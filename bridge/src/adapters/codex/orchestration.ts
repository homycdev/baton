/**
 * Codex multi-agent runs → Baton orchestration cards (PROTOCOL §5 `ToolCall.orchestration`).
 *
 * Codex 0.146 delegates when a turn runs at the `ultra` reasoning effort ("Maximum reasoning with
 * automatic task delegation"; the `multiAgentMode` fields are deprecated and ignored). The parent
 * thread then records collab tool calls (`collabAgentToolCall`: spawnAgent / sendInput /
 * resumeAgent / wait / closeAgent, each with the receivers' `agentsStates`) and `subAgentActivity`
 * items, and every spawned agent works in its own hidden sub-agent thread whose notifications Codex
 * also sends to the parent's subscribers.
 *
 * A {@link Roster} collects what is known about the agents of one parent turn, from those items and
 * (live) from the sub-agent threads. It renders
 *   - each `spawnAgent` item as a `task` tool with that one agent's orchestration, and
 *   - one synthetic `workflow` item per turn (`<turnId>:agents`, placed right after the item that
 *     introduced the first agent) with all of the turn's agents.
 * Rosters are rebuilt from stored turns for transcript pages, so reloaded transcripts show the same
 * cards. Every number is an integer (the phone decodes them as Long/Int).
 */
import type { Orchestration, OrchestrationAgent, OrchestrationStatus, ToolStatus, TranscriptItem } from '../../protocol.js';
import { isRecord, num, oneLine, str, strArr, text, transcriptId } from './util.js';

export type AgentRunStatus = OrchestrationAgent['status'];

/** Raw item id suffix of the synthetic per-turn workflow card. */
export const WORKFLOW_ITEM_ID = 'agents';
/** Most agents one orchestration carries (PROTOCOL: at most 100). */
export const MAX_AGENTS = 100;
const LABEL_MAX = 60;
const NAME_MAX = 80;
const ACTIVITY_MAX = 120;

/** What a sub-agent thread tells about itself (`thread/started`, thread/list). */
export interface AgentHint {
  nickname?: string;
  role?: string;
  /** Multi-agent v2 task path, e.g. `/root/review_tests`. */
  path?: string;
}

export interface AgentTrack {
  /** The sub-agent's thread id. */
  id: string;
  /** Order of first sight (spawn order). */
  order: number;
  nickname?: string;
  role?: string;
  path?: string;
  prompt?: string;
  status: AgentRunStatus;
  startedAt?: number;
  endedAt?: number;
  activity?: string;
  tokens?: number;
  /** Last change (trimming keeps the most recently active). */
  lastAt: number;
  /** The parent's spawnAgent item, to re-render its card when the agent changes. */
  spawn?: { itemId: string; raw: Record<string, unknown>; ts: number };
}

/** How the parent turn ended; undefined while it runs. */
export type TurnOutcome = 'completed' | 'failed' | 'interrupted';

const FINISHED: ReadonlySet<AgentRunStatus> = new Set(['done', 'failed', 'skipped']);

function int(v: number | undefined): number | undefined {
  return v !== undefined && Number.isFinite(v) ? Math.round(v) : undefined;
}

/** `CollabAgentStatus` (agentsStates) → agent status; `prev` keeps a finished agent finished on `shutdown`. */
export function collabAgentStatus(status: unknown, prev?: AgentRunStatus): AgentRunStatus | undefined {
  switch (status) {
    case 'pendingInit':
    case 'pending_init':
      return 'queued';
    case 'running':
      return 'running';
    case 'completed':
      return 'done';
    case 'errored':
    case 'notFound':
    case 'not_found':
      return 'failed';
    case 'interrupted':
      return 'skipped';
    case 'shutdown':
      return prev && FINISHED.has(prev) ? prev : 'skipped';
    default:
      return undefined;
  }
}

/** Sub-agent thread source → hint (`{subAgent:{thread_spawn:{agent_nickname, agent_role, agent_path}}}`). */
export function hintFromSource(source: unknown): AgentHint | undefined {
  if (!isRecord(source) || !isRecord(source.subAgent)) return undefined;
  const spawn = source.subAgent.thread_spawn;
  if (!isRecord(spawn)) return undefined;
  const hint: AgentHint = {};
  const nickname = text(spawn.agent_nickname);
  const role = text(spawn.agent_role);
  const p = text(spawn.agent_path);
  if (nickname) hint.nickname = nickname;
  if (role) hint.role = role;
  if (p) hint.path = p;
  return hint;
}

/** True for sub-agents a collab tool spawned (not reviews, compactions or guardians). */
export function isSpawnedAgentSource(source: unknown): boolean {
  return isRecord(source) && isRecord(source.subAgent) && isRecord(source.subAgent.thread_spawn);
}

function lastPathSegment(p: string): string {
  const parts = p.split('/').filter(Boolean);
  return parts[parts.length - 1] ?? p;
}

function orchestrationToolStatus(s: OrchestrationStatus): ToolStatus {
  switch (s) {
    case 'running':
      return 'running';
    case 'completed':
      return 'ok';
    default:
      return 'error';
  }
}

export class Roster {
  readonly agents = new Map<string, AgentTrack>();
  /** Raw id of the item that introduced the first agent (the workflow card goes right after it). */
  anchor?: string;
  /** When the run started: first sight of the first agent (or its item). */
  startedAt?: number;
  /** When the parent turn ended. */
  endedAt?: number;
  outcome?: TurnOutcome;
  /** Live: the workflow card has been sent. */
  emitted = false;
  private readonly dirty = new Set<string>();
  private changedSinceFlush = false;
  private seq = 0;

  constructor(readonly turnId: string | undefined) {}

  /** A roster rebuilt from one stored turn (items oldest first, `ts(i)` = item timestamp). */
  static fromItems(
    turnId: string | undefined,
    items: Record<string, unknown>[],
    ts: (index: number) => number,
    hints?: (agentId: string) => AgentHint | undefined,
  ): Roster {
    const r = new Roster(turnId);
    items.forEach((raw, i) => r.observeItem(raw, ts(i)));
    if (hints) for (const id of r.agents.keys()) r.hint(id, hints(id));
    return r;
  }

  get size(): number {
    return this.agents.size;
  }

  /** Something changed since the last {@link takeDirty}. */
  get changed(): boolean {
    return this.changedSinceFlush;
  }

  /** Agent ids changed since the last call (clears the change flags). */
  takeDirty(): string[] {
    const ids = [...this.dirty];
    this.dirty.clear();
    this.changedSinceFlush = false;
    return ids;
  }

  private touch(a: AgentTrack, ts: number): void {
    a.lastAt = Math.max(a.lastAt, ts);
    this.dirty.add(a.id);
    this.changedSinceFlush = true;
  }

  /** The agent's track, created (queued) on first sight. */
  track(id: string, ts: number, anchorItemId?: string): AgentTrack {
    let a = this.agents.get(id);
    if (!a) {
      a = { id, order: this.seq++, status: 'queued', lastAt: ts };
      this.agents.set(id, a);
      if (this.agents.size === 1) {
        this.anchor ??= anchorItemId;
        this.startedAt ??= ts;
      }
      this.touch(a, ts);
    }
    return a;
  }

  private setStatus(a: AgentTrack, next: AgentRunStatus | undefined, ts: number): void {
    if (!next || next === a.status) return;
    // `pendingInit` from an older snapshot never moves a started or finished agent back.
    if (next === 'queued') return;
    a.status = next;
    if (next === 'running') {
      a.startedAt ??= ts;
      a.endedAt = undefined;
    } else if (FINISHED.has(next)) {
      a.startedAt ??= ts;
      a.endedAt ??= ts;
    }
    this.touch(a, ts);
  }

  private setActivity(a: AgentTrack, activity: string | undefined, ts: number): void {
    const line = activity ? oneLine(activity, ACTIVITY_MAX) : undefined;
    if (!line || line === a.activity) return;
    a.activity = line;
    this.touch(a, ts);
  }

  /** Nickname / role / path of an agent (from its thread). */
  hint(id: string, h: AgentHint | undefined): void {
    const a = this.agents.get(id);
    if (!a || !h) return;
    let changed = false;
    if (h.nickname && h.nickname !== a.nickname) {
      a.nickname = h.nickname;
      changed = true;
    }
    if (h.role && h.role !== a.role) {
      a.role = h.role;
      changed = true;
    }
    if (h.path && !a.path) {
      a.path = h.path;
      changed = true;
    }
    if (changed) this.touch(a, a.lastAt);
  }

  /** A parent-thread item (live, tailed or stored). Returns true when it concerns sub-agents. */
  observeItem(raw: Record<string, unknown>, ts: number): boolean {
    if (raw.type === 'collabAgentToolCall') {
      this.observeCollab(raw, ts);
      return true;
    }
    if (raw.type === 'subAgentActivity') {
      this.observeActivity(raw, ts);
      return true;
    }
    return false;
  }

  private observeCollab(raw: Record<string, unknown>, ts: number): void {
    const itemId = str(raw.id) ?? '';
    const tool = str(raw.tool);
    const states = isRecord(raw.agentsStates) ? raw.agentsStates : {};
    const ids = [...new Set([...strArr(raw.receiverThreadIds), ...Object.keys(states)])].filter(Boolean);
    // Rollout items carry the receivers' nicknames and roles (`receiverAgents`).
    const refs = new Map<string, AgentHint>();
    for (const ref of Array.isArray(raw.receiverAgents) ? raw.receiverAgents : []) {
      if (!isRecord(ref)) continue;
      const id = text(ref.threadId) ?? text(ref.thread_id);
      if (!id) continue;
      refs.set(id, { nickname: text(ref.agentNickname) ?? text(ref.agent_nickname), role: text(ref.agentRole) ?? text(ref.agent_role) });
    }
    const failedCall = raw.status === 'failed';
    const spawn = tool === 'spawnAgent' || tool === 'spawn_agent';
    for (const id of ids) {
      const known = this.agents.has(id);
      const a = this.track(id, ts, itemId);
      this.hint(id, refs.get(id));
      const state = isRecord(states[id]) ? states[id] : undefined;
      if (spawn) {
        if (itemId && (!a.spawn || a.spawn.itemId === itemId)) a.spawn = { itemId, raw, ts: a.spawn?.ts ?? ts };
        const prompt = text(raw.prompt);
        if (prompt && !a.prompt) {
          a.prompt = prompt;
          this.touch(a, ts);
        }
        if (failedCall && !state) this.setStatus(a, 'failed', ts);
      } else if (!state && ((!known && !failedCall) || ((tool === 'resumeAgent' || tool === 'resume_agent') && raw.status === 'completed'))) {
        // Waited for, messaged or resumed: an agent that exists (spawned in an earlier turn when first seen here).
        this.setStatus(a, 'running', ts);
      }
      if (state) {
        this.setStatus(a, collabAgentStatus(state.status, a.status), ts);
        // A finished agent's message is its result (or error): show it as its last activity.
        if (FINISHED.has(a.status)) this.setActivity(a, text(state.message), ts);
      }
    }
  }

  private observeActivity(raw: Record<string, unknown>, ts: number): void {
    const id = text(raw.agentThreadId);
    if (!id) return;
    const a = this.track(id, ts, str(raw.id));
    const p = text(raw.agentPath);
    if (p && !a.path) {
      a.path = p;
      this.touch(a, ts);
    }
    if (raw.kind === 'started') this.setStatus(a, 'running', ts);
    else if (raw.kind === 'interrupted') this.setStatus(a, 'skipped', ts);
    // It interacted, so it is alive (an agent first seen here was spawned in an earlier turn).
    else if (raw.kind === 'interacted' && a.status === 'queued') this.setStatus(a, 'running', ts);
  }

  // ------------------------------------------------------------------ live sub-agent threads

  childTurnStarted(id: string, ts: number): void {
    const a = this.agents.get(id);
    if (a) this.setStatus(a, 'running', ts);
  }

  childTurnEnded(id: string, status: unknown, ts: number): void {
    const a = this.agents.get(id);
    if (!a) return;
    this.setStatus(a, status === 'failed' ? 'failed' : status === 'interrupted' ? 'skipped' : 'done', ts);
  }

  childActivity(id: string, activity: string | undefined, ts: number): void {
    const a = this.agents.get(id);
    if (a) this.setActivity(a, activity, ts);
  }

  childTokens(id: string, tokens: number | undefined, ts: number): void {
    const a = this.agents.get(id);
    const n = int(tokens);
    if (!a || n === undefined || n < 0 || n === a.tokens) return;
    a.tokens = n;
    this.touch(a, ts);
  }

  childFailed(id: string, ts: number): void {
    const a = this.agents.get(id);
    if (a) this.setStatus(a, 'failed', ts);
  }

  /** The parent turn ended (`turn/completed`, or a stored turn's status). */
  finish(outcome: TurnOutcome, ts: number): void {
    if (this.outcome === outcome && this.endedAt !== undefined) return;
    this.outcome = outcome;
    this.endedAt = int(ts);
    this.changedSinceFlush = true;
  }

  // ------------------------------------------------------------------ rendering

  label(a: AgentTrack): string {
    let label: string | undefined;
    if (a.nickname) label = a.role ? `${a.nickname} (${a.role})` : a.nickname;
    else if (a.path) label = lastPathSegment(a.path);
    else if (a.role) label = a.role;
    else if (a.prompt) label = a.prompt;
    return oneLine(label ?? `Sub-agent ${a.order + 1}`, LABEL_MAX);
  }

  private view(a: AgentTrack): OrchestrationAgent {
    const out: OrchestrationAgent = { id: a.id, label: this.label(a), status: a.status };
    const startedAt = int(a.startedAt);
    const endedAt = int(a.endedAt);
    if (startedAt !== undefined) out.startedAt = startedAt;
    if (endedAt !== undefined && FINISHED.has(a.status)) out.endedAt = endedAt;
    if (a.activity) out.activity = a.activity;
    if (a.tokens !== undefined) out.tokens = a.tokens;
    return out;
  }

  /** The run's status: running until the parent turn ends, then how it ended. */
  status(): OrchestrationStatus {
    switch (this.outcome) {
      case undefined:
        return 'running';
      case 'completed':
        return 'completed';
      case 'failed':
        return 'failed';
      case 'interrupted':
        return 'cancelled';
    }
  }

  /**
   * Every agent of the turn (spawn order; over 100: the most recently active, newest first).
   * `agentsDone` counts finished agents (done, failed or skipped): "2/3" means two are no longer
   * working; each agent's own status tells how it ended.
   */
  orchestration(): Orchestration {
    let list = [...this.agents.values()].sort((x, y) => x.order - y.order);
    if (list.length > MAX_AGENTS) {
      list = [...list].sort((x, y) => y.lastAt - x.lastAt || y.order - x.order).slice(0, MAX_AGENTS);
    }
    const all = [...this.agents.values()];
    const o: Orchestration = {
      name: 'Sub-agents',
      status: this.status(),
      phases: [],
      agents: list.map((a) => this.view(a)),
      agentsDone: all.filter((a) => FINISHED.has(a.status)).length,
      agentsTotal: all.length,
    };
    const startedAt = int(this.startedAt);
    if (startedAt !== undefined) o.startedAt = startedAt;
    if (this.outcome) {
      const endedAt = int(this.endedAt) ?? int(Math.max(0, ...all.map((a) => a.endedAt ?? 0)));
      if (endedAt) o.endedAt = endedAt;
    }
    return o;
  }

  /** One agent as a sub-agent run (the card of its spawn item). */
  agentOrchestration(id: string): Orchestration | undefined {
    const a = this.agents.get(id);
    if (!a) return undefined;
    let status: OrchestrationStatus;
    switch (a.status) {
      case 'done':
        status = 'completed';
        break;
      case 'failed':
        status = 'failed';
        break;
      case 'skipped':
        status = 'cancelled';
        break;
      default:
        // Nothing more will be learned about it once the parent turn is over (stored turns).
        status = this.outcome ? this.status() : 'running';
    }
    const o: Orchestration = {
      name: oneLine(a.prompt ?? this.label(a), NAME_MAX),
      status,
      phases: [],
      agents: [this.view(a)],
      agentsDone: FINISHED.has(a.status) ? 1 : 0,
      agentsTotal: 1,
    };
    const startedAt = int(a.startedAt);
    const endedAt = int(a.endedAt);
    if (startedAt !== undefined) o.startedAt = startedAt;
    if (endedAt !== undefined && FINISHED.has(a.status)) o.endedAt = endedAt;
    return o;
  }

  /** The spawned agent(s) of a spawnAgent item, for its `task` card. */
  spawnOrchestration(raw: Record<string, unknown>): { orchestration: Orchestration; status: ToolStatus } | undefined {
    const ids = strArr(raw.receiverThreadIds).filter((id) => this.agents.has(id));
    if (!ids.length && isRecord(raw.agentsStates)) ids.push(...Object.keys(raw.agentsStates).filter((id) => this.agents.has(id)));
    if (!ids.length) return undefined;
    const orchestration = this.agentOrchestration(ids[0]);
    if (!orchestration) return undefined;
    if (ids.length > 1) {
      // One call that spawned several agents (not seen in 0.146, but the item allows it).
      const tracks = ids.map((id) => this.agents.get(id)).filter((a): a is AgentTrack => !!a);
      orchestration.agents = tracks.slice(0, MAX_AGENTS).map((a) => this.view(a));
      orchestration.agentsTotal = tracks.length;
      orchestration.agentsDone = tracks.filter((a) => FINISHED.has(a.status)).length;
      orchestration.status = orchestration.agentsDone === tracks.length ? 'completed' : this.outcome ? this.status() : 'running';
    }
    let status: ToolStatus;
    if (raw.status === 'failed') status = 'error';
    else if (orchestration.status === 'running') status = 'running';
    else if (orchestration.status === 'failed') status = 'error';
    else status = 'ok';
    return { orchestration, status };
  }

  /** The synthetic per-turn workflow card (undefined without agents). */
  workflowItem(ts: number): TranscriptItem | undefined {
    if (!this.agents.size) return undefined;
    const orchestration = this.orchestration();
    const item: TranscriptItem = {
      id: transcriptId(this.turnId, WORKFLOW_ITEM_ID),
      kind: 'tool',
      ts: int(ts) ?? 0,
      tool: {
        name: 'collab.agents',
        kind: 'workflow',
        title: `Sub-agents · ${orchestration.agentsDone}/${orchestration.agentsTotal}`,
        status: orchestrationToolStatus(orchestration.status),
        orchestration,
      },
    };
    if (this.turnId) item.turnId = this.turnId;
    return item;
  }
}

/** Token total of a `thread/tokenUsage/updated` payload. */
export function totalTokens(tokenUsage: unknown): number | undefined {
  if (!isRecord(tokenUsage) || !isRecord(tokenUsage.total)) return undefined;
  const t = tokenUsage.total;
  return num(t.totalTokens) ?? (num(t.inputTokens) !== undefined || num(t.outputTokens) !== undefined ? (num(t.inputTokens) ?? 0) + (num(t.outputTokens) ?? 0) : undefined);
}
