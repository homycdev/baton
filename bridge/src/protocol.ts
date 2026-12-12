/**
 * Baton wire protocol v1 — mirrors docs/PROTOCOL.md exactly.
 * Keep in sync with android/app/src/main/java/com/homycdev/baton/data/protocol/Protocol.kt
 */

export const PROTOCOL_VERSION = 1 as const;
export const DEFAULT_PORT = 22866;

export type Agent = 'claude' | 'codex';
export type SessionStatus = 'running' | 'waiting' | 'idle' | 'error' | 'ended';
export type Control = 'managed' | 'observed' | 'history';
export type Origin = 'baton' | 'cli' | 'desktop' | 'ide' | 'exec' | 'unknown';

export interface SessionCapabilities {
  send: boolean;
  interrupt: boolean;
  setMode: boolean;
  setModel: boolean;
  takeover: boolean;
  rename: boolean;
  stop: boolean;
  /**
   * `session.send` on this observed session delivers a labelled note ("from Baton") through the
   * agent's cross-session inbox instead of a real user prompt (Claude Code ≥ 2.1.224 desktop/CLI
   * sessions that expose a messaging socket). The UI words it as "Nudge".
   */
  nudge: boolean;
  /** `session.setEffort` works. Optional on the wire: absent = false. */
  setEffort?: boolean;
  /** `session.setUltracode` works (multi-agent orchestration). Absent = false. */
  ultracode?: boolean;
  /** A fan-out run whose worktree `session.discardWorktree` can remove (set by the core, PROTOCOL §6). */
  discardWorktree?: boolean;
}

/** Fan-out membership (PROTOCOL §6); stored by the core per session, across restarts. */
export interface SessionGroup {
  id: string;
  label?: string;
  index: number;
  size: number;
}

/** Isolated checkout of a fan-out run (PROTOCOL §6). */
export interface Worktree {
  path: string;
  branch: string;
  baseBranch?: string;
  repoPath: string;
}

export interface Usage {
  inputTokens?: number;
  outputTokens?: number;
  costUsd?: number;
  contextPercent?: number;
}

export interface Session {
  id: string;
  agent: Agent;
  nativeId: string;
  title: string;
  cwd: string;
  projectName: string;
  gitBranch?: string;
  status: SessionStatus;
  control: Control;
  origin: Origin;
  model?: string;
  mode?: string;
  createdAt: number;
  updatedAt: number;
  turnStartedAt?: number;
  lastActivity?: string;
  pendingApprovals: number;
  usage?: Usage;
  capabilities: SessionCapabilities;
  resumeCommand?: string;
  /** Free text from the agent about what a waiting session waits for, e.g. "permission prompt". */
  waitingFor?: string;
  /**
   * Latest plan/todo progress of the current work (Claude TodoWrite, Codex turn/plan/updated):
   * drives "3/7" chips and progress bars. `current` = the in-progress step's text (≤ 200 chars).
   */
  progress?: SessionProgress;
  /** Current reasoning effort, when known (one of AgentInfo.efforts). */
  effort?: string;
  /** Multi-agent orchestration ("ultracode" for Claude) is on for this session. */
  ultracode?: boolean;
  /** Set by the core from its session-meta store; adapters leave these alone. */
  group?: SessionGroup;
  worktree?: Worktree;
}

export interface SessionProgress {
  done: number;
  total: number;
  current?: string;
}

export type ItemKind = 'user' | 'assistant' | 'reasoning' | 'tool' | 'system' | 'error';
export type ToolKind =
  | 'shell' | 'edit' | 'write' | 'read' | 'search' | 'web' | 'task' | 'todo' | 'mcp' | 'plan' | 'workflow' | 'other';
export type ToolStatus = 'pending' | 'running' | 'ok' | 'error' | 'denied';
export type TodoStatus = 'pending' | 'in_progress' | 'completed';

export interface TodoEntry {
  text: string;
  status: TodoStatus;
}

export interface ToolCall {
  name: string;
  kind: ToolKind;
  title: string;
  status: ToolStatus;
  input?: string;
  output?: string;
  exitCode?: number;
  diff?: string;
  path?: string;
  todos?: TodoEntry[];
  durationMs?: number;
  /** kind 'workflow' (a multi-agent run) or 'task' (one sub-agent): live progress for the phone's agents card. */
  orchestration?: Orchestration;
}

export type OrchestrationStatus = 'running' | 'completed' | 'failed' | 'cancelled';

export interface OrchestrationPhase {
  title: string;
  status: 'pending' | 'running' | 'done';
  done: number;
  total: number;
}

export interface OrchestrationAgent {
  id: string;
  label: string;
  phase?: string;
  status: 'queued' | 'running' | 'done' | 'failed' | 'skipped';
  startedAt?: number;
  endedAt?: number;
  /** Latest tool title or text, ≤ 120 chars. */
  activity?: string;
  tokens?: number;
}

export interface Orchestration {
  name?: string;
  status: OrchestrationStatus;
  phases: OrchestrationPhase[];
  /** At most 100 agents; when trimmed, keep the most recently active. */
  agents: OrchestrationAgent[];
  agentsDone: number;
  agentsTotal: number;
  startedAt?: number;
  endedAt?: number;
}

export interface TranscriptItem {
  id: string;
  kind: ItemKind;
  ts: number;
  text?: string;
  streaming?: boolean;
  tool?: ToolCall;
  turnId?: string;
  /** User items: sent from Baton as a nudge (cross-session note) or queued while the agent was busy. */
  via?: 'nudge' | 'queued';
  /** Nudge sender name, e.g. "Baton". */
  from?: string;
}

export type ApprovalKind = 'command' | 'edit' | 'tool' | 'question' | 'plan' | 'permissions';
export type Decision = 'allow' | 'allowAlways' | 'deny';
export type Risk = 'low' | 'medium' | 'high';

export interface QuestionOption {
  label: string;
  description?: string;
}

export interface ApprovalQuestion {
  id: string;
  question: string;
  header?: string;
  multiSelect: boolean;
  options: QuestionOption[];
}

export interface Approval {
  id: string;
  sessionId: string;
  agent: Agent;
  kind: ApprovalKind;
  title: string;
  summary: string;
  detail?: string;
  diff?: string;
  cwd?: string;
  reason?: string;
  risk: Risk;
  questions?: ApprovalQuestion[];
  decisions: Decision[];
  /**
   * What `allowAlways` will do, shown on the button/sheet, e.g. "Always allow Bash(npm test:*) in
   * this project" or (plan approvals) "Approve and switch to Auto-edit".
   */
  alwaysLabel?: string;
  createdAt: number;
  expiresAt?: number;
  source: 'managed' | 'hook';
}

export type NoticeKind =
  | 'turn_complete' | 'needs_input' | 'error' | 'session_started' | 'session_ended' | 'info';
export type NoticeLevel = 'info' | 'success' | 'warning' | 'error';

export interface Notice {
  id: string;
  kind: NoticeKind;
  level: NoticeLevel;
  title: string;
  body?: string;
  sessionId?: string;
  ts: number;
}

export interface ModelOption {
  id: string;
  label: string;
  description?: string;
  isDefault?: boolean;
}

export interface ModeOption {
  id: string;
  label: string;
  description?: string;
  isDefault?: boolean;
}

export interface AgentInfo {
  available: boolean;
  version?: string;
  error?: string;
  models: ModelOption[];
  modes: ModeOption[];
  efforts?: string[];
  defaultEffort?: string;
  /** Supports `session.setUltracode` and `session.start {ultracode}`. */
  ultracode?: boolean;
}

export type OsKind = 'macos' | 'linux' | 'windows';

export interface MachineInfo {
  id: string;
  name: string;
  hostname: string;
  os: OsKind;
  arch: string;
  bridgeVersion: string;
  protocol: typeof PROTOCOL_VERSION;
  agents: { claude: AgentInfo; codex: AgentInfo };
  away: boolean;
  hooksInstalled: boolean;
  /**
   * Addresses this bridge can be reached on, best first: private LAN IPv4s, Tailscale 100.x and the
   * MagicDNS name, then `<hostname>.local` (the pairing link's list, re-read every minute and on each
   * connect). Phones add them to the paired computer, so one that joins Tailscale after pairing stays
   * reachable over mobile data without pairing again. Older bridges omit it.
   */
  hosts?: string[];
}

export type AwayMode = 'auto' | 'on' | 'off';

export interface BridgeSettings {
  awayMode: AwayMode;
  awayIdleSeconds: number;
  /**
   * Opt-in "Codex terminal control": the bridge runs a shared `codex app-server --listen unix://` on
   * Codex's default control socket, so `codex` terminal sessions started afterwards attach to it and
   * become fully controllable from the phone (docs/research/codex-protocol.md §7.6–7.7). Default false.
   */
  codexSharedServer: boolean;
}

export interface HelloResult {
  protocol: typeof PROTOCOL_VERSION;
  machine: MachineInfo;
  settings: BridgeSettings;
  sessions: Session[];
  approvals: Approval[];
  serverTime: number;
}

export interface Project {
  path: string;
  name: string;
  lastUsed: number;
  agents: Agent[];
  sessionCount: number;
  /** Claude Code's workspace trust for this folder (false = folder settings and hooks are not loaded for phone-started sessions). */
  trusted?: boolean;
}

export interface FsEntry {
  name: string;
  path: string;
  isDir: boolean;
  isProject: boolean;
  /** As Project.trusted; only for directories that are projects. */
  trusted?: boolean;
}

// ---------------------------------------------------------------------------
// Method params / results
// ---------------------------------------------------------------------------

export interface ClientInfo {
  name: string;
  version: string;
  platform: string;
  device: string;
}

export interface MethodMap {
  hello: { params: { protocol: number; client: ClientInfo }; result: HelloResult };
  ping: { params: Record<string, never>; result: { now: number } };
  'sessions.list': { params: Record<string, never>; result: { sessions: Session[] } };
  'session.subscribe': {
    params: { sessionId: string; limit?: number };
    result: { session: Session; items: TranscriptItem[]; cursor?: string };
  };
  'session.unsubscribe': { params: { sessionId: string }; result: Record<string, never> };
  'session.history': {
    params: { sessionId: string; cursor: string; limit?: number };
    result: { items: TranscriptItem[]; cursor?: string };
  };
  'session.send': { params: { sessionId: string; text: string }; result: Record<string, never> };
  'session.interrupt': { params: { sessionId: string }; result: Record<string, never> };
  'session.start': {
    params: {
      agent: Agent;
      cwd: string;
      prompt: string;
      model?: string;
      mode?: string;
      effort?: string;
      ultracode?: boolean;
      /** Fan-out membership (PROTOCOL §6). */
      group?: SessionGroup;
      /** 'worktree': run in a new git worktree of cwd's repository (PROTOCOL §6). Default 'none'. */
      isolate?: 'worktree' | 'none';
    };
    result: { session: Session };
  };
  'session.takeover': { params: { sessionId: string }; result: { session: Session } };
  'session.setMode': { params: { sessionId: string; mode: string }; result: Record<string, never> };
  'session.setModel': { params: { sessionId: string; model: string }; result: Record<string, never> };
  'session.stop': { params: { sessionId: string }; result: Record<string, never> };
  'session.rename': { params: { sessionId: string; title: string }; result: Record<string, never> };
  'session.setEffort': { params: { sessionId: string; effort: string }; result: Record<string, never> };
  'session.setUltracode': { params: { sessionId: string; enabled: boolean }; result: Record<string, never> };
  /** Fan-out cleanup: stop if live, `git worktree remove --force`, optionally delete the branch. */
  'session.discardWorktree': { params: { sessionId: string; deleteBranch: boolean }; result: Record<string, never> };
  /** Rename this computer for every phone ("" restores the hostname). */
  'machine.rename': { params: { name: string }; result: { machine: MachineInfo } };
  'approval.respond': {
    params: { approvalId: string; decision: Decision; message?: string; answers?: Record<string, string> };
    result: Record<string, never>;
  };
  'projects.list': { params: Record<string, never>; result: { projects: Project[] } };
  'fs.list': {
    params: { path?: string };
    result: { path: string; parent?: string; entries: FsEntry[] };
  };
  'settings.update': {
    params: { awayMode?: AwayMode; codexSharedServer?: boolean };
    result: { settings: BridgeSettings };
  };
  /** Install Baton's Claude Code hooks (phone approvals for terminal/desktop sessions). User-consented in the app. */
  'hooks.install': { params: Record<string, never>; result: { machine: MachineInfo } };
  /** Remove exactly Baton's hook entries. */
  'hooks.uninstall': { params: Record<string, never>; result: { machine: MachineInfo } };
}

export type MethodName = keyof MethodMap;

export interface EventMap {
  'session.updated': { session: Session };
  'session.removed': { sessionId: string };
  'item.added': { sessionId: string; item: TranscriptItem };
  'item.updated': { sessionId: string; item: TranscriptItem };
  'item.delta': { sessionId: string; itemId: string; field: 'text' | 'output'; text: string };
  'approval.requested': { approval: Approval };
  'approval.resolved': {
    approvalId: string;
    sessionId: string;
    decision: Decision | 'cancelled';
    resolvedBy: 'phone' | 'local' | 'timeout' | 'cancelled';
  };
  notice: Notice;
  'settings.updated': { settings: BridgeSettings };
  'machine.updated': { machine: MachineInfo };
}

export type EventName = keyof EventMap;

// ---------------------------------------------------------------------------
// Frames
// ---------------------------------------------------------------------------

export interface RequestFrame<M extends MethodName = MethodName> {
  type: 'req';
  id: string;
  method: M;
  params: MethodMap[M]['params'];
}

export type ErrorCode =
  | 'bad_request'
  | 'unauthorized'
  | 'not_found'
  | 'not_controllable'
  | 'unsupported'
  | 'agent_unavailable'
  | 'conflict'
  | 'timeout'
  | 'internal';

export interface ResponseFrameOk {
  type: 'res';
  id: string;
  ok: true;
  result: unknown;
}

export interface ResponseFrameErr {
  type: 'res';
  id: string;
  ok: false;
  error: { code: ErrorCode; message: string };
}

export type ResponseFrame = ResponseFrameOk | ResponseFrameErr;

export interface EventFrame<E extends EventName = EventName> {
  type: 'evt';
  event: E;
  seq: number;
  data: EventMap[E];
}

/** Error thrown inside method handlers; converted to a ResponseFrameErr. */
export class BatonError extends Error {
  constructor(public readonly code: ErrorCode, message: string) {
    super(message);
    this.name = 'BatonError';
  }
}

// ---------------------------------------------------------------------------
// Limits (keep phone payloads small)
// ---------------------------------------------------------------------------

export const LIMITS = {
  textMax: 64 * 1024,
  toolInputMax: 4 * 1024,
  toolOutputMax: 16 * 1024,
  diffMax: 64 * 1024,
  approvalSummaryMax: 500,
  approvalDetailMax: 16 * 1024,
  lastActivityMax: 200,
  defaultTail: 200,
  defaultHistoryPage: 100,
} as const;

export function truncateHead(s: string | undefined, max: number): string | undefined {
  if (s == null) return s;
  return s.length <= max ? s : s.slice(0, max - 1) + '…';
}

export function truncateTail(s: string | undefined, max: number): string | undefined {
  if (s == null) return s;
  return s.length <= max ? s : '…' + s.slice(s.length - (max - 1));
}

/**
 * Keep the head and the tail of `s` with an explicit marker in between (≤ `max` characters). For
 * text someone decides on (approval commands, diffs): the end is often the part that matters.
 */
export function truncateMiddle(s: string | undefined, max: number): string | undefined {
  if (s == null || s.length <= max) return s;
  const marker = ` … [${s.length - max} more characters] … `;
  const keep = max - marker.length - 16; // the omitted count in the marker can grow by a few digits
  if (keep < 2) return truncateHead(s, max);
  const head = Math.ceil(keep / 2);
  const tail = keep - head;
  const out = `${s.slice(0, head)} … [${s.length - head - tail} more characters] … ${s.slice(s.length - tail)}`;
  return out.length <= max ? out : truncateHead(s, max);
}
