import http from 'node:http';
import { BodyTooLargeError, readBody, requestPath, sendEmpty, sendJson } from './http-util.js';
import { log } from './log.js';
import { closeServer, listenUnix, removeSocket, type SocketHandle } from './unix-socket.js';

/** Implemented by the Claude adapter (`ClaudeAdapter.handleHook`). */
export interface HookHandler {
  handleHook(event: string, payload: unknown, opts: { managedHint?: string; signal: AbortSignal }): Promise<unknown>;
}

export interface HookServerOptions {
  socketPath: string;
  handler: HookHandler;
  /** Largest accepted hook body (default 1 MiB). */
  maxBodyBytes?: number;
  /** Most PermissionRequests held at once; extra ones get "no decision" at once (default 256). */
  maxHeld?: number;
}

const BLOCKING_EVENT = 'PermissionRequest';
const EVENT_NAME = /^[A-Za-z][A-Za-z0-9]{0,63}$/;
const NEVER_ABORTED = new AbortController().signal;

/**
 * HTTP over the Unix socket `~/.baton/run/hook.sock`, fed by the `baton-hook` relay script that Claude
 * Code runs for each hook (docs/research/claude-control.md E.4):
 *
 * - `POST /hooks/PermissionRequest` → awaits the handler; `200` + JSON for a decision, `200` + empty
 *   body for "no decision" (also on any failure: Claude Code must never be blocked by Baton).
 * - `POST /hooks/<other>` → `204` immediately; the handler runs afterwards and its result is ignored.
 */
export class HookServer {
  private readonly server: http.Server;
  private readonly maxBody: number;
  private readonly maxHeld: number;
  private handle?: SocketHandle;
  private readonly held = new Map<http.ServerResponse, AbortController>();

  constructor(private readonly opts: HookServerOptions) {
    this.maxBody = opts.maxBodyBytes ?? 1024 * 1024;
    this.maxHeld = opts.maxHeld ?? 256;
    this.server = http.createServer((req, res) => {
      this.onRequest(req, res).catch((e: unknown) => {
        log.warn('hook request failed', e);
        sendEmpty(res, 200);
      });
    });
    // A held PermissionRequest may legitimately wait ~59 minutes for the phone.
    this.server.requestTimeout = 0;
    this.server.headersTimeout = 10_000;
    this.server.keepAliveTimeout = 5_000;
    this.server.on('clientError', (err, socket) => {
      log.debug('hook client error', err.message);
      socket.destroy();
    });
  }

  get socketPath(): string {
    return this.opts.socketPath;
  }

  /** Number of PermissionRequests currently waiting for a decision. */
  heldCount(): number {
    return this.held.size;
  }

  async start(): Promise<void> {
    this.handle = await listenUnix(this.server, this.opts.socketPath);
    log.info(`hook relay listening on ${this.opts.socketPath}`);
  }

  /** Answer every held request with "no decision", stop listening and remove the socket. */
  async close(): Promise<void> {
    for (const [res, ctrl] of this.held) {
      ctrl.abort();
      sendEmpty(res, 200);
    }
    this.held.clear();
    const closing = closeServer(this.server);
    this.server.closeAllConnections();
    await closing;
    removeSocket(this.handle);
    this.handle = undefined;
  }

  private async onRequest(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    const m = /^\/hooks\/([^/]+)$/.exec(requestPath(req));
    const event = m?.[1] ? safeDecode(m[1]) : '';
    if (req.method !== 'POST' || !EVENT_NAME.test(event)) {
      req.resume();
      sendJson(res, 404, { error: 'not_found' });
      return;
    }
    const blocking = event === BLOCKING_EVENT;
    const managedHint = headerValue(req.headers['x-baton-managed']);

    let payload: unknown;
    try {
      const body = await readBody(req, this.maxBody);
      payload = body.length ? (JSON.parse(body.toString('utf8')) as unknown) : {};
    } catch (e) {
      if (e instanceof BodyTooLargeError) {
        log.warn(`hook ${event}: body larger than ${this.maxBody} bytes ignored`);
        // The relay treats any non-2xx as "no decision"; close so the unread body is discarded.
        sendEmpty(res, 413, { Connection: 'close' });
      } else {
        log.warn(`hook ${event}: unreadable body (${(e as Error).message})`);
        sendEmpty(res, blocking ? 200 : 204);
      }
      return;
    }

    if (!blocking) {
      sendEmpty(res, 204);
      this.dispatchObserver(event, payload, managedHint);
      return;
    }
    await this.holdPermissionRequest(event, payload, managedHint, res);
  }

  private dispatchObserver(event: string, payload: unknown, managedHint: string | undefined): void {
    let pending: Promise<unknown>;
    try {
      pending = Promise.resolve(this.opts.handler.handleHook(event, payload, { managedHint, signal: NEVER_ABORTED }));
    } catch (e) {
      pending = Promise.reject(e);
    }
    pending.catch((e: unknown) => log.warn(`hook ${event} handler failed`, e));
  }

  private async holdPermissionRequest(
    event: string,
    payload: unknown,
    managedHint: string | undefined,
    res: http.ServerResponse,
  ): Promise<void> {
    if (this.held.size >= this.maxHeld) {
      log.warn(`hook ${event}: ${this.held.size} requests already held; answering "no decision"`);
      sendEmpty(res, 200);
      return;
    }
    const ctrl = new AbortController();
    this.held.set(res, ctrl);
    // The relay (curl) went away: Claude Code timed out the hook, the session ended, or the user
    // answered locally and the CLI killed the hook process.
    res.on('close', () => {
      if (!res.writableFinished) ctrl.abort();
      this.held.delete(res);
    });

    let decision: unknown = null;
    try {
      decision = await this.opts.handler.handleHook(event, payload, { managedHint, signal: ctrl.signal });
    } catch (e) {
      log.warn(`hook ${event} handler failed; answering "no decision"`, e);
      decision = null;
    } finally {
      this.held.delete(res);
    }
    if (res.destroyed || res.writableEnded) return;
    if (decision !== null && typeof decision === 'object') {
      try {
        sendJson(res, 200, decision);
        return;
      } catch (e) {
        log.warn(`hook ${event}: decision is not serializable`, e);
      }
    }
    sendEmpty(res, 200);
  }
}

function headerValue(v: string | string[] | undefined): string | undefined {
  const s = Array.isArray(v) ? v[0] : v;
  const t = s?.trim();
  return t ? t : undefined;
}

function safeDecode(s: string): string {
  try {
    return decodeURIComponent(s);
  } catch {
    return '';
  }
}
