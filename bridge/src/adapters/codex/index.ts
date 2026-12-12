/**
 * Codex adapter (docs/research/codex-protocol.md §9): drives `codex app-server` over JSON-RPC.
 *
 *   - Discovery: `thread/list` (all sources and providers, state DB, newest first) + writer-lock
 *     probing → managed (subscribed on our server) / observed (another process holds the writer
 *     lock; read-only via its rollout file) / history (nobody holds it; takeover resumes it).
 *   - Managed threads: start/resume/fork, turn/start, turn/steer, turn/interrupt, settings, names,
 *     live notifications → hub items, approvals (server requests) → phone.
 *   - Shared "terminal control" mode: a `codex app-server --listen unix://` on Codex's default
 *     control socket, so terminal sessions attach to it and become managed.
 *
 * Module map: rpc/transport (JSON-RPC), server (process lifecycle), items/rollout (mapping),
 * transcript (paging), approvals, locks, watchers, modes, sessions, owned, deltas.
 */
import { randomUUID } from 'node:crypto';
import path from 'node:path';
import { log } from '../../log.js';
import { batonPaths, resolveBatonHome } from '../../paths.js';
import {
  BatonError,
  LIMITS,
  type AgentInfo,
  type Control,
  type Origin,
  type Project,
  type Session,
  type SessionProgress,
  type SessionStatus,
  type TodoEntry,
  type TranscriptItem,
  type Usage,
} from '../../protocol.js';
import type { Hub } from '../../hub.js';
import { BRIDGE_VERSION } from '../../version.js';
import type { AgentAdapter, Presence, StartOptions, TranscriptPage } from '../types.js';
import { ApprovalBroker, type ApprovalHost } from './approvals.js';
import { codexChildEnv, loginShellPath, logVersionSkew, readCodexVersion, resolveCodexBinary, resolveCodexHome } from './binary.js';
import { DeltaBuffer } from './deltas.js';
import { CODEX_BINDINGS_VERSION, type ModelListParams, type RequestId, type ThreadSourceKind, type ThreadStartParams, type TurnStartParams } from './generated/app-server.js';
import { activityOf, mapThreadItem, planTodos, progressOf, transcriptId } from './items.js';
import { LockMonitor, SystemLockProbe, type LockProbe, type LockSnapshot } from './locks.js';
import {
  EFFORT_ULTRA,
  MODE_PLAN,
  collaborationMode,
  effortsFor,
  isKnownMode,
  modeOptions,
  parseConfig,
  parseModels,
  planSupportedFrom,
  policyOverrides,
  sortEfforts,
  startPolicy,
  supportsUltra,
  type CodexDefaults,
  type ModelCatalog,
} from './modes.js';
import { Roster, isSpawnedAgentSource, totalTokens, type AgentHint } from './orchestration.js';
import { OwnedThreads } from './owned.js';
import {
  RolloutTailer,
  findLiveRollout,
  modeFromPolicy,
  readRolloutMeta,
  readRolloutTail,
  type RolloutEvent,
  type RolloutState,
} from './rollout.js';
import { ERR_METHOD_NOT_FOUND, RpcClosedError, RpcError, RpcTimeoutError } from './rpc.js';
import { CodexServer, ServerNotReadyError, type CodexServerHooks, type ServerKind } from './server.js';
import {
  capabilitiesFor,
  isSubAgentThread,
  originFor,
  parseThread,
  projectName,
  resumeCommand,
  statusFromThreadStatus,
  threadTitle,
  type ThreadInfo,
} from './sessions.js';
import { loadTranscriptPage, pageFromAllTurns } from './transcript.js';
import { arr, errorMessage, isRecord, KeyedMutex, num, oneLine, secondsToMs, sleep, str, text } from './util.js';
import { CodexWatchers } from './watchers.js';

export interface CodexAdapterOptions {
  /** Away/present signal (e.g. for notices); approvals of managed threads always go to the phone. */
  presence: Presence;
  /** Defaults to ~/.codex (or $CODEX_HOME). */
  codexHome?: string;
  /** Path of the `codex` CLI; resolved automatically when omitted. */
  codexBinary?: string;

  // ---- Optional tuning, mainly for tests ------------------------------------------------------
  /** Where Baton keeps its own files (pidfile, owned-thread list). Defaults to $BATON_HOME / ~/.baton. */
  batonHome?: string;
  /** Writer-lock holder detection (default: lsof, /proc/locks). */
  lockProbe?: LockProbe;
  /** Extra environment for codex children. */
  childEnv?: Record<string, string>;
  /** PATH for codex children instead of the login shell's PATH. */
  pathOverride?: string;
  /** Backoff between app-server restarts (default 1, 2, 5, 10, 30 s). */
  reconnectDelaysMs?: number[];
  /** thread/list poll interval (default 15 s). */
  pollIntervalMs?: number;
  /** Shared mode: thread/loaded/list poll interval (default 3 s). */
  loadedPollMs?: number;
  /** Default JSON-RPC request timeout (default 30 s). */
  requestTimeoutMs?: number;
  /** Delay before starting the private server, so an immediate setSharedServer(true) avoids it (default 200 ms). */
  startDelayMs?: number;
  /** How long init() waits for detection before returning (default 3 s). */
  initWaitMs?: number;
  /** Disable filesystem watchers (tests). */
  watchFs?: boolean;
  /** Shared mode: how long a freshly spawned shared server may take to listen (default 15 s). */
  sharedStartTimeoutMs?: number;
}

interface ThreadState {
  id: string;
  sid: string;
  info: ThreadInfo;
  control: Control;
  origin: Origin;
  originChecked: boolean;
  status: SessionStatus;
  waitingFor?: string;
  hidden: boolean;
  /** Sub-agent threads: the parent thread (approvals are shown on the parent's session). */
  parentId?: string;
  published: boolean;
  // managed
  server?: CodexServer;
  subscribed: boolean;
  resubscribing: boolean;
  activeTurnId?: string;
  turnStartedAt?: number;
  model?: string;
  effort?: string;
  /** Last effort other than "ultra": what switching ultracode off goes back to. */
  baseEffort?: string;
  mode?: string;
  usage?: Usage;
  progress?: SessionProgress;
  todos?: TodoEntry[];
  lastActivity?: string;
  lastAgentMessage?: string;
  queue: string[];
  /** Settings to apply with the next turn/start (servers without thread/settings/update). */
  pendingOverrides?: Partial<TurnStartParams>;
  rawItems: Map<string, Record<string, unknown>>;
  /** Transcript ids already sent with item.added (live). */
  emitted: Set<string>;
  /** Item ids awaiting an approval. */
  pendingItems: Set<string>;
  /** itemId → turnId, for re-mapping items outside their notification. */
  itemTurns: Map<string, string | undefined>;
  /** itemId → first-seen timestamp (keeps TranscriptItem.ts stable across updates). */
  itemTs: Map<string, number>;
  reasoningPart: Map<string, number>;
  turnDiff?: string;
  /** Sub-agents of the latest turns (multi-agent runs), by turn id ('' = unknown turn). */
  rosters: Map<string, Roster>;
  /** Coalesces orchestration card updates. */
  rosterTimer?: NodeJS.Timeout;
  // observed
  holderPid?: number;
  tailer?: RolloutTailer;
  rolloutPath?: string;
  tailTimer?: NodeJS.Timeout;
  lastTailAt: number;
  notifiedTurn?: string;
  watched: boolean;
  /** Shared mode: unsubscribed by the user at this time; not re-attached until the thread changes. */
  releasedAt?: number;
}

const LIST_SOURCE_KINDS: ThreadSourceKind[] = ['cli', 'vscode', 'exec', 'appServer', 'unknown'];
const OPT_OUT_NOTIFICATIONS = [
  'remoteControl/status/changed',
  'item/reasoning/textDelta',
  'rawResponseItem/completed',
  'rawResponse/completed',
  'fs/changed',
  'app/list/updated',
  'skills/changed',
  'fuzzyFileSearch/sessionUpdated',
  'fuzzyFileSearch/sessionCompleted',
  'thread/realtime/started',
  'thread/realtime/itemAdded',
  'thread/realtime/transcript/delta',
  'thread/realtime/transcript/done',
  'thread/realtime/outputAudio/delta',
  'thread/realtime/sdp',
  'thread/realtime/error',
  'thread/realtime/closed',
  'command/exec/outputDelta',
  'process/outputDelta',
  'process/exited',
  'windows/worldWritableWarning',
  'windowsSandbox/setupCompleted',
  'account/updated',
  'account/login/completed',
  'account/rateLimits/updated',
  'mcpServer/startupStatus/updated',
  'externalAgentConfig/import/progress',
  'externalAgentConfig/import/completed',
  'item/commandExecution/terminalInteraction',
  'turn/moderationMetadata',
  'model/safetyBuffering/updated',
  'model/verification',
];
const OPEN_TIMEOUT_MS = 120_000;
const TURN_START_TIMEOUT_MS = 60_000;
const MAX_RAW_ITEMS = 400;
/** Rosters kept per thread (sub-agents can outlive the turn that spawned them). */
const MAX_ROSTERS = 3;
/** Orchestration card updates from sub-agent activity are batched this long (longer for big runs). */
const ROSTER_FLUSH_MS = 250;
const ROSTER_FLUSH_BIG_MS = 1000;
const BIG_ROSTER = 20;
const MODEL_LIST_PAGES = 5;
const AGENT_LOOKUP_TRIES = 3;
const SOCKET_PATH_MAX = process.platform === 'darwin' ? 103 : 107;
const NO_HOLDER: LockSnapshot = { holders: new Map(), files: new Set(), reliable: true, at: 0 };

/** Expected failures → BatonError with a phone-friendly message. */
function toBatonError(e: unknown, what: string): BatonError {
  if (e instanceof BatonError) return e;
  if (e instanceof ServerNotReadyError || e instanceof RpcClosedError) return new BatonError('agent_unavailable', e.message);
  if (e instanceof RpcTimeoutError) return new BatonError('timeout', e.message);
  if (e instanceof RpcError) {
    if (/not found|no rollout|unknown thread|does not exist/i.test(e.message)) return new BatonError('not_found', `${what}: ${e.message}`);
    if (/already has an active writer/i.test(e.message)) return new BatonError('conflict', `${what}: the thread is open in another Codex process`);
    if (e.code === ERR_METHOD_NOT_FOUND || /unknown variant|method not found/i.test(e.message)) {
      return new BatonError('unsupported', `${what}: not supported by this Codex version`);
    }
    return new BatonError('internal', `${what}: ${e.message}`);
  }
  return new BatonError('internal', `${what}: ${errorMessage(e)}`);
}

function isUnsupported(e: unknown): boolean {
  return e instanceof RpcError && (e.code === ERR_METHOD_NOT_FOUND || /unknown variant|method not found|unknown method/i.test(e.message));
}

function noUltra(model: string | undefined): BatonError {
  return new BatonError('unsupported', `${model ? `Codex model ${model}` : 'This Codex version'} has no multi-agent ("ultra") effort`);
}

export class CodexAdapter implements AgentAdapter {
  readonly agent = 'codex' as const;

  private hub: Hub | undefined;
  private readonly codexHome: string;
  private readonly batonHome: string;
  private readonly owned: OwnedThreads;
  private readonly locks: LockMonitor;
  private readonly mutex = new KeyedMutex();
  private broker: ApprovalBroker | undefined;
  private deltas: DeltaBuffer | undefined;
  private watchers: CodexWatchers | undefined;

  private binary: string | undefined;
  private version: string | undefined;
  private env: NodeJS.ProcessEnv | undefined;
  private unavailable: string | undefined = 'Detecting Codex…';
  private everConnected = false;
  private catalogFrom: CodexServer | undefined;
  private defaults: CodexDefaults = { workspaceWrite: { writableRoots: [], networkAccess: false, excludeTmpdirEnvVar: false, excludeSlashTmp: false } };
  private catalog: ModelCatalog = { models: [], efforts: [], byId: new Map() };
  private planSupported = false;

  private privateServer: CodexServer | undefined;
  private sharedServer: CodexServer | undefined;
  private readonly retiring = new Set<CodexServer>();
  private wantShared = false;
  private sharedDecided = false;
  private sharedNoticeShown = false;

  private readonly threads = new Map<string, ThreadState>();
  /**
   * Spawned sub-agent thread → parent thread, from the parent's collab items. Codex sends a
   * sub-agent's notifications to its parent's subscribers without a `thread/started` (seen with
   * 0.146), so they arrive for threads Baton has not listed yet.
   */
  private readonly agentParents = new Map<string, string>();
  /** thread/read lookups of sub-agent threads (a few tries each: a just-spawned one may not be readable yet). */
  private readonly agentLookups = new Map<string, { tries: number; busy: boolean }>();
  private readonly subscribing = new Set<string>();
  private discoveryPages = 3;
  private refreshing: Promise<void> | undefined;
  private refreshAgain = false;
  private disposed = false;

  private pollTimer: NodeJS.Timeout | undefined;
  private loadedTimer: NodeJS.Timeout | undefined;
  private startTimer: NodeJS.Timeout | undefined;
  private binaryRetryTimer: NodeJS.Timeout | undefined;
  private refreshSoonTimer: NodeJS.Timeout | undefined;
  private recyclePending = false;
  private bootPromise: Promise<void> | undefined;

  constructor(private readonly opts: CodexAdapterOptions) {
    this.codexHome = resolveCodexHome(opts.codexHome);
    this.batonHome = opts.batonHome ?? resolveBatonHome();
    this.owned = new OwnedThreads(path.join(this.batonHome, 'codex-threads.json'));
    this.locks = new LockMonitor(opts.lockProbe ?? new SystemLockProbe(), path.join(this.codexHome, 'thread-writer-locks'));
  }

  // =========================================================================================
  // AgentAdapter
  // =========================================================================================

  async init(hub: Hub): Promise<void> {
    this.hub = hub;
    this.deltas = new DeltaBuffer(hub);
    this.broker = new ApprovalBroker(this.approvalHost());
    if (this.opts.watchFs !== false) {
      this.watchers = new CodexWatchers(this.codexHome, {
        onLockChange: () => void this.recomputeControl(true).catch((e: unknown) => log.debug('codex: control refresh failed', e)),
        onRolloutChange: (id) => this.onRolloutChange(id),
      });
    }
    this.bootPromise = this.bootstrap().catch((e: unknown) => {
      this.unavailable = `Codex detection failed: ${errorMessage(e)}`;
      log.warn(`codex: ${this.unavailable}`);
    });
    const wait = this.opts.initWaitMs ?? 3000;
    await Promise.race([
      this.bootPromise,
      new Promise<void>((r) => {
        const t = setTimeout(r, wait);
        t.unref?.();
      }),
    ]);
  }

  info(): AgentInfo {
    const base: AgentInfo = { available: false, models: [], modes: [] };
    if (this.version) base.version = this.version;
    if (this.unavailable || !this.binary) {
      base.error = this.unavailable ?? 'Codex CLI not found';
      return base;
    }
    const info: AgentInfo = {
      ...base,
      available: true,
      models: this.catalog.models.map((m) => ({ ...m })),
      modes: modeOptions(this.defaults, this.planSupported),
    };
    if (this.catalog.efforts.length) info.efforts = [...this.catalog.efforts];
    if (this.catalog.defaultEffort) info.defaultEffort = this.catalog.defaultEffort;
    // Codex's multi-agent mode is the "ultra" effort (see modes.ts EFFORT_ULTRA).
    if (this.catalog.efforts.includes(EFFORT_ULTRA)) info.ultracode = true;
    return info;
  }

  async loadTranscript(nativeId: string, limit: number): Promise<TranscriptPage> {
    return this.page(nativeId, limit, undefined);
  }

  async loadHistory(nativeId: string, cursor: string, limit: number): Promise<TranscriptPage> {
    return this.page(nativeId, limit, cursor);
  }

  watch(nativeId: string): void {
    const t = this.threads.get(nativeId);
    if (!t) return;
    t.watched = true;
    if (t.control === 'observed') void this.startTailer(t);
  }

  unwatch(nativeId: string): void {
    const t = this.threads.get(nativeId);
    if (!t) return;
    t.watched = false;
    this.stopTailer(t);
  }

  async start(opts: StartOptions): Promise<Session> {
    const prompt = opts.prompt ?? '';
    if (!prompt.trim()) throw new BatonError('bad_request', 'The first message is empty');
    if (opts.mode && !isKnownMode(opts.mode, this.planSupported)) throw new BatonError('bad_request', `Unknown Codex mode: ${opts.mode}`);
    const requested = opts.effort?.trim() || undefined;
    const model = opts.model ?? this.catalog.defaultModel ?? this.defaults.model;
    if (requested) this.checkEffort(requested, model);
    if ((opts.ultracode === true || requested === EFFORT_ULTRA) && !supportsUltra(this.catalog, model)) throw noUltra(model);
    // Ultracode = the "ultra" effort; the effort asked for alongside it is what switching it off restores.
    const effort = opts.ultracode === true ? EFFORT_ULTRA : requested;
    const server = await this.workServer();
    const policy = startPolicy(opts.mode);
    // "paginated" history (what the Codex CLI and desktop app use) persists every item, so the
    // transcript keeps commands and edits when it is reloaded later; app-server threads default to
    // "legacy", whose history holds only the messages.
    const params: ThreadStartParams = { cwd: opts.cwd, historyMode: 'paginated' };
    if (opts.model) params.model = opts.model;
    if (policy) Object.assign(params, policy);
    if (effort) params.config = { model_reasoning_effort: effort };
    let res: unknown;
    try {
      try {
        res = await server.request('thread/start', params, { timeoutMs: OPEN_TIMEOUT_MS });
      } catch (e) {
        // A server without the field: start a legacy thread rather than fail.
        if (!(e instanceof RpcError) || !/historyMode|history_mode|unknown field/i.test(e.message)) throw e;
        delete params.historyMode;
        res = await server.request('thread/start', params, { timeoutMs: OPEN_TIMEOUT_MS });
      }
    } catch (e) {
      throw toBatonError(e, 'Could not start a Codex session');
    }
    const info = isRecord(res) ? parseThread(res.thread) : undefined;
    if (!info) throw new BatonError('internal', 'Codex returned no thread');
    this.owned.add(info.id);
    if (!info.preview) info.preview = prompt;
    if (!info.cwd) info.cwd = opts.cwd;
    const t = this.ingest(info);
    t.origin = 'baton';
    t.originChecked = true;
    t.server = server;
    t.subscribed = true;
    t.releasedAt = undefined;
    this.applyOpen(t, res);
    if (opts.mode === MODE_PLAN) t.mode = MODE_PLAN;
    if (requested && requested !== EFFORT_ULTRA) t.baseEffort = requested;
    if (effort) {
      this.noteEffort(t, effort);
      // Also on the first turn/start: `effort` there is the documented switch (config is the thread default).
      t.pendingOverrides = { ...t.pendingOverrides, effort };
    }
    this.setControl(t, 'managed', undefined, true);
    try {
      await this.mutex.run(t.id, () => this.startTurn(t, prompt, { plan: opts.mode === MODE_PLAN }));
    } catch (e) {
      const err = toBatonError(e, 'Codex did not accept the first message');
      this.addItem(t, { id: `start-error-${Date.now()}`, kind: 'error', ts: Date.now(), text: err.message });
      t.status = 'error';
      this.publish(t);
    }
    return this.sessionOf(t);
  }

  async send(nativeId: string, message: string): Promise<void> {
    if (!message.trim()) throw new BatonError('bad_request', 'The message is empty');
    const t = this.requireManaged(nativeId);
    await this.mutex.run(t.id, () => this.sendLocked(t, message));
  }

  async interrupt(nativeId: string): Promise<void> {
    const t = this.requireManaged(nativeId);
    const server = await this.liveServerOf(t);
    t.queue = [];
    const turnId = t.activeTurnId ?? (await this.findActiveTurn(server, t.id));
    if (!turnId) return;
    try {
      await server.request('turn/interrupt', { threadId: t.id, turnId }, { timeoutMs: 15_000 });
    } catch (e) {
      // The reply waits for the abort; a slow abort still completes (turn/completed follows).
      if (e instanceof RpcTimeoutError) return;
      if (e instanceof RpcError && /no active turn|not found|already/i.test(e.message)) return;
      throw toBatonError(e, 'Could not interrupt Codex');
    }
  }

  async takeover(nativeId: string): Promise<Session> {
    let t = this.threads.get(nativeId);
    if (!t) {
      await this.refreshThreads(1).catch(() => undefined);
      t = this.threads.get(nativeId);
    }
    if (!t) throw new BatonError('not_found', 'Unknown Codex session');
    if (t.control === 'managed' && t.server && !t.server.isDead) return this.sessionOf(t);
    const server = await this.workServer();
    if (server.kind === 'shared' && (await this.isLoadedOn(server, t.id))) {
      await this.subscribeShared(server, t.id);
      if (t.control === 'managed') return this.sessionOf(t);
    }
    const snap = await this.locks.get(true);
    const ours = this.ourPids();
    const foreign = (snap.holders.get(t.id) ?? []).some((h) => !ours.has(h.pid));
    if (!foreign) {
      try {
        await this.resumeOn(server, t);
        t.releasedAt = undefined;
        this.setControl(t, 'managed', undefined, true);
        return this.sessionOf(t);
      } catch (e) {
        if (!(e instanceof RpcError && /active writer/i.test(e.message))) throw toBatonError(e, 'Could not resume the Codex session');
      }
    }
    return this.fork(server, t);
  }

  async setMode(nativeId: string, mode: string): Promise<void> {
    const t = this.requireManaged(nativeId);
    if (!isKnownMode(mode, this.planSupported)) {
      throw new BatonError(mode === MODE_PLAN ? 'unsupported' : 'bad_request', `Unknown Codex mode: ${mode}`);
    }
    const server = await this.liveServerOf(t);
    const update: Record<string, unknown> = {};
    if (mode === MODE_PLAN) {
      update.collaborationMode = collaborationMode('plan', this.modelFor(t), t.effort);
    } else {
      const ov = policyOverrides(mode, this.defaults);
      if (!ov) throw new BatonError('bad_request', `Unknown Codex mode: ${mode}`);
      Object.assign(update, ov);
      if (t.mode === MODE_PLAN) update.collaborationMode = collaborationMode('default', this.modelFor(t), t.effort);
    }
    await this.applySettings(server, t, update);
    t.mode = mode;
    this.publish(t);
  }

  async setModel(nativeId: string, model: string): Promise<void> {
    if (!model.trim()) throw new BatonError('bad_request', 'No model given');
    const t = this.requireManaged(nativeId);
    await this.applySettings(await this.liveServerOf(t), t, { model });
    t.model = model;
    this.publish(t);
  }

  /**
   * Reasoning effort for the next turns: `thread/settings/update {effort}` while idle; during a
   * turn it rides on the next `turn/start` (or is applied when the turn ends).
   */
  async setEffort(nativeId: string, effort: string): Promise<void> {
    const e = typeof effort === 'string' ? effort.trim() : '';
    if (!e) throw new BatonError('bad_request', 'No effort given');
    const t = this.requireManaged(nativeId);
    const model = this.modelOf(t);
    this.checkEffort(e, model);
    if (e === EFFORT_ULTRA && !supportsUltra(this.catalog, model)) throw noUltra(model);
    await this.mutex.run(t.id, () => this.applyEffort(t, e));
  }

  /** Multi-agent mode on/off: for Codex 0.146 this is the "ultra" effort (modes.ts EFFORT_ULTRA). */
  async setUltracode(nativeId: string, enabled: boolean): Promise<void> {
    const t = this.requireManaged(nativeId);
    if (enabled) {
      const model = this.modelOf(t);
      if (!supportsUltra(this.catalog, model)) throw noUltra(model);
      if (this.effortOf(t) === EFFORT_ULTRA) return;
      await this.mutex.run(t.id, () => this.applyEffort(t, EFFORT_ULTRA));
      return;
    }
    if (this.effortOf(t) !== EFFORT_ULTRA) return;
    await this.mutex.run(t.id, () => this.applyEffort(t, this.effortWithoutUltra(t)));
  }

  async stop(nativeId: string): Promise<void> {
    const t = this.requireManaged(nativeId);
    const server = this.serverOf(t);
    t.queue = [];
    if (t.activeTurnId) {
      await Promise.race([
        this.interrupt(nativeId).catch(() => undefined),
        new Promise<void>((r) => {
          const timer = setTimeout(r, 10_000);
          timer.unref?.();
        }),
      ]);
    }
    this.broker?.threadTurnEnded(t.id);
    this.hub?.cancelApprovalsForSession(t.sid, 'local');
    try {
      await server.request('thread/unsubscribe', { threadId: t.id }, { timeoutMs: 15_000 });
    } catch (e) {
      log.debug('codex: unsubscribe failed', errorMessage(e));
    }
    // Hidden sub-agent threads of this one go with it.
    for (const c of this.threads.values()) {
      if (c.parentId === t.id && c.server === server) {
        c.server = undefined;
        c.subscribed = false;
      }
    }
    t.server = undefined;
    t.subscribed = false;
    t.activeTurnId = undefined;
    t.turnStartedAt = undefined;
    if (server.kind === 'shared') t.releasedAt = Date.now();
    this.setControl(t, 'history', undefined, true);
    if (server.kind === 'private') {
      this.recyclePending = true;
      void this.maybeRecycle();
    }
    await this.recomputeControl(true).catch(() => undefined);
  }

  async rename(nativeId: string, title: string): Promise<void> {
    const name = title.trim();
    if (!name) throw new BatonError('bad_request', 'The title is empty');
    const t = this.requireManaged(nativeId);
    try {
      await this.serverOf(t).request('thread/name/set', { threadId: t.id, name });
    } catch (e) {
      throw toBatonError(e, 'Could not rename the Codex session');
    }
    t.info.name = name;
    this.publish(t);
  }

  async projects(): Promise<Project[]> {
    if (this.threads.size === 0) await this.refreshThreads(1).catch(() => undefined);
    const byPath = new Map<string, Project>();
    for (const t of this.threads.values()) {
      if (t.hidden || !t.info.cwd) continue;
      const p = byPath.get(t.info.cwd);
      if (p) {
        p.sessionCount++;
        p.lastUsed = Math.max(p.lastUsed, t.info.updatedAt);
      } else {
        byPath.set(t.info.cwd, {
          path: t.info.cwd,
          name: projectName(t.info.cwd),
          lastUsed: t.info.updatedAt,
          agents: ['codex'],
          sessionCount: 1,
        });
      }
    }
    return [...byPath.values()].sort((a, b) => b.lastUsed - a.lastUsed);
  }

  /**
   * Switch "Codex terminal control" on/off at runtime. Called by the core once after init() with
   * the saved setting and again whenever it changes. On: run/attach to a shared `codex app-server
   * --listen unix://` on the default control socket (never take over a socket another live server
   * owns). Off: private stdio app-server only.
   */
  async setSharedServer(enabled: boolean): Promise<void> {
    const changed = !this.sharedDecided || this.wantShared !== enabled;
    this.sharedDecided = true;
    this.wantShared = enabled;
    if (!changed) return;
    if (enabled) this.sharedNoticeShown = false;
    if (this.startTimer) {
      clearTimeout(this.startTimer);
      this.startTimer = undefined;
    }
    if (!this.binary) {
      // Not detected yet: bootstrap() applies the wanted mode once it finishes.
      await this.bootPromise;
      if (!this.binary) return;
    }
    this.ensureServers();
    if (!enabled) await this.retireShared();
    else if (this.sharedServer) {
      await this.sharedServer.waitReady(this.opts.sharedStartTimeoutMs ?? 15_000).catch(() => undefined);
    }
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    for (const timer of [this.pollTimer, this.loadedTimer, this.startTimer, this.binaryRetryTimer, this.refreshSoonTimer]) {
      if (timer) clearInterval(timer);
    }
    this.pollTimer = this.loadedTimer = this.startTimer = this.binaryRetryTimer = this.refreshSoonTimer = undefined;
    this.watchers?.dispose();
    this.locks.dispose();
    for (const t of this.threads.values()) {
      this.stopTailer(t);
      if (t.tailTimer) clearTimeout(t.tailTimer);
      if (t.rosterTimer) clearTimeout(t.rosterTimer);
      t.tailTimer = undefined;
      t.rosterTimer = undefined;
    }
    this.broker?.dispose();
    this.deltas?.dispose();
    const servers = [this.privateServer, this.sharedServer, ...this.retiring].filter((s): s is CodexServer => !!s);
    this.privateServer = undefined;
    this.sharedServer = undefined;
    this.retiring.clear();
    await Promise.all(
      servers.map(async (s) => {
        let stopProcess = false;
        if (s.kind === 'shared' && s.owned && s.isReady) stopProcess = await this.nothingElseAttached(s).catch(() => false);
        // A running turn may finish: codex drains on one SIGTERM, and only a second one aborts it.
        const drainOnly = stopProcess && this.serverBusy(s);
        await s.dispose({ stopProcess, drainOnly }).catch((e: unknown) => log.debug('codex: dispose failed', e));
      }),
    );
  }

  // =========================================================================================
  // Detection and servers
  // =========================================================================================

  private async bootstrap(): Promise<void> {
    const pathValue = this.opts.pathOverride ?? (await loginShellPath());
    if (this.disposed) return;
    this.env = codexChildEnv({ pathValue, codexHome: this.codexHome, extra: this.opts.childEnv });
    const bin = await resolveCodexBinary(this.opts.codexBinary, pathValue);
    if (this.disposed) return;
    if (!bin) {
      this.unavailable = this.opts.codexBinary
        ? `Codex CLI not found at ${this.opts.codexBinary}`
        : 'Codex CLI not found on this computer (install @openai/codex)';
      log.info(`codex: ${this.unavailable}`);
      this.scheduleBinaryRetry();
      return;
    }
    const v = await readCodexVersion(bin, this.env);
    if (this.disposed) return;
    if (!v.version) {
      this.unavailable = v.error ?? 'Could not run the Codex CLI';
      log.warn(`codex: ${this.unavailable}`);
      this.scheduleBinaryRetry();
      return;
    }
    this.binary = bin;
    this.version = v.version;
    logVersionSkew(v.version, CODEX_BINDINGS_VERSION);
    log.info(`codex: found ${bin} (${v.version})`);
    this.unavailable = 'Starting Codex…';
    this.watchers?.refresh();
    if (!this.pollTimer) {
      this.pollTimer = setInterval(() => this.pollTick(), this.opts.pollIntervalMs ?? 15_000);
      this.pollTimer.unref?.();
    }
    if (this.sharedDecided) {
      this.ensureServers();
    } else if (!this.startTimer) {
      this.startTimer = setTimeout(() => {
        this.startTimer = undefined;
        this.ensureServers();
      }, this.opts.startDelayMs ?? 200);
      this.startTimer.unref?.();
    }
  }

  private scheduleBinaryRetry(): void {
    if (this.binaryRetryTimer || this.disposed) return;
    this.binaryRetryTimer = setTimeout(() => {
      this.binaryRetryTimer = undefined;
      if (this.disposed || this.binary) return;
      this.bootPromise = this.bootstrap().catch((e: unknown) => log.debug('codex: detection retry failed', e));
    }, 5 * 60_000);
    this.binaryRetryTimer.unref?.();
  }

  private sharedSocketPath(): string {
    return path.join(this.codexHome, 'app-server-control', 'app-server-control.sock');
  }

  private createServer(kind: ServerKind): CodexServer | undefined {
    if (!this.binary || !this.env) return undefined;
    const paths = batonPaths(this.batonHome);
    const hooks: CodexServerHooks = {
      ready: (s, reconnected) => this.onServerReady(s, reconnected),
      lost: (s, reason) => this.onServerLost(s, reason),
      notification: (s, method, params) => this.onNotification(s, method, params),
      request: (s, id, method, params) => this.onServerRequest(s, id, method, params),
      failed: (s, message, fatal) => this.onServerFailed(s, message, fatal),
    };
    return new CodexServer(
      {
        kind,
        binary: this.binary,
        env: this.env,
        clientVersion: BRIDGE_VERSION,
        optOutNotificationMethods: OPT_OUT_NOTIFICATIONS,
        reconnectDelaysMs: this.opts.reconnectDelaysMs ?? [1000, 2000, 5000, 10_000, 30_000],
        requestTimeoutMs: this.opts.requestTimeoutMs ?? 30_000,
        initializeTimeoutMs: Math.max(this.opts.requestTimeoutMs ?? 30_000, 20_000),
        socketPath: kind === 'shared' ? this.sharedSocketPath() : undefined,
        pidFile: kind === 'shared' ? path.join(paths.runDir, 'codex-app-server.pid') : undefined,
        logFile: kind === 'shared' ? path.join(paths.logsDir, 'codex-app-server.log') : undefined,
        sharedStartTimeoutMs: this.opts.sharedStartTimeoutMs,
      },
      hooks,
    );
  }

  /** Bring the set of servers in line with the wanted mode. Idempotent. */
  private ensureServers(): void {
    if (this.disposed || !this.binary) return;
    if (this.wantShared) {
      if (Buffer.byteLength(this.sharedSocketPath()) > SOCKET_PATH_MAX) {
        this.sharedUnavailable(`the Codex home path is too long for a control socket (${this.sharedSocketPath()})`);
      } else if (!this.sharedServer || this.sharedServer.isDead) {
        if (this.sharedServer) this.retireServer(this.sharedServer);
        this.sharedServer = this.createServer('shared');
        this.sharedServer?.start();
        this.startLoadedPoll();
      }
      if (this.sharedServer?.isReady) void this.retirePrivateIfIdle();
      else if (!this.privateServer && this.sharedServer?.lastError) this.startPrivate();
    } else {
      this.stopLoadedPoll();
      if (!this.privateServer || this.privateServer.isDead) this.startPrivate();
    }
  }

  private startPrivate(): void {
    if (this.privateServer && !this.privateServer.isDead) return;
    if (this.privateServer) this.retireServer(this.privateServer);
    this.privateServer = this.createServer('private');
    this.privateServer?.start();
  }

  private retireServer(s: CodexServer): void {
    s.retiring = true;
    this.retiring.add(s);
  }

  private sharedUnavailable(message: string): void {
    if (this.sharedNoticeShown) return;
    this.sharedNoticeShown = true;
    log.warn(`codex: terminal control unavailable: ${message}`);
    this.hub?.notice({ kind: 'error', level: 'warning', title: 'Codex terminal control is unavailable', body: message });
    if (!this.privateServer) this.startPrivate();
  }

  /** The server new work goes to. */
  private primary(): CodexServer | undefined {
    if (this.wantShared && this.sharedServer && this.sharedServer.isReady) return this.sharedServer;
    if (this.privateServer && !this.privateServer.isDead) return this.privateServer;
    if (this.wantShared && this.sharedServer && !this.sharedServer.isDead) return this.sharedServer;
    return undefined;
  }

  /** A ready server for reads (thread/list, turns). */
  private readServer(): CodexServer | undefined {
    const p = this.primary();
    if (p?.isReady) return p;
    for (const s of [this.privateServer, this.sharedServer, ...this.retiring]) if (s?.isReady) return s;
    return undefined;
  }

  private async workServer(timeoutMs = 20_000): Promise<CodexServer> {
    if (this.unavailable && !this.everConnected) throw new BatonError('agent_unavailable', this.unavailable);
    const s = this.primary();
    if (!s) throw new BatonError('agent_unavailable', this.unavailable ?? 'Codex is not running');
    try {
      await s.waitReady(timeoutMs);
      return s;
    } catch (e) {
      if (s.kind === 'shared' && this.privateServer?.isReady) return this.privateServer;
      throw toBatonError(e, 'Codex is not ready');
    }
  }

  private ourPids(): Set<number> {
    const pids = new Set<number>();
    for (const s of [this.privateServer, this.sharedServer, ...this.retiring]) if (s?.pid) pids.add(s.pid);
    return pids;
  }

  private onServerReady(server: CodexServer, reconnected: boolean): void {
    this.everConnected = true;
    void this.afterReady(server, reconnected).catch((e: unknown) => log.warn('codex: post-connect setup failed', errorMessage(e)));
  }

  private async afterReady(server: CodexServer, reconnected: boolean): Promise<void> {
    if (!this.catalogFrom || this.catalogFrom.isDead || server === this.primary()) await this.loadCatalog(server);
    // Report "available" once models and modes are known, so phones never see an empty catalog.
    if (!server.isDead && (server.kind === 'private' || !this.privateServer || this.primary() === server)) this.unavailable = undefined;
    // Re-subscribe threads that were subscribed on this connection before it dropped (§9.6).
    for (const t of this.threads.values()) if (t.hidden && t.server === server && !t.subscribed) t.server = undefined;
    const again = [...this.threads.values()].filter((t) => t.server === server && !t.subscribed && !t.hidden);
    for (const t of again) {
      try {
        await this.resumeOn(server, t);
      } catch (e) {
        log.info(`codex: could not resume a thread after reconnecting: ${errorMessage(e)}`);
        if (t.server === server) t.server = undefined;
        t.subscribed = false;
      }
    }
    if (server.kind === 'shared') {
      void this.pollLoaded();
      void this.retirePrivateIfIdle();
    }
    if (reconnected) this.discoveryPages = Math.max(this.discoveryPages, 1);
    await this.refreshThreads(this.discoveryPages);
    this.discoveryPages = 1;
  }

  private onServerLost(server: CodexServer, reason: string): void {
    this.broker?.serverLost(server);
    let affected = 0;
    for (const t of this.threads.values()) {
      if (t.server !== server) continue;
      t.subscribed = false;
      if (t.hidden) {
        t.server = undefined;
        continue;
      }
      affected++;
      if (t.activeTurnId && server.kind === 'private') {
        this.deltas?.flushSession(t.sid);
        this.addItem(t, {
          id: transcriptId(t.activeTurnId, 'lost'),
          kind: 'error',
          ts: Date.now(),
          turnId: t.activeTurnId,
          text: 'The Codex app-server stopped unexpectedly; this turn was lost.',
        });
        t.status = 'error';
      }
      t.activeTurnId = undefined;
      t.turnStartedAt = undefined;
      t.waitingFor = undefined;
      if (server.retiring || server.isDisposed || !server.autoReconnect) t.server = undefined;
      this.publish(t);
    }
    if (affected > 0 && server.kind === 'private' && !server.isDisposed) {
      this.hub?.notice({ kind: 'error', level: 'error', title: 'Codex app-server stopped', body: `${reason}; restarting it` });
    }
    void this.recomputeControl().catch(() => undefined);
    if (server.retiring) this.retiring.delete(server);
  }

  private onServerFailed(server: CodexServer, message: string, fatal: boolean): void {
    if (server.kind === 'private') {
      if (fatal || !this.everConnected) this.unavailable = message;
      if (fatal) {
        // The binary vanished: stop trying until it is found again (re-checked every 5 min).
        this.binary = undefined;
        this.scheduleBinaryRetry();
      }
    } else if (this.wantShared && server === this.sharedServer) {
      this.sharedUnavailable(message);
    }
  }

  /**
   * Every model/list page, hidden models included: the model config.toml names may be hidden from
   * the picker, and its efforts (e.g. "ultra") still matter. parseModels keeps hidden ones out of
   * the phone's model list.
   */
  private async listModels(server: CodexServer): Promise<unknown> {
    const data: unknown[] = [];
    let cursor: string | undefined;
    let includeHidden = true;
    for (let page = 0; page < MODEL_LIST_PAGES; page++) {
      const params: ModelListParams = {};
      if (includeHidden) params.includeHidden = true;
      if (cursor) params.cursor = cursor;
      let res: unknown;
      try {
        res = await server.request<unknown>('model/list', params);
      } catch (e) {
        if (!includeHidden || page > 0 || !(e instanceof RpcError) || !/includeHidden|unknown field/i.test(e.message)) throw e;
        includeHidden = false;
        page--;
        continue;
      }
      data.push(...(isRecord(res) ? arr(res.data) : []));
      cursor = isRecord(res) ? text(res.nextCursor) : undefined;
      if (!cursor) break;
    }
    return { data };
  }

  private async loadCatalog(server: CodexServer): Promise<void> {
    const [models, config, collab] = await Promise.allSettled([
      this.listModels(server),
      server.request('config/read', {}),
      server.request('collaborationMode/list', {}),
    ]);
    if (config.status === 'fulfilled') this.defaults = parseConfig(config.value);
    else log.debug('codex: config/read failed', errorMessage(config.reason));
    if (models.status === 'fulfilled') this.catalog = parseModels(models.value, this.defaults);
    else log.debug('codex: model/list failed', errorMessage(models.reason));
    this.planSupported = collab.status === 'fulfilled' && planSupportedFrom(collab.value);
    this.catalogFrom = server;
    // Effort / ultracode capabilities depend on the catalog (the hub skips unchanged sessions).
    for (const t of this.threads.values()) if (t.published) this.publish(t);
  }

  // =========================================================================================
  // Discovery and control levels
  // =========================================================================================

  private pollTick(): void {
    if (this.disposed) return;
    this.watchers?.refresh();
    this.ensureServers();
    void this.refreshThreads(1).catch((e: unknown) => log.debug('codex: thread poll failed', errorMessage(e)));
    if (!this.wantShared && this.sharedServer) void this.retireShared();
    if (this.wantShared) void this.retirePrivateIfIdle();
    void this.maybeRecycle();
  }

  private refreshSoon(): void {
    if (this.refreshSoonTimer || this.disposed) return;
    this.refreshSoonTimer = setTimeout(() => {
      this.refreshSoonTimer = undefined;
      void this.refreshThreads(1).catch(() => undefined);
    }, 1500);
    this.refreshSoonTimer.unref?.();
  }

  /** thread/list → ingest, then recompute control levels and publish. Coalesced. */
  private async refreshThreads(pages: number): Promise<void> {
    if (this.refreshing) {
      this.refreshAgain = true;
      return this.refreshing;
    }
    const run = async (): Promise<void> => {
      const server = this.readServer();
      if (!server) return;
      let cursor: string | null = null;
      let useStateDb = true;
      for (let page = 0; page < pages; page++) {
        const params: Record<string, unknown> = {
          limit: 100,
          sortKey: 'updated_at',
          sortDirection: 'desc',
          modelProviders: [],
          sourceKinds: LIST_SOURCE_KINDS,
          useStateDbOnly: useStateDb,
        };
        if (cursor) params.cursor = cursor;
        const res = await server.request<unknown>('thread/list', params);
        const data = isRecord(res) ? arr(res.data) : [];
        if (page === 0 && data.length === 0 && useStateDb) {
          // No state DB (older installs): scan the rollout files instead, once.
          useStateDb = false;
          page--;
          continue;
        }
        for (const raw of data) {
          const info = parseThread(raw);
          if (info) this.ingest(info);
        }
        cursor = isRecord(res) && typeof res.nextCursor === 'string' && res.nextCursor ? res.nextCursor : null;
        if (!cursor) break;
      }
      await this.recomputeControl();
      for (const t of this.threads.values()) if (!t.published) this.publish(t);
    };
    const p = run().finally(() => {
      this.refreshing = undefined;
    });
    this.refreshing = p;
    await p;
    if (this.refreshAgain) {
      this.refreshAgain = false;
      await this.refreshThreads(1);
    }
  }

  /** Create or update the state of a thread from list/open data. Does not publish. */
  private ingest(info: ThreadInfo): ThreadState {
    let t = this.threads.get(info.id);
    if (!t) {
      t = {
        id: info.id,
        sid: `codex:${info.id}`,
        info,
        control: 'history',
        origin: this.owned.has(info.id) ? 'baton' : originFor(info.source, { batonOwned: false }),
        originChecked: this.owned.has(info.id) || info.source !== 'vscode',
        status: 'ended',
        hidden: info.ephemeral || isSubAgentThread(info),
        parentId: info.parentThreadId,
        published: false,
        subscribed: false,
        resubscribing: false,
        queue: [],
        rawItems: new Map(),
        emitted: new Set(),
        pendingItems: new Set(),
        itemTurns: new Map(),
        itemTs: new Map(),
        reasoningPart: new Map(),
        rosters: new Map(),
        lastTailAt: 0,
        watched: this.hub?.isWatched(`codex:${info.id}`) ?? false,
      };
      this.threads.set(info.id, t);
      if (!t.originChecked) void this.resolveOrigin(t);
      return t;
    }
    const prev = t.info;
    t.info = {
      ...info,
      name: info.name ?? prev.name,
      preview: info.preview || prev.preview,
      cwd: info.cwd || prev.cwd,
      gitBranch: info.gitBranch ?? prev.gitBranch,
      updatedAt: Math.max(info.updatedAt, prev.updatedAt),
      path: info.path ?? prev.path,
    };
    if (info.parentThreadId) t.parentId = info.parentThreadId;
    if (isSubAgentThread(info)) t.hidden = true;
    if (t.control === 'observed' && info.updatedAt > prev.updatedAt) this.scheduleTailRead(t);
    if (t.published && (prev.name !== t.info.name || prev.updatedAt !== t.info.updatedAt || prev.preview !== t.info.preview)) this.publish(t);
    return t;
  }

  private async resolveOrigin(t: ThreadState): Promise<void> {
    t.originChecked = true;
    try {
      let file = t.info.path;
      if (file && file.endsWith('.jsonl')) {
        const live = await findLiveRollout(this.codexHome, t.id, file);
        file = live ?? `${file}.zst`;
      }
      if (!file) return;
      const meta = await readRolloutMeta(file);
      const origin = originFor(t.info.source, { batonOwned: this.owned.has(t.id), originator: meta?.originator });
      if (origin !== t.origin) {
        t.origin = origin;
        if (t.published) this.publish(t);
      }
    } catch (e) {
      log.debug('codex: origin lookup failed', errorMessage(e));
    }
  }

  private async recomputeControl(force = false): Promise<void> {
    if (this.disposed) return;
    const snap = this.threads.size ? await this.locks.get(force) : NO_HOLDER;
    const ours = this.ourPids();
    for (const t of this.threads.values()) {
      const next = this.controlFor(t, snap, ours);
      if (next.control !== t.control || next.holder !== t.holderPid) this.setControl(t, next.control, next.holder);
    }
  }

  private controlFor(t: ThreadState, snap: LockSnapshot, ours: Set<number>): { control: Control; holder?: number } {
    if (t.server && !t.server.isDead && (t.subscribed || t.resubscribing || !t.server.isReady)) return { control: 'managed' };
    const holders = snap.holders.get(t.id) ?? [];
    const foreign = holders.find((h) => !ours.has(h.pid));
    if (foreign) return { control: 'observed', holder: foreign.pid };
    if (!snap.reliable && snap.files.has(t.id) && holders.length === 0) return { control: 'observed' };
    return { control: 'history' };
  }

  private setControl(t: ThreadState, control: Control, holder: number | undefined, force = false): void {
    const prev = t.control;
    if (!force && prev === control && t.holderPid === holder) return;
    t.control = control;
    t.holderPid = holder;
    if (control === 'history') {
      this.stopTailer(t);
      t.status = 'ended';
      t.activeTurnId = undefined;
      t.turnStartedAt = undefined;
      t.waitingFor = undefined;
    } else if (control === 'observed') {
      if (prev !== 'observed') {
        t.status = 'idle';
        t.activeTurnId = undefined;
        t.turnStartedAt = undefined;
        t.waitingFor = undefined;
        void this.refreshObserved(t, true);
        if (t.watched) void this.startTailer(t);
      }
    } else {
      this.stopTailer(t);
      if (t.status === 'ended') t.status = 'idle';
    }
    if (t.published || control !== 'history') this.publish(t);
  }

  // =========================================================================================
  // Observed threads (rollout files)
  // =========================================================================================

  private onRolloutChange(threadId: string): void {
    const t = this.threads.get(threadId);
    if (!t) {
      this.refreshSoon();
      return;
    }
    if (t.tailer) {
      t.tailer.kick();
      return;
    }
    if (t.control === 'observed') this.scheduleTailRead(t);
    else if (t.control === 'history') void this.recomputeControl(true).catch(() => undefined);
  }

  /** Rate-limited one-shot status read of an observed thread (≤ 1 per 2 s, trailing). */
  private scheduleTailRead(t: ThreadState): void {
    if (t.tailer || t.tailTimer || this.disposed) return;
    const wait = Math.max(0, 2000 - (Date.now() - t.lastTailAt));
    t.tailTimer = setTimeout(() => {
      t.tailTimer = undefined;
      void this.refreshObserved(t, false);
    }, wait);
    t.tailTimer.unref?.();
  }

  private async refreshObserved(t: ThreadState, initial: boolean): Promise<void> {
    if (t.control !== 'observed' || t.tailer) return;
    t.lastTailAt = Date.now();
    try {
      const file = t.rolloutPath ?? (await findLiveRollout(this.codexHome, t.id, t.info.path));
      if (!file) return;
      t.rolloutPath = file;
      const st = await readRolloutTail(file);
      if (!st || t.control !== 'observed' || t.tailer) return;
      this.applyRolloutState(t, st, initial);
    } catch (e) {
      log.debug('codex: rollout status read failed', errorMessage(e));
    }
  }

  private applyRolloutState(t: ThreadState, st: RolloutState, initial: boolean): void {
    const prevStatus = t.status;
    t.status = st.activeTurnId ? 'running' : 'idle';
    t.activeTurnId = st.activeTurnId;
    t.turnStartedAt = st.activeTurnId ? st.turnStartedAt : undefined;
    if (st.model) t.model = st.model;
    if (st.mode) t.mode = st.mode;
    if (st.effort) this.noteEffort(t, st.effort);
    if (st.usage) t.usage = st.usage;
    t.progress = st.progress;
    if (st.lastActivity) t.lastActivity = st.lastActivity;
    if (st.lastEventAt) t.info.updatedAt = Math.max(t.info.updatedAt, st.lastEventAt);
    // A turn that already ended before we looked is not news; a running one still is.
    if (initial && !st.activeTurnId) t.notifiedTurn = st.lastTurnId;
    if (!initial && prevStatus === 'running' && t.status === 'idle' && st.lastTurnStatus === 'completed') {
      this.turnNotice(t, st.lastTurnId, st.lastAgentMessage);
    }
    this.publish(t);
  }

  /** A folder's project name in notices: the one phones list its sessions under (a fan-out checkout: its repository's). */
  private projectLabel(cwd: string): string {
    return this.hub?.projectNameOf(cwd) ?? projectName(cwd);
  }

  private turnNotice(t: ThreadState, turnId: string | undefined, lastMessage: string | undefined): void {
    if (turnId && t.notifiedTurn === turnId) return;
    t.notifiedTurn = turnId;
    this.hub?.notice({
      kind: 'turn_complete',
      level: 'success',
      title: `Codex finished · ${this.projectLabel(t.info.cwd)}`,
      ...(lastMessage ? { body: oneLine(lastMessage, 300) } : {}),
      sessionId: t.sid,
    });
  }

  private async startTailer(t: ThreadState): Promise<void> {
    if (t.tailer || t.control !== 'observed' || !t.watched) return;
    const file = t.rolloutPath ?? (await findLiveRollout(this.codexHome, t.id, t.info.path));
    if (!file || t.tailer || t.control !== 'observed' || !t.watched || this.disposed) return;
    t.rolloutPath = file;
    if (t.tailTimer) {
      clearTimeout(t.tailTimer);
      t.tailTimer = undefined;
    }
    t.emitted.clear();
    t.rosters.clear();
    const tailer: RolloutTailer = new RolloutTailer(file, (e) => this.onRolloutEvent(t, tailer, e));
    t.tailer = tailer;
    try {
      await tailer.start();
    } catch (e) {
      log.debug('codex: rollout tailer failed to start', errorMessage(e));
    }
    if (t.tailer !== tailer) {
      tailer.stop();
      return;
    }
    this.applyRolloutState(t, tailer.state, true);
  }

  private stopTailer(t: ThreadState): void {
    t.tailer?.stop();
    t.tailer = undefined;
  }

  private onRolloutEvent(t: ThreadState, tailer: RolloutTailer, e: RolloutEvent): void {
    if (t.tailer !== tailer || t.control !== 'observed') return;
    const cwd = t.info.cwd || undefined;
    switch (e.kind) {
      case 'item': {
        const roster = this.observeParentItem(t, e.item, e.turnId, e.ts);
        const item = mapThreadItem(e.item, { turnId: e.turnId, ts: e.ts, cwd, roster });
        if (!item) return;
        this.emitItem(t, item);
        if (roster?.changed) this.emitRoster(t, roster, text(e.item.id));
        const act = activityOf(item);
        if (act) t.lastActivity = act;
        if (item.kind === 'assistant' && item.text) t.lastAgentMessage = item.text;
        t.info.updatedAt = Math.max(t.info.updatedAt, e.ts);
        this.publish(t);
        return;
      }
      case 'turnStarted':
        t.status = 'running';
        t.activeTurnId = e.turnId;
        t.turnStartedAt = e.ts;
        t.progress = undefined;
        t.emitted.clear();
        this.publish(t);
        return;
      case 'turnEnded': {
        t.status = 'idle';
        t.activeTurnId = undefined;
        t.turnStartedAt = undefined;
        const roster = t.rosters.get(e.turnId);
        if (roster) {
          roster.finish(e.status, e.ts);
          this.emitRoster(t, roster);
        }
        if (e.status === 'interrupted') {
          this.emitItem(t, { id: transcriptId(e.turnId, 'interrupted'), kind: 'system', ts: e.ts, text: 'Interrupted', turnId: e.turnId });
        } else {
          this.turnNotice(t, e.turnId, e.lastAgentMessage ?? t.lastAgentMessage);
        }
        this.publish(t);
        return;
      }
      case 'usage':
        t.usage = e.usage;
        this.publish(t);
        return;
      case 'plan':
        t.todos = e.todos;
        t.progress = progressOf(e.todos);
        this.emitPlanItem(t, e.turnId, e.todos, e.ts);
        this.publish(t);
        return;
      case 'context':
        if (e.model) t.model = e.model;
        if (e.mode) t.mode = e.mode;
        if (e.effort) this.noteEffort(t, e.effort);
        this.publish(t);
        return;
    }
  }

  // =========================================================================================
  // Managed threads: notifications
  // =========================================================================================

  private onServerRequest(server: CodexServer, id: RequestId, method: string, params: unknown): void {
    if (!this.broker) {
      server.respondError(id, ERR_METHOD_NOT_FOUND, 'not ready');
      return;
    }
    this.broker.handle(server, id, method, params);
  }

  private onNotification(server: CodexServer, method: string, params: unknown): void {
    if (this.disposed) return;
    const p = isRecord(params) ? params : {};
    const threadId = text(p.threadId);
    switch (method) {
      case 'thread/started':
        this.onThreadStarted(server, p.thread);
        return;
      case 'thread/name/updated': {
        const t = threadId ? this.threads.get(threadId) : undefined;
        if (!t) return;
        t.info.name = text(p.threadName) ?? text(p.name);
        this.publish(t);
        return;
      }
      case 'thread/archived':
      case 'thread/deleted': {
        const t = threadId ? this.threads.get(threadId) : undefined;
        if (!t) return;
        this.stopTailer(t);
        this.threads.delete(t.id);
        if (t.published) this.hub?.removeSession(t.sid);
        return;
      }
      case 'thread/unarchived':
        this.refreshSoon();
        return;
      case 'serverRequest/resolved':
        this.broker?.resolved(server, p.requestId);
        return;
      default:
        break;
    }
    const t = threadId ? this.threads.get(threadId) : undefined;
    if (!t) {
      // A sub-agent of one of our threads that Baton has not met as a thread yet.
      if (threadId) this.onUnknownAgentNotification(server, threadId, method, p);
      return;
    }
    if (t.server !== server) return;
    if (t.hidden) {
      // Sub-agent threads: their approvals go to the parent session; spawned agents' progress feeds
      // the parent's orchestration cards.
      if (method === 'turn/completed') this.broker?.threadTurnEnded(t.id);
      this.onChildNotification(t, method, p);
      return;
    }
    switch (method) {
      case 'thread/status/changed':
        this.onThreadStatus(t, p.status);
        return;
      case 'thread/closed':
        t.subscribed = false;
        t.server = undefined;
        t.activeTurnId = undefined;
        void this.recomputeControl(true).catch(() => undefined);
        return;
      case 'thread/settings/updated': {
        const s = isRecord(p.threadSettings) ? p.threadSettings : p;
        const model = text(s.model);
        if (model) t.model = model;
        if (typeof s.effort === 'string' || s.effort === null) this.noteEffort(t, text(s.effort));
        const mode = modeFromPolicy(s.approvalPolicy, s.collaborationMode);
        if (mode) t.mode = mode;
        this.publish(t);
        return;
      }
      case 'thread/tokenUsage/updated':
        this.onTokenUsage(t, p.tokenUsage);
        return;
      case 'turn/started':
        this.onTurnStarted(t, p.turn);
        return;
      case 'turn/completed':
        this.onTurnCompleted(t, p.turn);
        return;
      case 'turn/plan/updated': {
        const todos = planTodos(p.plan);
        t.todos = todos;
        t.progress = progressOf(todos);
        this.emitPlanItem(t, text(p.turnId) ?? t.activeTurnId, todos, Date.now());
        this.publish(t);
        return;
      }
      case 'turn/diff/updated':
        t.turnDiff = str(p.diff);
        return;
      case 'item/started':
      case 'item/updated':
        this.onItem(t, p.item, text(p.turnId), num(p.startedAtMs) ?? Date.now(), false);
        return;
      case 'item/completed':
        this.onItem(t, p.item, text(p.turnId), num(p.completedAtMs) ?? Date.now(), true);
        return;
      case 'item/agentMessage/delta':
        this.onTextDelta(t, text(p.turnId), text(p.itemId), str(p.delta), 'assistant');
        return;
      case 'item/plan/delta':
        this.onTextDelta(t, text(p.turnId), text(p.itemId), str(p.delta), 'plan');
        return;
      case 'item/reasoning/summaryTextDelta':
        this.onReasoningDelta(t, text(p.turnId), text(p.itemId), str(p.delta), num(p.summaryIndex));
        return;
      case 'item/reasoning/summaryPartAdded':
        this.onReasoningDelta(t, text(p.turnId), text(p.itemId), '', num(p.summaryIndex));
        return;
      case 'item/commandExecution/outputDelta':
      case 'item/fileChange/outputDelta': {
        const itemId = text(p.itemId);
        const delta = str(p.delta);
        if (!itemId || !delta) return;
        const id = transcriptId(text(p.turnId), itemId);
        if (t.emitted.has(id)) this.deltas?.push(t.sid, id, 'output', delta);
        return;
      }
      case 'item/mcpToolCall/progress': {
        const itemId = text(p.itemId);
        const message = text(p.message);
        if (!itemId || !message) return;
        const id = transcriptId(text(p.turnId), itemId);
        if (t.emitted.has(id)) this.deltas?.push(t.sid, id, 'output', `${message}\n`);
        return;
      }
      case 'item/fileChange/patchUpdated': {
        const itemId = text(p.itemId);
        if (!itemId) return;
        const raw = t.rawItems.get(itemId);
        if (!raw) return;
        raw.changes = p.changes;
        this.onItem(t, raw, text(p.turnId), Date.now(), false);
        return;
      }
      case 'error': {
        if (p.willRetry === true) return;
        const err = isRecord(p.error) ? p.error : {};
        const turnId = text(p.turnId) ?? t.activeTurnId;
        this.emitItem(t, {
          id: transcriptId(turnId, 'error'),
          kind: 'error',
          ts: Date.now(),
          text: text(err.message) ?? 'Codex reported an error',
          ...(turnId ? { turnId } : {}),
        });
        return;
      }
      case 'warning':
      case 'guardianWarning': {
        const message = text(p.message);
        if (!message) return;
        const turnId = t.activeTurnId;
        this.emitItem(t, { id: `warning-${randomUUID()}`, kind: 'system', ts: Date.now(), text: message, ...(turnId ? { turnId } : {}) });
        return;
      }
      case 'model/rerouted': {
        const to = text(p.toModel);
        if (to) t.model = to;
        const turnId = text(p.turnId) ?? t.activeTurnId;
        this.emitItem(t, {
          id: `reroute-${randomUUID()}`,
          kind: 'system',
          ts: Date.now(),
          text: `Model switched from ${text(p.fromModel) ?? 'the requested model'} to ${to ?? 'another model'}`,
          ...(turnId ? { turnId } : {}),
        });
        this.publish(t);
        return;
      }
      default:
        return;
    }
  }

  private onThreadStarted(server: CodexServer, raw: unknown): void {
    const info = parseThread(raw);
    if (!info) return;
    const known = this.threads.get(info.id);
    const t = this.ingest(info);
    const parentId = info.parentThreadId ?? this.parentFromSource(info.source);
    if (parentId) {
      t.parentId = parentId;
      t.hidden = true;
      const parent = this.threads.get(parentId);
      // Spawned sub-agents of our threads: Codex subscribes their parent's clients to them.
      if (parent && parent.server === server) {
        t.server = server;
        t.subscribed = true;
        t.control = 'managed';
        // A delegated agent (not a review / compaction / guardian): one more agent on the parent's card.
        if (!parent.hidden && isSpawnedAgentSource(info.source)) {
          const r = this.rosterOf(parent, t.id) ?? this.rosterFor(parent, parent.activeTurnId);
          r.track(t.id, Date.now());
          r.hint(t.id, t.info.agent);
          if (r.changed) this.scheduleRosterFlush(parent);
        }
      }
      return;
    }
    if (!known && !t.hidden) {
      // Our own thread/start also announces the thread: give its response a moment to land.
      const timer = setTimeout(() => {
        if (this.disposed || t.server) return;
        if (server.kind === 'shared' && this.wantShared && server === this.sharedServer) void this.subscribeShared(server, t.id);
        else if (!t.published) void this.recomputeControl().then(() => this.publish(t)).catch(() => undefined);
      }, 300);
      timer.unref?.();
    }
  }

  // =========================================================================================
  // Multi-agent runs (orchestration cards; orchestration.ts)
  // =========================================================================================

  private rosterFor(t: ThreadState, turnId: string | undefined): Roster {
    const key = turnId ?? '';
    let r = t.rosters.get(key);
    if (!r) {
      r = new Roster(turnId);
      t.rosters.set(key, r);
      while (t.rosters.size > MAX_ROSTERS) {
        const oldest = t.rosters.keys().next().value;
        if (oldest === undefined) break;
        t.rosters.delete(oldest);
      }
    }
    return r;
  }

  /** The newest roster that knows this agent. */
  private rosterOf(t: ThreadState, agentId: string): Roster | undefined {
    let found: Roster | undefined;
    for (const r of t.rosters.values()) if (r.agents.has(agentId)) found = r;
    return found;
  }

  /** A parent item that spawns, waits for, messages or closes sub-agents → its turn's roster. */
  private observeParentItem(t: ThreadState, raw: Record<string, unknown>, turnId: string | undefined, ts: number): Roster | undefined {
    if (raw.type !== 'collabAgentToolCall' && raw.type !== 'subAgentActivity') return undefined;
    const r = this.rosterFor(t, turnId);
    r.observeItem(raw, ts);
    for (const id of r.agents.keys()) {
      const known = this.threads.get(id);
      r.hint(id, known?.info.agent);
      if (!known && t.control === 'managed' && t.server) {
        this.noteAgentParent(id, t.id);
        void this.learnAgent(t.server, t, id);
      }
    }
    return r;
  }

  private noteAgentParent(agentId: string, parentId: string): void {
    if (this.agentParents.get(agentId) === parentId) return;
    this.agentParents.set(agentId, parentId);
    while (this.agentParents.size > 2000) {
      const oldest = this.agentParents.keys().next().value;
      if (oldest === undefined) break;
      this.agentParents.delete(oldest);
    }
  }

  /** A notification for a thread Baton does not know: a sub-agent of one of our threads? */
  private onUnknownAgentNotification(server: CodexServer, agentId: string, method: string, p: Record<string, unknown>): void {
    const parentId = this.agentParents.get(agentId);
    const parent = parentId ? this.threads.get(parentId) : undefined;
    if (!parent || parent.hidden || parent.server !== server) return;
    this.onAgentProgress(parent, agentId, method, p);
    void this.learnAgent(server, parent, agentId);
  }

  /**
   * Meet a sub-agent thread (`thread/read`): its nickname / role label the cards, and its later
   * notifications (and approvals) take the hidden-thread path.
   */
  private async learnAgent(server: CodexServer, parent: ThreadState, agentId: string): Promise<void> {
    if (this.threads.has(agentId) || this.disposed) return;
    const look = this.agentLookups.get(agentId) ?? { tries: 0, busy: false };
    if (look.busy || look.tries >= AGENT_LOOKUP_TRIES) return;
    look.busy = true;
    look.tries++;
    this.agentLookups.set(agentId, look);
    while (this.agentLookups.size > 2000) {
      const oldest = this.agentLookups.keys().next().value;
      if (oldest === undefined || oldest === agentId) break;
      this.agentLookups.delete(oldest);
    }
    try {
      const res = await server.request<unknown>('thread/read', { threadId: agentId, includeTurns: false }, { timeoutMs: 10_000 });
      const info = isRecord(res) ? parseThread(res.thread) : undefined;
      if (!info || this.threads.has(agentId) || parent.server !== server) return;
      const t = this.ingest(info);
      t.hidden = true;
      t.parentId = parent.id;
      t.server = server;
      t.subscribed = true;
      t.control = 'managed';
      this.agentParents.delete(agentId);
      for (const r of parent.rosters.values()) r.hint(agentId, info.agent);
      this.scheduleRosterFlush(parent);
    } catch (e) {
      // Retried with its next notification.
      log.debug('codex: could not read a sub-agent thread', errorMessage(e));
    } finally {
      look.busy = false;
    }
  }

  /** Progress of a spawned agent's own thread (a hidden thread of ours). */
  private onChildNotification(child: ThreadState, method: string, p: Record<string, unknown>): void {
    const parent = child.parentId ? this.threads.get(child.parentId) : undefined;
    if (!parent || parent.hidden) return;
    this.onAgentProgress(parent, child.id, method, p);
  }

  /** A spawned agent's notification → every card of the parent that shows that agent. */
  private onAgentProgress(parent: ThreadState, agentId: string, method: string, p: Record<string, unknown>): void {
    const rosters = [...parent.rosters.values()].filter((r) => r.agents.has(agentId));
    if (!rosters.length) return;
    const now = Date.now();
    let apply: ((r: Roster) => void) | undefined;
    switch (method) {
      case 'turn/started':
        apply = (r) => r.childTurnStarted(agentId, now);
        break;
      case 'turn/completed': {
        const status = isRecord(p.turn) ? p.turn.status : undefined;
        apply = (r) => r.childTurnEnded(agentId, status, now);
        break;
      }
      case 'item/started':
      case 'item/completed': {
        const item = mapThreadItem(p.item, { ts: now });
        // What it is doing: a tool as it starts, its words once written.
        if (!item || (method === 'item/started' && item.kind !== 'tool')) return;
        const act = activityOf(item);
        if (!act) return;
        apply = (r) => r.childActivity(agentId, act, now);
        break;
      }
      case 'thread/tokenUsage/updated': {
        const tokens = totalTokens(p.tokenUsage);
        apply = (r) => r.childTokens(agentId, tokens, now);
        break;
      }
      case 'thread/status/changed': {
        const type = isRecord(p.status) ? p.status.type : undefined;
        if (type === 'active') apply = (r) => r.childTurnStarted(agentId, now);
        else if (type === 'systemError') apply = (r) => r.childFailed(agentId, now);
        break;
      }
      default:
        return;
    }
    if (!apply) return;
    for (const r of rosters) apply(r);
    this.scheduleRosterFlush(parent);
  }

  private scheduleRosterFlush(t: ThreadState): void {
    if (t.rosterTimer || this.disposed) return;
    // Big runs: fewer, larger cards (each carries up to 100 agents).
    const delay = [...t.rosters.values()].some((r) => r.size > BIG_ROSTER) ? ROSTER_FLUSH_BIG_MS : ROSTER_FLUSH_MS;
    t.rosterTimer = setTimeout(() => {
      t.rosterTimer = undefined;
      for (const r of t.rosters.values()) if (r.changed) this.emitRoster(t, r);
    }, delay);
    t.rosterTimer.unref?.();
  }

  /**
   * Send a roster's workflow card (item.added the first time) and re-render the spawn cards of the
   * agents that changed. `skipItemId`: a spawn item the caller has just sent itself.
   */
  private emitRoster(t: ThreadState, r: Roster, skipItemId?: string): void {
    const changed = r.takeDirty();
    const hub = this.hub;
    if (!hub || t.hidden || this.disposed) return;
    const card = r.workflowItem(r.startedAt ?? Date.now());
    if (card) {
      if (r.emitted) hub.updateItem(t.sid, card);
      else {
        r.emitted = true;
        hub.addItem(t.sid, card);
      }
    }
    const done = new Set<string>(skipItemId ? [skipItemId] : []);
    for (const id of changed) {
      const spawn = r.agents.get(id)?.spawn;
      if (!spawn || done.has(spawn.itemId)) continue;
      done.add(spawn.itemId);
      // Only cards sent live in the current turn (older ones are complete in reloaded history).
      if (!t.emitted.has(transcriptId(r.turnId, spawn.itemId))) continue;
      const item = mapThreadItem(spawn.raw, {
        turnId: r.turnId,
        ts: t.itemTs.get(spawn.itemId) ?? spawn.ts,
        streaming: spawn.raw.status === 'inProgress',
        cwd: t.info.cwd || undefined,
        roster: r,
      });
      if (item) this.emitItem(t, item);
    }
  }

  private parentFromSource(source: unknown): string | undefined {
    if (!isRecord(source) || !isRecord(source.subAgent)) return undefined;
    const spawn = source.subAgent.thread_spawn;
    return isRecord(spawn) ? text(spawn.parent_thread_id) : undefined;
  }

  private onThreadStatus(t: ThreadState, status: unknown): void {
    if (isRecord(status) && status.type === 'notLoaded') {
      t.subscribed = false;
      t.server = undefined;
      t.activeTurnId = undefined;
      void this.recomputeControl(true).catch(() => undefined);
      return;
    }
    const mapped = statusFromThreadStatus(status);
    if (!mapped) return;
    if (mapped.status === 'idle' && t.activeTurnId) return; // turn/completed decides
    t.status = mapped.status;
    t.waitingFor = mapped.waitingFor;
    this.publish(t);
  }

  private onTokenUsage(t: ThreadState, raw: unknown): void {
    if (!isRecord(raw)) return;
    const total = isRecord(raw.total) ? raw.total : undefined;
    const last = isRecord(raw.last) ? raw.last : undefined;
    const window = num(raw.modelContextWindow);
    const usage: Usage = { ...t.usage };
    if (total) {
      const input = num(total.inputTokens);
      const output = num(total.outputTokens);
      if (input !== undefined) usage.inputTokens = input;
      if (output !== undefined) usage.outputTokens = output;
    }
    const inContext = last ? num(last.totalTokens) : undefined;
    if (window && window > 0 && inContext !== undefined) usage.contextPercent = Math.min(100, Math.round((100 * inContext) / window));
    t.usage = usage;
    this.publish(t);
  }

  private onTurnStarted(t: ThreadState, turn: unknown): void {
    const turnId = isRecord(turn) ? text(turn.id) : undefined;
    if (!turnId) return;
    if (t.activeTurnId !== turnId) {
      t.rawItems.clear();
      t.emitted.clear();
      t.itemTurns.clear();
      t.itemTs.clear();
      t.reasoningPart.clear();
      t.turnDiff = undefined;
      t.todos = undefined;
      t.progress = undefined;
      t.lastAgentMessage = undefined;
    }
    t.activeTurnId = turnId;
    t.turnStartedAt = (isRecord(turn) ? secondsToMs(turn.startedAt) : undefined) ?? Date.now();
    t.status = 'running';
    t.waitingFor = undefined;
    t.info.updatedAt = Date.now();
    this.publish(t);
  }

  private onTurnCompleted(t: ThreadState, turn: unknown): void {
    if (!isRecord(turn)) return;
    const turnId = text(turn.id);
    this.deltas?.flushSession(t.sid);
    if (!turnId || !t.activeTurnId || t.activeTurnId === turnId) {
      t.activeTurnId = undefined;
      t.turnStartedAt = undefined;
    }
    this.broker?.threadTurnEnded(t.id);
    this.hub?.cancelApprovalsForSession(t.sid, 'local');
    t.waitingFor = undefined;
    t.info.updatedAt = Date.now();
    const roster = turnId ? t.rosters.get(turnId) : undefined;
    if (roster) {
      roster.finish(turn.status === 'failed' ? 'failed' : turn.status === 'interrupted' ? 'interrupted' : 'completed', Date.now());
      this.emitRoster(t, roster);
    }
    const project = this.projectLabel(t.info.cwd);
    if (turn.status === 'failed') {
      const message = isRecord(turn.error) ? (text(turn.error.message) ?? 'The turn failed') : 'The turn failed';
      this.emitItem(t, { id: transcriptId(turnId, 'error'), kind: 'error', ts: Date.now(), text: message, ...(turnId ? { turnId } : {}) });
      t.status = 'error';
      this.hub?.notice({ kind: 'error', level: 'error', title: `Codex hit an error · ${project}`, body: oneLine(message, 300), sessionId: t.sid });
    } else if (turn.status === 'interrupted') {
      this.emitItem(t, { id: transcriptId(turnId, 'interrupted'), kind: 'system', ts: Date.now(), text: 'Interrupted', ...(turnId ? { turnId } : {}) });
      t.status = 'idle';
    } else {
      t.status = 'idle';
      this.turnNotice(t, turnId, t.lastAgentMessage);
    }
    this.publish(t);
    // Effort (or plan effort) picked during the turn: the thread's setting from now on.
    if (t.pendingOverrides && !t.activeTurnId) {
      void this.mutex.run(t.id, () => this.flushPendingSettings(t)).catch((e: unknown) => log.debug('codex: pending settings', errorMessage(e)));
    }
    if (t.queue.length) {
      const queued = t.queue.join('\n\n');
      t.queue = [];
      void this.mutex
        .run(t.id, () => this.startTurn(t, queued))
        .catch((e: unknown) => {
          this.emitItem(t, { id: `queue-error-${Date.now()}`, kind: 'error', ts: Date.now(), text: `Could not send the queued message: ${errorMessage(e)}` });
        });
    }
    void this.maybeRecycle();
    if (this.wantShared) void this.retirePrivateIfIdle();
    else if (this.sharedServer) void this.retireShared();
  }

  private onItem(t: ThreadState, raw: unknown, turnId: string | undefined, ts: number, completed: boolean): void {
    if (!isRecord(raw)) return;
    const itemId = text(raw.id);
    if (!itemId) return;
    const effectiveTurn = turnId ?? t.itemTurns.get(itemId) ?? t.activeTurnId;
    if (!t.rawItems.has(itemId) && t.rawItems.size >= MAX_RAW_ITEMS) {
      const oldest = t.rawItems.keys().next().value;
      if (oldest !== undefined) t.rawItems.delete(oldest);
    }
    t.rawItems.set(itemId, raw);
    t.itemTurns.set(itemId, effectiveTurn);
    const firstTs = t.itemTs.get(itemId) ?? ts;
    t.itemTs.set(itemId, firstTs);
    const id = transcriptId(effectiveTurn, itemId);
    const roster = this.observeParentItem(t, raw, effectiveTurn, firstTs);
    const item = mapThreadItem(raw, { turnId: effectiveTurn, ts: firstTs, streaming: !completed, cwd: t.info.cwd || undefined, roster });
    if (!item) return;
    // Reasoning shows up once it has text.
    if (raw.type === 'reasoning' && !completed && !t.emitted.has(id) && !item.text) return;
    if (item.tool && t.pendingItems.has(itemId) && item.tool.status === 'running') item.tool.status = 'pending';
    if (completed) this.deltas?.finishItem(t.sid, id);
    this.emitItem(t, item);
    // The turn's agents card goes right after the item that brought its first agent.
    if (roster?.changed) this.emitRoster(t, roster, itemId);
    if (completed) {
      const act = activityOf(item);
      if (act) t.lastActivity = act;
      if (raw.type === 'agentMessage' && text(raw.text)) t.lastAgentMessage = String(raw.text);
      t.info.updatedAt = Math.max(t.info.updatedAt, ts);
      this.publish(t);
    }
  }

  private onTextDelta(t: ThreadState, turnId: string | undefined, itemId: string | undefined, delta: string | undefined, kind: 'assistant' | 'plan'): void {
    if (!itemId || !delta) return;
    const effectiveTurn = turnId ?? t.itemTurns.get(itemId) ?? t.activeTurnId;
    const id = transcriptId(effectiveTurn, itemId);
    if (!t.emitted.has(id)) {
      const ts = t.itemTs.get(itemId) ?? Date.now();
      t.itemTs.set(itemId, ts);
      const placeholder: TranscriptItem =
        kind === 'assistant'
          ? { id, kind: 'assistant', ts, text: '', streaming: true }
          : { id, kind: 'tool', ts, text: '', streaming: true, tool: { name: 'plan', kind: 'plan', title: 'Plan', status: 'running' } };
      if (effectiveTurn) placeholder.turnId = effectiveTurn;
      t.itemTurns.set(itemId, effectiveTurn);
      this.emitItem(t, placeholder);
    }
    this.deltas?.push(t.sid, id, 'text', delta);
  }

  private onReasoningDelta(t: ThreadState, turnId: string | undefined, itemId: string | undefined, delta: string | undefined, index: number | undefined): void {
    if (!itemId) return;
    const effectiveTurn = turnId ?? t.itemTurns.get(itemId) ?? t.activeTurnId;
    const id = transcriptId(effectiveTurn, itemId);
    const lastIndex = t.reasoningPart.get(id);
    let chunk = delta ?? '';
    if (!t.emitted.has(id)) {
      if (!chunk) return;
      const ts = t.itemTs.get(itemId) ?? Date.now();
      t.itemTs.set(itemId, ts);
      const item: TranscriptItem = { id, kind: 'reasoning', ts, text: '', streaming: true };
      if (effectiveTurn) item.turnId = effectiveTurn;
      t.itemTurns.set(itemId, effectiveTurn);
      this.emitItem(t, item);
    } else if (index !== undefined && lastIndex !== undefined && index !== lastIndex) {
      chunk = `\n\n${chunk}`;
    }
    if (index !== undefined) t.reasoningPart.set(id, index);
    if (chunk) this.deltas?.push(t.sid, id, 'text', chunk);
  }

  private emitPlanItem(t: ThreadState, turnId: string | undefined, todos: TodoEntry[], ts: number): void {
    if (!todos.length) return;
    const done = todos.filter((x) => x.status === 'completed').length;
    this.emitItem(t, {
      id: transcriptId(turnId, 'plan'),
      kind: 'tool',
      ts,
      ...(turnId ? { turnId } : {}),
      tool: {
        name: 'update_plan',
        kind: 'todo',
        title: `Plan · ${done}/${todos.length}`,
        status: done === todos.length ? 'ok' : 'running',
        todos,
      },
    });
  }

  /** item.added the first time an id is seen (per turn), item.updated afterwards. */
  private emitItem(t: ThreadState, item: TranscriptItem): void {
    const hub = this.hub;
    if (!hub || t.hidden) return;
    if (t.emitted.has(item.id)) {
      this.deltas?.flushItem(t.sid, item.id);
      hub.updateItem(t.sid, item);
    } else {
      t.emitted.add(item.id);
      hub.addItem(t.sid, item);
    }
  }

  private addItem(t: ThreadState, item: TranscriptItem): void {
    this.emitItem(t, item);
  }

  // =========================================================================================
  // Managed threads: actions
  // =========================================================================================

  private requireManaged(nativeId: string): ThreadState {
    const t = this.threads.get(nativeId);
    if (!t) throw new BatonError('not_found', 'Unknown Codex session');
    if (t.control !== 'managed' || !t.server || t.server.isDead) {
      throw new BatonError('not_controllable', 'This Codex session is not controlled by Baton; take it over first');
    }
    return t;
  }

  private serverOf(t: ThreadState): CodexServer {
    const s = t.server;
    if (!s || s.isDead) throw new BatonError('not_controllable', 'This Codex session is not controlled by Baton');
    if (!s.isReady) throw new BatonError('agent_unavailable', 'Codex is reconnecting; try again in a moment');
    return s;
  }

  /**
   * The thread's server, with the thread subscribed on it: right after a reconnect the resume in
   * afterReady() may still be running (wait for it) or may not have reached this thread yet.
   */
  private async liveServerOf(t: ThreadState): Promise<CodexServer> {
    const s = this.serverOf(t);
    if (t.subscribed) return s;
    const deadline = Date.now() + 30_000;
    while (t.resubscribing && !t.subscribed && Date.now() < deadline) await sleep(50);
    if (t.subscribed && t.server === s) return s;
    const again = this.serverOf(t);
    try {
      await this.resumeOn(again, t);
    } catch (e) {
      throw toBatonError(e, 'Could not reattach to the Codex session');
    }
    return again;
  }

  private modelFor(t: ThreadState): string {
    const m = this.modelOf(t);
    if (!m) throw new BatonError('unsupported', 'Codex did not report the current model');
    return m;
  }

  private modelOf(t: ThreadState): string | undefined {
    return t.model ?? this.catalog.defaultModel ?? this.defaults.model;
  }

  /** The effort the next turn runs at: one waiting for the next turn/start wins over the reported one. */
  private effortOf(t: ThreadState): string | undefined {
    const pending = t.pendingOverrides?.effort;
    return typeof pending === 'string' && pending ? pending : t.effort;
  }

  private noteEffort(t: ThreadState, effort: string | undefined): void {
    t.effort = effort;
    if (effort && effort !== EFFORT_ULTRA) t.baseEffort = effort;
  }

  /** Efforts the model offers (when model/list described any): anything else is a bad request. */
  private checkEffort(effort: string, model: string | undefined): void {
    const offered = effortsFor(this.catalog, model);
    if (offered.length && !offered.includes(effort)) {
      throw new BatonError('bad_request', `Codex${model ? ` model ${model}` : ''} has no "${effort}" effort (it offers ${offered.join(', ')})`);
    }
  }

  /** What switching ultracode off goes back to: the last other effort, else the configured / model default. */
  private effortWithoutUltra(t: ThreadState): string {
    const model = this.modelOf(t);
    const offered = sortEfforts(effortsFor(this.catalog, model));
    const usable = (e: string | undefined): e is string => !!e && e !== EFFORT_ULTRA && (!offered.length || offered.includes(e));
    const modelDefault = model ? this.catalog.byId.get(model)?.defaultEffort : undefined;
    for (const e of [t.baseEffort, this.defaults.effort, modelDefault, this.catalog.defaultEffort]) if (usable(e)) return e;
    // The deepest reasoning short of delegation.
    const below = offered.filter((e) => e !== EFFORT_ULTRA);
    return below[below.length - 1] ?? 'high';
  }

  /**
   * Set the effort (and, in plan mode, the plan collaboration mode's effort, which takes
   * precedence). Idle: thread/settings/update now. Mid-turn: kept for the next turn/start, and
   * applied with thread/settings/update when the turn ends.
   */
  private async applyEffort(t: ThreadState, effort: string): Promise<void> {
    const server = await this.liveServerOf(t);
    const update: Record<string, unknown> = { effort };
    if (t.mode === MODE_PLAN) update.collaborationMode = collaborationMode('plan', this.modelFor(t), effort);
    if (t.activeTurnId) {
      t.pendingOverrides = { ...t.pendingOverrides, ...update } as Partial<TurnStartParams>;
    } else {
      await this.applySettings(server, t, update);
    }
    this.noteEffort(t, effort);
    this.publish(t);
  }

  /** Turn over: settings chosen during it go to the thread now, not only with Baton's next turn/start. */
  private async flushPendingSettings(t: ThreadState): Promise<void> {
    const ov = t.pendingOverrides;
    const server = t.server;
    if (!ov || !Object.keys(ov).length || t.activeTurnId || !server || !server.isReady || !t.subscribed) return;
    try {
      await server.request('thread/settings/update', { threadId: t.id, ...ov });
      if (t.pendingOverrides === ov) t.pendingOverrides = undefined;
    } catch (e) {
      // Servers without thread/settings/update keep them for the next turn/start.
      if (!isUnsupported(e)) log.debug('codex: applying pending settings failed', errorMessage(e));
    }
  }

  private async sendLocked(t: ThreadState, message: string): Promise<void> {
    const server = await this.liveServerOf(t);
    let expected = t.activeTurnId;
    if (!expected && t.status === 'running') expected = await this.findActiveTurn(server, t.id);
    for (let attempt = 0; expected && attempt < 2; attempt++) {
      try {
        const res = await server.request<unknown>('turn/steer', {
          threadId: t.id,
          clientUserMessageId: `baton-${randomUUID()}`,
          input: [{ type: 'text', text: message, text_elements: [] }],
          expectedTurnId: expected,
        });
        const turnId = isRecord(res) ? text(res.turnId) : undefined;
        if (turnId) t.activeTurnId = turnId;
        return;
      } catch (e) {
        if (!(e instanceof RpcError)) throw toBatonError(e, 'Could not send the message');
        const mismatch = /expected active turn id [`'"]?([^`'"\s]*)[`'"]? but found [`'"]?([^`'"\s]+)[`'"]?/i.exec(e.message);
        if (mismatch && mismatch[2] && mismatch[2] !== expected) {
          expected = mismatch[2];
          t.activeTurnId = expected;
          continue;
        }
        if (/no active turn/i.test(e.message)) {
          t.activeTurnId = undefined;
          break;
        }
        if (/cannot steer|not steerable/i.test(e.message)) {
          t.queue.push(message);
          this.emitItem(t, { id: `queued-${randomUUID()}`, kind: 'system', ts: Date.now(), text: 'Message queued until the current turn ends' });
          return;
        }
        throw toBatonError(e, 'Could not send the message');
      }
    }
    await this.startTurn(t, message);
  }

  private async startTurn(t: ThreadState, message: string, opts: { plan?: boolean } = {}): Promise<void> {
    const server = this.serverOf(t);
    const params: Record<string, unknown> = {
      threadId: t.id,
      clientUserMessageId: `baton-${randomUUID()}`,
      input: [{ type: 'text', text: message, text_elements: [] }],
    };
    if (t.pendingOverrides) Object.assign(params, t.pendingOverrides);
    if (opts.plan) params.collaborationMode = collaborationMode('plan', this.modelFor(t), t.effort);
    let res: unknown;
    try {
      res = await server.request<unknown>('turn/start', params, { timeoutMs: TURN_START_TIMEOUT_MS });
    } catch (e) {
      throw toBatonError(e, 'Could not start a Codex turn');
    }
    t.pendingOverrides = undefined;
    const turn = isRecord(res) && isRecord(res.turn) ? res.turn : undefined;
    if (turn) this.onTurnStarted(t, turn);
  }

  private async findActiveTurn(server: CodexServer, threadId: string): Promise<string | undefined> {
    try {
      const res = await server.request<unknown>('thread/turns/list', { threadId, limit: 1, sortDirection: 'desc', itemsView: 'notLoaded' });
      const turn = isRecord(res) ? arr(res.data)[0] : undefined;
      return isRecord(turn) && turn.status === 'inProgress' ? text(turn.id) : undefined;
    } catch {
      return undefined;
    }
  }

  private async applySettings(server: CodexServer, t: ThreadState, update: Record<string, unknown>): Promise<void> {
    try {
      await server.request('thread/settings/update', { threadId: t.id, ...update });
    } catch (e) {
      if (!isUnsupported(e)) throw toBatonError(e, 'Could not change the Codex settings');
      // Older servers: apply with the next turn/start.
      const ov: Record<string, unknown> = { ...t.pendingOverrides, ...update };
      t.pendingOverrides = ov as Partial<TurnStartParams>;
    }
  }

  private async resumeOn(server: CodexServer, t: ThreadState): Promise<void> {
    t.server = server;
    t.resubscribing = true;
    try {
      const res = await server.request<unknown>('thread/resume', { threadId: t.id, excludeTurns: true }, { timeoutMs: OPEN_TIMEOUT_MS });
      if (t.server !== server) return;
      t.subscribed = true;
      this.applyOpen(t, res);
      const status = isRecord(res) && isRecord(res.thread) ? res.thread.status : undefined;
      if (isRecord(status) && status.type === 'active' && !t.activeTurnId) {
        const turnId = await this.findActiveTurn(server, t.id);
        if (turnId) {
          t.activeTurnId = turnId;
          t.turnStartedAt ??= Date.now();
          t.status = 'running';
        }
      }
    } catch (e) {
      if (t.server === server) {
        t.server = undefined;
        t.subscribed = false;
      }
      throw e;
    } finally {
      t.resubscribing = false;
    }
  }

  private async fork(server: CodexServer, source: ThreadState): Promise<Session> {
    let res: unknown;
    try {
      res = await server.request<unknown>('thread/fork', { threadId: source.id, excludeTurns: true }, { timeoutMs: OPEN_TIMEOUT_MS });
    } catch (e) {
      throw toBatonError(e, 'Could not take over the Codex session');
    }
    const info = isRecord(res) ? parseThread(res.thread) : undefined;
    if (!info) throw new BatonError('internal', 'Codex returned no thread');
    this.owned.add(info.id);
    if (!info.preview) info.preview = source.info.preview;
    if (!info.cwd) info.cwd = source.info.cwd;
    if (!info.name && source.info.name) info.name = source.info.name;
    const t = this.ingest(info);
    t.origin = 'baton';
    t.originChecked = true;
    t.server = server;
    t.subscribed = true;
    this.applyOpen(t, res);
    this.setControl(t, 'managed', undefined, true);
    return this.sessionOf(t);
  }

  /** thread/start | resume | fork response → thread state. */
  private applyOpen(t: ThreadState, res: unknown): void {
    if (!isRecord(res)) return;
    const info = parseThread(res.thread);
    if (info) {
      t.info = {
        ...info,
        name: info.name ?? t.info.name,
        preview: info.preview || t.info.preview,
        cwd: info.cwd || t.info.cwd,
        gitBranch: info.gitBranch ?? t.info.gitBranch,
        updatedAt: Math.max(info.updatedAt, t.info.updatedAt),
      };
    }
    const model = text(res.model);
    if (model) t.model = model;
    if (typeof res.reasoningEffort === 'string') this.noteEffort(t, res.reasoningEffort);
    const mode = modeFromPolicy(res.approvalPolicy);
    if (mode && t.mode !== MODE_PLAN) t.mode = mode;
    const st = info ? statusFromThreadStatus(info.status) : undefined;
    t.status = st?.status ?? 'idle';
    t.waitingFor = st?.waitingFor;
  }

  private async maybeRecycle(): Promise<void> {
    const server = this.privateServer;
    if (!this.recyclePending || !server || !server.isReady || this.wantShared) return;
    if (this.serverBusy(server)) return;
    this.recyclePending = false;
    log.debug('codex: restarting the private app-server to release writer locks');
    for (const t of this.threads.values()) {
      if (t.server !== server) continue;
      t.subscribed = false;
      if (t.hidden) t.server = undefined;
    }
    try {
      await server.recycle();
    } catch (e) {
      log.debug('codex: recycle failed', errorMessage(e));
    }
  }

  private serverBusy(server: CodexServer): boolean {
    for (const t of this.threads.values()) {
      if (t.server !== server) continue;
      if (t.activeTurnId || t.queue.length || t.resubscribing || (this.broker?.pendingForThread(t.id) ?? 0) > 0) return true;
    }
    return this.subscribing.size > 0 && server.kind === 'shared';
  }

  // =========================================================================================
  // Shared mode
  // =========================================================================================

  private startLoadedPoll(): void {
    if (this.loadedTimer) return;
    this.loadedTimer = setInterval(() => void this.pollLoaded(), this.opts.loadedPollMs ?? 3000);
    this.loadedTimer.unref?.();
  }

  private stopLoadedPoll(): void {
    if (this.loadedTimer) clearInterval(this.loadedTimer);
    this.loadedTimer = undefined;
  }

  /** Attach to every thread loaded in the shared server (terminal sessions) that Baton does not follow yet. */
  private async pollLoaded(): Promise<void> {
    const server = this.sharedServer;
    if (!server || !server.isReady || !this.wantShared) return;
    let ids: string[];
    try {
      const res = await server.request<unknown>('thread/loaded/list', {});
      ids = isRecord(res) ? arr(res.data).filter((x): x is string => typeof x === 'string') : [];
    } catch (e) {
      log.debug('codex: thread/loaded/list failed', errorMessage(e));
      return;
    }
    for (const id of ids) {
      const t = this.threads.get(id);
      if (t && t.server === server && (t.subscribed || t.resubscribing)) continue;
      if (t?.hidden) continue;
      if (t?.releasedAt && t.info.updatedAt <= t.releasedAt) continue;
      void this.subscribeShared(server, id);
    }
  }

  private async subscribeShared(server: CodexServer, id: string): Promise<void> {
    if (this.subscribing.has(id)) return;
    this.subscribing.add(id);
    try {
      let t = this.threads.get(id);
      if (!t) {
        const res = await server.request<unknown>('thread/read', { threadId: id, includeTurns: false });
        const info = isRecord(res) ? parseThread(res.thread) : undefined;
        if (!info) return;
        t = this.ingest(info);
        if (t.hidden) return;
      }
      await this.resumeOn(server, t);
      t.releasedAt = undefined;
      this.setControl(t, 'managed', undefined, true);
    } catch (e) {
      log.debug('codex: could not attach to a shared thread', errorMessage(e));
    } finally {
      this.subscribing.delete(id);
    }
  }

  private async isLoadedOn(server: CodexServer, threadId: string): Promise<boolean> {
    try {
      const res = await server.request<unknown>('thread/loaded/list', {}, { timeoutMs: 5000 });
      return isRecord(res) && arr(res.data).includes(threadId);
    } catch {
      return false;
    }
  }

  /** Shared server is up: move private threads over once nothing runs there. */
  private async retirePrivateIfIdle(): Promise<void> {
    const priv = this.privateServer;
    const shared = this.sharedServer;
    if (!priv || !shared || !shared.isReady || !this.wantShared) return;
    if (this.serverBusy(priv)) return;
    const moving = [...this.threads.values()].filter((t) => t.server === priv && !t.hidden);
    this.privateServer = undefined;
    priv.retiring = true;
    await priv.dispose();
    for (const t of moving) {
      t.server = undefined;
      t.subscribed = false;
      try {
        await this.resumeOn(shared, t);
        this.setControl(t, 'managed', undefined, true);
      } catch (e) {
        log.info(`codex: could not move a session to the shared server: ${errorMessage(e)}`);
      }
    }
    await this.recomputeControl(true).catch(() => undefined);
  }

  /** Terminal control turned off: leave the shared server once idle; stop it only if Baton owns it and nobody else uses it. */
  private async retireShared(): Promise<void> {
    const shared = this.sharedServer;
    if (!shared || this.wantShared) return;
    if (shared.isReady && this.serverBusy(shared)) return;
    if (!this.privateServer || this.privateServer.isDead) this.startPrivate();
    this.sharedServer = undefined;
    this.stopLoadedPoll();
    const stopProcess = shared.owned && shared.isReady ? await this.nothingElseAttached(shared).catch(() => false) : false;
    const moving = [...this.threads.values()].filter((t) => t.server === shared && !t.hidden);
    shared.retiring = true;
    await shared.dispose({ stopProcess });
    for (const t of moving) {
      t.server = undefined;
      t.subscribed = false;
    }
    if (stopProcess && this.privateServer) {
      const priv = this.privateServer;
      await priv.waitReady(20_000).catch(() => undefined);
      for (const t of moving) {
        if (!this.owned.has(t.id) || !priv.isReady) continue;
        try {
          await this.resumeOn(priv, t);
          this.setControl(t, 'managed', undefined, true);
        } catch (e) {
          log.info(`codex: could not move a session back to the private server: ${errorMessage(e)}`);
        }
      }
    } else if (!stopProcess) {
      log.info('codex: left the shared app-server running (it is not Baton’s, or terminal sessions still use it)');
    }
    await this.recomputeControl(true).catch(() => undefined);
  }

  /** Heuristic: every loaded thread is one Baton created and follows → no terminal client is attached. */
  private async nothingElseAttached(server: CodexServer): Promise<boolean> {
    const res = await server.request<unknown>('thread/loaded/list', {}, { timeoutMs: 5000 });
    const ids = isRecord(res) ? arr(res.data).filter((x): x is string => typeof x === 'string') : [];
    return ids.every((id) => {
      const t = this.threads.get(id);
      return !!t && t.server === server && (this.owned.has(id) || (!!t.parentId && this.owned.has(t.parentId)));
    });
  }

  // =========================================================================================
  // Sessions and transcripts
  // =========================================================================================

  private publish(t: ThreadState): void {
    if (!this.hub || t.hidden || this.disposed) return;
    t.published = true;
    this.hub.upsertSession(this.toSession(t));
  }

  private sessionOf(t: ThreadState): Session {
    this.publish(t);
    return this.hub?.getSession(t.sid) ?? this.toSession(t);
  }

  private toSession(t: ThreadState): Session {
    const managed = t.control === 'managed';
    const ultraOk = managed && supportsUltra(this.catalog, this.modelOf(t));
    const s: Session = {
      id: t.sid,
      agent: 'codex',
      nativeId: t.id,
      title: threadTitle(t.info.name, t.info.preview),
      cwd: t.info.cwd,
      projectName: projectName(t.info.cwd),
      status: t.status,
      control: t.control,
      origin: t.origin,
      createdAt: t.info.createdAt,
      updatedAt: t.info.updatedAt,
      pendingApprovals: 0,
      capabilities: capabilitiesFor(t.control, { setEffort: managed && this.catalog.efforts.length > 0, ultracode: ultraOk }),
    };
    if (t.info.gitBranch) s.gitBranch = t.info.gitBranch;
    if (t.model) s.model = t.model;
    if (t.mode) s.mode = t.mode;
    const effort = this.effortOf(t);
    if (effort) s.effort = effort;
    // Codex delegates to sub-agents at the "ultra" effort: that is this session's ultracode.
    if (effort === EFFORT_ULTRA) s.ultracode = true;
    else if (ultraOk) s.ultracode = false;
    if ((t.status === 'running' || t.status === 'waiting') && t.turnStartedAt) s.turnStartedAt = t.turnStartedAt;
    if (t.lastActivity) s.lastActivity = oneLine(t.lastActivity, LIMITS.lastActivityMax);
    if (t.usage && Object.keys(t.usage).length) s.usage = { ...t.usage };
    if (t.waitingFor && t.status === 'waiting') s.waitingFor = t.waitingFor;
    if (t.progress && t.control !== 'history') s.progress = { ...t.progress };
    if (t.control === 'history' || (t.control === 'managed' && t.server?.kind === 'shared')) {
      s.resumeCommand = resumeCommand(t.info.cwd, t.id);
    }
    return s;
  }

  private async page(nativeId: string, limit: number, cursor: string | undefined): Promise<TranscriptPage> {
    const t = this.threads.get(nativeId);
    const server = t?.server?.isReady ? t.server : this.readServer();
    if (!server) throw new BatonError('agent_unavailable', this.unavailable ?? 'Codex is not running');
    const opts = {
      cwd: t?.info.cwd || undefined,
      // Labels of sub-agents on orchestration cards: nickname / role of their threads when known.
      agentHints: (agentId: string): AgentHint | undefined => this.threads.get(agentId)?.info.agent,
    };
    try {
      const page = await loadTranscriptPage(
        (params) => server.request<unknown>('thread/turns/list', params),
        nativeId,
        limit > 0 ? limit : LIMITS.defaultTail,
        cursor,
        opts,
      );
      return t ? this.overlayRosters(t, page) : page;
    } catch (e) {
      if (!isUnsupported(e)) throw toBatonError(e, 'Could not load the Codex transcript');
    }
    try {
      const res = await server.request<unknown>('thread/read', { threadId: nativeId, includeTurns: true });
      const turns = isRecord(res) && isRecord(res.thread) ? arr(res.thread.turns) : [];
      const page = pageFromAllTurns(turns, limit > 0 ? limit : LIMITS.defaultTail, cursor, opts);
      return t ? this.overlayRosters(t, page) : page;
    } catch (e) {
      throw toBatonError(e, 'Could not load the Codex transcript');
    }
  }

  /**
   * Cards of a run Baton follows live carry more than the stored items (sub-agents' own progress,
   * tokens): a phone opening the session mid-run gets those, at the stored items' places.
   */
  private overlayRosters(t: ThreadState, page: TranscriptPage): TranscriptPage {
    if (!t.rosters.size) return page;
    const cwd = t.info.cwd || undefined;
    const items = page.items.map((item) => {
      const r = item.turnId ? t.rosters.get(item.turnId) : undefined;
      if (!r?.size || (item.tool?.kind !== 'workflow' && item.tool?.name !== 'collab.spawnAgent')) return item;
      if (item.tool?.kind === 'workflow') {
        // Only a live roster that knows every stored agent (not one rebuilt after a restart mid-run).
        const stored = item.tool.orchestration?.agents ?? [];
        return stored.every((a) => r.agents.has(a.id)) ? (r.workflowItem(item.ts) ?? item) : item;
      }
      for (const a of r.agents.values()) {
        if (!a.spawn || transcriptId(r.turnId, a.spawn.itemId) !== item.id) continue;
        return mapThreadItem(a.spawn.raw, { turnId: r.turnId, ts: item.ts, streaming: a.spawn.raw.status === 'inProgress', cwd, roster: r }) ?? item;
      }
      return item;
    });
    return page.cursor ? { items, cursor: page.cursor } : { items };
  }

  // =========================================================================================
  // Approvals
  // =========================================================================================

  private approvalHost(): ApprovalHost {
    const adapter = this;
    return {
      get hub(): Hub {
        if (!adapter.hub) throw new Error('hub not ready');
        return adapter.hub;
      },
      sessionFor: (server, threadId) => this.sessionForApproval(server, threadId),
      cachedItem: (threadId, itemId) => this.threads.get(threadId)?.rawItems.get(itemId),
      turnDiff: (threadId) => this.threads.get(threadId)?.turnDiff,
      cwdOf: (threadId) => {
        const t = this.threads.get(threadId);
        const owner = t?.hidden && t.parentId ? this.threads.get(t.parentId) : t;
        return owner?.info.cwd || t?.info.cwd || undefined;
      },
      setItemPending: (threadId, itemId, pending) => this.setItemPending(threadId, itemId, pending),
      steer: (threadId, message) => {
        const t = this.threads.get(threadId);
        const target = t?.hidden && t.parentId ? t.parentId : threadId;
        return this.send(target, message);
      },
      approvalsChanged: (threadId) => {
        const t = this.threads.get(threadId);
        const owner = t?.hidden && t.parentId ? this.threads.get(t.parentId) : t;
        if (owner) this.publish(owner);
      },
    };
  }

  private async sessionForApproval(server: CodexServer, threadId: string): Promise<string | undefined> {
    let t = this.threads.get(threadId);
    if (!t || t.server !== server) {
      // Possibly a sub-agent thread spawned by one of our threads that we have not seen start.
      try {
        const res = await server.request<unknown>('thread/read', { threadId, includeTurns: false }, { timeoutMs: 5000 });
        const info = isRecord(res) ? parseThread(res.thread) : undefined;
        const parentId = info ? (info.parentThreadId ?? this.parentFromSource(info.source)) : undefined;
        const parent = parentId ? this.threads.get(parentId) : undefined;
        if (!info || !parent || parent.server !== server) return undefined;
        t = this.ingest(info);
        t.hidden = true;
        t.parentId = parent.id;
        t.server = server;
        t.subscribed = true;
        t.control = 'managed';
      } catch {
        return undefined;
      }
    }
    if (t.hidden) {
      const parent = t.parentId ? this.threads.get(t.parentId) : undefined;
      return parent && !parent.hidden ? parent.sid : undefined;
    }
    return t.sid;
  }

  private setItemPending(threadId: string, itemId: string, pending: boolean): void {
    const t = this.threads.get(threadId);
    if (!t) return;
    if (pending) t.pendingItems.add(itemId);
    else t.pendingItems.delete(itemId);
    t.waitingFor = (this.broker?.pendingForThread(threadId) ?? 0) > 0 || pending ? 'approval' : undefined;
    const raw = t.rawItems.get(itemId);
    if (!raw || t.hidden) return;
    const turnId = t.itemTurns.get(itemId);
    const id = transcriptId(turnId, itemId);
    if (!t.emitted.has(id)) return;
    const item = mapThreadItem(raw, { turnId, ts: t.itemTs.get(itemId) ?? Date.now(), streaming: true, cwd: t.info.cwd || undefined });
    if (!item?.tool) return;
    if (pending && item.tool.status === 'running') item.tool.status = 'pending';
    this.emitItem(t, item);
  }
}
