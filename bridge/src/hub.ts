import { randomUUID } from 'node:crypto';
import path from 'node:path';
import type { AgentAdapter } from './adapters/types.js';
import {
  BatonError,
  LIMITS,
  truncateHead,
  truncateMiddle,
  type Agent,
  type Approval,
  type Decision,
  type EventMap,
  type EventName,
  type Notice,
  type Session,
  type TranscriptItem,
} from './protocol.js';
import { log } from './log.js';
import { SessionMetaStore, isInside, type SessionMeta } from './session-meta.js';
import { wireInt, wireItem, wireSession } from './wire.js';

/** A connected phone, as seen by the hub. Implemented by the WebSocket server. */
export interface HubConnection {
  readonly id: string;
  /** Session ids this connection receives item.* events for. Managed by the hub. */
  readonly subscriptions: Set<string>;
  sendEvent<E extends EventName>(event: E, data: EventMap[E]): void;
}

export interface ApprovalRequest
  extends Omit<Approval, 'id' | 'createdAt' | 'expiresAt' | 'agent'> {
  /** Optional stable id (e.g. derived from the agent's request id). */
  id?: string;
  /** Resolve with `timeout` after this long. Omit for no timeout. */
  timeoutMs?: number;
}

export interface ApprovalOutcome {
  decision: Decision | 'cancelled' | 'timeout';
  message?: string;
  answers?: Record<string, string>;
}

interface PendingApproval {
  approval: Approval;
  resolve: (outcome: ApprovalOutcome) => void;
  timer?: NodeJS.Timeout;
}

const MAX_NOTICES = 50;

/** Running, or open on the computer: not a past session. */
export function isLiveSession(s: Session): boolean {
  return s.control !== 'history' && s.status !== 'ended';
}

/** `cwd` is the checkout `dir` or a folder inside it (a cheap prefix test first: this runs for every session update). */
function worksIn(cwd: string | undefined, dir: string): boolean {
  return !!cwd && cwd.startsWith(dir) && isInside(cwd, dir);
}

export function sessionId(agent: Agent, nativeId: string): string {
  return `${agent}:${nativeId}`;
}

export function parseSessionId(id: string): { agent: Agent; nativeId: string } {
  const i = id.indexOf(':');
  const agent = i > 0 ? id.slice(0, i) : '';
  if (agent !== 'claude' && agent !== 'codex') {
    throw new BatonError('bad_request', `Malformed session id: ${id}`);
  }
  return { agent, nativeId: id.slice(i + 1) };
}

/**
 * The hub is the bridge's single source of truth: sessions reported by adapters, pending approvals,
 * and the set of connected phones with their subscriptions. It derives the effective session state
 * (`pendingApprovals`, `waiting`) and fans events out to connections.
 */
export class Hub {
  private readonly base = new Map<string, Session>();
  private readonly publishedJson = new Map<string, string>();
  private readonly dirty = new Set<string>();
  private flushScheduled = false;

  private readonly approvals = new Map<string, PendingApproval>();
  private readonly adapters = new Map<Agent, AgentAdapter>();
  private readonly connections = new Set<HubConnection>();
  private readonly watchCounts = new Map<string, number>();
  private readonly recentNotices: Notice[] = [];
  /** Fan-out group/worktree per session (PROTOCOL §6); in memory until the bridge attaches its file. */
  private meta = new SessionMetaStore();

  // ---------------------------------------------------------------- adapters

  registerAdapter(adapter: AgentAdapter): void {
    this.adapters.set(adapter.agent, adapter);
  }

  adapter(agent: Agent): AgentAdapter {
    const a = this.adapters.get(agent);
    if (!a) throw new BatonError('agent_unavailable', `${agent} adapter is not registered`);
    return a;
  }

  allAdapters(): AgentAdapter[] {
    return [...this.adapters.values()];
  }

  /** Resolve a Session.id to its adapter + native id. */
  route(id: string): { adapter: AgentAdapter; nativeId: string; agent: Agent } {
    const { agent, nativeId } = parseSessionId(id);
    return { adapter: this.adapter(agent), nativeId, agent };
  }

  // ---------------------------------------------------------------- sessions (adapter side)

  /** Insert or replace a session as the adapter sees it. Events are coalesced per tick. */
  upsertSession(session: Session): void {
    session.lastActivity = truncateHead(session.lastActivity, LIMITS.lastActivityMax);
    const prev = this.base.get(session.id);
    this.base.set(session.id, wireSession(session));
    this.markDirty(session.id);
    this.checkoutsChanged(session.id, session.cwd, prev?.cwd);
  }

  /** Patch selected fields of an existing session. No-op if unknown. */
  patchSession(id: string, patch: Partial<Session>): void {
    const s = this.base.get(id);
    if (!s) return;
    this.upsertSession({ ...s, ...patch });
  }

  removeSession(id: string): void {
    const prev = this.base.get(id);
    if (!prev || !this.base.delete(id)) return;
    this.checkoutsChanged(id, prev.cwd);
    this.publishedJson.delete(id);
    this.dirty.delete(id);
    for (const [aid, p] of this.approvals) {
      if (p.approval.sessionId === id) this.finishApproval(aid, { decision: 'cancelled' }, 'cancelled');
    }
    this.broadcast('session.removed', { sessionId: id });
  }

  getSession(id: string): Session | undefined {
    const s = this.base.get(id);
    return s ? this.effective(s) : undefined;
  }

  requireSession(id: string): Session {
    const s = this.getSession(id);
    if (!s) throw new BatonError('not_found', `Unknown session ${id}`);
    return s;
  }

  /** Base (adapter-reported) session, without derived fields. */
  getBaseSession(id: string): Session | undefined {
    return this.base.get(id);
  }

  listSessions(): Session[] {
    return [...this.base.values()]
      .map((s) => this.effective(s))
      .sort((a, b) => b.updatedAt - a.updatedAt);
  }

  /**
   * A session as phones see it: the hub's current view when an adapter listed it, else `s` itself
   * with the same treatment (integer fields, group/worktree). For results of start/takeover.
   */
  present(s: Session): Session {
    return this.getSession(s.id) ?? this.effective(wireSession({ ...s, lastActivity: truncateHead(s.lastActivity, LIMITS.lastActivityMax) }));
  }

  // ---------------------------------------------------------------- fan-out records (core side)

  /** Keep fan-out records in `store` (the bridge's session-meta.json) from now on. */
  useMetaStore(store: SessionMetaStore): void {
    const affected = new Set([...this.meta.ids(), ...store.ids()]);
    this.meta = store;
    for (const id of affected) if (this.base.has(id)) this.markDirty(id);
  }

  metaStore(): SessionMetaStore {
    return this.meta;
  }

  sessionMeta(id: string): SessionMeta | undefined {
    return this.meta.get(id);
  }

  /** Record a session's group/worktree (an empty record forgets it) and re-publish the session. */
  setSessionMeta(id: string, meta: SessionMeta): void {
    this.meta.set(id, meta);
    if (this.base.has(id)) this.markDirty(id);
  }

  /** A takeover forked `from` into `to`: the run continues in the new session. */
  moveSessionMeta(from: string, to: string): void {
    if (!this.meta.move(from, to)) return;
    if (this.base.has(from)) this.markDirty(from);
    if (this.base.has(to)) this.markDirty(to);
  }

  /**
   * A takeover forked `from` into `to` while `from` is still open on the computer: both are part of the run and
   * work in its checkout (phones show one session per run, the one they control), until it is discarded.
   */
  copySessionMeta(from: string, to: string): void {
    if (!this.meta.copy(from, to)) return;
    if (this.base.has(to)) this.markDirty(to);
    if (this.base.has(from)) this.markDirty(from);
  }

  /**
   * An adapter's session goes on under a new id in the same process (Claude Code's /clear starts a new
   * conversation): what the core keeps for the session, its fan-out record, goes along.
   */
  rekeySession(from: string, to: string): void {
    this.moveSessionMeta(from, to);
  }

  /**
   * The name phones know the project in `cwd` by: a Baton checkout (`<repo>-<group8>-<index>`, PROTOCOL §6) goes
   * by its repository's name, like its sessions; undefined for any other folder (its own name applies).
   */
  projectNameOf(cwd: string | undefined): string | undefined {
    const repo = cwd ? this.meta.checkoutRepo(cwd) : undefined;
    return repo ? path.basename(repo) || undefined : undefined;
  }

  /**
   * The checkout at `wtPath` was removed: every session recorded in it (a run and the copy a takeover made of
   * it) keeps its group and is still named after the repository, without the worktree.
   */
  worktreeDiscarded(wtPath: string): void {
    const target = path.resolve(wtPath);
    for (const [id, wt] of [...this.meta.worktreeHolders()]) {
      if (path.resolve(wt.path) !== target) continue;
      const meta = this.meta.get(id);
      this.setSessionMeta(id, { group: meta?.group, formerWorktree: { path: wt.path, repoPath: wt.repoPath } });
    }
  }

  // ---------------------------------------------------------------- transcript (adapter side)

  addItem(sessionId: string, item: TranscriptItem): void {
    this.toSubscribers(sessionId, 'item.added', { sessionId, item: wireItem(item) });
  }

  updateItem(sessionId: string, item: TranscriptItem): void {
    this.toSubscribers(sessionId, 'item.updated', { sessionId, item: wireItem(item) });
  }

  appendDelta(sessionId: string, itemId: string, field: 'text' | 'output', text: string): void {
    if (!text) return;
    this.toSubscribers(sessionId, 'item.delta', { sessionId, itemId, field, text });
  }

  /** True if at least one phone currently watches this session. */
  isWatched(sessionId: string): boolean {
    return (this.watchCounts.get(sessionId) ?? 0) > 0;
  }

  // ---------------------------------------------------------------- approvals

  /**
   * Ask the phone(s) to decide. Resolves when a phone responds, the request times out, or the
   * adapter cancels it (e.g. the agent moved on / was interrupted / answered locally).
   */
  requestApproval(req: ApprovalRequest): { id: string; outcome: Promise<ApprovalOutcome> } {
    const { agent } = parseSessionId(req.sessionId);
    const id = req.id ?? `ap_${randomUUID().slice(0, 12)}`;
    const createdAt = Date.now();
    const timeoutMs = wireInt(req.timeoutMs);
    // What the phone decides on must never lose its end silently: long text keeps its head and its
    // tail with a marker in between, and a request whose full text cannot be shown at all (a command
    // or input over the detail limit, a diff over the diff limit) is high risk, which the app guards
    // with hold-to-allow and the device credential.
    const cut = (req.detail?.length ?? 0) > LIMITS.approvalDetailMax || (req.diff?.length ?? 0) > LIMITS.diffMax;
    const approval: Approval = {
      id,
      sessionId: req.sessionId,
      agent,
      kind: req.kind,
      title: req.title,
      summary: truncateMiddle(req.summary, LIMITS.approvalSummaryMax) ?? '',
      detail: truncateMiddle(req.detail, LIMITS.approvalDetailMax),
      diff: truncateMiddle(req.diff, LIMITS.diffMax),
      cwd: req.cwd,
      reason: req.reason,
      risk: cut ? 'high' : req.risk,
      questions: req.questions,
      decisions: req.decisions,
      alwaysLabel: req.alwaysLabel,
      createdAt,
      expiresAt: timeoutMs ? createdAt + timeoutMs : undefined,
      source: req.source,
    };
    const outcome = new Promise<ApprovalOutcome>((resolve) => {
      const pending: PendingApproval = { approval, resolve };
      if (timeoutMs) {
        pending.timer = setTimeout(
          () => this.finishApproval(id, { decision: 'timeout' }, 'timeout'),
          timeoutMs,
        );
        pending.timer.unref?.();
      }
      this.approvals.set(id, pending);
    });
    // The summary can be a full command line: keep it out of info-level logs (codex-protocol.md 9.7).
    log.info(`approval requested ${id} (${approval.kind}) for ${approval.sessionId}`);
    log.debug(`approval ${id}: ${approval.summary}`);
    this.broadcast('approval.requested', { approval });
    this.markDirty(req.sessionId);
    return { id, outcome };
  }

  /** Phone decision. */
  respondApproval(
    approvalId: string,
    decision: Decision,
    message?: string,
    answers?: Record<string, string>,
  ): void {
    const p = this.approvals.get(approvalId);
    if (!p) throw new BatonError('not_found', 'This request was already answered or expired');
    if (!p.approval.decisions.includes(decision)) {
      throw new BatonError('bad_request', `Decision ${decision} is not allowed here`);
    }
    this.finishApproval(approvalId, { decision, message, answers }, 'phone');
  }

  /**
   * The agent resolved it elsewhere (answered in the terminal, turn aborted, …), or (`timeout`) the
   * adapter's own deadline for the request passed.
   */
  cancelApproval(approvalId: string, resolvedBy: 'local' | 'cancelled' | 'timeout' = 'cancelled'): void {
    this.finishApproval(approvalId, { decision: resolvedBy === 'timeout' ? 'timeout' : 'cancelled' }, resolvedBy);
  }

  cancelApprovalsForSession(sessionId: string, resolvedBy: 'local' | 'cancelled' = 'cancelled'): void {
    for (const [id, p] of [...this.approvals]) {
      if (p.approval.sessionId === sessionId) this.finishApproval(id, { decision: 'cancelled' }, resolvedBy);
    }
  }

  /** Cancel every pending approval (bridge shutdown): adapters waiting on them see `cancelled`. */
  cancelAllApprovals(resolvedBy: 'local' | 'cancelled' = 'cancelled'): void {
    for (const id of [...this.approvals.keys()]) this.finishApproval(id, { decision: 'cancelled' }, resolvedBy);
  }

  pendingApprovals(): Approval[] {
    return [...this.approvals.values()]
      .map((p) => p.approval)
      .sort((a, b) => a.createdAt - b.createdAt);
  }

  getApproval(id: string): Approval | undefined {
    return this.approvals.get(id)?.approval;
  }

  private finishApproval(
    id: string,
    outcome: ApprovalOutcome,
    resolvedBy: 'phone' | 'local' | 'timeout' | 'cancelled',
  ): void {
    const p = this.approvals.get(id);
    if (!p) return;
    this.approvals.delete(id);
    if (p.timer) clearTimeout(p.timer);
    log.info(`approval ${id} resolved: ${outcome.decision} by ${resolvedBy}`);
    try {
      p.resolve(outcome);
    } catch (e) {
      log.warn('approval resolver threw', e);
    }
    const decision = outcome.decision === 'timeout' ? 'cancelled' : outcome.decision;
    this.broadcast('approval.resolved', {
      approvalId: id,
      sessionId: p.approval.sessionId,
      decision,
      resolvedBy,
    });
    this.markDirty(p.approval.sessionId);
  }

  // ---------------------------------------------------------------- notices

  notice(n: Omit<Notice, 'id' | 'ts'> & { ts?: number }): void {
    const notice: Notice = { ...n, id: `n_${randomUUID().slice(0, 12)}`, ts: wireInt(n.ts) ?? Date.now() };
    notice.body = truncateHead(notice.body, 600);
    this.recentNotices.push(notice);
    if (this.recentNotices.length > MAX_NOTICES) this.recentNotices.shift();
    this.broadcast('notice', notice);
  }

  notices(): Notice[] {
    return [...this.recentNotices];
  }

  // ---------------------------------------------------------------- connections

  attach(conn: HubConnection): void {
    this.connections.add(conn);
  }

  detach(conn: HubConnection): void {
    for (const sid of [...conn.subscriptions]) this.unsubscribe(conn, sid);
    this.connections.delete(conn);
  }

  connectionCount(): number {
    return this.connections.size;
  }

  subscribe(conn: HubConnection, sessionId: string): void {
    if (conn.subscriptions.has(sessionId)) return;
    conn.subscriptions.add(sessionId);
    const n = (this.watchCounts.get(sessionId) ?? 0) + 1;
    this.watchCounts.set(sessionId, n);
    if (n === 1) {
      try {
        const { adapter, nativeId } = this.route(sessionId);
        adapter.watch(nativeId);
      } catch (e) {
        log.warn(`watch failed for ${sessionId}`, e);
      }
    }
  }

  unsubscribe(conn: HubConnection, sessionId: string): void {
    if (!conn.subscriptions.delete(sessionId)) return;
    const n = (this.watchCounts.get(sessionId) ?? 1) - 1;
    if (n <= 0) {
      this.watchCounts.delete(sessionId);
      try {
        const { adapter, nativeId } = this.route(sessionId);
        adapter.unwatch(nativeId);
      } catch (e) {
        log.warn(`unwatch failed for ${sessionId}`, e);
      }
    } else {
      this.watchCounts.set(sessionId, n);
    }
  }

  /** Send an event to every connected phone. */
  broadcast<E extends EventName>(event: E, data: EventMap[E]): void {
    for (const c of this.connections) {
      try {
        c.sendEvent(event, data);
      } catch (e) {
        log.warn(`send ${event} to ${c.id} failed`, e);
      }
    }
  }

  // ---------------------------------------------------------------- internals

  private toSubscribers<E extends EventName>(sessionId: string, event: E, data: EventMap[E]): void {
    for (const c of this.connections) {
      if (!c.subscriptions.has(sessionId)) continue;
      try {
        c.sendEvent(event, data);
      } catch (e) {
        log.warn(`send ${event} to ${c.id} failed`, e);
      }
    }
  }

  private effective(s: Session): Session {
    let pending = 0;
    for (const p of this.approvals.values()) if (p.approval.sessionId === s.id) pending++;
    // Adapters may report `waiting` themselves (e.g. a terminal prompt the phone can't answer);
    // a pending phone approval always means `waiting`.
    const status = pending > 0 ? 'waiting' : s.status;
    const out: Session = { ...s, pendingApprovals: pending, status };
    // group/worktree come from the core's records only (adapters leave them alone, PROTOCOL §6).
    delete out.group;
    delete out.worktree;
    const meta = this.meta.get(s.id);
    if (meta?.group) out.group = meta.group;
    const wt = meta?.worktree;
    if (wt) {
      out.worktree = wt;
      // A run still open elsewhere cannot be stopped from here, so its checkout cannot go either; nor can a
      // checkout another session still works in (the original of a copy, a terminal opened in the folder).
      const stoppable = !isLiveSession(s) || s.capabilities.stop || s.capabilities.interrupt;
      out.capabilities = { ...s.capabilities, discardWorktree: stoppable && !this.othersWorkIn(wt.path, s.id) };
    } else if (s.capabilities.discardWorktree !== undefined) {
      const { discardWorktree: _unused, ...caps } = s.capabilities;
      out.capabilities = caps;
    }
    // The checkout folder is named `<repo>-<group8>-<index>`: show the repository's name instead (also once discarded).
    const checkout = wt ?? meta?.formerWorktree;
    if (checkout && path.resolve(s.cwd || '/') === path.resolve(checkout.path)) out.projectName = path.basename(checkout.repoPath) || s.projectName;
    return wireSession(out);
  }

  private othersWorkIn(dir: string, except: string): boolean {
    for (const s of this.base.values()) if (s.id !== except && isLiveSession(s) && worksIn(s.cwd, dir)) return true;
    return false;
  }

  /** A session in a recorded checkout came, went or changed: the runs recorded there may now be discardable or not. */
  private checkoutsChanged(id: string, ...cwds: (string | undefined)[]): void {
    for (const [holder, wt] of this.meta.worktreeHolders()) {
      if (holder !== id && cwds.some((c) => worksIn(c, wt.path))) this.markDirty(holder);
    }
  }

  private markDirty(id: string): void {
    this.dirty.add(id);
    if (this.flushScheduled) return;
    this.flushScheduled = true;
    setImmediate(() => this.flush());
  }

  private flush(): void {
    this.flushScheduled = false;
    const ids = [...this.dirty];
    this.dirty.clear();
    for (const id of ids) {
      const s = this.base.get(id);
      if (!s) continue;
      const eff = this.effective(s);
      const json = JSON.stringify(eff);
      if (this.publishedJson.get(id) === json) continue;
      this.publishedJson.set(id, json);
      this.broadcast('session.updated', { session: eff });
    }
  }
}
