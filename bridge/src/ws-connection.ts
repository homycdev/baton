import { WebSocket, type RawData } from 'ws';
import type { HubConnection } from './hub.js';
import { log } from './log.js';
import { BatonError, type ClientInfo, type ErrorCode, type EventMap, type EventName } from './protocol.js';
import { handleRequest, type BridgeContext } from './rpc.js';

export interface ConnectionInfo {
  id: string;
  deviceId: string;
  deviceName: string;
  remoteAddress: string;
}

export interface WsConnectionLimits {
  /** Drop the connection when this much outgoing data is queued (the app resyncs on reconnect). */
  maxBufferedBytes: number;
  /** A request that takes longer is answered with `timeout`. */
  requestTimeoutMs: number;
  /** Requests a connection may have in flight at once. */
  maxInFlight: number;
  /** Events buffered while `hello` is being answered. */
  maxQueuedEvents: number;
}

const MAX_PROTOCOL_VIOLATIONS = 10;
const ERROR_MESSAGE_MAX = 500;
/**
 * Frames at least this large (one long transcript page) do not count towards the slow-network
 * backlog while they are being written: a single big reply is not a stalled phone.
 */
const LARGE_FRAME_CHARS = 1024 * 1024;
/** At most this much of such large frames is excused at once. */
const LARGE_FRAME_ALLOWANCE = 64 * 1024 * 1024;

type RequestId = string | number;

function rawToString(raw: RawData): string {
  if (Buffer.isBuffer(raw)) return raw.toString('utf8');
  if (Array.isArray(raw)) return Buffer.concat(raw).toString('utf8');
  return Buffer.from(raw).toString('utf8');
}

/**
 * One phone's WebSocket (docs/PROTOCOL.md §2): `hello` first, exactly one `res` per `req`, `evt`
 * frames with a per-connection `seq`. Events produced while `hello` is being answered are held back
 * and sent right after its response, so the phone never misses a change made after its snapshot.
 */
export class WsConnection implements HubConnection {
  readonly subscriptions = new Set<string>();
  /** Liveness for the ping loop: set by pongs and any inbound frame. */
  alive = true;
  client?: ClientInfo;

  private seq = 0;
  private helloSeen = false;
  private ready = false;
  private attached = false;
  private closed = false;
  /** close() was called (revoked, shutting down, protocol violation): no more requests are run. */
  private closing = false;
  private inFlight = 0;
  private largeQueued = 0;
  private violations = 0;
  private queue: [string, string][] = [];

  constructor(
    readonly ws: WebSocket,
    readonly info: ConnectionInfo,
    private readonly ctx: BridgeContext,
    private readonly limits: WsConnectionLimits,
  ) {}

  get id(): string {
    return this.info.id;
  }

  get isReady(): boolean {
    return this.ready;
  }

  sendEvent<E extends EventName>(event: E, data: EventMap[E]): void {
    if (this.closed || !this.attached) return;
    const dataJson = JSON.stringify(data) ?? 'null';
    if (!this.ready) {
      this.queue.push([event, dataJson]);
      if (this.queue.length > this.limits.maxQueuedEvents) this.terminate('too many events before hello completed');
      return;
    }
    this.sendEventJson(event, dataJson);
  }

  handleMessage(raw: RawData, isBinary: boolean): void {
    this.alive = true;
    // A socket being closed (e.g. its device was just revoked) still delivers frames until the
    // close handshake ends; none of them may run.
    if (this.closed || this.closing) return;
    if (isBinary) return this.violation('binary frames are not supported');
    let frame: unknown;
    try {
      frame = JSON.parse(rawToString(raw));
    } catch {
      return this.violation('invalid JSON');
    }
    if (!frame || typeof frame !== 'object' || Array.isArray(frame)) return this.violation('frame is not an object');
    const f = frame as Record<string, unknown>;
    if (f.type !== 'req') {
      log.debug(`${this.id}: ignoring frame of type ${typeof f.type === 'string' ? f.type.slice(0, 40) : typeof f.type}`);
      return;
    }
    const id = f.id;
    if ((typeof id !== 'string' || !id) && typeof id !== 'number') return this.violation('request without id');
    const method = f.method;
    if (typeof method !== 'string' || !method) {
      this.sendError(id, 'bad_request', 'Missing method');
      return;
    }
    if (!this.helloSeen && method !== 'hello') {
      this.sendError(id, 'bad_request', 'Send hello first');
      return;
    }
    if (this.inFlight >= this.limits.maxInFlight) {
      this.sendError(id, 'conflict', 'Too many requests in flight');
      return;
    }
    if (method === 'hello') {
      this.hello(id, f.params).catch((e: unknown) => log.warn(`${this.id}: hello failed`, e));
      return;
    }
    void this.dispatch(id, method, f.params);
  }

  /** Close gracefully (e.g. revoke, shutdown). Frames that still arrive are ignored from now on. */
  close(code: number, reason: string): void {
    if (this.closed) return;
    this.closing = true;
    try {
      this.ws.close(code, reason);
    } catch {
      this.ws.terminate();
    }
  }

  /** A frame the bridge could not handle counts like any other protocol violation. */
  protocolViolation(why: string): void {
    this.violation(why);
  }

  terminate(why: string): void {
    log.warn(`${this.id} (${this.info.deviceName}): dropping connection: ${why}`);
    this.ws.terminate();
  }

  /** Called by the server once the socket is gone. */
  onClosed(): void {
    if (this.closed) return;
    this.closed = true;
    this.queue = [];
    if (this.attached) {
      this.attached = false;
      this.ctx.hub.detach(this);
    }
  }

  // ------------------------------------------------------------------------------- internals

  private async hello(id: RequestId, params: unknown): Promise<void> {
    this.helloSeen = true;
    if (!this.attached) {
      this.attached = true;
      this.ctx.hub.attach(this);
    }
    // Only plain strings are taken from the client (never coerced: an object's toString can throw).
    const p = params && typeof params === 'object' ? (params as Record<string, unknown>) : {};
    const c = p.client && typeof p.client === 'object' ? (p.client as Record<string, unknown>) : undefined;
    if (c) {
      const field = (v: unknown): string => (typeof v === 'string' ? v.slice(0, 200) : '');
      this.client = { name: field(c.name), version: field(c.version), platform: field(c.platform), device: field(c.device) };
    }
    if (typeof p.protocol === 'number' && p.protocol !== 1) {
      log.info(`${this.id}: client speaks protocol ${p.protocol}; answering with protocol 1`);
    }
    const ok = await this.dispatch(id, 'hello', params);
    if (this.closed) return;
    if (ok) {
      if (!this.ready) {
        this.ready = true;
        const pending = this.queue;
        this.queue = [];
        for (const [event, dataJson] of pending) this.sendEventJson(event, dataJson);
      }
    } else if (!this.ready) {
      this.helloSeen = false;
      this.queue = [];
      if (this.attached) {
        this.attached = false;
        this.ctx.hub.detach(this);
      }
    }
  }

  /** Run one request and send its single response. Resolves true on success. */
  private async dispatch(id: RequestId, method: string, params: unknown): Promise<boolean> {
    this.inFlight++;
    let timer: NodeJS.Timeout | undefined;
    const timeout = new Promise<never>((_, reject) => {
      timer = setTimeout(
        () => reject(new BatonError('timeout', `${method} did not finish in time`)),
        this.limits.requestTimeoutMs,
      );
      timer.unref();
    });
    try {
      const result = await Promise.race([handleRequest(this.ctx, this, method, params), timeout]);
      this.sendFrame({ type: 'res', id, ok: true, result: result ?? {} });
      return true;
    } catch (e) {
      const { code, message } = toWireError(e, method);
      this.sendError(id, code, message);
      return false;
    } finally {
      clearTimeout(timer);
      this.inFlight--;
    }
  }

  private sendError(id: RequestId, code: ErrorCode, message: string): void {
    this.sendFrame({ type: 'res', id, ok: false, error: { code, message } });
  }

  private sendEventJson(event: string, dataJson: string): void {
    this.sendRaw(`{"type":"evt","event":${JSON.stringify(event)},"seq":${++this.seq},"data":${dataJson}}`);
  }

  private sendFrame(frame: unknown): void {
    let text: string;
    try {
      text = JSON.stringify(frame);
    } catch (e) {
      log.error(`${this.id}: response is not serializable`, e);
      const id = (frame as { id?: RequestId }).id ?? '';
      text = JSON.stringify({ type: 'res', id, ok: false, error: { code: 'internal', message: 'Response could not be encoded' } });
    }
    this.sendRaw(text);
  }

  private sendRaw(text: string): void {
    if (this.closed || this.ws.readyState !== WebSocket.OPEN) return;
    const large = text.length >= LARGE_FRAME_CHARS ? text.length : 0;
    this.largeQueued += large;
    this.ws.send(text, (err) => {
      this.largeQueued -= large;
      if (err) log.debug(`${this.id}: send failed: ${err.message}`);
    });
    // bufferedAmount includes the frame just queued until the OS takes it; a reply larger than the
    // limit must still go out, so large frames in flight are left out of the backlog.
    const backlog = this.ws.bufferedAmount - Math.min(this.largeQueued, LARGE_FRAME_ALLOWANCE);
    if (backlog > this.limits.maxBufferedBytes) {
      this.terminate(`more than ${Math.round(this.limits.maxBufferedBytes / 1048576)} MB queued (slow network)`);
    }
  }

  private violation(why: string): void {
    this.violations++;
    log.debug(`${this.id}: protocol violation: ${why}`);
    if (this.violations >= MAX_PROTOCOL_VIOLATIONS) this.close(1008, 'Protocol violation');
  }
}

/** BatonError → its code/message; anything else → `internal` (logged with its stack). */
export function toWireError(e: unknown, method: string): { code: ErrorCode; message: string } {
  if (e instanceof BatonError) return { code: e.code, message: truncate(e.message) };
  log.error(`${method} failed`, e);
  const message = e instanceof Error && e.message ? e.message : 'Unexpected error';
  return { code: 'internal', message: truncate(`Internal error: ${message}`) };
}

function truncate(s: string): string {
  return s.length > ERROR_MESSAGE_MAX ? s.slice(0, ERROR_MESSAGE_MAX - 1) + '…' : s;
}
