/**
 * Settings-hook events from Claude Code sessions Baton does not manage (research E.4).
 *
 * `PermissionRequest` is held: pushed to the phone at once when the user is away (or the session has
 * no dialog), otherwise kept silent until Claude Code's own `permission_prompt` notification says
 * the user is not answering, or presence flips to away. A held request ends with the phone's
 * decision, with "no decision" when it is resolved elsewhere (supersede), or at the deadline.
 * Other events only update session state and produce notices.
 */
import type { PermissionUpdate } from '@anthropic-ai/claude-agent-sdk';
import type { Hub } from '../../hub.js';
import { log } from '../../log.js';
import type { ApprovalKind, NoticeKind, NoticeLevel, SessionStatus } from '../../protocol.js';
import type { Presence } from '../types.js';
import { approvalKindFor, buildApprovalRequest, hookDecision, sanitizeSuggestions } from './approval-map.js';
import type { ToolResultSeen } from './meta.js';
import { isSafeSessionId } from './paths.js';
import { isHeadlessEntrypoint, type RegistryEntry } from './registry.js';
import { isRecord, num, oneLine, stableJson, text } from './util.js';

export interface HookActivity {
  event: string;
  nativeId: string;
  cwd?: string;
  transcriptPath?: string;
  status?: SessionStatus;
  /** SessionEnd: the session (process) is going away. */
  ended?: boolean;
  /** SessionStart: a session appeared; rescan the registry. */
  discover?: boolean;
}

export interface HookHost {
  hub: Hub;
  presence: Presence;
  /** Longest a held request may wait. */
  holdMs: number;
  /**
   * While present: how long a held request may wait for signs of a local permission dialog (registry
   * status `waiting`) from a CLI that reports status, before Baton answers "no decision" so Claude
   * Code decides on its own (default 8 s).
   */
  noDialogGraceMs?: number;
  isManaged(nativeId: string): boolean;
  /** The live registry entry of a session; `rescan` reads the registry afresh first. */
  registryEntry(nativeId: string, rescan: boolean): Promise<RegistryEntry | undefined>;
  activity(ev: HookActivity): void;
  /** The number of held requests for a session changed (tail its transcript while > 0). */
  heldChanged(nativeId: string, count: number): void;
  projectName(cwd: string | undefined): string;
}

interface Held {
  nativeId: string;
  toolName: string;
  inputKey: string;
  input: Record<string, unknown>;
  suggestions: PermissionUpdate[];
  kind: ApprovalKind;
  cwd?: string;
  /** The session's permission mode from the payload. */
  mode?: string;
  createdAt: number;
  deadline: number;
  approvalId?: string;
  escalating: boolean;
  sawWaiting: boolean;
  settled: boolean;
  timer?: NodeJS.Timeout;
  graceTimer?: NodeJS.Timeout;
  resolve: (v: Record<string, unknown> | null) => void;
  detach: () => void;
}

const STOP_ERRORS: Record<string, string> = {
  authentication_failed: 'Claude Code needs you to sign in again.',
  oauth_org_not_allowed: 'This account is not allowed to use Claude Code.',
  account_on_hold: 'The Claude account is on hold.',
  verification_required: 'The Claude account needs verification.',
  billing_error: 'There is a billing problem with the Claude account.',
  rate_limit: 'The usage limit was reached.',
  overloaded: 'Claude is overloaded right now.',
  invalid_request: 'The request to Claude was rejected.',
  model_not_found: 'The selected model is not available.',
  server_error: 'Claude had a server error.',
  max_output_tokens: 'The response hit the output limit.',
  cloud_credential_error: 'The cloud credentials are not valid.',
};

const MAX_SEEN = 1000;
/** Registry `waitingFor` while a permission dialog is open (e.g. "permission prompt"). */
const PERMISSION_WAIT_RE = /permission|approv/i;
/**
 * How much earlier than the hold a matching result may be and still answer it: only the relay's
 * latency (a call answered before its hook reached the bridge). An older result belongs to an
 * earlier identical call, e.g. the run before a quick re-run of the same command.
 */
const SKEW_MS = 500;
const NO_DIALOG_GRACE_MS = 8_000;

export class HookHandler {
  private readonly held = new Map<string, Held[]>();
  private readonly seen = new Map<string, number>();
  private readonly unsubscribePresence: () => void;
  private disposed = false;

  constructor(private readonly host: HookHost) {
    this.unsubscribePresence = host.presence.onChange((away) => {
      if (away) this.escalateAll();
    });
  }

  /** True once any hook arrived for this session (its notices then come from hooks). */
  hasHooks(nativeId: string): boolean {
    return this.seen.has(nativeId);
  }

  heldCount(nativeId: string): number {
    return this.held.get(nativeId)?.length ?? 0;
  }

  heldSessions(): string[] {
    return [...this.held.keys()];
  }

  async handle(event: string, payload: unknown, opts: { managedHint?: string; signal: AbortSignal }): Promise<Record<string, unknown> | null> {
    if (this.disposed || !isRecord(payload)) return null;
    const nativeId = text(payload.session_id);
    if (!nativeId || !isSafeSessionId(nativeId)) return null;
    // Baton's own SDK sessions answer through canUseTool; never double-prompt them. The relay's hint
    // (BATON_MANAGED_SESSION) counts only when it names a session Baton runs (it may differ from
    // session_id right after /clear): any repository could set that variable for its sessions.
    const hint = opts.managedHint;
    if (this.host.isManaged(nativeId) || (hint !== undefined && isSafeSessionId(hint) && this.host.isManaged(hint))) return null;
    this.markSeen(nativeId);
    const cwd = text(payload.cwd);
    const transcriptPath = text(payload.transcript_path);
    const activity = (status?: SessionStatus, extra: Partial<HookActivity> = {}) =>
      this.host.activity({ event, nativeId, ...(cwd ? { cwd } : {}), ...(transcriptPath ? { transcriptPath } : {}), ...(status ? { status } : {}), ...extra });

    switch (event) {
      case 'PermissionRequest':
        if (!text(payload.tool_name) || opts.signal.aborted) return null;
        activity('waiting');
        return this.permissionRequest(nativeId, payload, cwd, opts.signal);
      case 'PostToolUse':
      case 'PostToolUseFailure':
        this.supersedeTool(nativeId, text(payload.tool_name), payload.tool_input, num(payload.duration_ms));
        activity('running');
        return null;
      case 'UserPromptSubmit':
        this.supersedeSession(nativeId);
        activity('running');
        return null;
      case 'Stop': {
        this.supersedeSession(nativeId);
        activity('idle');
        const background = Array.isArray(payload.background_tasks) ? payload.background_tasks.length : 0;
        if (!background) {
          const body = text(payload.last_assistant_message);
          this.notice(nativeId, cwd, 'turn_complete', 'success', 'Claude finished', body ? oneLine(body, 300) : undefined);
        }
        return null;
      }
      case 'StopFailure': {
        this.supersedeSession(nativeId);
        activity('error');
        const reason = STOP_ERRORS[String(payload.error)] ?? 'The turn failed.';
        const details = text(payload.error_details);
        this.notice(nativeId, cwd, 'error', 'error', 'Claude hit an error', details ? `${reason} ${oneLine(details, 200)}` : reason);
        return null;
      }
      case 'Interrupt':
        this.supersedeSession(nativeId);
        activity('idle');
        return null;
      case 'Notification':
        this.notification(nativeId, payload, cwd);
        return null;
      case 'SessionStart':
        activity(undefined, { discover: true });
        return null;
      case 'SessionEnd':
        this.supersedeSession(nativeId);
        activity(undefined, { ended: true });
        return null;
      default:
        return null;
    }
  }

  // ------------------------------------------------------------------ supersede inputs

  /**
   * Registry poll result for a session with held requests. No entry says nothing: the session may
   * never have registered (headless, older CLIs, another config dir); a registered session that
   * goes away arrives as onSessionGone.
   */
  onRegistry(nativeId: string, entry: RegistryEntry | undefined): void {
    const list = this.held.get(nativeId);
    if (!list?.length || !entry) return;
    if (entry.status === 'waiting') {
      // Still waiting, but no longer on a permission prompt (e.g. now on a question): answered locally.
      if (entry.waitingFor && !PERMISSION_WAIT_RE.test(entry.waitingFor)) {
        for (const h of [...list]) if (h.sawWaiting) this.finish(h, null, 'local');
        return;
      }
      for (const h of list) h.sawWaiting = true;
      return;
    }
    if (entry.status === undefined) return;
    for (const h of [...list]) if (h.sawWaiting) this.finish(h, null, 'local');
  }

  /** A tool_result appeared in the session's transcript. */
  onToolResult(nativeId: string, r: ToolResultSeen): void {
    const list = this.held.get(nativeId);
    if (!list?.length) return;
    const key = stableJson(isRecord(r.input) ? r.input : {});
    const h = list.find((x) => x.toolName === r.name && x.inputKey === key && (r.ts === undefined || r.ts >= x.createdAt - SKEW_MS));
    if (h) this.finish(h, null, 'local');
  }

  /** The session's process is gone. */
  onSessionGone(nativeId: string): void {
    this.supersedeSession(nativeId);
  }

  dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    this.unsubscribePresence();
    for (const list of [...this.held.values()]) for (const h of [...list]) this.finish(h, null, 'cancelled');
  }

  // ------------------------------------------------------------------ internals

  private markSeen(nativeId: string): void {
    this.seen.delete(nativeId);
    this.seen.set(nativeId, Date.now());
    if (this.seen.size > MAX_SEEN) {
      const first = this.seen.keys().next().value;
      if (first !== undefined) this.seen.delete(first);
    }
  }

  private permissionRequest(
    nativeId: string,
    p: Record<string, unknown>,
    cwd: string | undefined,
    signal: AbortSignal,
  ): Promise<Record<string, unknown> | null> {
    const toolName = text(p.tool_name);
    if (!toolName || signal.aborted) return Promise.resolve(null);
    const input = isRecord(p.tool_input) ? p.tool_input : {};
    const now = Date.now();
    return new Promise((resolve) => {
      const held: Held = {
        nativeId,
        toolName,
        inputKey: stableJson(input),
        input,
        suggestions: sanitizeSuggestions(p.permission_suggestions),
        kind: approvalKindFor(toolName),
        ...(cwd ? { cwd } : {}),
        ...(text(p.permission_mode) ? { mode: text(p.permission_mode) } : {}),
        createdAt: now,
        deadline: now + Math.max(0, this.host.holdMs),
        escalating: false,
        sawWaiting: false,
        settled: false,
        resolve,
        detach: () => undefined,
      };
      const onAbort = () => this.finish(held, null, 'cancelled');
      signal.addEventListener('abort', onAbort, { once: true });
      held.detach = () => signal.removeEventListener('abort', onAbort);
      held.timer = setTimeout(() => this.finish(held, null, 'timeout'), Math.max(0, held.deadline - now));
      held.timer.unref?.();
      const list = this.held.get(nativeId) ?? [];
      list.push(held);
      this.held.set(nativeId, list);
      this.host.heldChanged(nativeId, list.length);
      void this.decide(held);
    });
  }

  /** Away or no local dialog: push now. Present: stay silent until escalated. */
  private async decide(held: Held): Promise<void> {
    try {
      if (this.host.presence.isAway()) return await this.escalate(held);
      // "Don't ask" mode shows no dialog: the call is denied unless a hook allows it. The user is
      // here and chose that mode, so let Claude Code deny as it would without Baton.
      if (held.mode === 'dontAsk') return this.finish(held, null);
      let entry = await this.host.registryEntry(held.nativeId, false);
      if (!entry && !held.settled) entry = await this.host.registryEntry(held.nativeId, true);
      if (held.settled) return;
      if (!entry || isHeadlessEntrypoint(entry.entrypoint)) return await this.escalate(held);
      if (entry.status === 'waiting' && (!entry.waitingFor || PERMISSION_WAIT_RE.test(entry.waitingFor))) held.sawWaiting = true;
      if (entry.status !== undefined && !held.sawWaiting) this.watchForDialog(held);
    } catch (e) {
      log.warn(`claude hook: could not classify a permission request for ${held.nativeId}`, e);
      await this.escalate(held);
    }
  }

  /**
   * A CLI that reports its status shows `waiting` while a permission dialog is open. Some requests
   * reach the hook with no dialog at all (deny-instead-of-prompting settings, hooks that run before
   * the dialog): holding those silently would freeze the session for up to an hour. Without a sign
   * of a dialog after a short grace, answer "no decision" so Claude Code goes on as it would without
   * Baton (shows its dialog, or denies).
   */
  private watchForDialog(held: Held): void {
    held.graceTimer = setTimeout(() => {
      held.graceTimer = undefined;
      void (async () => {
        if (held.settled || held.approvalId || held.escalating || held.sawWaiting || this.host.presence.isAway()) return;
        const entry = await this.host.registryEntry(held.nativeId, true).catch(() => undefined);
        if (held.settled || held.approvalId || held.escalating || held.sawWaiting || this.host.presence.isAway()) return;
        if (!entry || entry.status === undefined || entry.status === 'waiting') {
          if (entry?.status === 'waiting') held.sawWaiting = true;
          return;
        }
        log.debug(`claude hook: no permission dialog for ${held.nativeId}; leaving the ${held.toolName} request to Claude Code`);
        this.finish(held, null);
      })();
    }, Math.max(0, this.host.noDialogGraceMs ?? NO_DIALOG_GRACE_MS));
    held.graceTimer.unref?.();
  }

  private escalateAll(): void {
    for (const list of this.held.values()) for (const h of list) void this.escalate(h);
  }

  private escalateSession(nativeId: string): boolean {
    const list = this.held.get(nativeId);
    if (!list?.length) return false;
    for (const h of list) void this.escalate(h);
    return true;
  }

  private async escalate(held: Held): Promise<void> {
    if (held.settled || held.escalating || held.approvalId) return;
    held.escalating = true;
    try {
      const req = await buildApprovalRequest({
        sessionId: `claude:${held.nativeId}`,
        toolName: held.toolName,
        input: held.input,
        cwd: held.cwd,
        suggestions: held.suggestions,
        source: 'hook',
      });
      if (held.settled) return;
      const remaining = held.deadline - Date.now();
      if (remaining <= 0) return;
      const { id, outcome } = this.host.hub.requestApproval({ ...req, timeoutMs: remaining });
      held.approvalId = id;
      outcome.then(
        (o) => {
          if (held.settled) return;
          this.finish(held, hookDecision(held.kind, o, held.input, held.suggestions));
        },
        () => this.finish(held, null),
      );
    } catch (e) {
      log.warn(`claude hook: could not forward a permission request for ${held.nativeId}`, e);
    } finally {
      held.escalating = false;
    }
  }

  private finish(held: Held, value: Record<string, unknown> | null, cancel?: 'local' | 'cancelled' | 'timeout'): void {
    if (held.settled) return;
    held.settled = true;
    if (held.timer) clearTimeout(held.timer);
    if (held.graceTimer) clearTimeout(held.graceTimer);
    held.detach();
    const list = this.held.get(held.nativeId);
    if (list) {
      const i = list.indexOf(held);
      if (i >= 0) list.splice(i, 1);
      if (!list.length) this.held.delete(held.nativeId);
      this.host.heldChanged(held.nativeId, list.length);
    }
    if (cancel && held.approvalId) this.host.hub.cancelApproval(held.approvalId, cancel);
    try {
      held.resolve(value);
    } catch (e) {
      log.warn('claude hook: resolver threw', e);
    }
  }

  private supersedeTool(nativeId: string, toolName: string | undefined, input: unknown, durationMs: number | undefined): void {
    const list = this.held.get(nativeId);
    if (!list?.length || !toolName) return;
    const key = stableJson(isRecord(input) ? input : {});
    const startedAt = durationMs !== undefined ? Date.now() - durationMs : undefined;
    // FIFO among identical calls; a call that started before the request was held is a different one.
    const h = list.find((x) => x.toolName === toolName && x.inputKey === key && (startedAt === undefined || startedAt >= x.createdAt - SKEW_MS));
    if (h) this.finish(h, null, 'local');
  }

  private supersedeSession(nativeId: string): void {
    const list = this.held.get(nativeId);
    if (!list?.length) return;
    for (const h of [...list]) this.finish(h, null, 'local');
  }

  private notification(nativeId: string, p: Record<string, unknown>, cwd: string | undefined): void {
    const type = text(p.notification_type);
    const message = text(p.message);
    switch (type) {
      case 'permission_prompt':
        // The user has not answered the local dialog for a while: hand held requests to the phone.
        if (this.escalateSession(nativeId)) return;
        this.notice(nativeId, cwd, 'needs_input', 'warning', 'Claude needs your permission', message ? oneLine(message, 200) : undefined);
        return;
      case 'idle_prompt':
        // About 60 s after the turn ended; the Stop hook already sent "finished", so no second notice.
        this.host.activity({ event: 'Notification', nativeId, ...(cwd ? { cwd } : {}), status: 'idle' });
        return;
      case 'elicitation_dialog':
        this.notice(nativeId, cwd, 'needs_input', 'warning', 'Claude needs your input', message ? oneLine(message, 200) : undefined);
        return;
      default:
        return;
    }
  }

  private notice(nativeId: string, cwd: string | undefined, kind: NoticeKind, level: NoticeLevel, title: string, body: string | undefined): void {
    this.host.hub.notice({
      kind,
      level,
      title: `${title} · ${this.host.projectName(cwd)}`,
      ...(body ? { body } : {}),
      sessionId: `claude:${nativeId}`,
    });
  }
}
