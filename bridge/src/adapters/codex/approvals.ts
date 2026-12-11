/**
 * Server → client requests of `codex app-server` → phone approvals (docs/research/codex-protocol.md
 * §3.9, §9.5).
 *
 * Every approval-type request becomes `hub.requestApproval` (never with a timeout of our own) and is
 * answered with the mapped decision. Codex fans requests out to all subscribers and the first answer
 * wins: `serverRequest/resolved` (answered in a terminal, turn aborted) cancels the phone card with
 * `resolvedBy: local`, and Baton then stays silent. Requests Baton cannot handle get a JSON-RPC
 * error, which Codex treats as a denial. Approval ids embed the connection epoch, so they never
 * repeat across app-server restarts.
 */
import path from 'node:path';
import type { ApprovalOutcome, Hub } from '../../hub.js';
import { log } from '../../log.js';
import type { ApprovalQuestion, Decision, Risk } from '../../protocol.js';
import { commandRisk, editRisk } from '../../risk.js';
import type { CommandExecutionApprovalDecision, RequestId, ReviewDecision } from './generated/app-server.js';
import { changesDiff } from './items.js';
import { translateTurnItem } from './rollout.js';
import { ERR_METHOD_NOT_FOUND } from './rpc.js';
import type { CodexServer } from './server.js';
import { arr, displayCommand, displayPath, errorMessage, isRecord, num, oneLine, shellJoin, str, strArr, text } from './util.js';

export interface ApprovalHost {
  readonly hub: Hub;
  /** Session id of a thread this adapter has subscribed on `server` (sub-agents: the parent's); undefined if unknown. */
  sessionFor(server: CodexServer, threadId: string): Promise<string | undefined>;
  /** The raw ThreadItem (v2 shape) last seen for this item, if any. */
  cachedItem(threadId: string, itemId: string): Record<string, unknown> | undefined;
  /** Latest `turn/diff/updated` of the thread's current turn. */
  turnDiff(threadId: string): string | undefined;
  cwdOf(threadId: string): string | undefined;
  /** Show/clear the "awaiting approval" state on the transcript item. */
  setItemPending(threadId: string, itemId: string, pending: boolean): void;
  /** Tell the agent the user's message after a denial (best effort). */
  steer(threadId: string, text: string): Promise<void>;
  /** Pending approvals of the thread changed (status / waitingFor bookkeeping). */
  approvalsChanged(threadId: string): void;
}

interface PendingRequest {
  key: string;
  approvalId: string;
  server: CodexServer;
  rid: RequestId;
  threadId: string;
  itemId?: string;
  /** When Codex resolves the request by itself (auto-resolving questions), epoch ms. */
  deadline?: number;
  /** Answered elsewhere / connection gone: never reply. */
  settled: boolean;
}

interface Built {
  request: Parameters<Hub['requestApproval']>[0];
  reply: (outcome: ApprovalOutcome) => unknown;
  itemId?: string;
  /** Codex answers the request itself after this many ms (`autoResolutionMs`). */
  autoResolveMs?: number;
}

/**
 * Codex's own resolution this close to (or after) its deadline is a timeout, not an answer (the
 * deadline is counted from when the request reached Baton, a little after Codex started its clock).
 */
const DEADLINE_SLACK_MS = 500;

const RISK_ORDER: Risk[] = ['low', 'medium', 'high'];
function maxRisk(...risks: Risk[]): Risk {
  return risks.reduce((a, b) => (RISK_ORDER.indexOf(b) > RISK_ORDER.indexOf(a) ? b : a), 'low');
}

function outsideCwd(p: string, cwd: string | undefined): boolean {
  if (!cwd) return true;
  const abs = path.resolve(cwd, p);
  const root = path.resolve(cwd);
  return abs !== root && !abs.startsWith(root + path.sep);
}

function joinDetail(lines: (string | undefined | false)[]): string | undefined {
  const s = lines.filter((l): l is string => !!l).join('\n');
  return s || undefined;
}

function decisionKey(d: unknown): string | undefined {
  if (typeof d === 'string') return d;
  if (isRecord(d)) return Object.keys(d)[0];
  return undefined;
}

/** `permissions` request profile → human lines + risk. */
function describePermissions(perms: unknown, cwd: string | undefined): { lines: string[]; risk: Risk } {
  const lines: string[] = [];
  let risk: Risk = 'low';
  if (!isRecord(perms)) return { lines, risk };
  if (isRecord(perms.network) && perms.network.enabled === true) {
    lines.push('Network access');
    risk = maxRisk(risk, 'medium');
  }
  const fsp = isRecord(perms.fileSystem) ? perms.fileSystem : undefined;
  if (fsp) {
    const write = strArr(fsp.write);
    const read = strArr(fsp.read);
    if (write.length) {
      lines.push(`Write: ${write.map((p) => displayPath(p, cwd)).join(', ')}`);
      risk = maxRisk(risk, write.some((p) => outsideCwd(p, cwd)) ? 'high' : 'medium');
    }
    if (read.length) {
      lines.push(`Read: ${read.map((p) => displayPath(p, cwd)).join(', ')}`);
      risk = maxRisk(risk, 'low');
    }
    const entries = arr(fsp.entries).filter(isRecord);
    for (const e of entries) {
      const access = str(e.access) ?? 'access';
      const p = typeof e.path === 'string' ? e.path : JSON.stringify(e.path);
      lines.push(`${access[0].toUpperCase()}${access.slice(1)}: ${p}`);
      if (access === 'write') risk = maxRisk(risk, 'medium');
    }
  }
  return { lines, risk };
}

/** JSON-schema property → phone question. */
function schemaQuestion(key: string, prop: unknown, required: boolean): ApprovalQuestion {
  const p = isRecord(prop) ? prop : {};
  const title = text(p.title) ?? key;
  const options: { label: string; description?: string }[] = [];
  const items = isRecord(p.items) ? p.items : undefined;
  const enumSource = Array.isArray(p.enum) ? p.enum : items && Array.isArray(items.enum) ? items.enum : undefined;
  const oneOf = Array.isArray(p.oneOf) ? p.oneOf : Array.isArray(p.anyOf) ? p.anyOf : items && Array.isArray(items.anyOf) ? items.anyOf : undefined;
  if (enumSource) {
    const names = Array.isArray(p.enumNames) ? p.enumNames : [];
    enumSource.forEach((v, i) => {
      const label = typeof names[i] === 'string' ? (names[i] as string) : String(v);
      options.push({ label });
    });
  } else if (oneOf) {
    for (const o of oneOf) {
      if (!isRecord(o)) continue;
      const label = text(o.title) ?? (o.const !== undefined ? String(o.const) : undefined);
      if (label) options.push({ label });
    }
  } else if (p.type === 'boolean') {
    options.push({ label: 'Yes' }, { label: 'No' });
  }
  const q: ApprovalQuestion = {
    id: key,
    question: text(p.description) ?? title,
    header: oneLine(required ? title : `${title} (optional)`, 60),
    multiSelect: p.type === 'array',
    options,
  };
  return q;
}

/** Phone answer (label text) → JSON value for an elicitation property. */
function coerceAnswer(prop: unknown, answer: string): unknown {
  const p = isRecord(prop) ? prop : {};
  const mapLabel = (label: string, src: Record<string, unknown>): unknown => {
    const en = Array.isArray(src.enum) ? src.enum : undefined;
    const names = Array.isArray(src.enumNames) ? src.enumNames : [];
    if (en) {
      const idx = names.findIndex((n) => n === label);
      if (idx >= 0 && idx < en.length) return en[idx];
      const hit = en.find((v) => String(v) === label);
      if (hit !== undefined) return hit;
    }
    const one = Array.isArray(src.oneOf) ? src.oneOf : Array.isArray(src.anyOf) ? src.anyOf : undefined;
    if (one) {
      const hit = one.find((o) => isRecord(o) && (o.title === label || String(o.const) === label));
      if (isRecord(hit) && hit.const !== undefined) return hit.const;
    }
    return label;
  };
  switch (p.type) {
    case 'boolean':
      return /^(yes|true|y|1|on|allow|accept)$/i.test(answer.trim());
    case 'integer': {
      const n = Number.parseInt(answer, 10);
      return Number.isFinite(n) ? n : answer;
    }
    case 'number': {
      const n = Number(answer);
      return Number.isFinite(n) ? n : answer;
    }
    case 'array': {
      const items = isRecord(p.items) ? p.items : {};
      return answer
        .split(',')
        .map((s) => s.trim())
        .filter(Boolean)
        .map((s) => mapLabel(s, items));
    }
    default:
      return mapLabel(answer, p);
  }
}

export class ApprovalBroker {
  private readonly pending = new Map<string, PendingRequest>();

  constructor(private readonly host: ApprovalHost) {}

  pendingForThread(threadId: string): number {
    let n = 0;
    for (const p of this.pending.values()) if (p.threadId === threadId && !p.settled) n++;
    return n;
  }

  /** A server → client request. Always answers or registers; never throws. */
  handle(server: CodexServer, rid: RequestId, method: string, params: unknown): void {
    this.dispatch(server, rid, method, params).catch((e: unknown) => {
      log.warn(`codex: failed to handle ${method}`, errorMessage(e));
      server.respondError(rid, -32603, 'Baton failed to handle this request');
    });
  }

  /**
   * `serverRequest/resolved`: someone else answered, the turn ended, or (auto-resolving
   * questions) Codex's deadline passed — then the phone card ends as a timeout.
   */
  resolved(server: CodexServer, requestId: unknown): void {
    if (typeof requestId !== 'string' && typeof requestId !== 'number') return;
    const p = this.pending.get(`${server.epoch}:${String(requestId)}`);
    if (!p || p.settled) return;
    p.settled = true;
    const expired = p.deadline !== undefined && Date.now() >= p.deadline - DEADLINE_SLACK_MS;
    this.host.hub.cancelApproval(p.approvalId, expired ? 'timeout' : 'local');
  }

  /** The connection is gone: its requests can no longer be answered (Codex replays them on resubscribe). */
  serverLost(server: CodexServer): void {
    for (const p of [...this.pending.values()]) {
      if (p.server !== server || p.settled) continue;
      p.settled = true;
      this.host.hub.cancelApproval(p.approvalId, 'local');
    }
  }

  /** The thread's turn ended: Codex aborts its outstanding requests. */
  threadTurnEnded(threadId: string): void {
    for (const p of [...this.pending.values()]) {
      if (p.threadId !== threadId || p.settled) continue;
      p.settled = true;
      this.host.hub.cancelApproval(p.approvalId, 'local');
    }
  }

  dispose(): void {
    for (const p of this.pending.values()) p.settled = true;
  }

  // ------------------------------------------------------------------------------------------

  private async dispatch(server: CodexServer, rid: RequestId, method: string, params: unknown): Promise<void> {
    if (method === 'currentTime/read') {
      server.respond(rid, { currentTimeAt: Math.floor(Date.now() / 1000) });
      return;
    }
    const p = isRecord(params) ? params : {};
    const threadId = text(p.threadId) ?? text(p.conversationId);
    let builder: ((sid: string, threadId: string) => Built | undefined) | undefined;
    switch (method) {
      case 'item/commandExecution/requestApproval':
        builder = (sid, tid) => this.commandApproval(sid, tid, p);
        break;
      case 'item/fileChange/requestApproval':
        builder = (sid, tid) => this.fileChangeApproval(sid, tid, p);
        break;
      case 'item/permissions/requestApproval':
        builder = (sid, tid) => this.permissionsApproval(sid, tid, p);
        break;
      case 'item/tool/requestUserInput':
        builder = (sid, tid) => this.userInputRequest(sid, tid, p);
        break;
      case 'mcpServer/elicitation/request':
        builder = (sid, tid) => this.elicitation(sid, tid, p);
        break;
      case 'execCommandApproval':
        builder = (sid, tid) => this.legacyExec(sid, tid, p);
        break;
      case 'applyPatchApproval':
        builder = (sid, tid) => this.legacyPatch(sid, tid, p);
        break;
      default:
        // item/tool/call (dynamic tools), auth refresh, attestation, …: not Baton's to answer.
        server.respondError(rid, ERR_METHOD_NOT_FOUND, `${method} is not supported by Baton`);
        return;
    }
    const epoch = server.epoch;
    const sid = threadId ? await this.host.sessionFor(server, threadId) : undefined;
    if (server.epoch !== epoch) return; // the connection was replaced meanwhile
    if (!threadId || !sid) {
      if (server.kind === 'shared') {
        // Another client of the shared server (a terminal) can answer it.
        log.debug(`codex: ignoring ${method} for a thread Baton does not follow`);
      } else {
        server.respondError(rid, ERR_METHOD_NOT_FOUND, 'unknown thread');
      }
      return;
    }
    const built = builder(sid, threadId);
    if (!built) {
      server.respondError(rid, -32602, 'Baton could not parse this request');
      return;
    }
    this.ask(server, rid, threadId, built);
  }

  private ask(server: CodexServer, rid: RequestId, threadId: string, built: Built): void {
    const key = `${server.epoch}:${String(rid)}`;
    const approvalId = `codex_${server.epoch}_${String(rid)}`;
    const existing = this.pending.get(key);
    if (existing && !existing.settled) return;
    const entry: PendingRequest = { key, approvalId, server, rid, threadId, itemId: built.itemId, settled: false };
    if (built.autoResolveMs !== undefined) entry.deadline = Date.now() + built.autoResolveMs;
    this.pending.set(key, entry);
    if (built.itemId) this.host.setItemPending(threadId, built.itemId, true);
    const { outcome } = this.host.hub.requestApproval({ ...built.request, id: approvalId });
    this.host.approvalsChanged(threadId);
    void outcome
      .then((o) => {
        if (entry.settled || o.decision === 'cancelled' || o.decision === 'timeout') return;
        entry.settled = true;
        let result: unknown;
        try {
          result = built.reply(o);
        } catch (e) {
          log.warn('codex: approval reply mapping failed', errorMessage(e));
          server.respondError(rid, -32603, 'Baton failed to map the decision');
          return;
        }
        if (!server.respond(rid, result)) log.debug(`codex: could not deliver approval ${approvalId} (connection gone)`);
        if (o.decision === 'deny' && o.message?.trim()) {
          this.host.steer(threadId, o.message.trim()).catch((e: unknown) => log.debug('codex: steer after denial failed', errorMessage(e)));
        }
      })
      .catch((e: unknown) => log.warn('codex: approval handling failed', errorMessage(e)))
      .finally(() => {
        entry.settled = true;
        if (this.pending.get(key) === entry) this.pending.delete(key);
        if (built.itemId) this.host.setItemPending(threadId, built.itemId, false);
        this.host.approvalsChanged(threadId);
      });
  }

  // ------------------------------------------------------------------------- request builders

  private commandApproval(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const itemId = text(p.itemId);
    const cached = itemId ? this.host.cachedItem(threadId, itemId) : undefined;
    const command = text(p.command) ?? str(cached?.command) ?? '';
    const cwd = text(p.cwd) ?? text(cached?.cwd) ?? this.host.cwdOf(threadId);
    const network = isRecord(p.networkApprovalContext) ? p.networkApprovalContext : undefined;
    const host = network ? (text(network.host) ?? 'unknown host') : undefined;
    const protocol = network ? (text(network.protocol) ?? 'https') : undefined;
    const extra = describePermissions(p.additionalPermissions, cwd);
    const reason = text(p.reason);

    const available = Array.isArray(p.availableDecisions) ? p.availableDecisions : undefined;
    const has = (k: string): boolean => !available || available.some((d) => decisionKey(d) === k);
    const amendment = strArr(p.proposedExecpolicyAmendment);
    const netAmendment = arr(p.proposedNetworkPolicyAmendments)
      .filter(isRecord)
      .find((a) => a.action === 'allow' && typeof a.host === 'string');
    let always: CommandExecutionApprovalDecision | undefined;
    let alwaysLabel: string | undefined;
    if (amendment.length && has('acceptWithExecpolicyAmendment')) {
      always = { acceptWithExecpolicyAmendment: { execpolicy_amendment: amendment } };
      alwaysLabel = `Always allow commands starting with \`${oneLine(shellJoin(amendment), 120)}\``;
    } else if (netAmendment && has('applyNetworkPolicyAmendment')) {
      always = { applyNetworkPolicyAmendment: { network_policy_amendment: { host: String(netAmendment.host), action: 'allow' } } };
      alwaysLabel = `Always allow network access to ${String(netAmendment.host)}`;
    } else if (has('acceptForSession') && (available !== undefined || !p.additionalPermissions)) {
      always = 'acceptForSession';
      alwaysLabel = 'Allow for this session';
    }
    const decisions: Decision[] = always ? ['allow', 'allowAlways', 'deny'] : ['allow', 'deny'];
    let risk = command ? commandRisk(command, cwd) : 'medium';
    if (network) risk = maxRisk(risk, 'medium');
    if (extra.lines.length) risk = maxRisk(risk, extra.risk, 'medium');

    const title = network && !command ? `Allow network access to ${host}` : extra.lines.length ? 'Run command with extra permissions' : 'Run command';
    const summary = command || (network ? `${protocol}://${host}` : 'Command');
    return {
      itemId,
      request: {
        sessionId: sid,
        kind: 'command',
        title,
        summary,
        detail: joinDetail([
          command.length > 200 || command.includes('\n') ? command : undefined,
          network && `Network: ${host} (${protocol})`,
          ...extra.lines,
        ]),
        cwd,
        reason,
        risk,
        decisions,
        alwaysLabel,
        source: 'managed',
      },
      reply: (o) => {
        let decision: CommandExecutionApprovalDecision;
        if (o.decision === 'allow') decision = 'accept';
        else if (o.decision === 'allowAlways' && always) decision = always;
        else if (o.decision === 'allowAlways') decision = 'accept';
        else decision = has('decline') ? 'decline' : 'cancel';
        return { decision };
      },
    };
  }

  private fileChangeApproval(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const itemId = text(p.itemId);
    const cached = itemId ? this.host.cachedItem(threadId, itemId) : undefined;
    const cwd = this.host.cwdOf(threadId);
    const changes = arr(cached?.changes).filter(isRecord);
    const paths = changes.map((c) => str(c.path)).filter((x): x is string => !!x);
    const diff = changesDiff(changes, cwd) ?? this.host.turnDiff(threadId);
    const grantRoot = text(p.grantRoot);
    let risk: Risk = paths.length ? paths.map((f) => editRisk(f, cwd)).reduce((a, b) => maxRisk(a, b), 'low') : 'medium';
    if (grantRoot) risk = maxRisk(risk, outsideCwd(grantRoot, cwd) ? 'high' : 'medium');
    const verb = (c: Record<string, unknown>): string => {
      const k = isRecord(c.kind) ? c.kind.type : c.kind;
      return k === 'add' ? 'Create' : k === 'delete' ? 'Delete' : 'Edit';
    };
    const title =
      paths.length === 1 ? `${verb(changes[0])} ${displayPath(paths[0], cwd)}` : paths.length > 1 ? `Edit ${paths.length} files` : 'Apply file changes';
    return {
      itemId,
      request: {
        sessionId: sid,
        kind: 'edit',
        title: oneLine(title, 120),
        summary: paths.length ? paths.map((f) => displayPath(f, cwd)).join(', ') : 'File changes',
        detail: joinDetail([grantRoot && `Also allows writing under ${displayPath(grantRoot, cwd)} for this session`]),
        diff,
        cwd,
        reason: text(p.reason),
        risk,
        decisions: ['allow', 'allowAlways', 'deny'],
        alwaysLabel: grantRoot ? `Allow writes under ${displayPath(grantRoot, cwd)} for this session` : 'Allow edits for this session',
        source: 'managed',
      },
      reply: (o) => ({ decision: o.decision === 'allow' ? 'accept' : o.decision === 'allowAlways' ? 'acceptForSession' : 'decline' }),
    };
  }

  private permissionsApproval(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const cwd = text(p.cwd) ?? this.host.cwdOf(threadId);
    const perms = isRecord(p.permissions) ? p.permissions : {};
    const { lines, risk } = describePermissions(perms, cwd);
    const granted: Record<string, unknown> = {};
    if (isRecord(perms.network)) granted.network = perms.network;
    if (isRecord(perms.fileSystem)) granted.fileSystem = perms.fileSystem;
    return {
      itemId: text(p.itemId),
      request: {
        sessionId: sid,
        kind: 'permissions',
        title: 'Grant extra permissions',
        summary: lines.join('; ') || 'Additional permissions',
        detail: joinDetail(lines.length > 1 ? lines : []),
        cwd,
        reason: text(p.reason),
        risk: maxRisk(risk, 'medium'),
        decisions: ['allow', 'allowAlways', 'deny'],
        alwaysLabel: 'Grant for the rest of this session',
        source: 'managed',
      },
      reply: (o) => {
        if (o.decision === 'deny') return { permissions: {}, scope: 'turn' };
        return { permissions: granted, scope: o.decision === 'allowAlways' ? 'session' : 'turn' };
      },
    };
  }

  private userInputRequest(sid: string, threadId: string, p: Record<string, unknown>): Built | undefined {
    const raw = arr(p.questions).filter(isRecord);
    const questions: ApprovalQuestion[] = [];
    for (const q of raw) {
      const id = text(q.id);
      const question = text(q.question) ?? text(q.header);
      if (!id || !question) continue;
      const options = arr(q.options)
        .filter(isRecord)
        .map((o) => {
          const label = text(o.label);
          if (!label) return undefined;
          const d = text(o.description);
          return d ? { label, description: d } : { label };
        })
        .filter((o): o is { label: string; description?: string } => !!o);
      const header = text(q.header);
      questions.push({ id, question, ...(header ? { header: oneLine(header, 60) } : {}), multiSelect: false, options });
    }
    if (!questions.length) return undefined;
    const auto = num(p.autoResolutionMs);
    return {
      itemId: text(p.itemId),
      ...(auto && auto > 0 ? { autoResolveMs: auto } : {}),
      request: {
        sessionId: sid,
        kind: 'question',
        title: questions.length === 1 ? (questions[0].header ?? 'Codex has a question') : `Codex has ${questions.length} questions`,
        summary: questions[0].question,
        detail: joinDetail(questions.length > 1 ? questions.map((q) => `• ${q.question}`) : []),
        cwd: this.host.cwdOf(threadId),
        risk: 'low',
        questions,
        decisions: ['allow', 'deny'],
        source: 'managed',
        ...(auto && auto > 0 ? { timeoutMs: auto + 2000 } : {}),
      },
      reply: (o) => {
        const answers: Record<string, { answers: string[] }> = {};
        if (o.decision !== 'deny' && o.answers) {
          for (const q of questions) {
            const a = o.answers[q.id];
            if (typeof a === 'string' && a.trim()) answers[q.id] = { answers: [a] };
          }
        }
        return { answers };
      },
    };
  }

  private elicitation(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const server = text(p.serverName) ?? 'MCP server';
    const message = text(p.message) ?? `${server} needs your input`;
    const cwd = this.host.cwdOf(threadId);
    const decline = { action: 'decline', content: null, _meta: null };
    if (p.mode === 'url') {
      const url = text(p.url) ?? '';
      return {
        request: {
          sessionId: sid,
          kind: 'tool',
          title: `${server}: open a link`,
          summary: message,
          detail: url || undefined,
          cwd,
          risk: 'medium',
          decisions: ['allow', 'deny'],
          source: 'managed',
        },
        reply: (o) => (o.decision === 'deny' ? decline : { action: 'accept', content: null, _meta: null }),
      };
    }
    const schema = isRecord(p.requestedSchema) ? p.requestedSchema : undefined;
    const props = schema && isRecord(schema.properties) ? schema.properties : {};
    const required = new Set(strArr(schema?.required));
    const keys = Object.keys(props);
    const questions = keys.map((k) => schemaQuestion(k, props[k], required.has(k)));
    return {
      request: {
        sessionId: sid,
        kind: questions.length ? 'question' : 'tool',
        title: `${server} needs input`,
        summary: message,
        cwd,
        risk: 'low',
        ...(questions.length ? { questions } : {}),
        decisions: ['allow', 'deny'],
        source: 'managed',
      },
      reply: (o) => {
        if (o.decision === 'deny') return decline;
        const content: Record<string, unknown> = {};
        for (const k of keys) {
          const a = o.answers?.[k];
          if (typeof a === 'string' && a.trim()) content[k] = coerceAnswer(props[k], a);
        }
        return { action: 'accept', content: keys.length ? content : null, _meta: null };
      },
    };
  }

  private legacyExec(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const argv = strArr(p.command);
    const command = argv.length ? displayCommand(argv) : (text(p.command) ?? 'Command');
    const cwd = text(p.cwd) ?? this.host.cwdOf(threadId);
    return {
      request: {
        sessionId: sid,
        kind: 'command',
        title: 'Run command',
        summary: command,
        cwd,
        reason: text(p.reason),
        risk: commandRisk(command, cwd),
        decisions: ['allow', 'allowAlways', 'deny'],
        alwaysLabel: 'Allow for this session',
        source: 'managed',
      },
      reply: (o) => ({ decision: legacyDecision(o) }),
    };
  }

  private legacyPatch(sid: string, threadId: string, p: Record<string, unknown>): Built {
    const cwd = this.host.cwdOf(threadId);
    const item = translateTurnItem({ type: 'FileChange', id: text(p.callId) ?? 'patch', changes: p.fileChanges, status: 'inProgress' });
    const changes = arr(item?.changes).filter(isRecord);
    const paths = changes.map((c) => str(c.path)).filter((x): x is string => !!x);
    const grantRoot = text(p.grantRoot);
    let risk: Risk = paths.length ? paths.map((f) => editRisk(f, cwd)).reduce((a, b) => maxRisk(a, b), 'low') : 'medium';
    if (grantRoot) risk = maxRisk(risk, outsideCwd(grantRoot, cwd) ? 'high' : 'medium');
    return {
      request: {
        sessionId: sid,
        kind: 'edit',
        title: paths.length === 1 ? `Edit ${displayPath(paths[0], cwd)}` : `Edit ${paths.length || ''} files`.replace('  ', ' '),
        summary: paths.map((f) => displayPath(f, cwd)).join(', ') || 'File changes',
        diff: changesDiff(changes, cwd),
        cwd,
        reason: text(p.reason),
        risk,
        decisions: ['allow', 'allowAlways', 'deny'],
        alwaysLabel: 'Allow edits for this session',
        source: 'managed',
      },
      reply: (o) => ({ decision: legacyDecision(o) }),
    };
  }
}

function legacyDecision(o: ApprovalOutcome): ReviewDecision {
  if (o.decision === 'allow') return 'approved';
  if (o.decision === 'allowAlways') return 'approved_for_session';
  return { denied: { rejection: o.message?.trim() || 'Declined from Baton' } };
}
