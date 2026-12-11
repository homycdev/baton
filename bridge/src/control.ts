import fs from 'node:fs';
import http from 'node:http';
import { errnoCode } from './fsutil.js';
import { BodyTooLargeError, readJson, requestPath, sendJson } from './http-util.js';
import { log } from './log.js';
import { BatonError, type BridgeSettings, type MachineInfo } from './protocol.js';
import { closeServer, listenUnix, removeSocket, type SocketHandle } from './unix-socket.js';

/** What `baton status` shows about a running daemon. */
export interface BridgeStatus {
  pid: number;
  startedAt: number;
  version: string;
  machine: MachineInfo;
  settings: BridgeSettings;
  port: number;
  secure: boolean;
  fingerprint: string;
  hosts: string[];
  connections: number;
  devices: number;
  hookSocket: string;
  /** Set when the daemon runs as a launchd/systemd service. */
  managedBy?: 'launchd' | 'systemd';
  presence: { away: boolean; mode: string; idleSeconds: number | null; locked: boolean | null };
}

export interface PairingInfo {
  code: string;
  expiresAt: number;
  link: string;
  hosts: string[];
  fingerprint: string;
  port: number;
  machineId: string;
  name: string;
}

/** A paired phone as listed by `baton devices` (no token material). */
export interface DeviceSummary {
  id: string;
  name: string;
  model: string;
  platform: string;
  appVersion: string;
  pairedAt: number;
  lastSeenAt?: number;
  connected: boolean;
}

export interface HooksResult {
  settingsPath?: string;
  backupPath?: string;
  events?: string[];
  removed?: boolean;
  machine: MachineInfo;
}

/** Implemented by the Bridge. */
export interface ControlHandlers {
  status(): Promise<BridgeStatus>;
  createPairing(): Promise<PairingInfo>;
  devices(): DeviceSummary[];
  revokeDevice(id: string): boolean;
  installHooks(): Promise<HooksResult>;
  uninstallHooks(): Promise<HooksResult>;
  /** `baton rename`: as `machine.rename` from a phone (throws `bad_request` for an invalid name). */
  renameMachine(name: string): MachineInfo;
}

const MAX_BODY = 64 * 1024;

/**
 * Local control endpoint for the `baton` CLI: HTTP over `~/.baton/run/control.sock` (0600, in a 0700
 * directory, so only this user can reach it). Lets `baton pair`/`status`/`devices` work while the
 * daemon runs in the background.
 */
export class ControlServer {
  private readonly server: http.Server;
  private handle?: SocketHandle;

  constructor(
    private readonly socketPath: string,
    private readonly handlers: ControlHandlers,
  ) {
    this.server = http.createServer((req, res) => {
      this.route(req, res).catch((e: unknown) => {
        if (e instanceof BatonError && e.code !== 'internal') {
          log.debug(`control request ${req.method} ${req.url} refused: ${e.message}`);
          const status = e.code === 'not_found' ? 404 : e.code === 'bad_request' ? 400 : 409;
          sendJson(res, status, { error: e.code, message: e.message });
          return;
        }
        log.warn('control request failed', e);
        sendJson(res, 500, { error: 'internal', message: errorMessage(e) });
      });
    });
    this.server.requestTimeout = 30_000;
    this.server.on('clientError', (_err, socket) => socket.destroy());
  }

  async start(): Promise<void> {
    this.handle = await listenUnix(this.server, this.socketPath);
  }

  async close(): Promise<void> {
    const closing = closeServer(this.server);
    this.server.closeAllConnections();
    await closing;
    removeSocket(this.handle);
    this.handle = undefined;
  }

  private async route(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    const p = requestPath(req);
    const method = req.method ?? 'GET';
    const h = this.handlers;
    if (method === 'GET' && p === '/status') return sendJson(res, 200, await h.status());
    if (method === 'POST' && p === '/pair') return sendJson(res, 200, await h.createPairing());
    if (method === 'GET' && p === '/devices') return sendJson(res, 200, { devices: h.devices() });
    if (method === 'POST' && p === '/devices/revoke') {
      let body: unknown;
      try {
        body = await readJson(req, MAX_BODY);
      } catch (e) {
        return sendJson(res, e instanceof BodyTooLargeError ? 413 : 400, { error: 'bad_request' });
      }
      const id = body && typeof body === 'object' ? (body as { id?: unknown }).id : undefined;
      if (typeof id !== 'string' || !id) return sendJson(res, 400, { error: 'bad_request', message: 'id required' });
      if (!h.revokeDevice(id)) return sendJson(res, 404, { error: 'not_found', message: `No paired device ${id}` });
      return sendJson(res, 200, { revoked: true });
    }
    if (method === 'POST' && p === '/hooks/install') return sendJson(res, 200, await h.installHooks());
    if (method === 'POST' && p === '/hooks/uninstall') return sendJson(res, 200, await h.uninstallHooks());
    if (method === 'POST' && p === '/machine/rename') {
      let body: unknown;
      try {
        body = await readJson(req, MAX_BODY);
      } catch (e) {
        return sendJson(res, e instanceof BodyTooLargeError ? 413 : 400, { error: 'bad_request' });
      }
      const name = body && typeof body === 'object' ? (body as { name?: unknown }).name : undefined;
      if (typeof name !== 'string') return sendJson(res, 400, { error: 'bad_request', message: 'name required' });
      return sendJson(res, 200, { machine: h.renameMachine(name) });
    }
    req.resume();
    sendJson(res, 404, { error: 'not_found' });
  }
}

function errorMessage(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

/** The daemon is not running (no control socket, or nothing listening on it). */
export class DaemonNotRunningError extends Error {
  constructor(readonly socketPath: string) {
    super('The Baton bridge is not running');
    this.name = 'DaemonNotRunningError';
  }
}

export class ControlRequestError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly code?: string,
  ) {
    super(message);
    this.name = 'ControlRequestError';
  }
}

/** Client side, used by the CLI. */
export class ControlClient {
  constructor(
    readonly socketPath: string,
    private readonly timeoutMs = 15_000,
  ) {}

  /** True when a daemon answers on the control socket. */
  async isRunning(): Promise<boolean> {
    try {
      await this.status();
      return true;
    } catch (e) {
      if (e instanceof DaemonNotRunningError) return false;
      throw e;
    }
  }

  status(): Promise<BridgeStatus> {
    return this.request<BridgeStatus>('GET', '/status');
  }

  pair(): Promise<PairingInfo> {
    return this.request<PairingInfo>('POST', '/pair');
  }

  async devices(): Promise<DeviceSummary[]> {
    return (await this.request<{ devices: DeviceSummary[] }>('GET', '/devices')).devices;
  }

  async revoke(id: string): Promise<boolean> {
    try {
      await this.request('POST', '/devices/revoke', { id });
      return true;
    } catch (e) {
      if (e instanceof ControlRequestError && e.status === 404) return false;
      throw e;
    }
  }

  installHooks(): Promise<HooksResult> {
    return this.request<HooksResult>('POST', '/hooks/install', undefined, 60_000);
  }

  uninstallHooks(): Promise<HooksResult> {
    return this.request<HooksResult>('POST', '/hooks/uninstall', undefined, 60_000);
  }

  /** Rename the computer for every phone (`""` restores the host name). */
  async renameMachine(name: string): Promise<MachineInfo> {
    return (await this.request<{ machine: MachineInfo }>('POST', '/machine/rename', { name })).machine;
  }

  private request<T>(method: string, path: string, body?: unknown, timeoutMs = this.timeoutMs): Promise<T> {
    if (!fs.existsSync(this.socketPath)) return Promise.reject(new DaemonNotRunningError(this.socketPath));
    return new Promise<T>((resolve, reject) => {
      const payload = body === undefined ? undefined : JSON.stringify(body);
      const req = http.request(
        {
          socketPath: this.socketPath,
          path,
          method,
          headers: payload
            ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) }
            : { 'Content-Length': 0 },
          timeout: timeoutMs,
        },
        (res) => {
          const chunks: Buffer[] = [];
          res.on('data', (c: Buffer) => chunks.push(c));
          res.on('error', reject);
          res.on('end', () => {
            const text = Buffer.concat(chunks).toString('utf8');
            let json: unknown;
            try {
              json = text ? JSON.parse(text) : {};
            } catch {
              reject(new ControlRequestError(res.statusCode ?? 0, `Unexpected reply from the bridge: ${text.slice(0, 200)}`));
              return;
            }
            const status = res.statusCode ?? 0;
            if (status >= 200 && status < 300) {
              resolve(json as T);
              return;
            }
            const err = (json ?? {}) as { error?: string; message?: string };
            reject(new ControlRequestError(status, err.message ?? err.error ?? `HTTP ${status}`, err.error));
          });
        },
      );
      req.on('timeout', () => req.destroy(new ControlRequestError(0, 'The bridge did not answer in time')));
      req.on('error', (e) => {
        const code = errnoCode(e);
        if (code === 'ECONNREFUSED' || code === 'ENOENT' || code === 'ENOTSOCK') reject(new DaemonNotRunningError(this.socketPath));
        else reject(e);
      });
      if (payload) req.write(payload);
      req.end();
    });
  }
}
