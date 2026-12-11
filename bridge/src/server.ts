import http from 'node:http';
import https from 'node:https';
import type { AddressInfo, Socket } from 'node:net';
import type { Duplex } from 'node:stream';
import { WebSocketServer, type WebSocket } from 'ws';
import { parseBearer } from './auth.js';
import { BodyTooLargeError, readBody, requestPath, sendJson } from './http-util.js';
import { log } from './log.js';
import type { PairResponse } from './pairing.js';
import { PROTOCOL_VERSION } from './protocol.js';
import { remoteKey } from './rate-limit.js';
import type { BridgeContext } from './rpc.js';
import { WsConnection } from './ws-connection.js';

export interface AuthenticatedDevice {
  deviceId: string;
  deviceName: string;
}

export interface BridgeServerOptions {
  ctx: BridgeContext;
  port: number;
  /** Bind address (default `0.0.0.0`). */
  host?: string;
  /** PEM cert/key; omit to serve plain HTTP/WS (`--insecure`, development only). */
  tls?: { cert: string; key: string };
  /** Resolve a bearer token to a paired device, or null. */
  authenticate(token: string): AuthenticatedDevice | null;
  /** `POST /pair`. */
  pair(body: unknown, remoteAddress: string | undefined): PairResponse;
  /** A device's first connection opened / last connection closed (and every change in between). */
  onConnectionChange?(deviceId: string, connected: boolean): void;
  pingIntervalMs?: number;
  maxPayloadBytes?: number;
  maxBufferedBytes?: number;
  requestTimeoutMs?: number;
}

const PAIR_BODY_MAX = 16 * 1024;
const AUTH_LOG_INTERVAL_MS = 60_000;
/** Longest close() waits for the listener after every socket was destroyed. */
const CLOSE_DEADLINE_MS = 2_000;

const STATUS_TEXT: Record<number, string> = {
  401: 'Unauthorized',
  404: 'Not Found',
  503: 'Service Unavailable',
};

/** Write a minimal HTTP error on a not-yet-upgraded socket and close it. */
function rejectUpgrade(socket: Duplex, status: number, extraHeaders: Record<string, string> = {}): void {
  if (socket.destroyed) return;
  const body = JSON.stringify({ error: status === 401 ? 'unauthorized' : status === 404 ? 'not_found' : 'unavailable' });
  const headers = {
    Connection: 'close',
    'Content-Type': 'application/json',
    'Content-Length': String(Buffer.byteLength(body)),
    ...extraHeaders,
  };
  const head = Object.entries(headers)
    .map(([k, v]) => `${k}: ${v}\r\n`)
    .join('');
  socket.once('finish', () => socket.destroy());
  socket.end(`HTTP/1.1 ${status} ${STATUS_TEXT[status] ?? 'Error'}\r\n${head}\r\n${body}`);
}

/**
 * The phone-facing server: one HTTPS (or, with `--insecure`, HTTP) listener on the bridge port with
 * `GET /` (liveness), `POST /pair`, and the WebSocket at `/ws`, authenticated by bearer token before
 * the upgrade.
 */
export class BridgeServer {
  private readonly server: http.Server | https.Server;
  private readonly wss: WebSocketServer;
  private readonly conns = new Set<WsConnection>();
  /** Every TCP socket, also those still in the TLS handshake (closeAllConnections() misses those). */
  private readonly sockets = new Set<Socket>();
  private readonly authLogAt = new Map<string, number>();
  private readonly pairLog = new Map<string, { at: number; suppressed: number }>();
  private pingTimer?: NodeJS.Timeout;
  private closing = false;
  private nextId = 1;
  private boundPort = 0;

  constructor(private readonly opts: BridgeServerOptions) {
    const onRequest = (req: http.IncomingMessage, res: http.ServerResponse): void => {
      this.onRequest(req, res).catch((e: unknown) => {
        log.warn('HTTP request failed', e);
        sendJson(res, 500, { error: 'internal' });
      });
    };
    this.server = opts.tls
      ? https.createServer({ cert: opts.tls.cert, key: opts.tls.key, minVersion: 'TLSv1.2' }, onRequest)
      : http.createServer(onRequest);
    this.server.headersTimeout = 15_000;
    this.server.requestTimeout = 30_000;
    this.server.keepAliveTimeout = 5_000;
    this.server.on('connection', (socket: Socket) => {
      this.sockets.add(socket);
      socket.once('close', () => this.sockets.delete(socket));
    });
    this.server.on('upgrade', (req: http.IncomingMessage, socket: Duplex, head: Buffer) => this.onUpgrade(req, socket, head));
    this.server.on('clientError', (err, socket) => {
      log.debug('client error', err.message);
      socket.destroy();
    });
    this.server.on('tlsClientError', (err: Error) => log.debug('TLS handshake failed', err.message));
    this.wss = new WebSocketServer({
      noServer: true,
      maxPayload: opts.maxPayloadBytes ?? 1024 * 1024,
      perMessageDeflate: false,
      clientTracking: false,
    });
  }

  get secure(): boolean {
    return !!this.opts.tls;
  }

  /** The bound port (useful with port 0). */
  get port(): number {
    return this.boundPort;
  }

  listen(): Promise<number> {
    return new Promise((resolve, reject) => {
      const onError = (e: NodeJS.ErrnoException): void => {
        this.server.off('listening', onListening);
        if (e.code === 'EADDRINUSE') {
          reject(new Error(`Port ${this.opts.port} is already in use. Is another Baton bridge running? (try "baton status")`));
        } else if (e.code === 'EACCES') {
          reject(new Error(`Not allowed to listen on port ${this.opts.port}`));
        } else reject(e);
      };
      const onListening = (): void => {
        this.server.off('error', onError);
        this.server.on('error', (e) => log.error('server error', e));
        this.boundPort = (this.server.address() as AddressInfo).port;
        this.startPing();
        resolve(this.boundPort);
      };
      this.server.once('error', onError);
      this.server.once('listening', onListening);
      this.server.listen(this.opts.port, this.opts.host ?? '0.0.0.0');
    });
  }

  connectionCount(): number {
    return this.conns.size;
  }

  connectedDeviceIds(): Set<string> {
    return new Set([...this.conns].map((c) => c.info.deviceId));
  }

  /** Close every socket of a device (e.g. after revoking it). Returns how many were closed. */
  disconnectDevice(deviceId: string, code = 4001, reason = 'Device revoked'): number {
    let n = 0;
    for (const c of this.conns) {
      if (c.info.deviceId !== deviceId) continue;
      c.close(code, reason);
      const ws = c.ws;
      setTimeout(() => ws.terminate(), 1000).unref();
      n++;
    }
    return n;
  }

  async close(): Promise<void> {
    if (this.closing) return;
    this.closing = true;
    if (this.pingTimer) clearInterval(this.pingTimer);
    this.pingTimer = undefined;
    for (const c of this.conns) c.close(1001, 'Bridge shutting down');
    const closed = new Promise<void>((resolve) => {
      if (!this.server.listening) resolve();
      else this.server.close(() => resolve());
    });
    this.server.closeIdleConnections();
    const deadline = Date.now() + 1500;
    while (this.conns.size > 0 && Date.now() < deadline) await new Promise((r) => setTimeout(r, 50));
    for (const c of this.conns) c.ws.terminate();
    this.server.closeAllConnections();
    // A client stuck in the TLS handshake is not an HTTP connection yet; it would hold close() for
    // up to the 120 s handshake timeout and with it the rest of the shutdown.
    for (const s of this.sockets) s.destroy();
    this.wss.close();
    let timer: NodeJS.Timeout | undefined;
    await Promise.race([closed, new Promise<void>((r) => (timer = setTimeout(r, CLOSE_DEADLINE_MS)))]);
    clearTimeout(timer);
  }

  // ------------------------------------------------------------------------------- HTTP

  private async onRequest(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    const p = requestPath(req);
    if (p === '/') {
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        req.resume();
        return sendJson(res, 405, { error: 'method_not_allowed' }, { Allow: 'GET, HEAD' });
      }
      return sendJson(res, 200, { name: 'baton-bridge', protocol: PROTOCOL_VERSION });
    }
    if (p === '/pair') {
      if (req.method !== 'POST') {
        req.resume();
        return sendJson(res, 405, { error: 'method_not_allowed' }, { Allow: 'POST' });
      }
      return this.onPair(req, res);
    }
    req.resume();
    if (p === '/ws') return sendJson(res, 426, { error: 'upgrade_required' }, { Upgrade: 'websocket' });
    sendJson(res, 404, { error: 'not_found' });
  }

  private async onPair(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    let body: unknown;
    try {
      const buf = await readBody(req, PAIR_BODY_MAX);
      try {
        body = buf.length ? (JSON.parse(buf.toString('utf8')) as unknown) : undefined;
      } catch {
        body = undefined; // counted as an attempt and answered 400 below
      }
    } catch (e) {
      if (e instanceof BodyTooLargeError) return sendJson(res, 413, { error: 'too_large' }, { Connection: 'close' });
      throw e;
    }
    const remote = req.socket.remoteAddress;
    const out = this.opts.pair(body, remote);
    if (out.status === 200) log.debug(`pairing request from ${remote ?? 'unknown address'} accepted`);
    else this.logPairRejection(remote, out.status);
    sendJson(res, out.status, out.body, out.headers);
  }

  /**
   * At most one line per address and minute (with a count of what was left out): an unauthenticated
   * peer must not be able to fill the disk through the service log.
   */
  private logPairRejection(address: string | undefined, status: number): void {
    const key = remoteKey(address);
    const now = Date.now();
    const prev = this.pairLog.get(key);
    if (prev && now - prev.at < AUTH_LOG_INTERVAL_MS) {
      prev.suppressed++;
      return;
    }
    if (!prev && this.pairLog.size >= 1000) this.pairLog.clear();
    this.pairLog.set(key, { at: now, suppressed: 0 });
    const more = prev?.suppressed ? `; ${prev.suppressed} more rejected since the last report` : '';
    log.info(`pairing attempt from ${address ?? 'unknown address'} rejected (${status})${more}`);
  }

  // ------------------------------------------------------------------------------- WebSocket

  private onUpgrade(req: http.IncomingMessage, socket: Duplex, head: Buffer): void {
    socket.on('error', (e) => log.debug('upgrade socket error', e.message));
    if (this.closing) return rejectUpgrade(socket, 503);
    if (requestPath(req) !== '/ws') return rejectUpgrade(socket, 404);
    const token = parseBearer(req.headers.authorization);
    const device = token ? this.opts.authenticate(token) : null;
    if (!device) {
      this.logAuthFailure(req.socket.remoteAddress, token ? 'unknown or revoked token' : 'missing bearer token');
      return rejectUpgrade(socket, 401, { 'WWW-Authenticate': 'Bearer' });
    }
    this.wss.handleUpgrade(req, socket, head, (ws) => this.onConnection(ws, req, device));
  }

  private onConnection(ws: WebSocket, req: http.IncomingMessage, device: AuthenticatedDevice): void {
    const conn = new WsConnection(
      ws,
      {
        id: `c${this.nextId++}`,
        deviceId: device.deviceId,
        deviceName: device.deviceName,
        remoteAddress: req.socket.remoteAddress ?? 'unknown',
      },
      this.opts.ctx,
      {
        maxBufferedBytes: this.opts.maxBufferedBytes ?? 8 * 1024 * 1024,
        requestTimeoutMs: this.opts.requestTimeoutMs ?? 120_000,
        maxInFlight: 64,
        maxQueuedEvents: 10_000,
      },
    );
    if (this.closing) {
      conn.close(1001, 'Bridge shutting down');
      return;
    }
    this.conns.add(conn);
    log.info(`${conn.id}: ${device.deviceName} connected from ${conn.info.remoteAddress}`);
    this.notifyConnection(device.deviceId, true);
    ws.on('message', (data, isBinary) => {
      // Nothing a phone sends may throw into the socket's emitter (that would end the process).
      try {
        conn.handleMessage(data, isBinary);
      } catch (e) {
        log.warn(`${conn.id}: could not handle a frame`, e);
        conn.protocolViolation('frame handling failed');
      }
    });
    // Either side may ping (PROTOCOL §1): a phone that pings us is alive even when our own ping's
    // pong is stuck behind a large frame.
    const alive = (): void => {
      conn.alive = true;
    };
    ws.on('pong', alive);
    ws.on('ping', alive);
    ws.on('error', (e) => log.debug(`${conn.id}: socket error: ${e.message}`));
    ws.on('close', (code) => {
      conn.onClosed();
      this.conns.delete(conn);
      log.info(`${conn.id}: ${device.deviceName} disconnected (${code})`);
      this.notifyConnection(device.deviceId, false);
    });
  }

  private notifyConnection(deviceId: string, connected: boolean): void {
    try {
      this.opts.onConnectionChange?.(deviceId, connected);
    } catch (e) {
      log.warn('connection listener failed', e);
    }
  }

  private startPing(): void {
    const interval = this.opts.pingIntervalMs ?? 20_000;
    this.pingTimer = setInterval(() => {
      for (const c of this.conns) {
        if (!c.alive) {
          c.terminate('no pong within the ping interval');
          continue;
        }
        c.alive = false;
        try {
          c.ws.ping();
        } catch {
          /* closing */
        }
      }
    }, interval);
    this.pingTimer.unref();
  }

  private logAuthFailure(address: string | undefined, why: string): void {
    const key = remoteKey(address);
    const now = Date.now();
    if ((this.authLogAt.get(key) ?? 0) + AUTH_LOG_INTERVAL_MS > now) return;
    this.authLogAt.set(key, now);
    if (this.authLogAt.size > 1000) this.authLogAt.clear();
    log.warn(`rejected WebSocket from ${address ?? 'unknown address'}: ${why}`);
  }
}
