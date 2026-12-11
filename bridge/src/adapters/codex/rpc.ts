/**
 * JSON-RPC client for `codex app-server` (docs/research/codex-protocol.md §2).
 *
 * The wire format is JSON-RPC 2.0 without the `"jsonrpc"` member: requests `{id, method, params}`,
 * responses `{id, result}` / `{id, error:{code,message,data?}}`, notifications `{method, params}`.
 * The server also sends requests to the client (approvals). Responses can arrive out of order, so
 * every response is matched by id. The transport (stdio lines or WebSocket frames over a Unix
 * socket) is abstracted behind {@link Transport}.
 */
import { log } from '../../log.js';
import type { RequestId } from './generated/app-server.js';
import { isRecord } from './util.js';

/** One JSON message per `send`/`onMessage` call (a stdio line or a WebSocket text frame). */
export interface Transport {
  send(text: string): void;
  close(reason?: string): void;
  readonly closed: boolean;
  /** Set by the RpcConnection. */
  onMessage: ((text: string) => void) | null;
  /** Fires exactly once, after the transport is gone (process exit, socket close, close()). */
  onClose: ((reason: string) => void) | null;
}

export const ERR_INVALID_REQUEST = -32600;
export const ERR_METHOD_NOT_FOUND = -32601;
export const ERR_INVALID_PARAMS = -32602;
export const ERR_INTERNAL = -32603;
export const ERR_OVERLOADED = -32001;

/** An error response from the server. */
export class RpcError extends Error {
  constructor(
    readonly method: string,
    readonly code: number,
    message: string,
    readonly data?: unknown,
  ) {
    super(message);
    this.name = 'RpcError';
  }
}

export class RpcTimeoutError extends Error {
  constructor(readonly method: string, timeoutMs: number) {
    super(`codex app-server did not answer ${method} within ${Math.round(timeoutMs / 1000)} s`);
    this.name = 'RpcTimeoutError';
  }
}

export class RpcClosedError extends Error {
  constructor(readonly method: string, reason: string) {
    super(`codex app-server connection closed (${reason})`);
    this.name = 'RpcClosedError';
  }
}

export interface RpcHandlers {
  onNotification(method: string, params: unknown): void;
  onRequest(id: RequestId, method: string, params: unknown): void;
  onClose(reason: string): void;
}

export interface RpcOptions {
  /** Default per-request timeout. */
  timeoutMs?: number;
  /** Delays between retries of a request rejected with -32001 "Server overloaded". */
  overloadRetryDelaysMs?: number[];
  /** For log lines. */
  label?: string;
}

export interface RequestOptions {
  timeoutMs?: number;
  /** Retry on -32001 (default true). */
  retryOverload?: boolean;
}

interface Pending {
  method: string;
  resolve: (v: unknown) => void;
  reject: (e: unknown) => void;
  timer?: NodeJS.Timeout;
}

const DEFAULT_TIMEOUT_MS = 30_000;
const DEFAULT_OVERLOAD_DELAYS = [250, 1000, 3000];
/** Messages larger than this are dropped rather than parsed (defensive; real ones are far smaller). */
const MAX_MESSAGE_CHARS = 64 * 1024 * 1024;

export class RpcConnection {
  private nextId = 1;
  private readonly pending = new Map<number, Pending>();
  private closedReason: string | undefined;
  private readonly timeoutMs: number;
  private readonly overloadDelays: number[];
  private readonly label: string;

  constructor(
    private readonly transport: Transport,
    private readonly handlers: RpcHandlers,
    opts: RpcOptions = {},
  ) {
    this.timeoutMs = opts.timeoutMs ?? DEFAULT_TIMEOUT_MS;
    this.overloadDelays = opts.overloadRetryDelaysMs ?? DEFAULT_OVERLOAD_DELAYS;
    this.label = opts.label ?? 'codex';
    transport.onMessage = (t) => this.dispatch(t);
    transport.onClose = (reason) => this.handleClose(reason);
    if (transport.closed) queueMicrotask(() => this.handleClose('transport already closed'));
  }

  get closed(): boolean {
    return this.closedReason !== undefined;
  }

  get pendingCount(): number {
    return this.pending.size;
  }

  /** Send a request; resolves with `result`, rejects with RpcError / RpcTimeoutError / RpcClosedError. */
  async request<T = unknown>(method: string, params?: unknown, opts: RequestOptions = {}): Promise<T> {
    const retry = opts.retryOverload !== false;
    for (let attempt = 0; ; attempt++) {
      try {
        return (await this.requestOnce(method, params, opts.timeoutMs ?? this.timeoutMs)) as T;
      } catch (e) {
        if (retry && e instanceof RpcError && e.code === ERR_OVERLOADED && attempt < this.overloadDelays.length) {
          log.debug(`[${this.label}] ${method}: server overloaded, retry ${attempt + 1}`);
          await new Promise<void>((r) => {
            const t = setTimeout(r, this.overloadDelays[attempt]);
            t.unref?.();
          });
          if (this.closedReason !== undefined) throw new RpcClosedError(method, this.closedReason);
          continue;
        }
        throw e;
      }
    }
  }

  private requestOnce(method: string, params: unknown, timeoutMs: number): Promise<unknown> {
    if (this.closedReason !== undefined) return Promise.reject(new RpcClosedError(method, this.closedReason));
    const id = this.nextId++;
    return new Promise<unknown>((resolve, reject) => {
      const p: Pending = { method, resolve, reject };
      if (timeoutMs > 0) {
        p.timer = setTimeout(() => {
          if (this.pending.get(id) !== p) return;
          this.pending.delete(id);
          reject(new RpcTimeoutError(method, timeoutMs));
        }, timeoutMs);
        p.timer.unref?.();
      }
      this.pending.set(id, p);
      const msg: Record<string, unknown> = { id, method };
      if (params !== undefined) msg.params = params;
      try {
        this.transport.send(JSON.stringify(msg));
      } catch (e) {
        this.pending.delete(id);
        if (p.timer) clearTimeout(p.timer);
        reject(new RpcClosedError(method, e instanceof Error ? e.message : 'send failed'));
      }
    });
  }

  notify(method: string, params?: unknown): void {
    if (this.closedReason !== undefined) return;
    const msg: Record<string, unknown> = { method };
    if (params !== undefined) msg.params = params;
    this.sendRaw(msg);
  }

  /** Answer a server → client request. */
  respond(id: RequestId, result: unknown): boolean {
    return this.sendRaw({ id, result });
  }

  respondError(id: RequestId, code: number, message: string, data?: unknown): boolean {
    const error: Record<string, unknown> = { code, message };
    if (data !== undefined) error.data = data;
    return this.sendRaw({ id, error });
  }

  close(reason = 'closed by client'): void {
    if (this.closedReason !== undefined) return;
    try {
      this.transport.close(reason);
    } catch {
      /* already gone */
    }
    this.handleClose(reason);
  }

  private sendRaw(msg: Record<string, unknown>): boolean {
    if (this.closedReason !== undefined) return false;
    try {
      this.transport.send(JSON.stringify(msg));
      return true;
    } catch (e) {
      log.debug(`[${this.label}] send failed`, e);
      return false;
    }
  }

  private dispatch(textMsg: string): void {
    if (textMsg.length === 0) return;
    if (textMsg.length > MAX_MESSAGE_CHARS) {
      log.warn(`[${this.label}] dropped an oversized message (${textMsg.length} chars)`);
      return;
    }
    let msg: unknown;
    try {
      msg = JSON.parse(textMsg);
    } catch {
      log.debug(`[${this.label}] non-JSON line from app-server (${textMsg.length} chars)`);
      return;
    }
    if (!isRecord(msg)) return;
    const id = msg.id;
    const hasId = typeof id === 'number' || typeof id === 'string';
    if (typeof msg.method === 'string') {
      try {
        if (hasId) this.handlers.onRequest(id as RequestId, msg.method, msg.params);
        else this.handlers.onNotification(msg.method, msg.params);
      } catch (e) {
        log.warn(`[${this.label}] handler for ${msg.method} threw`, e);
      }
      return;
    }
    if (!hasId) return;
    const key = typeof id === 'number' ? id : Number(id);
    const p = Number.isFinite(key) ? this.pending.get(key) : undefined;
    if (!p) {
      log.debug(`[${this.label}] response for unknown request id ${String(id)}`);
      return;
    }
    this.pending.delete(key);
    if (p.timer) clearTimeout(p.timer);
    if ('error' in msg && msg.error !== undefined && msg.error !== null) {
      const err = isRecord(msg.error) ? msg.error : {};
      const code = typeof err.code === 'number' ? err.code : ERR_INTERNAL;
      const message = typeof err.message === 'string' ? err.message : 'unknown error';
      p.reject(new RpcError(p.method, code, message, err.data));
    } else {
      p.resolve(msg.result);
    }
  }

  private handleClose(reason: string): void {
    if (this.closedReason !== undefined) return;
    this.closedReason = reason;
    this.transport.onMessage = null;
    this.transport.onClose = null;
    const pending = [...this.pending.values()];
    this.pending.clear();
    for (const p of pending) {
      if (p.timer) clearTimeout(p.timer);
      p.reject(new RpcClosedError(p.method, reason));
    }
    try {
      this.handlers.onClose(reason);
    } catch (e) {
      log.warn(`[${this.label}] close handler threw`, e);
    }
  }
}
