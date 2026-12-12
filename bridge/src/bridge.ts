import { randomBytes } from 'node:crypto';
import { EventEmitter } from 'node:events';
import fs from 'node:fs';
import os from 'node:os';
import {
  ClaudeAdapter,
  claudeHooksInstalled,
  installClaudeHooks,
  uninstallClaudeHooks,
  type HookInstallOptions,
  type HookInstallResult,
} from './adapters/claude/index.js';
import { resolveClaudeHome } from './adapters/claude/paths.js';
import { globalConfigFiles, WorkspaceTrust } from './adapters/claude/trust.js';
import { CodexAdapter } from './adapters/codex/index.js';
import type { AgentAdapter } from './adapters/types.js';
import { findDeviceByToken } from './auth.js';
import { PresenceMonitor } from './away.js';
import { ConfigStore, isValidPort, validateMachineName, type DeviceRecord } from './config.js';
import {
  ControlServer,
  type BridgeStatus,
  type DeviceSummary,
  type HooksResult,
  type PairingInfo,
} from './control.js';
import { ensureDirSync } from './fsutil.js';
import { HookServer, type HookHandler } from './hook-server.js';
import { Hub } from './hub.js';
import { log } from './log.js';
import { MdnsAdvertiser, type MdnsOptions } from './mdns.js';
import { candidateHosts, type NetDeps } from './net.js';
import { PairingCodes, buildPairingLink, handlePairRequest, type PairDeviceInput } from './pairing.js';
import { batonPaths, type BatonPaths } from './paths.js';
import type { PresenceProbe } from './presence-probe.js';
import {
  BatonError,
  PROTOCOL_VERSION,
  type AgentInfo,
  type BridgeSettings,
  type MachineInfo,
  type OsKind,
} from './protocol.js';
import type { BridgeContext } from './rpc.js';
import { BridgeServer } from './server.js';
import { SERVICE_LABEL } from './service.js';
import { SessionMetaStore } from './session-meta.js';
import { ensureTls, type TlsMaterial } from './tls.js';
import { BRIDGE_VERSION } from './version.js';

/** Longest a held PermissionRequest waits for the phone (the installed hook timeout is 3600 s). */
export const HOOK_HOLD_MS = 3_580_000;

/** How often fan-out records of sessions that are long gone are forgotten. */
const META_PRUNE_INTERVAL_MS = 6 * 60 * 60 * 1000;

/** How often MachineInfo.hosts is re-read (Tailscale coming up, a new Wi-Fi address). */
const HOSTS_REFRESH_MS = 60_000;

function sameList(a: readonly string[], b: readonly string[]): boolean {
  return a.length === b.length && a.every((v, i) => v === b[i]);
}

/** Claude Code's workspace trust, read only (adapters/claude/trust.ts). */
export interface TrustChecker {
  isTrusted(dir: string): Promise<boolean>;
}

export interface ClaudeAdapterLike extends AgentAdapter, HookHandler {}

export interface CodexAdapterLike extends AgentAdapter {
  /** "Codex terminal control" (BridgeSettings.codexSharedServer). */
  setSharedServer?(enabled: boolean): Promise<void>;
}

/** Claude Code settings hooks ("Approve from phone"); injectable so tests never touch ~/.claude. */
export interface HookFunctions {
  install(opts: HookInstallOptions): Promise<HookInstallResult>;
  uninstall(): Promise<boolean>;
  /** Whether hooks relaying through `scriptPath` (this bridge's relay) are in place. */
  installed(opts?: { scriptPath?: string }): boolean;
}

export interface BridgeOptions {
  /** Defaults to `batonPaths()` (`$BATON_HOME` or `~/.baton`). */
  paths?: BatonPaths;
  /** Listen port; persisted when valid (1–65535). 0 picks a free port (not persisted). */
  port?: number;
  /** Machine name shown in the app; persisted. */
  name?: string;
  /** Plain HTTP/WS instead of HTTPS/WSS (development only). */
  insecure?: boolean;
  /** Bind address (default 0.0.0.0). */
  host?: string;
  /** Advertise over mDNS (default true). */
  mdns?: boolean;
  adapters?: { claude?: ClaudeAdapterLike; codex?: CodexAdapterLike };
  hooks?: HookFunctions;
  presenceProbe?: PresenceProbe;
  presencePollMs?: number;
  net?: NetDeps;
  pingIntervalMs?: number;
  /** How long start() waits for adapters before continuing without them (default 15 s). */
  adapterInitTimeoutMs?: number;
  /**
   * Claude Code's workspace trust for `Project.trusted`/`FsEntry.trusted`. Default: read from Claude
   * Code's global config like the Claude adapter does; `null`: not reported (tests).
   */
  workspaceTrust?: TrustChecker | null;
  /** mDNS seams for tests (Bonjour factory, interfaces, host name). */
  mdnsDeps?: Pick<MdnsOptions, 'createBonjour' | 'interfaces' | 'hostname' | 'watchIntervalMs'>;
}

export interface BridgeEvents {
  paired: [device: DeviceSummary];
  connected: [device: DeviceSummary];
  disconnected: [device: DeviceSummary];
  'agents-ready': [];
}

const DEFAULT_HOOKS: HookFunctions = {
  install: (opts) => installClaudeHooks(opts),
  uninstall: () => uninstallClaudeHooks(),
  installed: (opts) => claudeHooksInstalled(undefined, opts),
};

function osKind(): OsKind {
  if (process.platform === 'darwin') return 'macos';
  if (process.platform === 'win32') return 'windows';
  return 'linux';
}

function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

function delay(ms: number): { promise: Promise<void>; cancel: () => void } {
  let timer: NodeJS.Timeout | undefined;
  const promise = new Promise<void>((resolve) => {
    timer = setTimeout(resolve, ms);
    timer.unref();
  });
  return { promise, cancel: () => clearTimeout(timer) };
}

/**
 * The daemon: config, TLS, hub, adapters, phone server, hook relay, control socket, mDNS and
 * presence, wired together. Implements the BridgeContext the RPC layer runs against.
 */
export class Bridge extends EventEmitter<BridgeEvents> implements BridgeContext {
  readonly hub = new Hub();
  readonly paths: BatonPaths;
  readonly presence: PresenceMonitor;
  readonly startedAt = Date.now();
  readonly insecure: boolean;

  private readonly claude: ClaudeAdapterLike;
  private readonly codex: CodexAdapterLike;
  private readonly hooks: HookFunctions;
  private readonly codes = new PairingCodes();
  private readonly initErrors = new Map<string, string>();
  private tls?: TlsMaterial;
  private server?: BridgeServer;
  private hookServer?: HookServer;
  private controlServer?: ControlServer;
  private mdns?: MdnsAdvertiser;
  private lastMachineJson = '';
  private codexReady = false;
  private adaptersStarted = false;
  private codexShared: Promise<void> = Promise.resolve();
  private stopping?: Promise<void>;
  private configStore?: ConfigStore;
  private metaStore?: SessionMetaStore;
  private metaPruneTimer?: NodeJS.Timeout;
  /** Addresses phones can reach this bridge on (MachineInfo.hosts), refreshed in the background. */
  private hostList: string[] = [];
  private hostsTimer?: NodeJS.Timeout;
  private hostsRefresh?: Promise<void>;
  private readonly trust: TrustChecker | undefined;
  /** Devices being revoked: refused even while config.json cannot be written. */
  private readonly revoked = new Set<string>();

  private constructor(private readonly opts: BridgeOptions) {
    super();
    this.paths = opts.paths ?? batonPaths();
    this.insecure = !!opts.insecure;
    ensureDirSync(this.paths.home, 0o700);
    this.presence = new PresenceMonitor({
      settings: () => this.config.settings,
      probe: opts.presenceProbe,
      pollMs: opts.presencePollMs,
    });
    this.hooks = opts.hooks ?? DEFAULT_HOOKS;
    this.claude =
      opts.adapters?.claude ??
      new ClaudeAdapter({
        presence: this.presence,
        hookHoldMs: HOOK_HOLD_MS,
        // A fan-out worktree inherits the workspace trust of the repository it was checked out from.
        trustRoot: (cwd) => this.metaStore?.trustRootFor(cwd),
      });
    this.codex = opts.adapters?.codex ?? new CodexAdapter({ presence: this.presence, batonHome: this.paths.home });
    this.trust =
      opts.workspaceTrust === null ? undefined : (opts.workspaceTrust ?? new WorkspaceTrust(globalConfigFiles(resolveClaudeHome())));
  }

  /**
   * config.json, loaded once this process owns the control socket: a second `baton start` never
   * touches a running bridge's config, and a `baton devices revoke` that found no control socket
   * cannot be undone by a bridge that read the old device list just before (cli.ts re-checks).
   */
  get config(): ConfigStore {
    if (!this.configStore) throw new BatonError('conflict', 'The bridge is still starting; try again in a moment.');
    return this.configStore;
  }

  /** Start the bridge. On failure everything already started is stopped again. */
  static async start(opts: BridgeOptions = {}): Promise<Bridge> {
    const bridge = new Bridge(opts);
    try {
      await bridge.startInternal();
    } catch (e) {
      await bridge.stop().catch(() => undefined);
      throw e;
    }
    return bridge;
  }

  private async startInternal(): Promise<void> {
    const { opts } = this;

    // The control socket doubles as the "is another bridge running?" check, so it goes first:
    // nothing below may touch the config or the certificate of a bridge that is already running.
    this.controlServer = new ControlServer(this.paths.controlSocket, {
      status: () => this.status(),
      createPairing: () => this.createPairing(),
      devices: () => this.devices(),
      revokeDevice: (id) => this.revokeDevice(id),
      installHooks: () => this.installHooksDetailed(),
      uninstallHooks: () => this.uninstallHooksDetailed(),
      renameMachine: (name) => this.renameMachine(name),
    });
    await this.controlServer.start();
    this.configStore = ConfigStore.load(this.paths.configFile);
    // Like config.json, only the bridge that owns the control socket reads (and later rewrites) it.
    this.metaStore = SessionMetaStore.load(this.paths.sessionMetaFile);
    this.hub.useMetaStore(this.metaStore);

    if (opts.name !== undefined) this.config.setName(opts.name);
    if (opts.port !== undefined && isValidPort(opts.port)) this.config.setPort(opts.port);
    const port = opts.port ?? this.config.port;

    this.tls = await ensureTls(this.paths.tlsDir);
    if (this.tls.created) log.info(`generated TLS certificate in ${this.paths.tlsDir}`);

    this.hookServer = new HookServer({ socketPath: this.paths.hookSocket, handler: this.claude });
    await this.hookServer.start();

    await this.presence.start();
    this.presence.onChange(() => this.broadcastMachine());

    this.hub.registerAdapter(this.claude);
    this.hub.registerAdapter(this.codex);

    if (this.insecure) {
      log.warn('--insecure: serving plain HTTP/WS. Tokens and transcripts are not encrypted; use only for development.');
    }
    this.server = new BridgeServer({
      ctx: this,
      port,
      host: opts.host,
      tls: this.insecure ? undefined : { cert: this.tls.cert, key: this.tls.key },
      authenticate: (token) => this.authenticate(token),
      pair: (body, remote) =>
        handlePairRequest(body, remote, {
          codes: this.codes,
          createDevice: (device, tokenHash) => this.createDevice(device, tokenHash),
          machineInfo: () => this.machineInfo(),
        }),
      onConnectionChange: (deviceId, connected) => this.onConnectionChange(deviceId, connected),
      pingIntervalMs: opts.pingIntervalMs,
    });
    const bound = await this.server.listen();
    log.info(`listening on ${this.insecure ? 'http' : 'https'}://${formatHostForUrl(opts.host ?? '0.0.0.0')}:${bound}`);

    await this.refreshHosts();
    this.hostsTimer = setInterval(() => void this.refreshHosts(), HOSTS_REFRESH_MS);
    this.hostsTimer.unref();

    await this.initAdapters();

    if (opts.mdns !== false) {
      this.mdns = new MdnsAdvertiser({
        ...opts.mdnsDeps,
        machineId: this.config.machineId,
        name: this.config.name,
        port: bound,
        fingerprint: this.tls.fingerprint,
      });
      this.mdns.start();
    }
  }

  // ------------------------------------------------------------------------------- BridgeContext

  machineInfo(): MachineInfo {
    return {
      id: this.config.machineId,
      name: this.config.name,
      hostname: os.hostname(),
      os: osKind(),
      arch: os.arch(),
      bridgeVersion: BRIDGE_VERSION,
      protocol: PROTOCOL_VERSION,
      agents: { claude: this.agentInfo(this.claude), codex: this.agentInfo(this.codex) },
      away: this.presence.isAway(),
      hooksInstalled: this.hooksInstalled(),
      hosts: [...this.hostList],
    };
  }

  settings(): BridgeSettings {
    return this.config.settings;
  }

  updateSettings(patch: Partial<BridgeSettings>): BridgeSettings {
    const before = this.config.settings;
    const after = this.config.updateSettings(patch);
    if (JSON.stringify(before) !== JSON.stringify(after)) {
      log.info(`settings updated: ${JSON.stringify(after)}`);
      this.hub.broadcast('settings.updated', { settings: after });
    }
    // on/off apply synchronously; auto re-probes in the background.
    this.presence.reconfigure().catch((e: unknown) => log.warn('presence update failed', e));
    if (before.codexSharedServer !== after.codexSharedServer) this.applyCodexShared();
    this.broadcastMachine();
    return after;
  }

  async installHooks(): Promise<void> {
    await this.installHooksDetailed();
  }

  async uninstallHooks(): Promise<void> {
    await this.uninstallHooksDetailed();
  }

  /**
   * Rename this computer for every phone (`machine.rename`, `baton rename`): validated (throws
   * `bad_request`), saved in config.json, re-announced over mDNS and broadcast as `machine.updated`.
   * `""` restores the host name.
   */
  renameMachine(raw: string): MachineInfo {
    const name = validateMachineName(raw);
    const before = this.config.name;
    const after = this.config.setName(name);
    if (after !== before) {
      log.info(`this computer is now called "${after}"`);
      void this.mdns?.rename(after);
    }
    this.broadcastMachine();
    return this.machineInfo();
  }

  /** Isolated fan-out runs get their git worktrees here (PROTOCOL §6). */
  get worktreesDir(): string {
    return this.paths.worktreesDir;
  }

  /** Claude Code's workspace trust of `dir`; undefined when unknown or when Claude Code is not available here. */
  async workspaceTrusted(dir: string): Promise<boolean | undefined> {
    if (!this.trust || !this.agentInfo(this.claude).available) return undefined;
    return this.trust.isTrusted(dir);
  }

  // ------------------------------------------------------------------------------- operations

  /** Install Baton's Claude Code hooks (explicit user action only). */
  async installHooksDetailed(): Promise<HooksResult> {
    let result: HookInstallResult;
    try {
      result = await this.hooks.install({ scriptPath: this.paths.hookScript, socketPath: this.paths.hookSocket });
    } catch (e) {
      if (e instanceof BatonError) throw e;
      log.warn('installing Claude Code hooks failed', e);
      throw new BatonError('internal', `Could not install the Claude Code hooks: ${errorText(e)}`);
    }
    log.info(`Claude Code hooks installed in ${result.settingsPath}${result.backupPath ? ` (backup: ${result.backupPath})` : ''}`);
    this.broadcastMachine();
    return { ...result, machine: this.machineInfo() };
  }

  async uninstallHooksDetailed(): Promise<HooksResult> {
    let removed: boolean;
    try {
      removed = await this.hooks.uninstall();
    } catch (e) {
      if (e instanceof BatonError) throw e;
      log.warn('removing Claude Code hooks failed', e);
      throw new BatonError('internal', `Could not remove the Claude Code hooks: ${errorText(e)}`);
    }
    log.info(removed ? 'Claude Code hooks removed' : 'no Claude Code hooks to remove');
    this.broadcastMachine();
    return { removed, machine: this.machineInfo() };
  }

  /** The bound port (after start). */
  get port(): number {
    return this.server?.port ?? this.config.port;
  }

  get fingerprint(): string {
    return this.tls?.fingerprint ?? '';
  }

  /** Candidate addresses for the phone, best first. */
  async hosts(): Promise<string[]> {
    // Bound to one specific address (--host): only that address can reach the bridge.
    const bind = this.opts.host;
    if (bind && !WILDCARD_HOSTS.has(bind)) return [bind];
    const hosts = await candidateHosts(this.opts.net).catch(() => [] as string[]);
    return hosts.length ? hosts : [os.hostname()];
  }

  /** A fresh one-time pairing code and link. */
  async createPairing(): Promise<PairingInfo> {
    if (!this.server?.port || !this.tls) throw new BatonError('conflict', 'The bridge is still starting; try again in a moment.');
    const { code, expiresAt } = this.codes.create();
    const hosts = await this.hosts();
    const info = {
      machineId: this.config.machineId,
      name: this.config.name,
      code,
      fingerprint: this.fingerprint,
      port: this.port,
      hosts,
    };
    return { ...info, expiresAt, link: buildPairingLink({ ...info, insecure: this.insecure }) };
  }

  devices(): DeviceSummary[] {
    const connected = this.server?.connectedDeviceIds() ?? new Set<string>();
    return this.config.devices().map((d) => summarize(d, connected.has(d.id)));
  }

  /**
   * Forget a device and close its connections. Fails closed: the device is cut off and refused
   * before config.json is written, and stays refused (for this run) when that write fails; the
   * error then reaches the caller and the device stays listed so the revoke can be retried.
   */
  revokeDevice(id: string): boolean {
    const device = this.config.getDevice(id);
    if (!device) return false;
    this.revoked.add(id);
    const closed = this.server?.disconnectDevice(id) ?? 0;
    try {
      this.config.removeDevice(id);
    } catch (e) {
      log.error(`could not save the revocation of ${device.name} (${id}); it stays disconnected until the bridge restarts`, e);
      throw e;
    }
    this.revoked.delete(id);
    log.info(`revoked ${device.name} (${id})${closed ? `, closed ${closed} connection(s)` : ''}`);
    return true;
  }

  async status(): Promise<BridgeStatus> {
    const svc = process.env.BATON_SERVICE;
    const managedBy =
      svc === 'launchd' || process.env.XPC_SERVICE_NAME === SERVICE_LABEL
        ? ('launchd' as const)
        : svc === 'systemd'
          ? ('systemd' as const)
          : undefined;
    return {
      pid: process.pid,
      startedAt: this.startedAt,
      version: BRIDGE_VERSION,
      machine: this.machineInfo(),
      settings: this.config.settings,
      port: this.port,
      secure: !this.insecure,
      fingerprint: this.fingerprint,
      hosts: await this.hosts(),
      connections: this.server?.connectionCount() ?? 0,
      devices: this.config.devices().length,
      hookSocket: this.paths.hookSocket,
      managedBy,
      presence: this.presence.snapshot(),
    };
  }

  /** Graceful shutdown: phones, adapters, sockets. Safe to call more than once. */
  stop(): Promise<void> {
    if (!this.stopping) this.stopping = this.stopInternal();
    return this.stopping;
  }

  private async stopInternal(): Promise<void> {
    log.info('shutting down');
    if (this.metaPruneTimer) clearInterval(this.metaPruneTimer);
    this.metaPruneTimer = undefined;
    if (this.hostsTimer) clearInterval(this.hostsTimer);
    this.hostsTimer = undefined;
    this.presence.stop();
    await this.mdns?.stop().catch((e: unknown) => log.debug('mDNS stop failed', e));
    // Held hook requests get "no decision" so Claude Code's own dialogs carry on.
    this.hub.cancelAllApprovals('cancelled');
    await this.server?.close().catch((e: unknown) => log.warn('closing the phone server failed', e));
    await this.disposeAdapters();
    await this.hookServer?.close().catch((e: unknown) => log.warn('closing the hook relay failed', e));
    await this.controlServer?.close().catch((e: unknown) => log.warn('closing the control socket failed', e));
    this.configStore?.dispose();
    log.info('stopped');
  }

  // ------------------------------------------------------------------------------- internals

  private async initAdapters(): Promise<void> {
    this.adaptersStarted = true;
    const timeoutMs = this.opts.adapterInitTimeoutMs ?? 15_000;
    const all = Promise.allSettled([this.initAdapter(this.claude), this.initAdapter(this.codex)]).then(() =>
      this.startMetaPruning(),
    );
    const timer = delay(timeoutMs);
    const finished = await Promise.race([all.then(() => true), timer.promise.then(() => false)]);
    timer.cancel();
    if (finished) this.emit('agents-ready');
    else {
      log.warn(`agents still starting after ${Math.round(timeoutMs / 1000)} s; continuing`);
      void all.then(() => this.emit('agents-ready'));
    }
  }

  private async initAdapter(adapter: AgentAdapter): Promise<void> {
    const started = Date.now();
    let ok = false;
    try {
      await adapter.init(this.hub);
      ok = true;
      const info = this.agentInfo(adapter);
      if (info.available) log.info(`${adapter.agent}: ready in ${Date.now() - started} ms${info.version ? ` (${info.version})` : ''}`);
      else log.info(`${adapter.agent}: not available${info.error ? ` – ${info.error}` : ''}`);
    } catch (e) {
      this.initErrors.set(adapter.agent, errorText(e));
      log.error(`${adapter.agent} adapter failed to start`, e);
    }
    if (ok && adapter === this.codex && !this.stopping) {
      this.codexReady = true;
      this.applyCodexShared();
    }
    this.broadcastMachine();
  }

  /** Once the adapters listed their sessions: forget long-gone fan-out records now and every few hours. */
  private startMetaPruning(): void {
    if (this.stopping || this.metaPruneTimer) return;
    this.pruneMeta();
    this.metaPruneTimer = setInterval(() => this.pruneMeta(), META_PRUNE_INTERVAL_MS);
    this.metaPruneTimer.unref();
  }

  /** Forget fan-out records of sessions no adapter listed for 30 days (worktrees still on disk stay). */
  pruneMeta(): number {
    const store = this.metaStore;
    if (!store) return 0;
    try {
      const dropped = store.prune({ isListed: (id) => !!this.hub.getBaseSession(id), exists: (p) => fs.existsSync(p) });
      if (dropped) log.info(`forgot ${dropped} fan-out record(s) of sessions that are long gone`);
      return dropped;
    } catch (e) {
      log.warn('could not prune fan-out records', e);
      return 0;
    }
  }

  /** Tell the Codex adapter the saved "Codex terminal control" setting (serialized). */
  private applyCodexShared(): void {
    if (!this.codexReady || typeof this.codex.setSharedServer !== 'function') return;
    const enabled = this.config.settings.codexSharedServer;
    this.codexShared = this.codexShared
      .then(() => (this.stopping ? undefined : this.codex.setSharedServer!(enabled)))
      .catch((e: unknown) => {
        log.warn(`could not turn Codex terminal control ${enabled ? 'on' : 'off'}`, e);
        this.hub.notice({
          kind: 'error',
          level: 'error',
          title: `Codex terminal control could not be turned ${enabled ? 'on' : 'off'}`,
          body: errorText(e),
        });
      });
  }

  private async disposeAdapters(): Promise<void> {
    if (!this.adaptersStarted) return;
    const all = Promise.allSettled(
      [this.claude, this.codex].map(async (a) => {
        try {
          await a.dispose();
        } catch (e) {
          log.warn(`${a.agent}: dispose failed`, e);
        }
      }),
    );
    const timer = delay(5_000);
    await Promise.race([all, timer.promise]);
    timer.cancel();
  }

  private agentInfo(adapter: AgentAdapter): AgentInfo {
    let info: AgentInfo;
    try {
      info = adapter.info();
    } catch (e) {
      return { available: false, error: errorText(e), models: [], modes: [] };
    }
    const initError = this.initErrors.get(adapter.agent);
    if (initError && !info.error) return { ...info, available: false, error: `Failed to start: ${initError}` };
    return info;
  }

  private hooksInstalled(): boolean {
    try {
      return this.hooks.installed({ scriptPath: this.paths.hookScript });
    } catch (e) {
      log.debug('could not read Claude Code hook state', e);
      return false;
    }
  }

  /**
   * Re-read the addresses phones can use (one run at a time). A change, such as Tailscale coming up
   * or a new Wi-Fi address, reaches connected phones as `machine.updated`; they keep the list so the
   * computer stays reachable when they leave the local network.
   */
  refreshHosts(): Promise<void> {
    if (this.hostsRefresh) return this.hostsRefresh;
    this.hostsRefresh = this.hosts()
      .then((hosts) => {
        if (this.stopping || sameList(hosts, this.hostList)) return;
        this.hostList = hosts;
        log.debug(`reachable at ${hosts.join(', ')}`);
        this.broadcastMachine();
      })
      .catch((e: unknown) => log.debug('could not list this computer\'s addresses', e))
      .finally(() => {
        this.hostsRefresh = undefined;
      });
    return this.hostsRefresh;
  }

  /** Broadcast `machine.updated` when anything in MachineInfo changed since the last broadcast. */
  private broadcastMachine(): void {
    const machine = this.machineInfo();
    const json = JSON.stringify(machine);
    if (json === this.lastMachineJson) return;
    this.lastMachineJson = json;
    this.hub.broadcast('machine.updated', { machine });
  }

  private authenticate(token: string): { deviceId: string; deviceName: string } | null {
    const match = findDeviceByToken(this.config.deviceHashes(), token);
    if (!match || this.revoked.has(match.id)) return null;
    return { deviceId: match.id, deviceName: this.config.getDevice(match.id)?.name ?? 'Phone' };
  }

  private createDevice(device: PairDeviceInput, tokenHash: string): string {
    const id = `dev_${randomBytes(6).toString('hex')}`;
    const rec = this.config.addDevice({ id, ...device, tokenHash });
    log.info(`paired ${rec.name}${rec.model && rec.model !== rec.name ? ` (${rec.model})` : ''} as ${id}`);
    this.emit('paired', summarize(rec, false));
    return id;
  }

  private onConnectionChange(deviceId: string, connected: boolean): void {
    if (!this.configStore) return;
    this.config.touchDevice(deviceId);
    const rec = this.config.getDevice(deviceId);
    if (!rec) return;
    const stillConnected = this.server?.connectedDeviceIds().has(deviceId) ?? false;
    this.emit(connected ? 'connected' : 'disconnected', summarize(rec, connected || stillConnected));
    // A phone that just (re)connected gets current addresses without waiting for the next refresh.
    if (connected) void this.refreshHosts();
  }
}

function summarize(d: DeviceRecord, connected: boolean): DeviceSummary {
  return {
    id: d.id,
    name: d.name,
    model: d.model,
    platform: d.platform,
    appVersion: d.appVersion,
    pairedAt: d.pairedAt,
    lastSeenAt: d.lastSeenAt,
    connected,
  };
}

/**
 * Stop the bridge gracefully on SIGINT/SIGTERM (a second signal exits at once). Returns a function
 * that removes the handlers.
 */
export function stopOnSignals(bridge: Bridge, onStopped: (code: number) => void): () => void {
  let stopping = false;
  const handler = (signal: NodeJS.Signals): void => {
    if (stopping) {
      log.warn(`${signal} again; exiting now`);
      onStopped(130);
      return;
    }
    stopping = true;
    log.info(`${signal} received`);
    bridge
      .stop()
      .catch((e: unknown) => log.error('shutdown failed', e))
      .finally(() => onStopped(0));
  };
  process.on('SIGINT', handler);
  process.on('SIGTERM', handler);
  process.on('SIGHUP', handler);
  return () => {
    process.off('SIGINT', handler);
    process.off('SIGTERM', handler);
    process.off('SIGHUP', handler);
  };
}

const WILDCARD_HOSTS = new Set(['0.0.0.0', '::', '[::]']);

/** Bracket IPv6 literals for use in a URL. */
function formatHostForUrl(host: string): string {
  return host.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
}
