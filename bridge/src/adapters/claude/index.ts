/**
 * Claude Code adapter (contract: bridge.ts / cli.ts / hook-server.ts depend on the exports below).
 *
 * Discovers live sessions from the registry and past ones from transcripts (read-only), mirrors
 * transcripts to watching phones, drives Baton-managed sessions through the Agent SDK, and answers
 * settings-hook events. The work happens in the focused modules next to this file; this class
 * keeps one record per session and publishes it to the hub.
 */
import { randomUUID } from 'node:crypto';
import { watch as fsWatch, promises as fs, type FSWatcher } from 'node:fs';
import path from 'node:path';
import type { ModelInfo, PermissionMode } from '@anthropic-ai/claude-agent-sdk';
import type { AgentAdapter, Presence, StartOptions, TranscriptPage } from '../types.js';
import type { Hub } from '../../hub.js';
import { log } from '../../log.js';
import {
  BatonError,
  type AgentInfo,
  type ModelOption,
  type ModeOption,
  type Project,
  type Session,
  type SessionStatus,
  type TranscriptItem,
} from '../../protocol.js';
import { BRIDGE_VERSION } from '../../version.js';
import { HookHandler, type HookActivity, type HookHost } from './hook-handler.js';
import { listTranscriptFiles, selectRecent } from './history.js';
import { applyHooks, checkSettings, hookEventsFor, hooksInstalledSync, writeRelayScript } from './hooks-install.js';
import { ManagedSession, type EndReason, type ManagedHost } from './managed.js';
import { sendNudge } from './nudge.js';
import { OrchestrationTracker, type OrchRef } from './orchestration.js';
import { acceptTranscriptPath, findTranscript, isSafeSessionId, registryDir, resolveClaudeHome, settingsPath } from './paths.js';
import { RegistryScanner, systemProbe, type ProcessProbe, type RegistryEntry } from './registry.js';
import { EFFORT_LEVELS, isEffort, isPermissionMode, loadRealSdk, ULTRACODE_MIN_VERSION, type ClaudeSdk, type Effort } from './sdk.js';
import {
  buildSession,
  canNudge,
  effortAndUltracode,
  hasConversation,
  projectName,
  promptTitle,
  type SessionInput,
} from './session-model.js';
import { loginShellPath } from './shell-env.js';
import { TranscriptFile, type CatchUpResult } from './transcript-file.js';
import { mergeLive, olderPage, tailPage } from './transcript-page.js';
import { globalConfigFiles, WorkspaceTrust } from './trust.js';
import { errorMessage, isRecord, mapLimit, oneLine } from './util.js';
import { installedCliVersions, probeCliVersion, sdkBundleInfo, versionAtLeast, type SdkBundleInfo } from './version.js';

export interface ClaudeAdapterOptions {
  /** Away/present signal. Hook permission requests are pushed to the phone only while away (docs/research/claude-control.md E.4). */
  presence: Presence;
  /** Longest a held PermissionRequest may wait for the phone (the installed hook timeout is 3600 s; stay below it). */
  hookHoldMs: number;
  /** Defaults to $CLAUDE_CONFIG_DIR or ~/.claude (tests override). */
  claudeHome?: string;
  /**
   * Claude Code's global config, read only for workspace trust (default ~/.claude.json, or
   * $CLAUDE_CONFIG_DIR/.claude.json; with `claudeHome` set, `<claudeHome>/.claude.json`).
   */
  globalConfigPath?: string;
  /**
   * Maps a folder to the one whose workspace trust applies (the core maps a fan-out worktree to the repository it was
   * checked out from). Undefined or a result of undefined: the folder itself.
   */
  trustRoot?: (cwd: string) => string | undefined;
  /** Agent SDK seam (tests pass a fake; default: the real SDK, imported on first use). */
  sdk?: ClaudeSdk;
  /** Process liveness probes for the registry (tests). */
  processProbe?: ProcessProbe;
  /** `claude --version` probe (tests). */
  cliVersionProbe?: () => Promise<string | undefined>;
  /** Base environment for managed sessions (default: process env + login-shell PATH). */
  sessionEnv?: () => Promise<Record<string, string | undefined>>;
  /** Registry poll interval (default 2 s). */
  pollMs?: number;
  /** Transcript catch-up interval for live sessions (default 1 s). */
  tailPollMs?: number;
  /** Transcript directory rescan interval (default 60 s). */
  historyRescanMs?: number;
  /** Past sessions listed (default 150 newest, within 30 days; at least 10). */
  historyLimit?: number;
  historyMaxAgeDays?: number;
  /** Concurrent managed Claude processes (default 6). */
  maxManaged?: number;
  /** Idle managed processes are closed (resumable) after this long (default 30 min). */
  managedIdleMs?: number;
  /** Use fs.watch for low-latency updates (default true; polling always runs). */
  watchFiles?: boolean;
  /** Whether Baton's Claude Code supports ultracode (default: its version, see ULTRACODE_MIN_VERSION; tests). */
  ultracode?: boolean;
}

interface Rec {
  nativeId: string;
  path?: string;
  file?: TranscriptFile;
  /** Accepted live registry entry (not Baton's own process). */
  live?: RegistryEntry;
  hook?: { at: number; status?: SessionStatus; cwd?: string; ended: boolean };
  managed?: ManagedSession;
  inHistory: boolean;
  fileMtime?: number;
  renamed?: string;
  provisionalTitle?: string;
  forkedFrom?: string;
  /** When Baton's last process for this session ended (its registry entry may linger briefly). */
  closedAt?: number;
  /** Started or taken over by Baton during this bridge run. */
  baton: boolean;
  /** A phone was sent this session's transcript while it had no file yet: send the file once it appears. */
  awaitingFile?: boolean;
  lastFindAt?: number;
  published?: string;
  lastStatus?: SessionStatus;
  lastControl?: Session['control'];
}

/** Sessions known only from hooks (no registry entry) count as live this long after their last hook. */
const HOOK_LIVE_MS = 5 * 60_000;
const MAX_LOADED_UNWATCHED = 6;
const MAX_PROJECTS = 100;

// Every mode a session can report (Session.mode is an id from this list, PROTOCOL §5.1): the user's
// settings may start sessions in "Don't ask" or "Auto", and terminal sessions can switch to them.
const MODES: ModeOption[] = [
  { id: 'default', label: 'Ask', description: 'Ask before editing files or running commands', isDefault: true },
  { id: 'acceptEdits', label: 'Auto-edit', description: 'Edit files without asking; ask before commands' },
  { id: 'plan', label: 'Plan', description: 'Read and plan only; no changes' },
  { id: 'auto', label: 'Auto', description: 'A safety check approves or blocks each action; asks when unsure' },
  { id: 'dontAsk', label: "Don't ask", description: 'Never ask: anything not already allowed is denied' },
  { id: 'bypassPermissions', label: 'Full auto', description: 'Run everything without asking' },
];

const DEFAULT_MODELS: ModelOption[] = [
  { id: 'default', label: 'Default', description: 'The model set in Claude Code', isDefault: true },
  { id: 'opus', label: 'Opus', description: 'Most capable for complex work' },
  { id: 'sonnet', label: 'Sonnet', description: 'Fast and capable for everyday work' },
  { id: 'haiku', label: 'Haiku', description: 'Fastest for quick answers' },
];

export class ClaudeAdapter implements AgentAdapter {
  readonly agent = 'claude' as const;

  private hub: Hub | undefined;
  private readonly home: string;
  private readonly scanner: RegistryScanner;
  private hooks: HookHandler | undefined;
  private readonly records = new Map<string, Rec>();
  private readonly watched = new Set<string>();
  private readonly fileWatchers = new Map<string, FSWatcher>();
  private readonly catchUpTimers = new Map<string, NodeJS.Timeout>();
  private readonly loadedLru: string[] = [];
  private registryWatcher: FSWatcher | undefined;
  private registryDebounce: NodeJS.Timeout | undefined;
  private readonly timers: NodeJS.Timeout[] = [];
  private lastLive = new Map<string, RegistryEntry>();
  private registryScan: Promise<void> | undefined;
  private historyScan: Promise<void> | undefined;
  private tailRunning = false;
  private disposed = false;
  private initError: string | undefined;
  private cliVersion: string | undefined;
  private bundle: SdkBundleInfo = {};
  private models: ModelOption[] | undefined;
  private sdkPromise: Promise<ClaudeSdk> | undefined;
  private envPromise: Promise<Record<string, string | undefined>> | undefined;
  private readonly managedHost: ManagedHost;
  private readonly trust: WorkspaceTrust;
  /** Live detail of Workflow / Agent cards, read from the files next to transcripts. */
  private readonly tracker = new OrchestrationTracker();
  /** What phones last got for each card (`nativeId␀itemId` → JSON), so unchanged cards are not resent. */
  private readonly cardsSent = new Map<string, string>();
  private defaultEffort: Effort | undefined;
  private sdkLoaded = false;

  constructor(private readonly opts: ClaudeAdapterOptions) {
    this.home = resolveClaudeHome(opts.claudeHome);
    this.trust = new WorkspaceTrust(
      globalConfigFiles(this.home, opts.globalConfigPath ?? (opts.claudeHome ? path.join(this.home, '.claude.json') : undefined)),
    );
    this.scanner = new RegistryScanner(registryDir(this.home), opts.processProbe ?? systemProbe);
    this.managedHost = this.createManagedHost();
    this.bundle = sdkBundleInfo();
  }

  // ------------------------------------------------------------------ lifecycle

  async init(hub: Hub): Promise<void> {
    if (this.hub || this.disposed) return;
    this.hub = hub;
    try {
      this.hooks = new HookHandler(this.createHookHost());
      const probe = this.opts.cliVersionProbe ?? (() => probeCliVersion());
      probe()
        .then((v) => {
          this.cliVersion = v;
        })
        .catch(() => undefined);
      await Promise.allSettled([this.refreshRegistry(), this.refreshHistory(), this.refreshDefaultEffort()]);
      this.startTimers();
      this.watchRegistryDir();
    } catch (e) {
      this.initError = errorMessage(e);
      log.warn('claude adapter: init failed', e);
    }
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    for (const t of this.timers) clearInterval(t);
    this.timers.length = 0;
    if (this.registryDebounce) clearTimeout(this.registryDebounce);
    for (const t of this.catchUpTimers.values()) clearTimeout(t);
    this.catchUpTimers.clear();
    this.registryWatcher?.close();
    this.registryWatcher = undefined;
    for (const w of this.fileWatchers.values()) w.close();
    this.fileWatchers.clear();
    this.hooks?.dispose();
    const managed = [...this.records.values()].map((r) => r.managed).filter((m): m is ManagedSession => !!m);
    await Promise.allSettled(managed.map((m) => m.shutdown()));
    this.records.clear();
  }

  /** Re-read the registry and transcript directory now (tests and diagnostics). */
  async refresh(): Promise<void> {
    await this.refreshRegistry(true);
    await this.refreshHistory();
    await this.tailTick();
  }

  info(): AgentInfo {
    // The Claude Code that Baton runs (bundled with the SDK); the CLI on PATH only as a fallback.
    const version = this.bundle.cliVersion ?? this.cliVersion;
    const canStart = !!this.opts.sdk || !!this.bundle.binaryPath;
    const info: AgentInfo = {
      available: canStart && !this.initError,
      models: this.models ?? DEFAULT_MODELS,
      modes: MODES,
      efforts: [...EFFORT_LEVELS],
      ultracode: canStart && this.ultracodeSupported,
    };
    if (this.defaultEffort) info.defaultEffort = this.defaultEffort;
    if (version) info.version = version;
    if (this.initError) info.error = this.initError;
    else if (!canStart) info.error = `Baton's bundled Claude Code is missing for ${process.platform}-${process.arch}; reinstall the bridge`;
    return info;
  }

  /** Baton's Claude Code (the one bundled with the SDK) knows the ultracode session setting. */
  private get ultracodeSupported(): boolean {
    return this.opts.ultracode ?? versionAtLeast(this.bundle.cliVersion, ULTRACODE_MIN_VERSION);
  }

  /**
   * The effort sessions start at when none is chosen: CLAUDE_CODE_EFFORT_LEVEL in the environment
   * sessions inherit, else the user's settings (through the SDK once it is loaded, which also applies
   * managed policy; until then `effortLevel` in settings.json, read only). Undefined: the model's default.
   */
  private async refreshDefaultEffort(): Promise<void> {
    const env = process.env.CLAUDE_CODE_EFFORT_LEVEL?.trim();
    if (isEffort(env)) {
      this.defaultEffort = env;
      return;
    }
    let level: string | undefined;
    try {
      const sdk = this.opts.sdk ?? (this.sdkLoaded ? await this.sdk() : undefined);
      if (sdk?.defaultEffort) level = await sdk.defaultEffort();
      else if (!sdk) level = await settingsEffort(this.home);
    } catch (e) {
      log.debug('claude: could not read the default effort', e);
      return;
    }
    this.defaultEffort = isEffort(level) ? level : undefined;
  }

  // ------------------------------------------------------------------ hooks

  /**
   * Called by the core hook server (HTTP over the Unix socket ~/.baton/run/hook.sock) for every
   * `POST /hooks/<event>` the installed `baton-hook` script relays. `payload` is the JSON the
   * Claude Code hook received on stdin.
   *
   * - `PermissionRequest`: resolve to the decision object to print, e.g.
   *   `{hookSpecificOutput:{hookEventName:'PermissionRequest', decision:{behavior:'allow'}}}`, or to
   *   null for "no decision" (Claude Code keeps its own dialog). Must resolve null immediately for
   *   sessions Baton manages (or when `managedHint` is set) and when the user is present (unless
   *   escalated, see E.4). `signal` aborts when the hook process went away.
   * - Every other event: observer only. The server has already answered 204; the return value is ignored.
   */
  async handleHook(
    event: string,
    payload: unknown,
    opts: { managedHint?: string; signal: AbortSignal },
  ): Promise<unknown | null> {
    const hooks = this.hooks;
    if (!hooks || this.disposed) return null;
    try {
      return await hooks.handle(event, payload, opts);
    } catch (e) {
      log.warn(`claude hook ${event}: handler failed`, e);
      return null;
    }
  }

  // ------------------------------------------------------------------ transcripts

  async loadTranscript(nativeId: string, limit: number): Promise<TranscriptPage> {
    const rec = this.requireRec(nativeId);
    // This is a subscribe snapshot (the phone is already subscribed): chunks a managed session
    // streams while it is built go out after it, never both inside it and as deltas.
    const managed = rec.managed;
    managed?.holdDeltas();
    try {
      const n = clampLimit(limit);
      const page = await this.withCards(rec, await this.transcriptItems(rec), (items) => tailPage(items, n));
      for (const item of page.items) if (item.tool?.orchestration) this.noteCardSent(rec, item);
      return page;
    } finally {
      managed?.releaseDeltas();
    }
  }

  async loadHistory(nativeId: string, cursor: string, limit: number): Promise<TranscriptPage> {
    const rec = this.requireRec(nativeId);
    const n = clampLimit(limit);
    return this.withCards(rec, await this.transcriptItems(rec), (items) => olderPage(items, cursor, n));
  }

  watch(nativeId: string): void {
    if (!isSafeSessionId(nativeId)) return;
    this.watched.add(nativeId);
    const rec = this.records.get(nativeId);
    if (rec) {
      this.prepareWatch(rec).catch((e: unknown) => log.debug(`claude: watch ${nativeId} failed`, e));
    }
  }

  unwatch(nativeId: string): void {
    if (!this.watched.delete(nativeId)) return;
    this.stopFileWatcher(nativeId);
    this.touchLoaded(nativeId);
    const rec = this.records.get(nativeId);
    if (rec) {
      this.forgetCards(rec);
      this.publish(rec);
    }
  }

  // ------------------------------------------------------------------ control

  async start(opts: StartOptions): Promise<Session> {
    this.requireReady();
    const cwd = path.resolve(opts.cwd);
    await assertDirectory(cwd, 'bad_request');
    const prompt = typeof opts.prompt === 'string' ? opts.prompt : '';
    if (!prompt.trim()) throw new BatonError('bad_request', 'The first message is empty');
    const effort = parseEffort(opts.effort);
    if (opts.ultracode !== undefined && typeof opts.ultracode !== 'boolean') throw new BatonError('bad_request', 'ultracode must be true or false');
    const ultracode = opts.ultracode === true;
    if (ultracode && !this.ultracodeSupported) throw new BatonError('unsupported', "Baton's Claude Code does not support ultracode; update the bridge");
    const mode = await this.resolveMode(opts.mode, cwd);
    const model = opts.model?.trim() && opts.model.trim() !== 'default' ? opts.model.trim() : undefined;
    const nativeId = randomUUID();
    const rec = this.ensureRec(nativeId);
    rec.baton = true;
    rec.provisionalTitle = promptTitle(prompt);
    const managed = new ManagedSession(this.managedHost, { nativeId, cwd, mode, model, effort, ultracode, launch: { kind: 'new' } });
    rec.managed = managed;
    try {
      await managed.open(prompt);
    } catch (e) {
      rec.managed = undefined;
      this.drop(rec);
      throw e instanceof BatonError ? e : new BatonError('agent_unavailable', `Could not start Claude Code: ${errorMessage(e)}`);
    }
    return this.publishNow(rec);
  }

  async send(nativeId: string, textIn: string): Promise<void> {
    const rec = this.requireRec(nativeId);
    if (typeof textIn !== 'string' || !textIn.trim()) throw new BatonError('bad_request', 'The message is empty');
    if (rec.managed) {
      await rec.managed.send(textIn);
      return;
    }
    const live = rec.live;
    if (live?.messagingSocketPath && canNudge(live.messagingSocketPath, live.version)) {
      await sendNudge(live.messagingSocketPath, textIn);
      return;
    }
    throw new BatonError('not_controllable', 'This session is running elsewhere. Take it over to send messages.');
  }

  async interrupt(nativeId: string): Promise<void> {
    await this.requireManaged(nativeId).interrupt();
  }

  async takeover(nativeId: string): Promise<Session> {
    this.requireReady();
    const rec = this.requireRec(nativeId);
    if (rec.managed) return this.publishNow(rec);
    await this.refreshRegistry(true);
    const meta = rec.file?.meta.meta;
    const cwd = rec.live?.cwd ?? meta?.cwd ?? rec.hook?.cwd;
    if (!cwd) throw new BatonError('conflict', 'The project folder of this session is unknown');
    await assertDirectory(cwd, 'conflict');
    const mode = await this.resolveMode(undefined, cwd);
    if (rec.live || this.hookLive(rec)) {
      // Live elsewhere: continue in a copy, never as a second writer of the same transcript.
      const forkId = randomUUID();
      const frec = this.ensureRec(forkId);
      frec.baton = true;
      frec.forkedFrom = nativeId;
      const title = this.hub?.getSession(`claude:${nativeId}`)?.title;
      frec.provisionalTitle = title ? oneLine(`${title} (copy)`, 200) : undefined;
      frec.managed = new ManagedSession(this.managedHost, { nativeId: forkId, cwd, mode, launch: { kind: 'fork', from: nativeId } });
      return this.publishNow(frec);
    }
    rec.baton = true;
    rec.managed = new ManagedSession(this.managedHost, { nativeId, cwd, mode, launch: { kind: 'resume' } });
    return this.publishNow(rec);
  }

  async setMode(nativeId: string, mode: string): Promise<void> {
    if (!isPermissionMode(mode)) throw new BatonError('bad_request', `Unknown mode: ${mode}`);
    await this.requireManaged(nativeId).setMode(mode);
  }

  async setModel(nativeId: string, model: string): Promise<void> {
    const m = typeof model === 'string' ? model.trim() : '';
    if (!m || m.length > 200) throw new BatonError('bad_request', 'Invalid model');
    await this.requireManaged(nativeId).setModel(m);
  }

  /** Reasoning effort for the next turns of a session Baton runs (applied as a session setting). */
  async setEffort(nativeId: string, effort: string): Promise<void> {
    if (!isEffort(effort)) throw new BatonError('bad_request', `Unknown effort level: ${String(effort)}`);
    const managed = this.requireManaged(nativeId);
    const rec = this.requireRec(nativeId);
    // Ultracode as the session has it now (it may be on from the user's own settings).
    const { ultracode } = effortAndUltracode(this.sessionInput(rec));
    await managed.setEffort(effort, ultracode === true);
  }

  /** Multi-agent orchestration ("ultracode") on or off for the next turns of a session Baton runs. */
  async setUltracode(nativeId: string, enabled: boolean): Promise<void> {
    if (typeof enabled !== 'boolean') throw new BatonError('bad_request', 'enabled must be true or false');
    const managed = this.requireManaged(nativeId);
    if (!this.ultracodeSupported) throw new BatonError('unsupported', "Baton's Claude Code does not support ultracode; update the bridge");
    await managed.setUltracode(enabled);
  }

  async stop(nativeId: string): Promise<void> {
    await this.requireManaged(nativeId).stop();
  }

  async rename(nativeId: string, title: string): Promise<void> {
    const managed = this.requireManaged(nativeId);
    const rec = this.requireRec(nativeId);
    const t = oneLine(typeof title === 'string' ? title : '', 200);
    if (!t) throw new BatonError('bad_request', 'The title is empty');
    rec.renamed = t;
    this.publish(rec);
    await this.persistTitle(rec, managed.cwd);
  }

  async projects(): Promise<Project[]> {
    const byPath = new Map<string, { lastUsed: number; count: number }>();
    for (const rec of this.records.values()) {
      const meta = rec.file?.meta.meta;
      const cwd = rec.managed?.cwd ?? rec.live?.cwd ?? meta?.cwd;
      if (!cwd) continue;
      const used = Math.max(meta?.updatedAt ?? 0, rec.managed?.lastEventAt ?? 0, rec.live?.updatedAt ?? 0, rec.fileMtime ?? 0);
      const p = byPath.get(cwd) ?? { lastUsed: 0, count: 0 };
      p.lastUsed = Math.max(p.lastUsed, used);
      p.count++;
      byPath.set(cwd, p);
    }
    const candidates = [...byPath.entries()].sort((a, b) => b[1].lastUsed - a[1].lastUsed).slice(0, MAX_PROJECTS * 2);
    const exists = await mapLimit(candidates, 8, async ([p]) => {
      try {
        return (await fs.stat(p)).isDirectory();
      } catch {
        return false;
      }
    });
    return candidates
      .filter((_, i) => exists[i])
      .slice(0, MAX_PROJECTS)
      .map(([p, v]) => ({ path: p, name: projectName(p), lastUsed: v.lastUsed, agents: ['claude'], sessionCount: v.count }));
  }

  // ------------------------------------------------------------------ discovery

  private startTimers(): void {
    const every = (ms: number, fn: () => Promise<void>) => {
      const t = setInterval(() => {
        fn().catch((e: unknown) => log.debug('claude: periodic task failed', e));
      }, ms);
      t.unref?.();
      this.timers.push(t);
    };
    every(this.opts.pollMs ?? 2000, () => this.refreshRegistry());
    every(this.opts.tailPollMs ?? 1000, () => this.tailTick());
    every(this.opts.historyRescanMs ?? 60_000, () => Promise.all([this.refreshHistory(), this.refreshDefaultEffort()]).then(() => undefined));
    every(60_000, () => this.reapIdle());
  }

  private watchRegistryDir(): void {
    if (this.registryWatcher || this.disposed || this.opts.watchFiles === false) return;
    try {
      const w = fsWatch(registryDir(this.home), { persistent: false }, () => {
        if (this.registryDebounce) return;
        this.registryDebounce = setTimeout(() => {
          this.registryDebounce = undefined;
          void this.refreshRegistry();
        }, 150);
        this.registryDebounce.unref?.();
      });
      w.on('error', () => {
        w.close();
        if (this.registryWatcher === w) this.registryWatcher = undefined;
      });
      this.registryWatcher = w;
    } catch {
      /* no registry directory yet: polling covers it, and the next scan retries */
    }
  }

  /** Coalesced registry scan; `force` waits for a scan that started after this call. */
  private async refreshRegistry(force = false): Promise<void> {
    if (this.disposed) return;
    if (this.registryScan && force) await this.registryScan;
    this.registryScan ??= this.scanRegistry()
      .catch((e: unknown) => log.warn('claude: registry scan failed', e))
      .finally(() => {
        this.registryScan = undefined;
      });
    await this.registryScan;
  }

  private async scanRegistry(): Promise<void> {
    const live = await this.scanner.scan();
    if (this.disposed) return;
    this.lastLive = live;
    this.watchRegistryDir();
    const accepted = new Map<string, RegistryEntry>();
    for (const [id, entry] of live) {
      if (!isSafeSessionId(id)) continue;
      const rec = this.records.get(id);
      const external = !rec?.closedAt || entry.startedAt === undefined || entry.startedAt > rec.closedAt;
      if (rec?.managed) {
        if (rec.managed.isLive || rec.managed.state === 'starting' || !external) continue; // Baton's own process
        // A dormant managed session was resumed in another window: it is observed now.
        rec.managed = undefined;
      }
      if (!external) continue;
      accepted.set(id, entry);
    }
    for (const id of accepted.keys()) this.ensureRec(id);
    for (const rec of this.records.values()) {
      const next = accepted.get(rec.nativeId);
      if (rec.live && !next) this.hooks?.onSessionGone(rec.nativeId);
      rec.live = next;
    }
    for (const id of this.hooks?.heldSessions() ?? []) this.hooks?.onRegistry(id, accepted.get(id));
    await mapLimit(
      [...this.records.values()].filter((r) => r.live && !r.file),
      4,
      (r) => this.ensureFile(r),
    );
    this.publishAll();
  }

  private refreshHistory(): Promise<void> {
    if (this.disposed) return Promise.resolve();
    this.historyScan ??= this.scanHistory()
      .catch((e: unknown) => log.warn('claude: transcript scan failed', e))
      .finally(() => {
        this.historyScan = undefined;
      });
    return this.historyScan;
  }

  private async scanHistory(): Promise<void> {
    const files = await listTranscriptFiles(this.home);
    if (this.disposed) return;
    const recent = selectRecent(files, {
      limit: this.opts.historyLimit ?? 150,
      maxAgeDays: this.opts.historyMaxAgeDays ?? 30,
      minKeep: Math.min(10, this.opts.historyLimit ?? 150),
    });
    const keep = new Set(recent.map((f) => f.sessionId));
    const changed: Rec[] = [];
    for (const f of recent) {
      const rec = this.ensureRec(f.sessionId);
      rec.inHistory = true;
      rec.path ??= f.path;
      if (rec.fileMtime !== f.mtimeMs) {
        rec.fileMtime = f.mtimeMs;
        changed.push(rec);
      }
    }
    for (const rec of this.records.values()) if (!keep.has(rec.nativeId)) rec.inHistory = false;
    await mapLimit(changed, 8, async (rec) => {
      const had = !!rec.file;
      const file = await this.ensureFile(rec, true);
      if (file && had && !this.isActive(rec)) await file.catchUp().catch(() => undefined);
    });
    this.publishAll();
  }

  private ensureRec(nativeId: string): Rec {
    let rec = this.records.get(nativeId);
    if (!rec) {
      rec = { nativeId, inHistory: false, baton: false };
      this.records.set(nativeId, rec);
    }
    return rec;
  }

  private async ensureFile(rec: Rec, force = false): Promise<TranscriptFile | undefined> {
    if (rec.file) return rec.file;
    const now = Date.now();
    if (!force && rec.lastFindAt !== undefined && now - rec.lastFindAt < 5000) return undefined;
    rec.lastFindAt = now;
    const cwd = rec.managed?.cwd ?? rec.live?.cwd ?? rec.hook?.cwd;
    const p = rec.path ?? (await findTranscript(this.home, rec.nativeId, cwd));
    if (!p) return undefined;
    rec.path = p;
    if (!rec.file) {
      const file = new TranscriptFile(p);
      rec.file = file;
      if (rec.awaitingFile && this.watched.has(rec.nativeId)) await this.attachLateFile(rec, file);
      else await file.catchUp().catch((e: unknown) => log.debug(`claude: reading ${p} failed`, e));
    }
    return rec.file;
  }

  /**
   * A watched session's transcript appeared after the phone received its (empty) transcript: send
   * everything the file holds now, then tail it like any watched transcript.
   */
  private async attachLateFile(rec: Rec, file: TranscriptFile): Promise<void> {
    rec.awaitingFile = false;
    let loaded;
    try {
      loaded = await file.loadWithChanges();
    } catch (e) {
      log.debug(`claude: reading ${file.path} failed`, e);
      return;
    }
    for (const r of loaded.result.toolResults) this.hooks?.onToolResult(rec.nativeId, r);
    const hub = this.hub;
    if (hub && !rec.managed && this.watched.has(rec.nativeId)) {
      for (const item of loaded.mapper.list()) hub.addItem(`claude:${rec.nativeId}`, this.decorateCard(rec, item));
    }
    if (this.watched.has(rec.nativeId)) this.startFileWatcher(rec);
    this.publish(rec); // title, activity and status now come from the file too
  }

  // ------------------------------------------------------------------ tailing

  /**
   * Known only from hooks: live while hooks keep coming, and while one of its permission requests is
   * held (a session blocked on a prompt sends no more hooks; unpublishing it would withdraw the
   * request from the phone).
   */
  private hookLive(rec: Rec): boolean {
    if ((this.hooks?.heldCount(rec.nativeId) ?? 0) > 0) return true;
    return !!rec.hook && !rec.hook.ended && Date.now() - rec.hook.at < HOOK_LIVE_MS;
  }

  private isActive(rec: Rec): boolean {
    return (
      !!rec.live ||
      this.hookLive(rec) ||
      !!rec.managed?.isLive ||
      this.watched.has(rec.nativeId) ||
      (this.hooks?.heldCount(rec.nativeId) ?? 0) > 0
    );
  }

  private async tailTick(): Promise<void> {
    if (this.tailRunning || this.disposed) return;
    this.tailRunning = true;
    try {
      const active = [...this.records.values()].filter((r) => this.isActive(r));
      await mapLimit(active, 4, (r) => this.catchUpRec(r));
      // Workflow / Agent cards of watched sessions follow their files (once per tick, about 1 s).
      const watched = active.filter((r) => this.watched.has(r.nativeId));
      await mapLimit(watched, 4, (r) => this.refreshCards(r).catch((e: unknown) => log.debug('claude: card refresh failed', e)));
    } finally {
      this.tailRunning = false;
    }
  }

  private scheduleCatchUp(nativeId: string): void {
    if (this.catchUpTimers.has(nativeId) || this.disposed) return;
    const t = setTimeout(() => {
      this.catchUpTimers.delete(nativeId);
      const rec = this.records.get(nativeId);
      if (rec) this.catchUpRec(rec).catch((e: unknown) => log.debug('claude: catch-up failed', e));
    }, 25);
    t.unref?.();
    this.catchUpTimers.set(nativeId, t);
  }

  private async catchUpRec(rec: Rec): Promise<void> {
    const watched = this.watched.has(rec.nativeId);
    const file = rec.file ?? (await this.ensureFile(rec, watched));
    if (!file) return;
    let result;
    try {
      result = await file.catchUp();
    } catch (e) {
      log.debug(`claude: tailing ${file.path} failed`, e);
      return;
    }
    this.dispatchCatchUp(rec, result);
    // A watched transcript that did not exist yet when the phone subscribed gets its watcher now.
    if (result.advanced && file.loaded && this.watched.has(rec.nativeId) && !this.fileWatchers.has(rec.nativeId)) this.startFileWatcher(rec);
  }

  /**
   * Hand what a read of the transcript consumed to everyone who needs it: held hook requests (tool
   * results supersede them), watching phones (item changes) and the session list. Every read that
   * consumes new lines comes through here, tail catch-ups and on-demand loads alike, or the lines it
   * took would never reach anyone.
   */
  private dispatchCatchUp(rec: Rec, result: CatchUpResult): void {
    if (!result.advanced) return;
    for (const r of result.toolResults) this.hooks?.onToolResult(rec.nativeId, r);
    const hub = this.hub;
    // Managed sessions stream items from the SDK; the file is only a source for everything else.
    if (hub && result.changes.length && this.watched.has(rec.nativeId) && !rec.managed) {
      const sid = `claude:${rec.nativeId}`;
      for (const c of result.changes) {
        const item = this.decorateCard(rec, c.item);
        if (item.tool?.orchestration) this.noteCardSent(rec, item);
        if (c.op === 'add') hub.addItem(sid, item);
        else hub.updateItem(sid, item);
      }
    }
    this.publish(rec);
  }

  /** Load (or bring up to date) a transcript's items, forwarding what the read consumed. */
  private async loadItems(owner: Rec, file: TranscriptFile): Promise<TranscriptItem[]> {
    const { mapper, result } = await file.loadWithChanges();
    this.dispatchCatchUp(owner, result);
    return mapper.list();
  }

  private async prepareWatch(rec: Rec): Promise<void> {
    const file = await this.ensureFile(rec, true);
    if (!this.watched.has(rec.nativeId) || this.disposed) return;
    if (!file) {
      if (!rec.managed) rec.awaitingFile = true; // the phone's transcript is empty until the file appears
      return;
    }
    await this.loadItems(rec, file); // from now on catch-ups yield item changes
    // The last phone may have left while the file loaded.
    if (this.watched.has(rec.nativeId) && !this.disposed) this.startFileWatcher(rec);
  }

  private startFileWatcher(rec: Rec): void {
    const id = rec.nativeId;
    if (!rec.path || this.fileWatchers.has(id) || this.opts.watchFiles === false || this.disposed) return;
    try {
      const w = fsWatch(rec.path, { persistent: false }, () => this.scheduleCatchUp(id));
      w.on('error', () => this.stopFileWatcher(id));
      this.fileWatchers.set(id, w);
    } catch {
      /* polling covers it */
    }
  }

  private stopFileWatcher(nativeId: string): void {
    const w = this.fileWatchers.get(nativeId);
    if (!w) return;
    this.fileWatchers.delete(nativeId);
    w.close();
  }

  private async transcriptItems(rec: Rec): Promise<{ items: TranscriptItem[]; owner: Rec }> {
    let owner = rec;
    let file = await this.ensureFile(rec, true);
    rec.awaitingFile = !file && !rec.managed;
    if (!file && rec.forkedFrom) {
      // A copy that has not run yet shows the conversation it continues.
      const parent = this.records.get(rec.forkedFrom);
      file = parent ? await this.ensureFile(parent, true) : undefined;
      if (parent) owner = parent;
    }
    let items: TranscriptItem[] = [];
    if (file) {
      items = await this.loadItems(owner, file);
      this.touchLoaded(owner.nativeId);
    }
    return { items: rec.managed ? mergeLive(items, rec.managed.recentItems()) : items, owner };
  }

  // ------------------------------------------------------------------ orchestration cards

  /** Where a session's sub-agent files are: its transcript path without `.jsonl`. */
  private sessionDir(rec: Rec): string | undefined {
    return rec.path?.endsWith('.jsonl') ? rec.path.slice(0, -'.jsonl'.length) : undefined;
  }

  /** Whether the process that runs this session's background work is alive. */
  private runsWork(rec: Rec): boolean {
    if (rec.managed) return rec.managed.isLive || rec.managed.state === 'starting';
    return this.control(rec) === 'observed';
  }

  /** Workflow / Agent calls of a session: from its loaded transcript and its live stream (which wins). */
  private orchRefs(rec: Rec): OrchRef[] {
    const byId = new Map<string, OrchRef>();
    for (const r of rec.file?.peekMapper()?.orchestrationRefs() ?? []) byId.set(r.id, { ...r });
    for (const r of rec.managed?.orchestrationRefs() ?? []) {
      const had = byId.get(r.id);
      const defined = Object.fromEntries(Object.entries(r).filter(([, v]) => v !== undefined)) as Partial<OrchRef>;
      byId.set(r.id, had ? { ...had, ...defined } : { ...r });
    }
    return [...byId.values()];
  }

  /** A card with what is known from disk laid over it. */
  private decorateCard(rec: Rec, item: TranscriptItem): TranscriptItem {
    if (!item.tool?.orchestration) return item;
    return this.tracker.decorate(this.sessionDir(rec), item, { live: this.runsWork(rec) });
  }

  /** A page whose cards are read from disk first (cards can be large: the page is cut after they are laid on). */
  private async withCards(rec: Rec, loaded: { items: TranscriptItem[]; owner: Rec }, pageOf: (items: TranscriptItem[]) => TranscriptPage): Promise<TranscriptPage> {
    const { items, owner } = loaded;
    const first = pageOf(items);
    const dir = this.sessionDir(owner);
    const wanted = new Set(first.items.filter((i) => i.tool?.orchestration).map((i) => i.id));
    if (!dir || wanted.size === 0) return first;
    const refs = this.orchRefs(owner)
      .concat(owner === rec ? [] : this.orchRefs(rec))
      .filter((r) => wanted.has(r.id));
    try {
      await this.tracker.refresh(dir, refs);
    } catch (e) {
      log.debug('claude: reading workflow files failed', e);
    }
    const live = this.runsWork(rec) || this.runsWork(owner);
    return pageOf(items.map((i) => (i.tool?.orchestration ? this.tracker.decorate(dir, i, { live }) : i)));
  }

  private noteCardSent(rec: Rec, item: TranscriptItem): void {
    this.cardsSent.set(`${rec.nativeId}\u0000${item.id}`, JSON.stringify(item));
  }

  /** Read the files of a watched session's unfinished cards and send the cards that changed. */
  private async refreshCards(rec: Rec): Promise<void> {
    const dir = this.sessionDir(rec);
    const hub = this.hub;
    if (!dir || !hub) return;
    const managed = rec.managed;
    const mapper = rec.file?.peekMapper();
    const now = Date.now();
    const refs = this.orchRefs(rec).filter((r) => {
      const o = (managed?.recentItem(r.id) ?? mapper?.get(r.id))?.tool?.orchestration;
      return this.tracker.needsRefresh(dir, r, o, now);
    });
    if (!refs.length) return;
    await this.tracker.refresh(dir, refs, now);
    if (!this.watched.has(rec.nativeId)) return;
    const sid = `claude:${rec.nativeId}`;
    for (const r of refs) {
      if (managed) {
        managed.refreshOrchestration(r.id); // the stream owns these items
        continue;
      }
      const base = mapper?.get(r.id);
      if (!base) continue;
      const item = this.decorateCard(rec, base);
      const key = `${rec.nativeId}\u0000${r.id}`;
      const json = JSON.stringify(item);
      if (this.cardsSent.get(key) === json) continue;
      this.cardsSent.set(key, json);
      hub.updateItem(sid, item);
    }
  }

  private forgetCards(rec: Rec): void {
    const prefix = `${rec.nativeId}\u0000`;
    for (const k of [...this.cardsSent.keys()]) if (k.startsWith(prefix)) this.cardsSent.delete(k);
  }

  /** Keep item caches for watched sessions plus a few recently viewed ones. */
  private touchLoaded(nativeId: string): void {
    const i = this.loadedLru.indexOf(nativeId);
    if (i >= 0) this.loadedLru.splice(i, 1);
    this.loadedLru.push(nativeId);
    const unwatched = this.loadedLru.filter((id) => !this.watched.has(id));
    for (const id of unwatched.slice(0, Math.max(0, unwatched.length - MAX_LOADED_UNWATCHED))) {
      this.records.get(id)?.file?.dropMapper();
      this.loadedLru.splice(this.loadedLru.indexOf(id), 1);
    }
  }

  // ------------------------------------------------------------------ publishing

  private control(rec: Rec): Session['control'] {
    if (rec.managed && rec.managed.state !== 'closed') return 'managed';
    if (rec.live || this.hookLive(rec)) return 'observed';
    return 'history';
  }

  private visible(rec: Rec): boolean {
    if (rec.managed || rec.live || this.hookLive(rec) || this.watched.has(rec.nativeId)) return true;
    if (!rec.inHistory && !rec.baton) return false;
    if (rec.baton) return true;
    const file = rec.file;
    return !!file?.isInitialized && hasConversation(file.meta.meta);
  }

  private sessionInput(rec: Rec): SessionInput {
    const control = this.control(rec);
    const m = rec.managed;
    const input: SessionInput = {
      nativeId: rec.nativeId,
      control,
      baton: rec.baton,
      meta: rec.file?.meta.meta ?? {},
      now: Date.now(),
    };
    if (m && control === 'managed') {
      input.managed = {
        cwd: m.cwd,
        status: m.status,
        mode: m.mode,
        model: m.model,
        turnStartedAt: m.turnStartedAt,
        lastActivity: m.lastActivity,
        lastEventAt: m.lastEventAt,
        createdAt: m.createdAt,
        usage: m.usage,
        progress: m.progress.progress(),
        ...(m.effort ? { effort: m.effort } : {}),
        ultracode: m.ultracode,
        ...(m.ultracodeSetAt !== undefined ? { ultracodeSetAt: m.ultracodeSetAt } : {}),
      };
      input.ultracodeSupported = this.ultracodeSupported;
    }
    if (rec.live) input.live = rec.live;
    if (rec.hook && control === 'observed') input.hook = rec.hook;
    const progress = rec.file?.meta.progress.progress();
    if (progress) input.progress = progress;
    if (rec.renamed) input.renamed = rec.renamed;
    if (rec.provisionalTitle) input.provisionalTitle = rec.provisionalTitle;
    if (rec.fileMtime !== undefined) input.fileMtime = rec.fileMtime;
    return input;
  }

  private publishAll(): void {
    for (const rec of [...this.records.values()]) this.publish(rec);
  }

  private publish(rec: Rec): void {
    const hub = this.hub;
    if (!hub || this.disposed) return;
    if (!this.visible(rec)) {
      this.unpublish(rec);
      // Keep records still being discovered (history) or active; forget the rest.
      if (!rec.inHistory && !rec.managed && !this.isActive(rec)) this.drop(rec);
      return;
    }
    const s = buildSession(this.sessionInput(rec));
    const json = JSON.stringify(s);
    if (json === rec.published) return;
    const prevStatus = rec.lastStatus;
    const prevControl = rec.lastControl;
    rec.published = json;
    rec.lastStatus = s.status;
    rec.lastControl = s.control;
    hub.upsertSession(s);
    if (s.control === 'observed' && prevControl === 'observed' && prevStatus && prevStatus !== s.status && !this.hooks?.hasHooks(rec.nativeId)) {
      this.transitionNotice(rec, s, prevStatus);
    }
  }

  private publishNow(rec: Rec): Session {
    this.publish(rec);
    const id = `claude:${rec.nativeId}`;
    return this.hub?.getSession(id) ?? buildSession(this.sessionInput(rec));
  }

  /** Notices for observed sessions without hooks, from registry/transcript state changes. */
  private transitionNotice(rec: Rec, s: Session, prev: SessionStatus): void {
    const hub = this.hub;
    if (!hub) return;
    const base = { sessionId: s.id };
    const project = hub.getSession(s.id)?.projectName ?? s.projectName;
    if (s.status === 'idle' && prev === 'running') {
      const body = rec.file?.meta.meta.lastAssistantText;
      hub.notice({ ...base, kind: 'turn_complete', level: 'success', title: `Claude finished · ${project}`, ...(body ? { body } : {}) });
    } else if (s.status === 'waiting') {
      hub.notice({ ...base, kind: 'needs_input', level: 'warning', title: `Claude needs your input · ${project}`, ...(s.waitingFor ? { body: s.waitingFor } : {}) });
    } else if (s.status === 'error') {
      hub.notice({ ...base, kind: 'error', level: 'error', title: `Claude hit an error · ${project}` });
    }
  }

  private unpublish(rec: Rec): void {
    if (rec.published) this.hub?.removeSession(`claude:${rec.nativeId}`);
    rec.published = undefined;
    rec.lastStatus = undefined;
    rec.lastControl = undefined;
  }

  private drop(rec: Rec): void {
    this.unpublish(rec);
    this.forgetCards(rec);
    const dir = this.sessionDir(rec);
    if (dir) this.tracker.forget(dir);
    this.stopFileWatcher(rec.nativeId);
    const t = this.catchUpTimers.get(rec.nativeId);
    if (t) clearTimeout(t);
    this.catchUpTimers.delete(rec.nativeId);
    const i = this.loadedLru.indexOf(rec.nativeId);
    if (i >= 0) this.loadedLru.splice(i, 1);
    this.records.delete(rec.nativeId);
  }

  // ------------------------------------------------------------------ managed sessions

  private createManagedHost(): ManagedHost {
    const self = this;
    return {
      get hub(): Hub {
        return self.requireHub();
      },
      sdk: () => self.sdk(),
      env: () => self.sessionEnv(),
      beforeOpen: (s) => self.beforeOpen(s),
      workspaceTrusted: (cwd) => self.trust.isTrusted(self.trustFolder(cwd)),
      changed: (s) => {
        const rec = self.records.get(s.nativeId);
        if (rec?.managed === s) self.publish(rec);
      },
      ended: (s, reason) => self.managedEnded(s, reason),
      rekeyed: (s, oldId) => self.managedRekeyed(s, oldId),
      models: (models) => self.setModels(models),
      projectName: (cwd) => self.projectLabel(cwd),
      decorate: (s, item) => {
        const rec = self.records.get(s.nativeId);
        return rec?.managed === s ? self.decorateCard(rec, item) : item;
      },
    };
  }

  private async beforeOpen(s: ManagedSession): Promise<void> {
    if (this.disposed) throw new BatonError('agent_unavailable', 'The bridge is shutting down');
    if (!this.opts.sdk && !this.bundle.binaryPath) {
      throw new BatonError('agent_unavailable', `Baton's bundled Claude Code is missing for ${process.platform}-${process.arch}`);
    }
    if (s.launchKind === 'resume') {
      await this.refreshRegistry(true);
      const entry = this.lastLive.get(s.nativeId);
      const closedAt = this.records.get(s.nativeId)?.closedAt;
      const ours = closedAt !== undefined && entry?.startedAt !== undefined && entry.startedAt <= closedAt;
      if (entry && !ours) {
        throw new BatonError('conflict', 'This session is open in another Claude Code window. Take it over again to continue in a copy.');
      }
    }
    const max = Math.max(1, this.opts.maxManaged ?? 6);
    const running = [...this.records.values()]
      .map((r) => r.managed)
      .filter((m): m is ManagedSession => !!m && m !== s && (m.isLive || m.state === 'starting'));
    if (running.length < max) return;
    // Never one whose background work (a workflow, a background agent) would die with it.
    const idle = running
      .filter((m) => m.isLive && (m.status === 'idle' || m.status === 'error') && !m.hasBackgroundWork)
      .sort((a, b) => a.lastEventAt - b.lastEventAt)[0];
    if (!idle) throw new BatonError('conflict', `Baton is already running ${max} Claude sessions on this computer. Stop one first.`);
    await idle.sleep();
  }

  private managedEnded(s: ManagedSession, reason: EndReason): void {
    const rec = this.records.get(s.nativeId);
    if (!rec || rec.managed !== s) return;
    rec.closedAt = Date.now();
    this.hub?.cancelApprovalsForSession(`claude:${s.nativeId}`, 'cancelled');
    if (reason === 'stopped') rec.managed = undefined;
    if (rec.renamed) void this.persistTitle(rec, s.cwd);
    this.publish(rec);
  }

  private managedRekeyed(s: ManagedSession, oldId: string): void {
    // The run goes on in the new conversation (same process, same folder): so does its fan-out record.
    this.hub?.rekeySession(`claude:${oldId}`, `claude:${s.nativeId}`);
    const old = this.records.get(oldId);
    if (old?.managed === s) {
      old.managed = undefined;
      old.closedAt = Date.now();
      this.publish(old);
    }
    const rec = this.ensureRec(s.nativeId);
    rec.managed = s;
    rec.baton = true;
    this.publish(rec);
  }

  /** A folder's project name in notices: the one phones list its sessions under (a fan-out checkout: its repository's). */
  private projectLabel(cwd: string | undefined): string {
    return this.hub?.projectNameOf(cwd) ?? projectName(cwd);
  }

  private async persistTitle(rec: Rec, cwd: string): Promise<void> {
    const title = rec.renamed;
    if (!title) return;
    try {
      const sdk = await this.sdk();
      await sdk.renameSession(rec.nativeId, title, cwd);
    } catch (e) {
      // The transcript may not exist yet (no message sent); the in-memory title still applies.
      log.debug(`claude: could not persist the title of ${rec.nativeId}`, e);
    }
  }

  private setModels(models: ModelInfo[]): void {
    const list: ModelOption[] = [];
    for (const m of models) {
      if (!m || typeof m.value !== 'string' || !m.value) continue;
      list.push({
        id: m.value,
        label: m.displayName || m.value,
        ...(m.description ? { description: m.description } : {}),
        ...(m.value === 'default' ? { isDefault: true } : {}),
      });
    }
    if (list.length) this.models = list;
  }

  private async reapIdle(): Promise<void> {
    const idleMs = this.opts.managedIdleMs ?? 30 * 60_000;
    const now = Date.now();
    const sleepy = [...this.records.values()]
      .map((r) => r.managed)
      .filter((m): m is ManagedSession => !!m && m.isLive && (m.status === 'idle' || m.status === 'error') && !m.hasBackgroundWork && now - m.lastEventAt > idleMs);
    await Promise.allSettled(sleepy.map((m) => m.sleep()));
  }

  private sdk(): Promise<ClaudeSdk> {
    if (this.opts.sdk) return Promise.resolve(this.opts.sdk);
    this.sdkPromise ??= loadRealSdk().then(
      (sdk) => {
        this.sdkLoaded = true;
        return sdk;
      },
      (e: unknown) => {
        this.sdkPromise = undefined;
        throw new BatonError('agent_unavailable', `The Claude Agent SDK could not be loaded: ${errorMessage(e)}`);
      },
    );
    return this.sdkPromise;
  }

  private sessionEnv(): Promise<Record<string, string | undefined>> {
    this.envPromise ??= (async () => {
      if (this.opts.sessionEnv) return this.opts.sessionEnv();
      const env: Record<string, string | undefined> = { ...process.env };
      delete env.CLAUDECODE; // the bridge itself may run inside a Claude Code session
      env.PATH = await loginShellPath();
      env.CLAUDE_AGENT_SDK_CLIENT_APP = `baton-bridge/${BRIDGE_VERSION}`;
      return env;
    })();
    return this.envPromise;
  }

  /** The folder whose Claude Code trust applies to `cwd` (see ClaudeAdapterOptions.trustRoot). */
  private trustFolder(cwd: string): string {
    try {
      return this.opts.trustRoot?.(cwd) ?? cwd;
    } catch {
      return cwd;
    }
  }

  private async resolveMode(requested: string | undefined, cwd: string): Promise<PermissionMode> {
    if (requested !== undefined && requested !== '') {
      if (!isPermissionMode(requested)) throw new BatonError('bad_request', `Unknown mode: ${requested}`);
      return requested;
    }
    try {
      const trusted = await this.trust.isTrusted(this.trustFolder(cwd)).catch(() => false);
      const mode = await (await this.sdk()).defaultMode(cwd, { trusted });
      if (isPermissionMode(mode)) return mode;
    } catch (e) {
      log.debug('claude: could not read the default permission mode', e);
    }
    return 'default';
  }

  // ------------------------------------------------------------------ hooks host

  private createHookHost(): HookHost {
    const self = this;
    return {
      get hub(): Hub {
        return self.requireHub();
      },
      presence: this.opts.presence,
      holdMs: this.opts.hookHoldMs,
      isManaged: (id) => {
        const m = self.records.get(id)?.managed;
        return !!m && (m.isLive || m.state === 'starting');
      },
      registryEntry: async (id, rescan) => {
        if (rescan) await self.refreshRegistry(true);
        return self.lastLive.get(id);
      },
      activity: (ev) => self.hookActivity(ev),
      heldChanged: (id, count) => {
        if (count > 0) self.scheduleCatchUp(id);
        // Held requests keep a hook-only session listed (hookLive); republish when that changes.
        const rec = self.records.get(id);
        if (rec) self.publish(rec);
      },
      projectName: (cwd) => self.projectLabel(cwd),
    };
  }

  private hookActivity(ev: HookActivity): void {
    if (this.disposed) return;
    const rec = this.ensureRec(ev.nativeId);
    const prev = rec.hook;
    rec.hook = {
      at: Date.now(),
      status: ev.status ?? (ev.discover ? 'idle' : prev?.status),
      cwd: ev.cwd ?? prev?.cwd,
      ended: ev.ended === true,
    };
    if (!rec.path && ev.transcriptPath) rec.path = acceptTranscriptPath(this.home, ev.transcriptPath);
    if (ev.discover || ev.ended) void this.refreshRegistry();
    this.scheduleCatchUp(ev.nativeId);
    this.publish(rec);
  }

  // ------------------------------------------------------------------ helpers

  private requireHub(): Hub {
    if (!this.hub) throw new BatonError('agent_unavailable', 'The Claude adapter is not initialised');
    return this.hub;
  }

  private requireReady(): void {
    this.requireHub();
    if (this.disposed) throw new BatonError('agent_unavailable', 'The bridge is shutting down');
  }

  private requireRec(nativeId: string): Rec {
    if (typeof nativeId !== 'string' || !isSafeSessionId(nativeId)) throw new BatonError('bad_request', 'Invalid session id');
    const rec = this.records.get(nativeId);
    if (!rec) throw new BatonError('not_found', 'Unknown Claude session');
    return rec;
  }

  private requireManaged(nativeId: string): ManagedSession {
    const rec = this.requireRec(nativeId);
    if (!rec.managed) throw new BatonError('not_controllable', 'Baton does not control this session. Take it over first.');
    return rec.managed;
  }
}

function clampLimit(limit: number): number {
  return Number.isFinite(limit) ? Math.min(2000, Math.max(1, Math.floor(limit))) : 200;
}

function parseEffort(v: string | undefined): (typeof EFFORT_LEVELS)[number] | undefined {
  if (v === undefined || v === '') return undefined;
  if (!isEffort(v)) throw new BatonError('bad_request', `Unknown effort level: ${v}`);
  return v;
}

/** `effortLevel` from the user's settings.json (read only), when it names a level. */
async function settingsEffort(home: string): Promise<string | undefined> {
  try {
    const raw = await fs.readFile(settingsPath(home), 'utf8');
    if (raw.length > 1024 * 1024) return undefined;
    const v: unknown = JSON.parse(raw);
    return isRecord(v) && isEffort(v.effortLevel) ? v.effortLevel : undefined;
  } catch {
    return undefined; // no settings file, or one being written
  }
}

async function assertDirectory(p: string, code: 'bad_request' | 'conflict'): Promise<void> {
  try {
    if ((await fs.stat(p)).isDirectory()) return;
  } catch {
    /* fall through */
  }
  throw new BatonError(code, `Folder does not exist: ${p}`);
}

// ------------------------------------------------------------------------------- hooks install

export interface HookInstallOptions {
  scriptPath: string;
  socketPath: string;
  /** CLI versions to gate events on (default: detected from PATH, the registry and Claude Desktop). */
  cliVersions?: string[];
  /** Home directory used for the `$HOME/...` form of the hook command (tests). */
  homeDir?: string;
  /** Timestamp for the backup name (tests). */
  now?: Date;
}

export interface HookInstallResult {
  settingsPath: string;
  backupPath?: string;
  events: string[];
}

/**
 * Install the relay script and merge Baton's hook entries into `<claudeHome>/settings.json`
 * (explicit user consent only). Aborts without changes when settings.json cannot be parsed.
 */
export async function installClaudeHooks(opts: HookInstallOptions, claudeHome?: string): Promise<HookInstallResult> {
  const home = resolveClaudeHome(claudeHome);
  const versions = opts.cliVersions ?? (await installedCliVersions(home));
  const specs = hookEventsFor(versions);
  const m = { scriptPath: opts.scriptPath, installPath: opts.scriptPath, homeDir: opts.homeDir };
  await checkSettings(home, specs, m); // refuse before writing anything
  await writeRelayScript(opts.scriptPath, opts.socketPath); // before settings point at it
  const r = await applyHooks(home, specs, { ...m, now: opts.now });
  return { settingsPath: r.settingsPath, ...(r.backupPath ? { backupPath: r.backupPath } : {}), events: specs.map((s) => s.event) };
}

/** Remove exactly Baton's hook entries. Resolves true when something was removed. */
export async function uninstallClaudeHooks(claudeHome?: string, opts: { scriptPath?: string; homeDir?: string; now?: Date } = {}): Promise<boolean> {
  const r = await applyHooks(resolveClaudeHome(claudeHome), [], { scriptPath: opts.scriptPath, homeDir: opts.homeDir, now: opts.now });
  return r.changed;
}

export function claudeHooksInstalled(claudeHome?: string, opts: { scriptPath?: string; homeDir?: string } = {}): boolean {
  return hooksInstalledSync(resolveClaudeHome(claudeHome), opts);
}
