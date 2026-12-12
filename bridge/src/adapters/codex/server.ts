/**
 * One `codex app-server` connection and its process lifecycle (docs/research/codex-protocol.md
 * §9.1, §9.6):
 *
 *   - `private`: the bridge spawns `codex app-server` (stdio) as its child. Never binds a socket.
 *   - `shared`: "terminal control". Attach to a live server on Codex's default control socket
 *     (`$CODEX_HOME/app-server-control/app-server-control.sock`), or spawn
 *     `codex app-server --listen unix://` detached (pidfile in ~/.baton/run) and connect over
 *     WebSocket-on-Unix-socket. Terminal `codex` sessions started afterwards attach to it.
 *
 * Both run `initialize` + `initialized`, reconnect with backoff (1, 2, 5, 10, 30 s by default)
 * after a crash or socket close, and report through {@link CodexServerHooks}. A server Baton did
 * not start is never killed.
 */
import { execFile, spawn, type ChildProcess, type ChildProcessWithoutNullStreams } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { log } from '../../log.js';
import type { InitializeParams, InitializeResponse, RequestId } from './generated/app-server.js';
import { ERR_METHOD_NOT_FOUND, RpcConnection, type RequestOptions, type Transport } from './rpc.js';
import { StdioTransport, WsTransport } from './transport.js';
import { errnoCode, errorMessage, isRecord, shortId, sleep } from './util.js';

export type ServerKind = 'private' | 'shared';

export interface CodexServerHooks {
  /** Connected and initialized. `reconnected` is false only for the very first connection. */
  ready(server: CodexServer, reconnected: boolean, init: InitializeResponse): void;
  /** An established connection was lost (crash, socket close). Pending requests are already rejected. */
  lost(server: CodexServer, reason: string): void;
  notification(server: CodexServer, method: string, params: unknown): void;
  request(server: CodexServer, id: RequestId, method: string, params: unknown): void;
  /** A connection attempt failed. `fatal`: the binary is gone; no further attempts are made. */
  failed(server: CodexServer, message: string, fatal: boolean): void;
}

export interface CodexServerConfig {
  kind: ServerKind;
  binary: string;
  env: NodeJS.ProcessEnv;
  clientVersion: string;
  optOutNotificationMethods: string[];
  reconnectDelaysMs: number[];
  requestTimeoutMs: number;
  initializeTimeoutMs: number;
  /** shared: Codex's default control socket. */
  socketPath?: string;
  /** shared: pidfile describing a server Baton spawned. */
  pidFile?: string;
  /** shared: stdout/stderr of a server Baton spawns. */
  logFile?: string;
  /** shared: how long a freshly spawned server may take to accept connections. */
  sharedStartTimeoutMs?: number;
}

export class ServerNotReadyError extends Error {
  constructor(detail?: string) {
    super(detail ? `Codex is not ready: ${detail}` : 'Codex is not ready yet');
    this.name = 'ServerNotReadyError';
  }
}

type State = 'idle' | 'connecting' | 'ready' | 'backoff' | 'closed' | 'disposed';

interface PidRecord {
  pid: number;
  socketPath: string;
  binary: string;
  startedAt: number;
}

interface Waiter {
  resolve: () => void;
  reject: (e: Error) => void;
  timer: NodeJS.Timeout;
}

const LOG_ROTATE_BYTES = 10 * 1024 * 1024;

export const CLIENT_NAME = 'baton_bridge';

let epochCounter = 0;
function newEpoch(): string {
  epochCounter = (epochCounter + 1) % 1296;
  return `${Date.now().toString(36)}${epochCounter.toString(36).padStart(2, '0')}${shortId().slice(0, 3)}`;
}

function processAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return errnoCode(e) === 'EPERM';
  }
}

function processArgs(pid: number): Promise<string | undefined> {
  return new Promise((resolve) => {
    execFile('ps', ['-o', 'args=', '-p', String(pid)], { timeout: 3000, windowsHide: true }, (err, stdout) => {
      resolve(err ? undefined : String(stdout).trim() || undefined);
    });
  });
}

/** True when `pid` is alive and looks like `codex app-server --listen …`. Guards against pid reuse. */
async function isCodexListener(pid: number): Promise<boolean> {
  if (!Number.isInteger(pid) || pid <= 1 || !processAlive(pid)) return false;
  const args = await processArgs(pid);
  return !!args && args.includes('app-server') && args.includes('--listen');
}

export class CodexServer {
  readonly kind: ServerKind;
  readonly label: string;
  /** Changes with every connection; approval ids embed it so they never repeat across restarts. */
  epoch = '';
  /** Server process id when known (private child, or a shared server Baton spawned). */
  pid: number | undefined;
  /** shared: Baton spawned the listening process (and may stop it). */
  owned = false;
  /** No new work is routed here; it is being drained or released. */
  retiring = false;
  autoReconnect = true;
  lastError: string | undefined;

  private state: State = 'idle';
  private rpc: RpcConnection | undefined;
  private transport: Transport | undefined;
  private child: ChildProcess | undefined;
  private sharedChild: ChildProcess | undefined;
  private sharedChildExited = false;
  private attempt = 0;
  private consecutiveFailures = 0;
  private everReady = false;
  private readyAt = 0;
  private timer: NodeJS.Timeout | undefined;
  private readonly waiters = new Set<Waiter>();
  private connectSeq = 0;
  private recycling = false;

  constructor(
    private readonly config: CodexServerConfig,
    private readonly hooks: CodexServerHooks,
  ) {
    this.kind = config.kind;
    this.label = config.kind === 'private' ? 'codex' : 'codex-shared';
  }

  get isReady(): boolean {
    return this.state === 'ready' && !!this.rpc && !this.rpc.closed;
  }

  get isDisposed(): boolean {
    return this.state === 'disposed';
  }

  /** Neither connected nor trying to connect (fatal failure, or no auto-reconnect). */
  get isDead(): boolean {
    return this.state === 'closed' || this.state === 'disposed';
  }

  /** Begin connecting in the background. */
  start(): void {
    if (this.state !== 'idle' && this.state !== 'closed') return;
    void this.connect();
  }

  waitReady(timeoutMs: number): Promise<void> {
    if (this.isReady) return Promise.resolve();
    if (this.isDead) return Promise.reject(new ServerNotReadyError(this.lastError ?? 'the connection is closed'));
    return new Promise((resolve, reject) => {
      const w: Waiter = {
        resolve,
        reject,
        timer: setTimeout(() => {
          this.waiters.delete(w);
          reject(new ServerNotReadyError(this.lastError ?? 'still starting'));
        }, timeoutMs),
      };
      w.timer.unref?.();
      this.waiters.add(w);
    });
  }

  request<T>(method: string, params?: unknown, opts?: RequestOptions): Promise<T> {
    const rpc = this.rpc;
    if (!rpc || !this.isReady) return Promise.reject(new ServerNotReadyError(this.lastError));
    return rpc.request<T>(method, params, opts);
  }

  respond(id: RequestId, result: unknown): boolean {
    return this.rpc?.respond(id, result) ?? false;
  }

  respondError(id: RequestId, code: number, message: string): boolean {
    return this.rpc?.respondError(id, code, message) ?? false;
  }

  /** The stdio child's recent stderr (private mode), for error messages. */
  stderrTail(): string {
    return this.transport instanceof StdioTransport ? this.transport.stderrTail() : '';
  }

  /**
   * Private mode: restart the child to release the writer locks of threads it still has loaded
   * (§3.8). Subscribed threads are resumed by the `ready(reconnected=true)` hook.
   */
  async recycle(): Promise<void> {
    if (this.kind !== 'private' || this.isDisposed || !this.isReady) return;
    this.recycling = true;
    try {
      const rpc = this.rpc;
      this.rpc = undefined;
      this.epoch = '';
      rpc?.close('recycling');
      await this.killChild();
      this.attempt = 0;
      if (!this.isDisposed) await this.connect();
    } finally {
      this.recycling = false;
    }
  }

  /**
   * Close the connection. Private: the child is terminated (running turns are lost). Shared: the
   * listening process is stopped only with `stopProcess` and only if Baton spawned it; with
   * `drainOnly` it gets one SIGTERM, which codex takes as "finish the running turns, then exit".
   */
  async dispose(opts: { stopProcess?: boolean; drainOnly?: boolean } = {}): Promise<void> {
    if (this.state === 'disposed') return;
    this.state = 'disposed';
    this.connectSeq++;
    if (this.timer) clearTimeout(this.timer);
    this.timer = undefined;
    this.rejectWaiters(new ServerNotReadyError('the connection was closed'));
    const rpc = this.rpc;
    this.rpc = undefined;
    this.epoch = '';
    rpc?.close('disposed');
    if (this.kind === 'private') {
      await this.killChild();
    } else if (opts.stopProcess && this.owned) {
      await this.stopSharedProcess(!opts.drainOnly);
    }
  }

  // ------------------------------------------------------------------------------------------

  private async connect(): Promise<void> {
    const seq = ++this.connectSeq;
    this.state = 'connecting';
    let transport: Transport | undefined;
    try {
      transport = this.kind === 'private' ? await this.spawnPrivate() : await this.connectShared();
      if (seq !== this.connectSeq || this.isDisposed) {
        transport.close('superseded');
        if (this.kind === 'private') await this.killChild();
        return;
      }
      this.transport = transport;
      const epoch = newEpoch();
      const rpc: RpcConnection = new RpcConnection(
        transport,
        {
          onNotification: (method, params) => {
            if (this.rpc === rpc && this.state === 'ready') this.hooks.notification(this, method, params);
          },
          onRequest: (id, method, params) => {
            if (this.rpc === rpc && this.state === 'ready') this.hooks.request(this, id, method, params);
            else rpc.respondError(id, ERR_METHOD_NOT_FOUND, 'client is not ready');
          },
          onClose: (reason) => this.onRpcClose(rpc, reason),
        },
        { timeoutMs: this.config.requestTimeoutMs, label: this.label },
      );
      this.rpc = rpc;
      const params: InitializeParams = {
        clientInfo: { name: CLIENT_NAME, title: 'Baton', version: this.config.clientVersion },
        capabilities: {
          experimentalApi: true,
          requestAttestation: false,
          optOutNotificationMethods: this.config.optOutNotificationMethods,
        },
      };
      const init = await rpc.request<InitializeResponse>('initialize', params, {
        timeoutMs: this.config.initializeTimeoutMs,
        retryOverload: true,
      });
      if (seq !== this.connectSeq || this.isDisposed || rpc.closed) {
        if (!rpc.closed) rpc.close('superseded');
        return;
      }
      rpc.notify('initialized');
      this.epoch = epoch;
      this.state = 'ready';
      this.readyAt = Date.now();
      const reconnected = this.everReady;
      this.everReady = true;
      this.consecutiveFailures = 0;
      this.lastError = undefined;
      for (const w of [...this.waiters]) {
        clearTimeout(w.timer);
        this.waiters.delete(w);
        w.resolve();
      }
      log.info(`${this.label}: connected${this.pid ? ` (pid ${this.pid})` : ''}${reconnected ? ' (reconnected)' : ''}`);
      try {
        this.hooks.ready(this, reconnected, isRecord(init) ? init : ({} as InitializeResponse));
      } catch (e) {
        log.warn(`${this.label}: ready hook threw`, e);
      }
    } catch (e) {
      if (seq !== this.connectSeq || this.isDisposed) return;
      const fatal = this.kind === 'private' && errnoCode(e) === 'ENOENT';
      const tail = this.stderrTail().split('\n').filter(Boolean).slice(-1)[0];
      const message = `${errorMessage(e)}${tail ? ` — ${tail}` : ''}`;
      const rpc = this.rpc;
      this.rpc = undefined;
      this.epoch = '';
      rpc?.close('connect failed');
      if (!rpc) transport?.close('connect failed');
      if (this.kind === 'private') await this.killChild();
      if (seq !== this.connectSeq || this.isDisposed) return;
      this.lastError = message;
      this.consecutiveFailures++;
      log.warn(`${this.label}: could not connect: ${message}`);
      try {
        this.hooks.failed(this, message, fatal);
      } catch (err) {
        log.warn(`${this.label}: failed hook threw`, err);
      }
      if (fatal || this.retiring || !this.autoReconnect) {
        this.state = 'closed';
        this.rejectWaiters(new ServerNotReadyError(message));
        return;
      }
      this.scheduleReconnect();
    }
  }

  private onRpcClose(rpc: RpcConnection, reason: string): void {
    if (this.rpc !== rpc) return;
    // Failures during the handshake are handled by connect().
    if (this.state !== 'ready') return;
    this.rpc = undefined;
    this.epoch = '';
    if (this.recycling) return;
    if (this.kind === 'private') void this.killChild();
    this.lastError = `codex app-server ${reason}`;
    log.warn(`${this.label}: connection lost (${reason})`);
    // A connection that was healthy for a while starts the backoff from the beginning.
    if (Date.now() - this.readyAt > 60_000) this.attempt = 0;
    const willReconnect = !this.retiring && this.autoReconnect;
    this.state = willReconnect ? 'backoff' : 'closed';
    try {
      this.hooks.lost(this, reason);
    } catch (e) {
      log.warn(`${this.label}: lost hook threw`, e);
    }
    if (this.isDisposed) return;
    if (!willReconnect) {
      this.state = 'closed';
      this.rejectWaiters(new ServerNotReadyError(this.lastError));
      return;
    }
    this.scheduleReconnect();
  }

  private scheduleReconnect(): void {
    if (this.isDisposed) return;
    const delays = this.config.reconnectDelaysMs.length ? this.config.reconnectDelaysMs : [1000];
    let delay = delays[Math.min(this.attempt, delays.length - 1)];
    // Persistent failure (broken install, incompatible binary): slow down instead of looping.
    if (this.consecutiveFailures >= 10) delay = Math.max(delay, 5 * 60_000);
    this.attempt++;
    this.state = 'backoff';
    if (this.timer) clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      this.timer = undefined;
      if (this.state === 'backoff') void this.connect();
    }, delay);
    this.timer.unref?.();
  }

  private rejectWaiters(e: Error): void {
    for (const w of [...this.waiters]) {
      clearTimeout(w.timer);
      this.waiters.delete(w);
      w.reject(e);
    }
  }

  // ------------------------------------------------------------------------------- private mode

  private spawnPrivate(): Promise<StdioTransport> {
    return new Promise((resolve, reject) => {
      let child: ChildProcessWithoutNullStreams;
      try {
        child = spawn(this.config.binary, ['app-server'], {
          stdio: ['pipe', 'pipe', 'pipe'],
          env: this.config.env,
          cwd: os.homedir(),
          windowsHide: true,
        });
      } catch (e) {
        reject(e);
        return;
      }
      const onError = (e: Error): void => reject(e);
      child.once('error', onError);
      child.once('spawn', () => {
        child.off('error', onError);
        this.child = child;
        this.pid = child.pid;
        resolve(new StdioTransport(child, this.label));
      });
    });
  }

  private killChild(): Promise<void> {
    const child = this.child;
    this.child = undefined;
    if (!child || child.exitCode !== null || child.signalCode !== null) return Promise.resolve();
    return new Promise((resolve) => {
      let t1: NodeJS.Timeout | undefined;
      let t2: NodeJS.Timeout | undefined;
      const done = (): void => {
        if (t1) clearTimeout(t1);
        if (t2) clearTimeout(t2);
        resolve();
      };
      child.once('exit', done);
      try {
        child.stdin?.end();
      } catch {
        /* ignore */
      }
      t1 = setTimeout(() => {
        try {
          child.kill('SIGTERM');
        } catch {
          /* ignore */
        }
      }, 1500);
      t2 = setTimeout(() => {
        try {
          child.kill('SIGKILL');
        } catch {
          /* ignore */
        }
        done();
      }, 6000);
    });
  }

  // -------------------------------------------------------------------------------- shared mode

  private async connectShared(): Promise<Transport> {
    const sock = this.config.socketPath;
    if (!sock) throw new Error('no control socket path');
    try {
      const t = await WsTransport.connect(sock, 2000, this.label);
      await this.adoptExistingListener();
      return t;
    } catch (e) {
      log.debug(`${this.label}: no live server on the control socket (${errnoCode(e) ?? errorMessage(e)})`);
    }
    if (this.isDisposed) throw new Error('disposed');
    if (!this.sharedChild || this.sharedChildExited) await this.spawnShared();
    const deadline = Date.now() + (this.config.sharedStartTimeoutMs ?? 15_000);
    let last: unknown;
    while (Date.now() < deadline) {
      if (this.isDisposed) throw new Error('disposed');
      if (this.sharedChildExited) throw new Error(`codex app-server --listen exited during startup${this.sharedLogTail()}`);
      try {
        return await WsTransport.connect(sock, 1000, this.label);
      } catch (e) {
        last = e;
        await sleep(150);
      }
    }
    throw new Error(`the shared codex app-server did not accept connections (${errorMessage(last)})${this.sharedLogTail()}`);
  }

  /** Attached to a live listener: it is ours only if our pidfile names it (and it still looks like codex). */
  private async adoptExistingListener(): Promise<void> {
    if (this.sharedChild && !this.sharedChildExited && this.owned) return;
    const rec = this.readPidFile();
    if (rec && rec.socketPath === this.config.socketPath && (await isCodexListener(rec.pid))) {
      this.owned = true;
      this.pid = rec.pid;
      return;
    }
    this.owned = false;
    this.pid = undefined;
    if (rec) this.removePidFile();
  }

  private async spawnShared(): Promise<void> {
    let fd: number | undefined;
    const logFile = this.config.logFile;
    if (logFile) {
      try {
        fs.mkdirSync(path.dirname(logFile), { recursive: true, mode: 0o700 });
        try {
          if (fs.statSync(logFile).size > LOG_ROTATE_BYTES) fs.renameSync(logFile, `${logFile}.1`);
        } catch {
          /* no log yet */
        }
        fd = fs.openSync(logFile, 'a', 0o600);
      } catch (e) {
        log.debug(`${this.label}: cannot open ${logFile}`, e);
      }
    }
    let child: ChildProcess;
    try {
      child = spawn(this.config.binary, ['app-server', '--listen', 'unix://'], {
        detached: true,
        stdio: ['ignore', fd ?? 'ignore', fd ?? 'ignore'],
        env: this.config.env,
        cwd: os.homedir(),
        windowsHide: true,
      });
    } finally {
      if (fd !== undefined) fs.closeSync(fd);
    }
    await new Promise<void>((resolve, reject) => {
      child.once('spawn', () => resolve());
      child.once('error', (e) => reject(e));
    });
    child.unref();
    this.sharedChild = child;
    this.sharedChildExited = false;
    child.once('exit', () => {
      if (this.sharedChild === child) this.sharedChildExited = true;
    });
    this.owned = true;
    this.pid = child.pid;
    if (child.pid) {
      this.writePidFile({
        pid: child.pid,
        socketPath: this.config.socketPath ?? '',
        binary: this.config.binary,
        startedAt: Date.now(),
      });
    }
    log.info(`${this.label}: started codex app-server --listen unix:// (pid ${child.pid ?? '?'})`);
  }

  /**
   * Stop the shared server Baton spawned (callers checked that nothing else is attached). Codex
   * takes the first SIGTERM as a graceful drain that can wait indefinitely, so a second SIGTERM
   * follows and SIGKILL is the last resort; the pid is re-checked before each signal. About 3.5 s at
   * most, inside the bridge's 5 s shutdown budget. Without `escalate` (a turn is still running) it
   * sends the first SIGTERM only: codex exits by itself once the turn is done, and the pidfile stays
   * so a bridge started meanwhile can adopt it.
   */
  private async stopSharedProcess(escalate = true): Promise<void> {
    const pid = this.pid;
    if (!pid || !this.owned) return;
    if (!(await isCodexListener(pid))) {
      this.removePidFile();
      return;
    }
    if (!escalate) {
      log.info(`${this.label}: asking the shared codex app-server (pid ${pid}) to exit once its running turns finish`);
      try {
        process.kill(pid, 'SIGTERM');
      } catch (e) {
        log.debug(`${this.label}: SIGTERM failed`, e);
      }
      this.owned = false;
      return;
    }
    log.info(`${this.label}: stopping the shared codex app-server (pid ${pid})`);
    const steps: readonly (readonly [NodeJS.Signals, number])[] = [
      ['SIGTERM', 1500],
      ['SIGTERM', 1500],
      ['SIGKILL', 500],
    ];
    for (const [i, [signal, waitMs]] of steps.entries()) {
      if (i > 0 && !(await isCodexListener(pid))) break;
      try {
        process.kill(pid, signal);
      } catch (e) {
        log.debug(`${this.label}: ${signal} failed`, e);
      }
      const deadline = Date.now() + waitMs;
      while (Date.now() < deadline && processAlive(pid)) await sleep(100);
      if (!processAlive(pid)) break;
    }
    if (processAlive(pid)) log.warn(`${this.label}: pid ${pid} did not exit; leaving it running`);
    else this.removePidFile();
    this.owned = false;
  }

  private sharedLogTail(): string {
    const f = this.config.logFile;
    if (!f) return '';
    try {
      const data = fs.readFileSync(f, 'utf8');
      const last = data.split('\n').filter((l) => l.trim()).slice(-1)[0];
      return last ? ` — ${last.slice(0, 300)}` : '';
    } catch {
      return '';
    }
  }

  private readPidFile(): PidRecord | undefined {
    const f = this.config.pidFile;
    if (!f) return undefined;
    try {
      const v: unknown = JSON.parse(fs.readFileSync(f, 'utf8'));
      if (isRecord(v) && typeof v.pid === 'number' && typeof v.socketPath === 'string') {
        return {
          pid: v.pid,
          socketPath: v.socketPath,
          binary: typeof v.binary === 'string' ? v.binary : '',
          startedAt: typeof v.startedAt === 'number' ? v.startedAt : 0,
        };
      }
    } catch {
      /* missing or corrupt */
    }
    return undefined;
  }

  private writePidFile(rec: PidRecord): void {
    const f = this.config.pidFile;
    if (!f) return;
    try {
      fs.mkdirSync(path.dirname(f), { recursive: true, mode: 0o700 });
      const tmp = `${f}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify(rec), { mode: 0o600 });
      fs.renameSync(tmp, f);
    } catch (e) {
      log.warn(`${this.label}: cannot write ${f}`, e);
    }
  }

  private removePidFile(): void {
    const f = this.config.pidFile;
    if (!f) return;
    try {
      fs.unlinkSync(f);
    } catch {
      /* already gone */
    }
  }
}
