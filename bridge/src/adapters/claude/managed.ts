/**
 * One Baton-managed Claude session driven through the Agent SDK (research E.2): streaming input,
 * SDK-bundled Claude Code, CLI-parity options, phone approvals through `canUseTool`, live token
 * deltas, and a process lifecycle that can sleep when idle and transparently resume on the next
 * message. Messages are parsed defensively: the stream format evolves with Claude Code.
 */
import { randomUUID } from 'node:crypto';
import type { CanUseTool, ModelInfo, Options, PermissionMode, PermissionResult, SDKMessage } from '@anthropic-ai/claude-agent-sdk';
import type { ApprovalOutcome, Hub } from '../../hub.js';
import { log } from '../../log.js';
import {
  BatonError,
  LIMITS,
  truncateHead,
  type NoticeKind,
  type NoticeLevel,
  type Orchestration,
  type SessionStatus,
  type ToolStatus,
  type TranscriptItem,
  type Usage,
} from '../../protocol.js';
import { approvalKindFor, buildApprovalRequest, managedResult, sanitizeSuggestions } from './approval-map.js';
import { InputQueue } from './input-queue.js';
import {
  activityOf,
  finishOrchestration,
  initialOrchestration,
  newRef,
  notificationStatus,
  orchKindOf,
  usageTokens,
  withAgentActivity,
  withNotification,
  withToolResult,
  type OrchRef,
} from './orchestration.js';
import { ProgressTracker } from './progress.js';
import { isEffort, isPermissionMode, settingSourcesFor, type ClaudeSdk, type Effort, type FlagSettings, type QueryHandle } from './sdk.js';
import { compactText } from './transcript-map.js';
import { inputDiff, resultText, todosFrom, toolInputText, toolKind, toolPath, toolResultInfo, toolTitle } from './tools.js';
import { errorMessage, isRecord, num, oneLine, parseTime, str, text } from './util.js';

export type ManagedState = 'starting' | 'live' | 'dormant' | 'closed';
export type EndReason = 'stopped' | 'slept' | 'exited' | 'failed';

export interface ManagedHost {
  hub: Hub;
  sdk(): Promise<ClaudeSdk>;
  /** Base environment for the CLI child (PATH etc.); the session adds BATON_MANAGED_SESSION. */
  env(): Promise<Record<string, string | undefined>>;
  /** Called before a process (re)opens; may throw (cap reached, session live elsewhere). */
  beforeOpen(s: ManagedSession): Promise<void>;
  /** Whether the user trusted `cwd` in Claude Code (its own settings files load only then). */
  workspaceTrusted(cwd: string): Promise<boolean>;
  /** Session fields changed: republish. */
  changed(s: ManagedSession): void;
  /** The CLI process ended. */
  ended(s: ManagedSession, reason: EndReason): void;
  /** The CLI moved to a new conversation id (e.g. after /clear). */
  rekeyed(s: ManagedSession, oldNativeId: string): void;
  /** Models reported by a live CLI. */
  models(models: ModelInfo[]): void;
  projectName(cwd: string): string;
  /** A Workflow / Agent card with what is known from disk laid over it (orchestration.ts); pure. */
  decorate(s: ManagedSession, item: TranscriptItem): TranscriptItem;
}

export type Launch = { kind: 'new' } | { kind: 'resume' } | { kind: 'fork'; from: string };

export interface ManagedInit {
  nativeId: string;
  cwd: string;
  mode: PermissionMode;
  model?: string;
  effort?: Effort;
  /** Multi-agent orchestration from the first turn (the `ultracode` session setting). */
  ultracode?: boolean;
  launch: Launch;
}

interface Proc {
  q: QueryHandle;
  input: InputQueue;
  abort: AbortController;
  done: Promise<void>;
  /** Ultracode passed at start was confirmed (or refused) once this process reported in. */
  ultracodeChecked?: boolean;
}

interface StreamState {
  kind: 'assistant' | 'reasoning';
  text: string;
  ts: number;
}

const MAX_RECENT = 400;
const DELTA_FLUSH_MS = 50;
const CLOSE_GRACE_MS = 4000;
/** Card updates from the stream (sub-agent activity, task progress) go out at most this often per call. */
const ORCH_MIN_MS = 1000;
const MAX_REFS = 256;

const RESULT_ERRORS: Record<string, string> = {
  error_max_turns: 'Stopped after reaching the maximum number of turns.',
  error_max_budget_usd: 'Stopped after reaching the budget limit.',
  error_during_execution: 'The turn failed.',
  error_max_structured_output_retries: 'Claude could not produce the requested output.',
};

function delay(ms: number): Promise<void> {
  return new Promise((r) => setTimeout(r, ms).unref?.());
}

export class ManagedSession {
  nativeId: string;
  readonly cwd: string;
  mode: PermissionMode;
  model: string | undefined;
  /** Reasoning effort the next turn runs at, when known: what Baton set, or what the CLI reported. */
  effort: Effort | undefined;
  /** Multi-agent orchestration is on (the `ultracode` session setting Baton passes). */
  ultracode: boolean;
  /** When Baton last switched ultracode (a later marker in the transcript is newer news). */
  ultracodeSetAt: number | undefined;
  /** The ultracode setting a change on its way to the CLI asks for (setUltracode), and that change's number. */
  private ultracodeTarget: boolean | undefined;
  private ultracodeSeq = 0;
  status: SessionStatus = 'idle';
  /** `dormant` until the first open (sessions taken over open lazily on the first message). */
  state: ManagedState = 'dormant';
  turnStartedAt: number | undefined;
  lastActivity: string | undefined;
  lastAssistantText: string | undefined;
  lastEventAt = Date.now();
  readonly createdAt = Date.now();
  usage: Usage | undefined;
  version: string | undefined;
  readonly progress = new ProgressTracker();

  private launch: Launch;
  /** The effort passed to Claude Code at (re)start: chosen by the user, never a reported value. */
  private effortOption: Effort | undefined;
  private proc: Proc | undefined;
  private opening: Promise<void> | undefined;
  private stopping: EndReason | undefined;
  private lastTurnFailed = false;
  private interruptRequested = false;
  private untrustedNoticeSent = false;
  /** Transcript snapshots being built for subscribing phones: streamed chunks wait until they are taken. */
  private deltaHolds = 0;
  private modelsRequested = false;
  private lastErrorNoticeAt = 0;
  private rateLimitStatus: string | undefined;
  private turnId: string | undefined;
  private streamMsgId: string | undefined;
  private contextTokens: number | undefined;
  private contextWindow: number | undefined;
  private readonly recent = new Map<string, TranscriptItem>();
  private readonly streams = new Map<string, StreamState>();
  private readonly blockIndex = new Map<string, number>();
  private readonly ordinals = new Map<string, number>();
  private readonly toolCalls = new Map<string, { name: string; input: unknown; ts: number }>();
  private readonly approvals = new Map<string, Promise<PermissionResult>>();
  private readonly deltaBuf = new Map<string, string>();
  private deltaTimer: NodeJS.Timeout | undefined;
  /** Workflow / Agent calls of this process (live detail on disk is found through them). */
  private readonly orchRefs = new Map<string, OrchRef>();
  /** Background task id → the tool call that launched it. */
  private readonly taskTools = new Map<string, string>();
  /** Live background tasks (agents, workflows, shells): the process must not be put to sleep under them. */
  private readonly bgTasks = new Set<string>();
  /** The CLI reports the full set itself (background_tasks_changed). */
  private bgListed = false;
  private readonly orchTimers = new Map<string, NodeJS.Timeout>();
  private readonly orchSentAt = new Map<string, number>();

  constructor(
    private readonly host: ManagedHost,
    init: ManagedInit,
  ) {
    this.nativeId = init.nativeId;
    this.cwd = init.cwd;
    this.mode = init.mode;
    this.model = init.model && init.model !== 'default' ? init.model : undefined;
    this.effort = init.effort;
    this.effortOption = init.effort;
    this.ultracode = init.ultracode === true;
    if (this.ultracode) this.ultracodeSetAt = Date.now();
    this.launch = init.launch;
  }

  get hubId(): string {
    return `claude:${this.nativeId}`;
  }

  get isLive(): boolean {
    return this.proc !== undefined;
  }

  /** How the next process start attaches to the conversation. */
  get launchKind(): Launch['kind'] {
    return this.launch.kind;
  }

  /**
   * Background work is still running in this process (a workflow, a background agent or shell): it
   * would die with the process, so the session must not be put to sleep.
   */
  get hasBackgroundWork(): boolean {
    if (this.bgTasks.size > 0) return true;
    if (this.bgListed) return false;
    for (const id of this.orchRefs.keys()) {
      const t = this.recent.get(id)?.tool;
      if (t?.orchestration?.status === 'running' && t.status !== 'running' && t.status !== 'pending') return true;
    }
    return false;
  }

  /** Workflow / Agent calls this session made (for reading their live detail from disk). */
  orchestrationRefs(): OrchRef[] {
    return [...this.orchRefs.values()];
  }

  /** A recent item by id (the stream's view). */
  recentItem(id: string): TranscriptItem | undefined {
    return this.recent.get(id);
  }

  /** The detail of a card changed on disk: send it again if that changes what phones see. */
  refreshOrchestration(id: string): void {
    const item = this.recent.get(id);
    if (!item?.tool?.orchestration) return;
    const out = this.host.decorate(this, item);
    if (out === item || JSON.stringify(out) === JSON.stringify(item)) return;
    this.updateItem(out);
  }

  /**
   * Items produced by the live stream recently (oldest → newest), for transcript merges. Streaming
   * text is as far as phones were sent it: chunks not flushed yet are not in it (they follow as
   * item.delta, so a subscribe snapshot plus the deltas after it never repeat text).
   */
  recentItems(): TranscriptItem[] {
    return [...this.recent.values()];
  }

  /**
   * A phone is subscribing: hold streamed chunks back while its snapshot (recentItems) is built, so
   * none is both inside the snapshot and sent to it as a delta. Pair with releaseDeltas().
   */
  holdDeltas(): void {
    this.deltaHolds++;
  }

  /** The snapshot was taken: send the chunks held meanwhile (they arrive after it). */
  releaseDeltas(): void {
    if (this.deltaHolds === 0) return;
    this.deltaHolds--;
    if (this.deltaHolds === 0) this.flushDeltas();
  }

  // ------------------------------------------------------------------ lifecycle

  /** Start (or resume) the CLI process; optionally run a first prompt. */
  async open(firstPrompt?: string): Promise<void> {
    if (this.state === 'closed') throw new BatonError('not_controllable', 'This session was stopped. Resume it to continue.');
    if (this.proc) {
      if (firstPrompt) this.pushUser(firstPrompt);
      return;
    }
    this.opening ??= this.doOpen().finally(() => {
      this.opening = undefined;
    });
    await this.opening;
    if (firstPrompt) this.pushUser(firstPrompt);
  }

  private async doOpen(): Promise<void> {
    this.state = 'starting';
    let q: QueryHandle;
    let input: InputQueue;
    let abort: AbortController;
    let trusted: boolean;
    try {
      await this.host.beforeOpen(this);
      const sdk = await this.host.sdk();
      const env = await this.host.env();
      trusted = await this.host.workspaceTrusted(this.cwd).catch(() => false);
      input = new InputQueue();
      abort = new AbortController();
      try {
        q = sdk.query({ prompt: input, options: this.buildOptions(env, abort, trusted) });
      } catch (e) {
        input.close();
        throw new BatonError('agent_unavailable', `Could not start Claude Code: ${errorMessage(e)}`);
      }
    } catch (e) {
      if (this.state === 'starting') this.state = 'dormant';
      throw e instanceof BatonError ? e : new BatonError('agent_unavailable', `Could not start Claude Code: ${errorMessage(e)}`);
    }
    const proc: Proc = { q, input, abort, done: Promise.resolve() };
    this.proc = proc;
    this.launch = { kind: 'resume' }; // later re-opens continue the same conversation
    this.state = 'live';
    this.lastEventAt = Date.now();
    proc.done = this.pump(proc);
    this.host.changed(this);
    if (!trusted && !this.untrustedNoticeSent) {
      this.untrustedNoticeSent = true;
      this.notice(
        'info',
        'warning',
        `Folder settings not loaded · ${this.host.projectName(this.cwd)}`,
        "This folder isn't trusted in Claude Code on this computer, so its own .claude settings (hooks, permission rules, environment, CLAUDE.md) were not loaded. Open the folder in Claude Code on the computer and trust it to use them.",
      );
    }
  }

  private buildOptions(env: Record<string, string | undefined>, abort: AbortController, trusted: boolean): Options {
    const options: Options = {
      cwd: this.cwd,
      // SDK sessions treat every folder as trusted: a repository's own settings load only once the
      // user trusted the folder in Claude Code (see trust.ts).
      settingSources: settingSourcesFor(trusted),
      systemPrompt: { type: 'preset', preset: 'claude_code' },
      permissionMode: this.mode,
      // Makes "Full auto" selectable later from the phone (biometric-gated there); it does not enable it.
      allowDangerouslySkipPermissions: true,
      canUseTool: this.canUseTool,
      includePartialMessages: true,
      thinking: { type: 'adaptive', display: 'summarized' },
      toolConfig: { askUserQuestion: { previewFormat: 'markdown' } },
      env: { ...env, BATON_MANAGED_SESSION: this.nativeId },
      abortController: abort,
      stderr: (data: string) => log.debug(`claude[${this.nativeId.slice(0, 8)}] ${data.trimEnd().slice(0, 500)}`),
      ...(this.model ? { model: this.model } : {}),
      ...(this.effortOption ? { effort: this.effortOption } : {}),
      // Session-scoped: passed again on every (re)start of the process.
      ...(this.ultracodeWanted ? { settings: { ultracode: true } } : {}),
    };
    const launch = this.launch;
    if (launch.kind === 'new') options.sessionId = this.nativeId;
    else if (launch.kind === 'resume') options.resume = this.nativeId;
    else {
      options.resume = launch.from;
      options.forkSession = true;
      options.sessionId = this.nativeId;
    }
    return options;
  }

  private async pump(proc: Proc): Promise<void> {
    let failure: unknown;
    try {
      for await (const m of proc.q) {
        this.lastEventAt = Date.now();
        try {
          this.handle(m, proc);
        } catch (e) {
          log.warn(`claude managed ${this.nativeId}: failed to handle a ${String((m as { type?: unknown }).type)} message`, e);
        }
      }
    } catch (e) {
      failure = e;
    }
    try {
      this.processEnded(proc, failure);
    } catch (e) {
      log.warn(`claude managed ${this.nativeId}: cleanup after the process ended failed`, e);
    }
  }

  private processEnded(proc: Proc, failure: unknown): void {
    if (this.proc !== proc) return;
    this.proc = undefined;
    proc.input.close();
    const reason: EndReason = this.stopping ?? (failure ? 'failed' : 'exited');
    this.stopping = undefined;
    this.flushDeltas();
    this.finalizeStreams();
    this.interruptOpenTools();
    this.endOrchestrations(); // background work dies with the process
    this.turnStartedAt = undefined;
    if (reason === 'stopped') {
      this.state = 'closed';
      this.status = 'ended';
    } else {
      this.state = 'dormant';
      if (reason === 'slept') {
        this.status = this.lastTurnFailed ? 'error' : 'idle';
      } else {
        this.status = 'error';
        this.lastTurnFailed = true;
        if (Date.now() - this.lastErrorNoticeAt > 5000) {
          this.notice('error', 'error', `Claude stopped · ${this.host.projectName(this.cwd)}`, failure ? errorMessage(failure) : 'The Claude Code process exited.');
        }
      }
    }
    log.info(`claude managed ${this.nativeId}: process ended (${reason})`);
    this.host.ended(this, reason);
    this.host.changed(this);
  }

  /** Close the process because it has been idle; the next message resumes it. Not while background work runs. */
  async sleep(): Promise<void> {
    if (!this.proc || this.status === 'running' || this.status === 'waiting' || this.hasBackgroundWork) return;
    await this.closeProc('slept');
  }

  /** Bridge shutdown: end the process whatever it is doing; the conversation stays resumable. */
  async shutdown(): Promise<void> {
    if (this.opening) await this.opening.catch(() => undefined);
    const proc = this.proc;
    if (!proc) return;
    if (this.status === 'running' || this.status === 'waiting') await proc.q.interrupt().catch(() => undefined);
    await this.closeProc('slept');
  }

  /** End the session for good: it becomes history. */
  async stop(): Promise<void> {
    if (this.state === 'closed') return;
    if (this.opening) await this.opening.catch(() => undefined);
    if (!this.proc) {
      this.state = 'closed';
      this.status = 'ended';
      this.host.ended(this, 'stopped');
      this.host.changed(this);
      return;
    }
    if (this.status === 'running' || this.status === 'waiting') {
      await this.proc.q.interrupt().catch(() => undefined);
    }
    await this.closeProc('stopped');
  }

  private async closeProc(reason: EndReason): Promise<void> {
    const proc = this.proc;
    if (!proc) return;
    this.stopping = reason;
    proc.input.close();
    const finished = await Promise.race([proc.done.then(() => true), delay(CLOSE_GRACE_MS).then(() => false)]);
    if (!finished) {
      try {
        proc.q.close();
      } catch {
        /* already closed */
      }
      proc.abort.abort();
      await Promise.race([proc.done, delay(CLOSE_GRACE_MS)]);
    }
    this.processEnded(proc, undefined); // no-op when the pump already finished
  }

  // ------------------------------------------------------------------ controls

  async send(textIn: string): Promise<void> {
    if (this.state === 'closed') throw new BatonError('not_controllable', 'This session was stopped. Resume it to continue.');
    await this.open();
    this.pushUser(textIn);
  }

  async interrupt(): Promise<void> {
    const proc = this.proc;
    if (!proc) return;
    // Only a running turn can be interrupted: a stale flag would pass the next turn's failure off
    // as an interruption.
    if (this.status === 'running' || this.status === 'waiting') this.interruptRequested = true;
    try {
      await proc.q.interrupt();
    } catch (e) {
      this.interruptRequested = false;
      throw new BatonError('conflict', `Could not interrupt: ${errorMessage(e)}`);
    }
  }

  async setMode(mode: PermissionMode): Promise<void> {
    if (this.proc) {
      try {
        const r = await this.proc.q.setPermissionMode(mode);
        const applied = isRecord(r) && isPermissionMode(r.mode) ? r.mode : mode;
        this.mode = applied;
      } catch (e) {
        throw new BatonError('conflict', `Claude Code refused the mode change: ${errorMessage(e)}`);
      }
    } else {
      this.mode = mode;
    }
    this.host.changed(this);
  }

  async setModel(model: string): Promise<void> {
    const next = model === 'default' ? undefined : model;
    if (this.proc) {
      try {
        await this.proc.q.setModel(next);
      } catch (e) {
        throw new BatonError('conflict', `Claude Code refused the model change: ${errorMessage(e)}`);
      }
    }
    this.model = next;
    this.host.changed(this);
  }

  /**
   * Reasoning effort from the next turn on. A live process gets it as a session setting at once; a
   * sleeping one at its next start. An effort change alone would also turn ultracode off, so it is
   * sent along while ultracode is on (`keepUltracode`: on here or, e.g., from the user's settings).
   */
  async setEffort(effort: Effort, keepUltracode = this.ultracode): Promise<void> {
    const flags: FlagSettings = keepUltracode ? { effortLevel: effort, ultracode: true } : { effortLevel: effort };
    await this.applyFlags(flags, `Claude Code refused the effort change`);
    this.effortOption = effort;
    this.effort = effort;
    if (keepUltracode && !this.ultracode) {
      this.ultracode = true;
      this.ultracodeSetAt = Date.now();
    }
    this.host.changed(this);
  }

  /** Multi-agent orchestration ("ultracode") on or off from the next turn on. */
  async setUltracode(enabled: boolean): Promise<void> {
    // Known at once: a process that reports in (or starts) while the change is on its way must not undo it.
    const seq = ++this.ultracodeSeq;
    this.ultracodeTarget = enabled;
    try {
      await this.applyFlags({ ultracode: enabled }, enabled ? 'Ultracode could not be turned on' : 'Ultracode could not be turned off');
    } finally {
      if (seq === this.ultracodeSeq) this.ultracodeTarget = undefined;
    }
    this.ultracode = enabled;
    this.ultracodeSetAt = Date.now();
    this.host.changed(this);
  }

  /** Ultracode as the user wants it: a change still on its way, else the current setting. */
  private get ultracodeWanted(): boolean {
    return this.ultracodeTarget ?? this.ultracode;
  }

  /**
   * Ultracode passed at start (`--settings`) is not refused there when the account or model cannot
   * use it: setting it again on the running process is a no-op when it is on and says why otherwise.
   */
  private confirmUltracode(proc: Proc): void {
    proc.q.applyFlagSettings({ ultracode: true }).then(
      () => undefined,
      (e: unknown) => {
        if (this.proc !== proc || !this.ultracodeWanted) return;
        this.ultracode = false;
        this.ultracodeSetAt = Date.now();
        this.notice('info', 'warning', `Ultracode is off · ${this.host.projectName(this.cwd)}`, `Claude Code could not turn it on: ${oneLine(errorMessage(e), 300)}`);
        this.host.changed(this);
      },
    );
  }

  private async applyFlags(flags: FlagSettings, failure: string): Promise<void> {
    if (this.state === 'closed') throw new BatonError('not_controllable', 'This session was stopped. Resume it to continue.');
    if (this.opening) await this.opening.catch(() => undefined); // a process being started gets it too
    const proc = this.proc;
    if (!proc) return; // applied when the process next starts
    try {
      await proc.q.applyFlagSettings(flags);
    } catch (e) {
      throw new BatonError('conflict', `${failure}: ${errorMessage(e)}`);
    }
  }

  private pushUser(textIn: string): void {
    const proc = this.proc;
    if (!proc) throw new BatonError('not_controllable', 'The session is not running');
    if (proc.input.isClosed) throw new BatonError('conflict', 'The session is restarting; try again in a moment');
    const uuid = proc.input.push(textIn, { uuid: randomUUID() });
    const now = Date.now();
    const busy = this.status === 'running' || this.status === 'waiting';
    if (!busy) this.interruptRequested = false; // a fresh turn
    this.turnId = uuid;
    // Sent while Claude works: Claude Code queues it and takes it in at the next step.
    this.addItem({ id: uuid, kind: 'user', ts: now, text: truncateHead(textIn, LIMITS.textMax), turnId: uuid, ...(busy ? { via: 'queued' as const } : {}) });
    this.status = 'running';
    this.turnStartedAt ??= now;
    this.lastTurnFailed = false;
    this.lastEventAt = now;
    this.host.changed(this);
  }

  // ------------------------------------------------------------------ approvals

  private readonly canUseTool: CanUseTool = (toolName, input, opts) => {
    // Re-delivered requests (after a transport gap) share one phone prompt.
    const existing = this.approvals.get(opts.requestId);
    if (existing) return existing;
    const p = this.askPhone(toolName, input, opts).finally(() => this.approvals.delete(opts.requestId));
    this.approvals.set(opts.requestId, p);
    return p;
  };

  private async askPhone(toolName: string, input: Record<string, unknown>, opts: Parameters<CanUseTool>[2]): Promise<PermissionResult> {
    const cancelled: PermissionResult = { behavior: 'deny', message: 'The permission request was cancelled.' };
    if (opts.signal.aborted) return cancelled;
    const suggestions = sanitizeSuggestions(opts.suggestions);
    const kind = approvalKindFor(toolName);
    const req = await buildApprovalRequest({
      sessionId: this.hubId,
      toolName,
      input,
      cwd: this.cwd,
      suggestions,
      suppressAlways: opts.suppressAlwaysAllowRule,
      title: opts.title,
      displayName: opts.displayName,
      description: opts.description,
      decisionReason: opts.decisionReason,
      blockedPath: opts.blockedPath,
      source: 'managed',
    });
    if (opts.signal.aborted) return cancelled;
    this.setToolStatus(opts.toolUseID, 'pending');
    const { id, outcome } = this.host.hub.requestApproval(req);
    const onAbort = () => this.host.hub.cancelApproval(id, 'cancelled');
    opts.signal.addEventListener('abort', onAbort, { once: true });
    let result: ApprovalOutcome;
    try {
      result = await outcome;
    } finally {
      opts.signal.removeEventListener('abort', onAbort);
    }
    const permission = managedResult(kind, result, input, suggestions);
    if (kind === 'plan' && result.decision === 'allowAlways') {
      this.mode = 'acceptEdits';
      this.host.changed(this);
    }
    if (result.decision === 'deny') this.setToolStatus(opts.toolUseID, 'denied');
    else if (permission.behavior === 'allow') this.setToolStatus(opts.toolUseID, 'running');
    return permission;
  }

  // ------------------------------------------------------------------ stream handling

  private handle(msg: SDKMessage, proc: Proc): void {
    const m = msg as unknown as Record<string, unknown>;
    if (m.parent_tool_use_id) {
      this.onSubagent(m); // sub-agent traffic: only its latest activity shows, on the Agent call's card
      return;
    }
    switch (m.type) {
      case 'system':
        this.onSystem(m, proc);
        return;
      case 'stream_event':
        this.onStreamEvent(m.event);
        return;
      case 'assistant':
        this.onAssistant(m);
        return;
      case 'user':
        this.onUser(m);
        return;
      case 'result':
        this.onResult(m);
        return;
      case 'auth_status':
        if (text(m.error)) {
          this.addItem({ id: str(m.uuid) ?? randomUUID(), kind: 'error', ts: Date.now(), text: `Sign-in problem: ${String(m.error)}` });
          this.notice('error', 'error', `Claude needs you to sign in · ${this.host.projectName(this.cwd)}`, 'Open Claude Code on the computer to sign in again.');
        }
        return;
      case 'rate_limit_event':
        this.onRateLimit(m.rate_limit_info);
        return;
      case 'conversation_reset':
        this.onReset(m);
        return;
      default:
        return;
    }
  }

  private onSystem(m: Record<string, unknown>, proc: Proc): void {
    switch (m.subtype) {
      case 'init': {
        this.version = text(m.claude_code_version) ?? this.version;
        const model = text(m.model);
        if (model) this.model = model;
        if (isPermissionMode(m.permissionMode)) this.mode = m.permissionMode;
        // The level the next message runs at, after settings, caps and model support (newer CLIs).
        if (isEffort(m.effort)) this.effort = m.effort;
        else if (m.effort === null) this.effort = undefined;
        if (this.ultracodeWanted && !proc.ultracodeChecked) {
          proc.ultracodeChecked = true;
          this.confirmUltracode(proc);
        }
        if (!this.modelsRequested) {
          this.modelsRequested = true;
          proc.q
            .supportedModels()
            .then((models) => this.host.models(models))
            .catch((e) => log.debug('supportedModels failed', e));
        }
        this.host.changed(this);
        return;
      }
      case 'session_state_changed': {
        if (m.state === 'running') {
          this.status = 'running';
          this.turnStartedAt ??= Date.now();
        } else if (m.state === 'requires_action') {
          this.status = 'waiting';
        } else if (m.state === 'idle') {
          this.flushDeltas();
          this.status = this.lastTurnFailed ? 'error' : 'idle';
          this.turnStartedAt = undefined;
        }
        this.host.changed(this);
        return;
      }
      case 'status': {
        if (m.status === 'compacting') this.lastActivity = 'Compacting conversation…';
        if (isPermissionMode(m.permissionMode)) this.mode = m.permissionMode;
        this.host.changed(this);
        return;
      }
      case 'compact_boundary':
        this.addItem({ id: str(m.uuid) ?? randomUUID(), kind: 'system', ts: Date.now(), text: compactText(m.compact_metadata) });
        return;
      case 'api_retry': {
        const attempt = num(m.attempt);
        const max = num(m.max_retries);
        this.lastActivity = attempt !== undefined && max !== undefined ? `Retrying (${attempt}/${max})…` : 'Retrying…';
        this.host.changed(this);
        return;
      }
      case 'permission_denied': {
        const id = text(m.tool_use_id);
        if (id) this.setToolStatus(id, 'denied');
        return;
      }
      case 'informational':
      case 'local_command_output': {
        const content = text(m.content);
        if (content) {
          this.addItem({
            id: str(m.uuid) ?? randomUUID(),
            kind: 'system',
            ts: Date.now(),
            text: truncateHead(content, LIMITS.textMax),
          });
        }
        return;
      }
      case 'task_started':
      case 'task_progress':
      case 'task_notification':
      case 'task_updated':
      case 'background_tasks_changed':
        this.onTask(m);
        return;
      default:
        return;
    }
  }

  // ------------------------------------------------------------------ background tasks and cards

  /** Background task events: which tasks live, and the Workflow / Agent cards they belong to. */
  private onTask(m: Record<string, unknown>): void {
    const taskId = text(m.task_id);
    const toolUseId = text(m.tool_use_id) ?? (taskId ? this.taskTools.get(taskId) : undefined);
    switch (m.subtype) {
      case 'task_started': {
        if (taskId && toolUseId) {
          this.taskTools.set(taskId, toolUseId);
          if (this.taskTools.size > MAX_REFS) {
            const first = this.taskTools.keys().next().value;
            if (first !== undefined) this.taskTools.delete(first);
          }
        }
        const background = m.is_backgrounded === true || m.task_type === 'local_workflow';
        if (taskId && background && m.ambient !== true) this.bgTasks.add(taskId);
        return;
      }
      case 'task_progress': {
        if (!toolUseId || this.recent.get(toolUseId)?.tool?.kind !== 'task') return;
        const usage = isRecord(m.usage) ? m.usage : undefined;
        const tokens = num(usage?.total_tokens);
        this.updateOrchestration(toolUseId, (o) => withAgentActivity(o, text(m.summary), tokens));
        return;
      }
      case 'task_notification': {
        if (taskId && this.bgTasks.delete(taskId)) this.host.changed(this);
        if (!toolUseId) return;
        const usage = isRecord(m.usage) ? m.usage : undefined;
        const tokens = num(usage?.total_tokens);
        const isTask = this.recent.get(toolUseId)?.tool?.kind === 'task';
        this.updateOrchestration(toolUseId, (o) => withNotification(isTask ? withAgentActivity(o, undefined, tokens) : o, m.status, Date.now()), true);
        return;
      }
      case 'task_updated': {
        const patch = isRecord(m.patch) ? m.patch : undefined;
        if (!patch || !taskId) return;
        if (patch.is_backgrounded === true) this.bgTasks.add(taskId);
        if (!notificationStatus(patch.status)) return;
        if (this.bgTasks.delete(taskId)) this.host.changed(this);
        if (toolUseId) this.updateOrchestration(toolUseId, (o) => withNotification(o, patch.status, parseTime(patch.end_time) ?? Date.now()), true);
        return;
      }
      case 'background_tasks_changed': {
        if (!Array.isArray(m.tasks)) return;
        this.bgListed = true;
        this.bgTasks.clear();
        for (const t of m.tasks) {
          if (isRecord(t) && t.ambient !== true && text(t.task_id)) this.bgTasks.add(String(t.task_id));
        }
        this.host.changed(this);
        return;
      }
      default:
        return;
    }
  }

  /** A sub-agent's message: its latest tool call or text becomes the activity line of its Agent card. */
  private onSubagent(m: Record<string, unknown>): void {
    if (m.type !== 'assistant') return;
    const parent = text(m.parent_tool_use_id);
    if (!parent || this.recent.get(parent)?.tool?.kind !== 'task') return;
    const msg = isRecord(m.message) ? m.message : undefined;
    const activity = activityOf(msg?.content, this.cwd);
    const tokens = usageTokens(msg?.usage);
    if (!activity && tokens === undefined) return;
    this.updateOrchestration(parent, (o) => withAgentActivity(o, activity, tokens));
  }

  /**
   * Change one card. Progress goes out at most about once a second per call (the latest state, on a
   * trailing timer); a card that ends (`urgent`) goes out at once.
   */
  private updateOrchestration(id: string, fn: (o: Orchestration) => Orchestration, urgent = false): void {
    const item = this.recent.get(id);
    const o = item?.tool?.orchestration;
    if (!item?.tool || !o) return;
    const next = fn(o);
    if (next === o) return;
    const updated: TranscriptItem = { ...item, tool: { ...item.tool, orchestration: next } };
    const wait = ORCH_MIN_MS - (Date.now() - (this.orchSentAt.get(id) ?? 0));
    if (urgent || wait <= 0) {
      this.sendOrchestration(updated);
      return;
    }
    this.remember(updated);
    if (this.orchTimers.has(id)) return;
    const t = setTimeout(() => {
      this.orchTimers.delete(id);
      const latest = this.recent.get(id);
      if (latest) this.sendOrchestration(latest);
    }, wait);
    t.unref?.();
    this.orchTimers.set(id, t);
  }

  private sendOrchestration(item: TranscriptItem): void {
    const t = this.orchTimers.get(item.id);
    if (t) clearTimeout(t);
    this.orchTimers.delete(item.id);
    this.orchSentAt.set(item.id, Date.now());
    if (this.orchSentAt.size > MAX_REFS) {
      const first = this.orchSentAt.keys().next().value;
      if (first !== undefined) this.orchSentAt.delete(first);
    }
    this.updateItem(item);
  }

  /** The process ended: cards still running end with it. */
  private endOrchestrations(): void {
    const now = Date.now();
    for (const id of this.orchRefs.keys()) this.updateOrchestration(id, (o) => finishOrchestration(o, 'cancelled', now), true);
    this.bgTasks.clear();
    this.bgListed = false;
  }

  private onStreamEvent(ev: unknown): void {
    if (!isRecord(ev)) return;
    switch (ev.type) {
      case 'message_start':
        this.streamMsgId = isRecord(ev.message) ? text(ev.message.id) : undefined;
        return;
      case 'content_block_start': {
        const msgId = this.streamMsgId;
        const index = num(ev.index);
        if (!msgId || index === undefined) return;
        this.noteBlock(msgId, index);
        const block = isRecord(ev.content_block) ? ev.content_block : undefined;
        if (!block || (block.type !== 'text' && block.type !== 'thinking')) return;
        const kind = block.type === 'text' ? 'assistant' : 'reasoning';
        const initial = (block.type === 'text' ? str(block.text) : str(block.thinking)) ?? '';
        const id = `${msgId}#${index}`;
        const ts = Date.now();
        this.streams.set(id, { kind, text: initial, ts });
        this.addItem({ id, kind, ts, text: initial, streaming: true, ...(this.turnId ? { turnId: this.turnId } : {}) });
        return;
      }
      case 'content_block_delta': {
        const msgId = this.streamMsgId;
        const index = num(ev.index);
        if (!msgId || index === undefined || !isRecord(ev.delta)) return;
        const id = `${msgId}#${index}`;
        const s = this.streams.get(id);
        if (!s) return;
        const d = ev.delta;
        const chunk = d.type === 'text_delta' ? str(d.text) : d.type === 'thinking_delta' ? str(d.thinking) : undefined;
        if (!chunk || s.text.length >= LIMITS.textMax) return;
        s.text += chunk;
        this.deltaBuf.set(id, (this.deltaBuf.get(id) ?? '') + chunk);
        this.deltaTimer ??= setTimeout(() => {
          try {
            this.flushDeltas();
          } catch (e) {
            log.debug('claude managed: delta flush failed', e);
          }
        }, DELTA_FLUSH_MS);
        return;
      }
      case 'content_block_stop': {
        const index = num(ev.index);
        if (this.streamMsgId && index !== undefined) this.noteBlock(this.streamMsgId, index);
        return;
      }
      default:
        return;
    }
  }

  private onAssistant(m: Record<string, unknown>): void {
    const msg = isRecord(m.message) ? m.message : undefined;
    if (!msg) return;
    const blocks: unknown[] = Array.isArray(msg.content) ? msg.content : [];
    const msgId = text(msg.id);
    const uuid = text(m.uuid) ?? randomUUID();
    const isError = m.error !== undefined && m.error !== null;
    const model = text(msg.model);
    if (model && model !== '<synthetic>') this.model = model;
    if (isRecord(msg.usage)) {
      const u = msg.usage;
      const tokens = (num(u.input_tokens) ?? 0) + (num(u.cache_read_input_tokens) ?? 0) + (num(u.cache_creation_input_tokens) ?? 0) + (num(u.output_tokens) ?? 0);
      if (tokens > 0) this.contextTokens = tokens;
    }
    const turn = this.turnId ? { turnId: this.turnId } : {};
    blocks.forEach((b, i) => {
      if (!isRecord(b)) return;
      const idx = blocks.length > 1 ? i : msgId ? (this.blockIndex.get(msgId) ?? this.nextOrdinal(msgId)) : i;
      const id = msgId ? `${msgId}#${idx}` : `${uuid}#${i}`;
      if (b.type === 'text' || b.type === 'thinking') {
        const kind = b.type === 'text' ? (isError ? 'error' : 'assistant') : 'reasoning';
        const stream = this.streams.get(id);
        const full = (b.type === 'text' ? str(b.text) : str(b.thinking)) || stream?.text || '';
        this.streams.delete(id);
        if (!full.trim()) {
          if (stream) this.updateItem({ id, kind, ts: stream.ts, text: '', streaming: false, ...turn });
          return;
        }
        const item: TranscriptItem = { id, kind, ts: stream?.ts ?? Date.now(), text: truncateHead(full, LIMITS.textMax), streaming: false, ...turn };
        if (stream || this.recent.has(id)) this.updateItem(item);
        else this.addItem(item);
        if (b.type === 'text') {
          this.lastActivity = oneLine(full, LIMITS.lastActivityMax);
          this.lastAssistantText = oneLine(full, 300);
        }
      } else if (b.type === 'tool_use' || b.type === 'server_tool_use' || b.type === 'mcp_tool_use') {
        const toolId = text(b.id) ?? id;
        const name = text(b.name) ?? 'tool';
        const input = b.input ?? {};
        const ts = Date.now();
        this.toolCalls.set(toolId, { name, input, ts });
        this.progress.onToolUse(name, toolId, input);
        const p = toolPath(name, input);
        const todos = name === 'TodoWrite' ? todosFrom(input) : undefined;
        const diff = name === 'Edit' || name === 'MultiEdit' || name === 'Write' ? inputDiff(name, input, this.cwd) : undefined;
        const inputText = toolInputText(name, input);
        const prev = this.recent.get(toolId);
        const orchKind = orchKindOf(name);
        if (orchKind && !this.orchRefs.has(toolId)) {
          this.orchRefs.set(toolId, newRef(orchKind, toolId, input, ts));
          if (this.orchRefs.size > MAX_REFS) {
            const first = this.orchRefs.keys().next().value;
            if (first !== undefined) this.orchRefs.delete(first);
          }
        }
        const orchestration = orchKind ? (prev?.tool?.orchestration ?? initialOrchestration(orchKind, toolId, input, prev?.ts ?? ts)) : undefined;
        const item: TranscriptItem = {
          id: toolId,
          kind: 'tool',
          ts: prev?.ts ?? ts,
          ...turn,
          tool: {
            name,
            kind: toolKind(name),
            title: toolTitle(name, input, this.cwd),
            status: prev?.tool?.status ?? 'running',
            ...(inputText !== undefined ? { input: inputText } : {}),
            ...(p ? { path: p } : {}),
            ...(todos ? { todos } : {}),
            ...(diff ? { diff } : {}),
            ...(orchestration ? { orchestration } : {}),
          },
        };
        if (prev) this.updateItem(item);
        else this.addItem(item);
        this.lastActivity = item.tool!.title;
      }
    });
    this.host.changed(this);
  }

  private onUser(m: Record<string, unknown>): void {
    const msg = isRecord(m.message) ? m.message : undefined;
    if (!msg || !Array.isArray(msg.content)) return;
    const results = msg.content.filter((b): b is Record<string, unknown> => isRecord(b) && b.type === 'tool_result');
    for (const b of results) this.onToolResult(b, results.length === 1 ? m.tool_use_result : undefined);
  }

  private onToolResult(b: Record<string, unknown>, structured: unknown): void {
    const id = text(b.tool_use_id);
    if (!id) return;
    const item = this.recent.get(id);
    const call = this.toolCalls.get(id);
    if (!item?.tool || !call) return;
    const info = toolResultInfo(call.name, call.input, b, structured, this.cwd);
    this.progress.onToolResult(call.name, id, structured, resultText(b.content), info.status !== 'ok');
    const tool = { ...item.tool, status: info.status };
    if (info.output !== undefined) tool.output = info.output;
    if (info.exitCode !== undefined) tool.exitCode = info.exitCode;
    if (info.diff) tool.diff = info.diff;
    if (info.todos) tool.todos = info.todos;
    tool.durationMs = info.durationMs ?? Math.max(0, Date.now() - call.ts);
    const ref = this.orchRefs.get(id);
    if (ref && tool.orchestration) tool.orchestration = withToolResult(tool.orchestration, ref, info.status, structured, Date.now());
    this.toolCalls.delete(id);
    this.updateItem({ ...item, tool });
  }

  private onResult(r: Record<string, unknown>): void {
    this.flushDeltas();
    this.finalizeStreams();
    this.updateUsage(r);
    const interrupted =
      this.interruptRequested || r.terminal_reason === 'aborted_streaming' || r.terminal_reason === 'aborted_tools';
    this.interruptRequested = false;
    const project = this.host.projectName(this.cwd);
    if (r.subtype === 'success' && r.is_error !== true) {
      this.lastTurnFailed = false;
      const body = text(r.result) ? oneLine(String(r.result), 300) : this.lastAssistantText;
      this.notice('turn_complete', 'success', `Claude finished · ${project}`, body);
    } else if (interrupted) {
      this.lastTurnFailed = false;
    } else {
      this.lastTurnFailed = true;
      const errors = Array.isArray(r.errors) ? r.errors.filter((e): e is string => typeof e === 'string' && e.trim().length > 0) : [];
      const detail =
        (r.subtype === 'success' ? text(r.result) : undefined) ?? (errors.length ? errors.join('\n') : RESULT_ERRORS[String(r.subtype)] ?? 'The turn failed.');
      this.addItem({ id: str(r.uuid) ?? randomUUID(), kind: 'error', ts: Date.now(), text: truncateHead(detail, LIMITS.textMax) });
      this.lastErrorNoticeAt = Date.now();
      this.notice('error', 'error', `Claude hit an error · ${project}`, oneLine(detail, 300));
    }
    this.status = this.lastTurnFailed ? 'error' : 'idle';
    this.turnStartedAt = undefined;
    this.host.changed(this);
  }

  private updateUsage(r: Record<string, unknown>): void {
    const usage: Usage = { ...(this.usage ?? {}) };
    const cost = num(r.total_cost_usd);
    if (cost !== undefined) usage.costUsd = cost;
    if (isRecord(r.modelUsage)) {
      let input = 0;
      let output = 0;
      let window = 0;
      for (const v of Object.values(r.modelUsage)) {
        if (!isRecord(v)) continue;
        input += (num(v.inputTokens) ?? 0) + (num(v.cacheReadInputTokens) ?? 0) + (num(v.cacheCreationInputTokens) ?? 0);
        output += num(v.outputTokens) ?? 0;
        window = Math.max(window, num(v.contextWindow) ?? 0);
      }
      if (input || output) {
        usage.inputTokens = input;
        usage.outputTokens = output;
      }
      if (window > 0) this.contextWindow = window;
    }
    if (this.contextTokens && this.contextWindow) {
      usage.contextPercent = Math.min(100, Math.round((100 * this.contextTokens) / this.contextWindow));
    }
    this.usage = usage;
  }

  private onRateLimit(info: unknown): void {
    if (!isRecord(info)) return;
    const status = str(info.status);
    if (!status || status === this.rateLimitStatus) return;
    this.rateLimitStatus = status;
    if (status === 'allowed_warning') this.notice('info', 'warning', 'Approaching the Claude usage limit', undefined);
    else if (status === 'rejected') this.notice('error', 'error', 'Claude usage limit reached', 'Claude will continue when the limit resets.');
  }

  private onReset(m: Record<string, unknown>): void {
    const next = text(m.new_conversation_id);
    if (!next || next === this.nativeId) return;
    const old = this.nativeId;
    this.flushDeltas();
    this.deltaBuf.clear(); // chunks still held for a snapshot belong to the previous conversation
    this.nativeId = next;
    this.recent.clear();
    this.streams.clear();
    this.toolCalls.clear();
    this.blockIndex.clear();
    this.ordinals.clear();
    for (const t of this.orchTimers.values()) clearTimeout(t);
    this.orchTimers.clear();
    this.orchSentAt.clear();
    this.orchRefs.clear(); // background tasks keep running; their cards were in the previous conversation
    this.contextTokens = undefined;
    this.host.rekeyed(this, old);
  }

  // ------------------------------------------------------------------ items

  /** The API block index the next `assistant` message of `msgId` refers to (bounded map). */
  private noteBlock(msgId: string, index: number): void {
    this.blockIndex.delete(msgId);
    this.blockIndex.set(msgId, index);
    if (this.blockIndex.size > 256) {
      const first = this.blockIndex.keys().next().value;
      if (first !== undefined) this.blockIndex.delete(first);
    }
  }

  private nextOrdinal(msgId: string): number {
    const n = this.ordinals.get(msgId) ?? 0;
    this.ordinals.set(msgId, n + 1);
    if (this.ordinals.size > 256) {
      const first = this.ordinals.keys().next().value;
      if (first !== undefined) this.ordinals.delete(first);
    }
    return n;
  }

  private setToolStatus(toolUseId: string | undefined, status: ToolStatus): void {
    if (!toolUseId) return;
    const item = this.recent.get(toolUseId);
    if (!item?.tool || item.tool.status === status) return;
    if (item.tool.status === 'ok' || item.tool.status === 'error') return;
    this.updateItem({ ...item, tool: { ...item.tool, status } });
  }

  private interruptOpenTools(): void {
    const now = Date.now();
    for (const [id] of this.toolCalls) {
      const item = this.recent.get(id);
      if (item?.tool && (item.tool.status === 'running' || item.tool.status === 'pending')) {
        const tool = { ...item.tool, status: 'error' as const, output: item.tool.output ?? 'Interrupted' };
        if (tool.orchestration) tool.orchestration = finishOrchestration(tool.orchestration, 'cancelled', now);
        this.updateItem({ ...item, tool });
      }
    }
    this.toolCalls.clear();
  }

  private finalizeStreams(): void {
    for (const [id, s] of this.streams) {
      this.updateItem({ id, kind: s.kind, ts: s.ts, text: truncateHead(s.text, LIMITS.textMax), streaming: false, ...(this.turnId ? { turnId: this.turnId } : {}) });
    }
    this.streams.clear();
  }

  private flushDeltas(): void {
    if (this.deltaTimer) {
      clearTimeout(this.deltaTimer);
      this.deltaTimer = undefined;
    }
    if (this.deltaHolds > 0 || this.deltaBuf.size === 0) return;
    const pending = [...this.deltaBuf];
    this.deltaBuf.clear();
    for (const [id, chunk] of pending) {
      const s = this.streams.get(id);
      const item = this.recent.get(id);
      if (s && item) this.recent.set(id, { ...item, text: s.text });
      this.host.hub.appendDelta(this.hubId, id, 'text', chunk);
    }
  }

  private remember(item: TranscriptItem): void {
    this.recent.set(item.id, item);
    if (this.recent.size > MAX_RECENT) {
      const first = this.recent.keys().next().value;
      if (first !== undefined) this.recent.delete(first);
    }
  }

  private addItem(item: TranscriptItem): void {
    this.flushDeltas();
    const out = item.tool?.orchestration ? this.host.decorate(this, item) : item;
    this.remember(out);
    this.host.hub.addItem(this.hubId, out);
  }

  private updateItem(item: TranscriptItem): void {
    // While held, chunks of this item are dropped: the full replacement carries them.
    if (this.deltaHolds > 0) this.deltaBuf.delete(item.id);
    else this.flushDeltas();
    const out = item.tool?.orchestration ? this.host.decorate(this, item) : item;
    this.remember(out);
    this.host.hub.updateItem(this.hubId, out);
  }

  private notice(kind: NoticeKind, level: NoticeLevel, title: string, body: string | undefined): void {
    this.host.hub.notice({ kind, level, title, ...(body ? { body } : {}), sessionId: this.hubId });
  }
}
