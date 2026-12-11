/**
 * Orchestration cards (PROTOCOL ToolCall.orchestration) for Claude's Workflow tool (a multi-agent
 * run, tool kind `workflow`) and its Agent/Task tool (one sub-agent, tool kind `task`).
 *
 * What the conversation itself says (the call, its launch result, the background task's
 * notification) is folded in by the transcript mapper and the managed-session stream with the pure
 * helpers below. Live detail comes from the files Claude Code writes next to the transcript, read
 * only and incrementally by OrchestrationTracker:
 *
 *   <session>/subagents/workflows/<runId>/journal.jsonl        one line per event:
 *       {type:'launched'} · {type:'started', agentId, key, label, phase} · {type:'result', agentId, key, result, …}
 *   <session>/subagents/workflows/<runId>/agent-<agentId>.jsonl  each workflow agent's own transcript
 *   <session>/subagents/agent-<agentId>.jsonl (+ .meta.json {agentType, description, …})  Agent-tool sub-agents
 *
 * where <session> is the transcript path without `.jsonl`. Only a short activity line (≤ 120
 * characters: the agent's latest tool title or text) and token counts leave an agent's transcript.
 */
import { promises as fs } from 'node:fs';
import path from 'node:path';
import type {
  Orchestration,
  OrchestrationAgent,
  OrchestrationPhase,
  OrchestrationStatus,
  ToolStatus,
  TranscriptItem,
} from '../../protocol.js';
import { LineSplitter, parseLine, readRange } from './jsonl.js';
import { toolTitle, workflowName } from './tools.js';
import { errorCode, isRecord, mapLimit, num, oneLine, parseTime, str, text } from './util.js';
import { workflowMeta } from './workflow-meta.js';

export type OrchKind = 'workflow' | 'task';

/** What is known about one Workflow / Agent call beyond its card: where its live detail is on disk. */
export interface OrchRef {
  /** The tool_use id (= the transcript item id). */
  id: string;
  kind: OrchKind;
  startedAt: number;
  /** Workflow: the local run id (`wf_…`) from the launch result. */
  runId?: string;
  /** Task: the sub-agent's id (from the result, or found by its description while it runs). */
  agentId?: string;
  /** Task: the Agent call's description (finds its transcript while it runs). */
  description?: string;
  /** Launched in the cloud: no local files. */
  remote?: boolean;
}

export const ACTIVITY_MAX = 120;
export const MAX_AGENTS = 100;
const LABEL_MAX = 120;
/** A run whose files did not change for this long, in a session that is not running, has stopped. */
const STALE_MS = 2 * 60_000;

const RUN_ID_RE = /^wf_[A-Za-z0-9_-]{1,64}$/;
const AGENT_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;

export function isRunId(v: unknown): v is string {
  return typeof v === 'string' && RUN_ID_RE.test(v);
}

export function isAgentId(v: unknown): v is string {
  return typeof v === 'string' && AGENT_ID_RE.test(v);
}

export function orchKindOf(toolName: string): OrchKind | undefined {
  if (toolName === 'Workflow') return 'workflow';
  if (toolName === 'Agent' || toolName === 'Task') return 'task';
  return undefined;
}

function taskLabel(input: unknown): string {
  const i = isRecord(input) ? input : {};
  const d = text(i.description) ?? text(i.subagent_type);
  return d ? oneLine(d, LABEL_MAX) : 'Agent';
}

/** The ref for a new Workflow / Agent call. */
export function newRef(kind: OrchKind, id: string, input: unknown, ts: number): OrchRef {
  const ref: OrchRef = { id, kind, startedAt: ts };
  if (kind === 'task') {
    const i = isRecord(input) ? input : {};
    const d = text(i.description);
    if (d) ref.description = d;
  }
  return ref;
}

/** The card a Workflow / Agent call starts with: declared phases pending, the one sub-agent running. */
export function initialOrchestration(kind: OrchKind, id: string, input: unknown, ts: number): Orchestration {
  if (kind === 'workflow') {
    const i = isRecord(input) ? input : {};
    const name = workflowName(input);
    const phases = workflowMeta(i.script)?.phases ?? [];
    return {
      ...(name ? { name } : {}),
      status: 'running',
      phases: phases.map((title) => ({ title, status: 'pending', done: 0, total: 0 })),
      agents: [],
      agentsDone: 0,
      agentsTotal: 0,
      startedAt: ts,
    };
  }
  const label = taskLabel(input);
  return {
    name: label,
    status: 'running',
    phases: [],
    agents: [{ id, label, status: 'running', startedAt: ts }],
    agentsDone: 0,
    agentsTotal: 1,
    startedAt: ts,
  };
}

function finishedCount(agents: OrchestrationAgent[]): number {
  return agents.filter((a) => a.status === 'done' || a.status === 'failed' || a.status === 'skipped').length;
}

/** End a card: running agents end with it (done when the run completed, else failed; queued ones skipped). */
export function finishOrchestration(o: Orchestration, status: Exclude<OrchestrationStatus, 'running'>, ts: number): Orchestration {
  if (o.status !== 'running') return o;
  const agents = o.agents.map((a): OrchestrationAgent => {
    if (a.status === 'queued') return { ...a, status: 'skipped' };
    if (a.status !== 'running') return a;
    return { ...a, status: status === 'completed' ? 'done' : 'failed', endedAt: a.endedAt ?? ts };
  });
  return { ...o, status, agents, agentsDone: Math.max(o.agentsDone, finishedCount(agents)), endedAt: o.endedAt ?? ts };
}

/** Status of a `<task-notification>` / SDK task_notification / task_updated as a card status. */
export function notificationStatus(status: unknown): Exclude<OrchestrationStatus, 'running'> | undefined {
  switch (status) {
    case 'completed':
      return 'completed';
    case 'failed':
    case 'error':
      return 'failed';
    case 'stopped':
    case 'killed':
    case 'cancelled':
    case 'canceled':
      return 'cancelled';
    default:
      return undefined;
  }
}

/**
 * Fold the call's tool result into its card and ref. A Workflow returns at once (`async_launched`
 * with its run id) and keeps running in the background; an Agent call returns when its sub-agent
 * finished (`completed`, with its token total) unless it was started in the background.
 */
export function withToolResult(o: Orchestration, ref: OrchRef, status: ToolStatus, structured: unknown, ts: number): Orchestration {
  const r = isRecord(structured) ? structured : undefined;
  if (status === 'denied') return finishOrchestration({ ...o, agents: o.agents.map((a) => (a.status === 'running' ? { ...a, status: 'skipped' } : a)) }, 'cancelled', ts);
  if (status !== 'ok' && status !== 'running' && status !== 'pending') return finishOrchestration(o, 'failed', ts);
  if (ref.kind === 'workflow') {
    if (!r) return o;
    if (isRunId(r.runId)) ref.runId = r.runId;
    if (r.status === 'remote_launched') ref.remote = true;
    const name = text(r.workflowName);
    const next = name && !o.name ? { ...o, name: oneLine(name, LABEL_MAX) } : o;
    return text(r.error) ? finishOrchestration(next, 'failed', ts) : next;
  }
  if (r && isAgentId(r.agentId)) ref.agentId = r.agentId;
  if (r?.status === 'remote_launched') ref.remote = true;
  if (r && (r.status === 'async_launched' || r.status === 'remote_launched')) return o; // still running in the background
  // A finished sub-agent (older Claude Code versions return only its report).
  const tokens = r ? num(r.totalTokens) : undefined;
  const agents = o.agents.map((a, i): OrchestrationAgent => (i === 0 && tokens !== undefined ? { ...a, tokens: Math.round(tokens) } : a));
  return finishOrchestration({ ...o, agents }, 'completed', ts);
}

/** A background task's notification for this card's call. */
export function withNotification(o: Orchestration, status: unknown, ts: number): Orchestration {
  const s = notificationStatus(status);
  return s ? finishOrchestration(o, s, ts) : o;
}

/** The latest activity line of a sub-agent (SDK subagent messages), and its token count when known. */
export function withAgentActivity(o: Orchestration, activity: string | undefined, tokens: number | undefined): Orchestration {
  const a = o.agents[0];
  if (!a || a.status !== 'running') return o;
  const next: OrchestrationAgent = { ...a };
  if (activity) next.activity = oneLine(activity, ACTIVITY_MAX);
  if (tokens !== undefined) next.tokens = Math.round(tokens);
  return { ...o, agents: [next, ...o.agents.slice(1)] };
}

/** One activity line from an assistant message's content blocks: the last tool call or text. */
export function activityOf(content: unknown, cwd?: string): string | undefined {
  if (!Array.isArray(content)) return undefined;
  let out: string | undefined;
  for (const b of content) {
    if (!isRecord(b)) continue;
    if (b.type === 'tool_use' || b.type === 'server_tool_use' || b.type === 'mcp_tool_use') {
      out = toolTitle(text(b.name) ?? 'tool', b.input ?? {}, cwd);
    } else if (b.type === 'text' && text(b.text)) {
      out = String(b.text);
    }
  }
  return out ? oneLine(out, ACTIVITY_MAX) : undefined;
}

/** Context size of one assistant message (what Claude Code reports as a sub-agent's tokens). */
export function usageTokens(usage: unknown): number | undefined {
  if (!isRecord(usage)) return undefined;
  const n =
    (num(usage.input_tokens) ?? 0) +
    (num(usage.cache_creation_input_tokens) ?? 0) +
    (num(usage.cache_read_input_tokens) ?? 0) +
    (num(usage.output_tokens) ?? 0);
  return n > 0 ? Math.round(n) : undefined;
}

// ------------------------------------------------------------------------------ file readers

const HEAD_BYTES = 64 * 1024;
const TAIL_BYTES = 512 * 1024;
const READ_MAX = 4 * 1024 * 1024;
const META_MAX = 64 * 1024;

/** Incremental reader of one JSONL file: complete new lines since the last call; the partial last line waits. */
export class JsonlTail {
  private pos = 0;
  private splitter = new LineSplitter();
  private started = false;
  private ino: number | undefined;
  mtimeMs = 0;

  /** `skipTo`: on the first read of a larger file, read only its first line and its last `skipTo` bytes. */
  constructor(
    readonly file: string,
    private readonly skipTo?: number,
  ) {}

  /** New records, the file's first record when the first read skipped ahead, and whether it restarted. Undefined while the file is missing. */
  async read(): Promise<{ records: Record<string, unknown>[]; first?: Record<string, unknown>; reset: boolean } | undefined> {
    let st;
    try {
      st = await fs.stat(this.file);
    } catch (e) {
      const code = errorCode(e);
      if (code === 'ENOENT' || code === 'ENOTDIR') return undefined;
      throw e;
    }
    if (!st.isFile()) return undefined;
    let reset = false;
    if ((this.ino !== undefined && st.ino !== this.ino) || st.size < this.pos) {
      this.pos = 0;
      this.splitter.reset();
      this.started = false;
      reset = true;
    }
    this.ino = st.ino;
    this.mtimeMs = st.mtimeMs;
    let first: Record<string, unknown> | undefined;
    if (!this.started) {
      this.started = true;
      if (this.skipTo !== undefined && st.size > HEAD_BYTES + this.skipTo) {
        const head = await readRange(this.file, 0, HEAD_BYTES);
        const nl = head.indexOf(0x0a);
        if (nl > 0) first = parseLine(head.subarray(0, nl).toString('utf8'));
        this.pos = await this.lineStart(st.size - this.skipTo, st.size);
      }
    }
    const records: Record<string, unknown>[] = [];
    const end = Math.min(st.size, this.pos + READ_MAX);
    while (this.pos < end) {
      const buf = await readRange(this.file, this.pos, Math.min(end, this.pos + READ_MAX));
      if (buf.length === 0) break;
      this.pos += buf.length;
      for (const line of this.splitter.push(buf)) {
        const rec = parseLine(line);
        if (rec) records.push(rec);
      }
    }
    return { records, ...(first ? { first } : {}), reset };
  }

  private async lineStart(from: number, size: number): Promise<number> {
    const probe = await readRange(this.file, from, Math.min(size, from + 1024 * 1024));
    const nl = probe.indexOf(0x0a);
    return nl < 0 ? size : from + nl + 1;
  }
}

/** Progress of one sub-agent from its transcript: first/last timestamps, latest activity, tokens. */
export class AgentProgress {
  startedAt: number | undefined;
  lastAt: number | undefined;
  activity: string | undefined;
  tokens: number | undefined;
  private readonly tail: JsonlTail;

  constructor(readonly file: string) {
    this.tail = new JsonlTail(file, TAIL_BYTES);
  }

  get mtimeMs(): number {
    return this.tail.mtimeMs;
  }

  /** Read what was appended; true when anything shown changed. */
  async refresh(): Promise<boolean> {
    const r = await this.tail.read();
    if (!r) return false;
    const before = this.snapshot();
    if (r.reset) {
      this.startedAt = this.lastAt = this.activity = this.tokens = undefined;
    }
    if (r.first) this.note(r.first);
    for (const rec of r.records) this.note(rec);
    return this.snapshot() !== before;
  }

  private snapshot(): string {
    return `${this.startedAt}|${this.lastAt}|${this.activity}|${this.tokens}`;
  }

  private note(rec: Record<string, unknown>): void {
    const ts = parseTime(rec.timestamp);
    if (ts !== undefined) {
      if (this.startedAt === undefined || ts < this.startedAt) this.startedAt = ts;
      if (this.lastAt === undefined || ts > this.lastAt) this.lastAt = ts;
    }
    if (rec.type !== 'assistant' || !isRecord(rec.message)) return;
    const activity = activityOf(rec.message.content, text(rec.cwd));
    if (activity) this.activity = activity;
    const tokens = usageTokens(rec.message.usage);
    if (tokens !== undefined) this.tokens = tokens;
  }
}

type AgentRunStatus = OrchestrationAgent['status'];

interface RunAgent {
  id: string;
  label: string;
  phase?: string;
  status: AgentRunStatus;
  progress?: AgentProgress;
  /** Read once more after it finished, then left alone. */
  settled?: boolean;
  /** When the journal said it finished (fallback end time). */
  endSeenAt?: number;
}

/** Journal types that end one agent (with its `agentId`) unsuccessfully. */
const AGENT_FAILED = new Set(['failed', 'error', 'refused', 'killed', 'stopped', 'cancelled', 'canceled', 'aborted']);
/** Journal types that end the whole run (records without an `agentId`). */
const RUN_ENDED: Record<string, Exclude<OrchestrationStatus, 'running'>> = {
  completed: 'completed',
  done: 'completed',
  finished: 'completed',
  failed: 'failed',
  error: 'failed',
  cancelled: 'cancelled',
  canceled: 'cancelled',
  stopped: 'cancelled',
  killed: 'cancelled',
  aborted: 'cancelled',
};
/** A finished call is read for this long more (its last journal and transcript lines may lag the notification). */
const SETTLE_MS = 60_000;

/** One local workflow run folder. */
class WorkflowRun {
  readonly agents = new Map<string, RunAgent>();
  /** Phases in the order agents first ran in them. */
  readonly phasesSeen: string[] = [];
  ended: Exclude<OrchestrationStatus, 'running'> | undefined;
  lastChangeAt = 0;
  private readonly journal: JsonlTail;

  constructor(readonly dir: string) {
    this.journal = new JsonlTail(path.join(dir, 'journal.jsonl'));
  }

  async refresh(now: number): Promise<boolean> {
    let changed = false;
    const r = await this.journal.read();
    if (r) {
      if (r.reset) {
        this.agents.clear();
        this.phasesSeen.length = 0;
        this.ended = undefined;
        changed = true;
      }
      for (const rec of r.records) changed = this.apply(rec, now) || changed;
      this.lastChangeAt = Math.max(this.lastChangeAt, Math.floor(this.journal.mtimeMs));
    }
    const active = [...this.agents.values()].filter((a) => !a.settled && isAgentId(a.id));
    const results = await mapLimit(active, 8, async (a) => {
      a.progress ??= new AgentProgress(path.join(this.dir, `agent-${a.id}.jsonl`));
      let moved = false;
      try {
        moved = await a.progress.refresh();
      } catch {
        /* unreadable for now: try again next time */
      }
      if (a.status !== 'running') a.settled = true;
      if (a.progress.lastAt !== undefined) this.lastChangeAt = Math.max(this.lastChangeAt, a.progress.lastAt);
      return moved;
    });
    return changed || results.some(Boolean);
  }

  private apply(rec: Record<string, unknown>, now: number): boolean {
    const type = str(rec.type);
    if (!type) return false;
    const id = str(rec.agentId);
    if (!id) {
      const end = RUN_ENDED[type];
      if (end && !this.ended) {
        this.ended = end;
        return true;
      }
      return false;
    }
    let a = this.agents.get(id);
    if (type === 'started') {
      const label = text(rec.label) ? oneLine(String(rec.label), LABEL_MAX) : id;
      const phase = text(rec.phase) ? oneLine(String(rec.phase), LABEL_MAX) : undefined;
      if (!a) {
        a = { id, label, status: 'running', ...(phase ? { phase } : {}) };
        this.agents.set(id, a);
      } else {
        // Started again (a retry or a resumed run): running once more.
        a.label = label;
        if (phase) a.phase = phase;
        a.status = 'running';
        a.settled = false;
      }
      if (phase && !this.phasesSeen.includes(phase)) this.phasesSeen.push(phase);
      return true;
    }
    if (!a) {
      a = { id, label: id, status: 'running' };
      this.agents.set(id, a);
    }
    let status: AgentRunStatus | undefined;
    if (type === 'result') status = rec.error !== undefined && rec.error !== null ? 'failed' : 'done';
    else if (AGENT_FAILED.has(type)) status = 'failed';
    else if (type === 'skipped') status = 'skipped';
    if (!status || a.status === status) return false;
    a.status = status;
    a.endSeenAt = now;
    return true;
  }
}

/** The sub-agent of one Agent call. */
class TaskRun {
  agentId: string | undefined;
  progress: AgentProgress | undefined;
  private lastSearchAt = 0;

  constructor(readonly subagentsDir: string) {}

  async refresh(ref: OrchRef, claimed: Set<string>, now: number): Promise<boolean> {
    if (ref.agentId && ref.agentId !== this.agentId) {
      if (this.agentId) claimed.delete(this.agentId);
      this.agentId = ref.agentId;
      this.progress = undefined;
    }
    if (!this.agentId && ref.description && !ref.remote && now - this.lastSearchAt >= 3000) {
      this.lastSearchAt = now;
      this.agentId = await this.find(ref, claimed);
    }
    if (!this.agentId || !isAgentId(this.agentId)) return false;
    claimed.add(this.agentId);
    this.progress ??= new AgentProgress(path.join(this.subagentsDir, `agent-${this.agentId}.jsonl`));
    try {
      return await this.progress.refresh();
    } catch {
      return false;
    }
  }

  /** The sub-agent transcript started for this call: same description, created after the call, not taken. */
  private async find(ref: OrchRef, claimed: Set<string>): Promise<string | undefined> {
    let names: string[];
    try {
      names = await fs.readdir(this.subagentsDir);
    } catch {
      return undefined;
    }
    const candidates: { id: string; born: number }[] = [];
    for (const name of names) {
      const m = /^agent-([A-Za-z0-9_-]{1,64})\.meta\.json$/.exec(name);
      if (!m || claimed.has(m[1]!)) continue;
      const file = path.join(this.subagentsDir, name);
      try {
        const st = await fs.stat(file);
        if (!st.isFile() || st.size > META_MAX) continue;
        const born = Math.floor(st.birthtimeMs > 0 ? st.birthtimeMs : st.mtimeMs);
        if (born < ref.startedAt - 10_000) continue;
        const meta: unknown = JSON.parse(await fs.readFile(file, 'utf8'));
        if (!isRecord(meta) || meta.inWorkflowRun === true || meta.agentType === 'workflow-subagent') continue;
        if (text(meta.description) !== ref.description) continue;
        candidates.push({ id: m[1]!, born });
      } catch {
        /* vanished or being written */
      }
    }
    candidates.sort((a, b) => a.born - b.born || a.id.localeCompare(b.id));
    return candidates[0]?.id;
  }
}

interface Entry {
  ref: OrchRef;
  run?: WorkflowRun;
  task?: TaskRun;
  touchedAt: number;
}

export interface DecorateOptions {
  /** The session that runs these calls is running (its background work can still be going). */
  live: boolean;
  now?: number;
}

/**
 * Live detail of the Workflow / Agent calls of watched transcripts, read from disk on refresh and
 * laid over the cards (decorate) without I/O.
 */
export class OrchestrationTracker {
  private readonly entries = new Map<string, Entry>();
  private readonly claimed = new Map<string, Set<string>>();

  constructor(private readonly maxEntries = 256) {}

  private static key(sessionDir: string, id: string): string {
    return `${sessionDir}\u0000${id}`;
  }

  /**
   * Read what changed for these calls of the session stored at `sessionDir` (its transcript path
   * without `.jsonl`). Resolves the ids whose detail changed.
   */
  async refresh(sessionDir: string, refs: OrchRef[], now = Date.now()): Promise<string[]> {
    const claimed = this.claimed.get(sessionDir) ?? new Set<string>();
    this.claimed.set(sessionDir, claimed);
    const changed: string[] = [];
    const entryOf = (ref: OrchRef): Entry => {
      const key = OrchestrationTracker.key(sessionDir, ref.id);
      let e = this.entries.get(key);
      if (!e) {
        e = { ref: { ...ref }, touchedAt: now };
        this.entries.set(key, e);
      } else {
        e.ref = { ...e.ref, ...definedOf(ref) };
        e.touchedAt = now;
      }
      return e;
    };
    await mapLimit(
      refs.filter((r) => r.kind === 'workflow'),
      4,
      async (ref) => {
        const e = entryOf(ref);
        if (!e.ref.runId || e.ref.remote) return;
        e.run ??= new WorkflowRun(path.join(sessionDir, 'subagents', 'workflows', e.ref.runId));
        try {
          if (await e.run.refresh(now)) changed.push(ref.id);
        } catch {
          /* a file in flux: the next refresh retries */
        }
      },
    );
    // One at a time: parallel calls with the same description must not find the same transcript.
    for (const ref of refs.filter((r) => r.kind === 'task')) {
      const e = entryOf(ref);
      e.task ??= new TaskRun(path.join(sessionDir, 'subagents'));
      try {
        if (await e.task.refresh(e.ref, claimed, now)) changed.push(ref.id);
      } catch {
        /* a file in flux: the next refresh retries */
      }
    }
    this.prune();
    return changed;
  }

  /** Whether a card still needs reading: running, never read, or finished only a moment ago. */
  needsRefresh(sessionDir: string, ref: OrchRef, o: Orchestration | undefined, now = Date.now()): boolean {
    if (!o || o.status === 'running') return true;
    const e = this.entries.get(OrchestrationTracker.key(sessionDir, ref.id));
    if (!e) return true;
    if (e.run && [...e.run.agents.values()].some((a) => !a.settled)) return true;
    return o.endedAt === undefined || now - o.endedAt < SETTLE_MS;
  }

  /** The item with what is known from disk laid over its card. Pure: no I/O. */
  decorate(sessionDir: string | undefined, item: TranscriptItem, opts: DecorateOptions): TranscriptItem {
    const tool = item.tool;
    const o = tool?.orchestration;
    if (!tool || !o) return item;
    const e = sessionDir ? this.entries.get(OrchestrationTracker.key(sessionDir, item.id)) : undefined;
    const now = opts.now ?? Date.now();
    let next: Orchestration;
    if (tool.kind === 'workflow') next = mergeWorkflow(o, e, opts.live, now);
    else next = mergeTask(o, e, opts.live, now);
    return next === o ? item : { ...item, tool: { ...tool, orchestration: next } };
  }

  /** Drop everything known about a session's calls. */
  forget(sessionDir: string): void {
    const prefix = `${sessionDir}\u0000`;
    for (const k of [...this.entries.keys()]) if (k.startsWith(prefix)) this.entries.delete(k);
    this.claimed.delete(sessionDir);
  }

  private prune(): void {
    if (this.entries.size <= this.maxEntries) return;
    const oldest = [...this.entries.entries()].sort((a, b) => a[1].touchedAt - b[1].touchedAt);
    for (const [k] of oldest.slice(0, this.entries.size - this.maxEntries)) this.entries.delete(k);
  }
}

function definedOf(ref: OrchRef): Partial<OrchRef> {
  const out: Partial<OrchRef> = {};
  for (const [k, v] of Object.entries(ref)) if (v !== undefined) (out as Record<string, unknown>)[k] = v;
  return out;
}

/** Card status after what disk says: a stopped session's unfinished run has stopped with it. */
function effectiveStatus(o: Orchestration, ended: OrchestrationStatus | undefined, lastChangeAt: number, remote: boolean, live: boolean, now: number): OrchestrationStatus {
  if (o.status !== 'running') return o.status;
  if (ended) return ended;
  if (!live && !remote && now - lastChangeAt > STALE_MS) return 'cancelled';
  return 'running';
}

function mergeWorkflow(o: Orchestration, e: Entry | undefined, live: boolean, now: number): Orchestration {
  const run = e?.run;
  const lastChangeAt = Math.max(run?.lastChangeAt ?? 0, o.startedAt ?? 0);
  const status = effectiveStatus(o, run?.ended, lastChangeAt, !!e?.ref.remote, live, now);
  if (!run) {
    return status === o.status ? o : finishOrchestration(o, status as Exclude<OrchestrationStatus, 'running'>, lastChangeAt);
  }
  const terminal = status !== 'running';
  const all: OrchestrationAgent[] = [...run.agents.values()].map((a) => {
    const p = a.progress;
    let st: AgentRunStatus = a.status;
    // Agents still open in the journal end with the run, as in finishOrchestration: done when it completed (its
    // result lines can lag the notification), failed when it did not; queued ones never ran.
    if (terminal && st === 'queued') st = 'skipped';
    else if (terminal && st === 'running') st = status === 'completed' ? 'done' : 'failed';
    const out: OrchestrationAgent = { id: a.id, label: a.label, status: st };
    if (a.phase) out.phase = a.phase;
    if (p?.startedAt !== undefined) out.startedAt = p.startedAt;
    const ended = st === 'running' || st === 'queued' ? undefined : (p?.lastAt ?? a.endSeenAt);
    if (ended !== undefined) out.endedAt = ended;
    if (p?.activity) out.activity = p.activity;
    if (p?.tokens !== undefined) out.tokens = p.tokens;
    return out;
  });
  // Phases: the declared ones in order, then any the journal names that were not declared.
  const titles = o.phases.map((p) => p.title);
  for (const t of run.phasesSeen) if (!titles.includes(t)) titles.push(t);
  const lastStarted = titles.reduce((acc, t, i) => (all.some((a) => a.phase === t) ? i : acc), -1);
  const phases: OrchestrationPhase[] = titles.map((title, i) => {
    const mine = all.filter((a) => a.phase === title);
    const total = mine.length;
    const done = finishedCount(mine);
    let st: OrchestrationPhase['status'] = 'pending';
    if (total > 0) {
      if (mine.some((a) => a.status === 'running')) st = 'running';
      else st = terminal || i < lastStarted ? 'done' : 'running';
    }
    return { title, status: st, done, total };
  });
  const agentsDone = finishedCount(all);
  const next: Orchestration = {
    ...o,
    status,
    phases,
    agents: trimAgents(all),
    agentsDone,
    agentsTotal: all.length,
  };
  if (terminal && next.endedAt === undefined) next.endedAt = Math.max(lastChangeAt, ...all.map((a) => a.endedAt ?? 0));
  return sameJson(next, o) ? o : next;
}

function mergeTask(o: Orchestration, e: Entry | undefined, live: boolean, now: number): Orchestration {
  const p = e?.task?.progress;
  const lastChangeAt = Math.max(p?.lastAt ?? 0, o.startedAt ?? 0);
  const status = effectiveStatus(o, undefined, lastChangeAt, !!e?.ref.remote, live, now);
  let next = status === o.status ? o : finishOrchestration(o, status as Exclude<OrchestrationStatus, 'running'>, lastChangeAt);
  const a = next.agents[0];
  if (a && p) {
    const agent: OrchestrationAgent = { ...a };
    if (p.activity) agent.activity = p.activity;
    if (agent.tokens === undefined && p.tokens !== undefined) agent.tokens = p.tokens;
    if (agent.startedAt === undefined && p.startedAt !== undefined) agent.startedAt = p.startedAt;
    if (agent.status !== 'running' && agent.endedAt === undefined && p.lastAt !== undefined) agent.endedAt = p.lastAt;
    next = { ...next, agents: [agent, ...next.agents.slice(1)] };
  }
  return sameJson(next, o) ? o : next;
}

/** At most MAX_AGENTS: everything while it fits; otherwise the most recently active, newest first. */
export function trimAgents(all: OrchestrationAgent[]): OrchestrationAgent[] {
  if (all.length <= MAX_AGENTS) return all;
  const activeAt = (a: OrchestrationAgent) => (a.status === 'running' ? Number.MAX_SAFE_INTEGER : (a.endedAt ?? a.startedAt ?? 0));
  const order = all.map((a, i) => ({ a, i }));
  order.sort((x, y) => activeAt(y.a) - activeAt(x.a) || y.i - x.i);
  return order
    .slice(0, MAX_AGENTS)
    .sort((x, y) => (y.a.startedAt ?? 0) - (x.a.startedAt ?? 0) || y.i - x.i)
    .map((x) => x.a);
}

function sameJson(a: unknown, b: unknown): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}
