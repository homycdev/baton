import type {
  Agent,
  AgentInfo,
  Project,
  Session,
  TranscriptItem,
} from '../protocol.js';
import type { Hub } from '../hub.js';

/**
 * Whether the user is at this computer. Implemented by the core (away.ts) from the bridge's
 * `awayMode` setting (`on`/`off`) or, for `auto`, from HID idle time / screen lock.
 */
export interface Presence {
  isAway(): boolean;
  /** Subscribe to changes; returns an unsubscribe function. */
  onChange(listener: (away: boolean) => void): () => void;
}

export interface StartOptions {
  cwd: string;
  prompt: string;
  model?: string;
  mode?: string;
  effort?: string;
  /** Turn on multi-agent orchestration from the first turn (AgentInfo.ultracode). */
  ultracode?: boolean;
}

export interface TranscriptPage {
  /** Oldest → newest. */
  items: TranscriptItem[];
  /** Opaque cursor for loading items older than `items[0]`; undefined when the beginning is reached. */
  cursor?: string;
}

/**
 * One adapter per agent kind. Adapters own all agent-specific logic and report state to the Hub:
 *   hub.upsertSession / removeSession          – session list
 *   hub.addItem / updateItem / appendDelta     – transcript (only matters for watched sessions,
 *                                                but calling it for unwatched ones is harmless)
 *   hub.requestApproval(...) → Promise         – blocks until the phone decides / timeout / cancel
 *   hub.notice(...)                            – human-facing pushes (turn finished, error, …)
 *
 * All methods taking `nativeId` receive the agent-native id (Claude session UUID, Codex thread id),
 * never the `${agent}:` prefixed Session.id. Methods throw `BatonError` for expected failures
 * (`not_found`, `not_controllable`, `unsupported`, `agent_unavailable`, `conflict`).
 */
export interface AgentAdapter {
  readonly agent: Agent;

  /** Detect the agent, publish existing sessions to the hub, start watchers. Must not throw. */
  init(hub: Hub): Promise<void>;

  /** Availability, version, models and modes. Cheap; called on every hello. */
  info(): AgentInfo;

  /** Newest `limit` items of the transcript (returned oldest → newest). */
  loadTranscript(nativeId: string, limit: number): Promise<TranscriptPage>;

  /** Items older than `cursor`. */
  loadHistory(nativeId: string, cursor: string, limit: number): Promise<TranscriptPage>;

  /** First phone subscribed to this session: start live tailing if the adapter needs to. */
  watch(nativeId: string): void;

  /** Last phone unsubscribed. */
  unwatch(nativeId: string): void;

  /** Start a new managed session and run `opts.prompt` as its first turn. */
  start(opts: StartOptions): Promise<Session>;

  /** Send a user message. While a turn is running, steer or queue it. */
  send(nativeId: string, text: string): Promise<void>;

  interrupt(nativeId: string): Promise<void>;

  /** Resume an observed/history session as managed. May return a session with a different id (fork). */
  takeover(nativeId: string): Promise<Session>;

  setMode(nativeId: string, mode: string): Promise<void>;

  setModel(nativeId: string, model: string): Promise<void>;

  /** Stop the managed process; the session becomes `history`. */
  stop(nativeId: string): Promise<void>;

  rename(nativeId: string, title: string): Promise<void>;

  /** Change reasoning effort for the next turns (capabilities.setEffort). Absent = unsupported. */
  setEffort?(nativeId: string, effort: string): Promise<void>;

  /** Multi-agent orchestration on/off for the next turns (capabilities.ultracode). Absent = unsupported. */
  setUltracode?(nativeId: string, enabled: boolean): Promise<void>;

  /** Recent project directories known to this agent. */
  projects(): Promise<Project[]>;

  dispose(): Promise<void>;
}
