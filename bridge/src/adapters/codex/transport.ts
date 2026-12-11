/**
 * Transports for {@link RpcConnection}:
 *   - {@link StdioTransport}: newline-delimited JSON on a child's stdin/stdout (`codex app-server`).
 *     The child's stderr goes to the debug log; the last lines are kept for error messages.
 *   - {@link WsTransport}: WebSocket text frames over a Unix socket (`codex app-server --listen
 *     unix://`). permessage-deflate must be off: 0.146 drops connections that offer it (§2.1).
 */
import type { ChildProcessWithoutNullStreams } from 'node:child_process';
import { WebSocket } from 'ws';
import { log } from '../../log.js';
import type { Transport } from './rpc.js';

const STDERR_KEEP_LINES = 30;
const MAX_LINE_LOG = 400;
/** A stdout line that grows beyond this without a newline is discarded (defensive). */
const MAX_PENDING_LINE = 128 * 1024 * 1024;

export class StdioTransport implements Transport {
  onMessage: ((text: string) => void) | null = null;
  onClose: ((reason: string) => void) | null = null;
  private isClosed = false;
  private buf = '';
  private discarding = false;
  private readonly stderrLines: string[] = [];
  private stderrBuf = '';

  constructor(
    private readonly child: ChildProcessWithoutNullStreams,
    private readonly label = 'codex',
  ) {
    child.stdout.setEncoding('utf8');
    child.stderr.setEncoding('utf8');
    child.stdout.on('data', (chunk: string) => this.onStdout(chunk));
    child.stderr.on('data', (chunk: string) => this.onStderr(chunk));
    child.stdin.on('error', (e) => log.debug(`[${this.label}] stdin error`, e.message));
    child.stdout.on('error', (e) => log.debug(`[${this.label}] stdout error`, e.message));
    child.on('exit', (code, signal) => {
      this.flushStderr();
      this.finish(signal ? `exited on ${signal}` : `exited with code ${code ?? 'unknown'}`);
    });
    child.on('error', (e) => this.finish(`process error: ${e.message}`));
  }

  get closed(): boolean {
    return this.isClosed;
  }

  /** The child's last stderr lines (for "failed to start" messages). */
  stderrTail(): string {
    return this.stderrLines.join('\n');
  }

  send(text: string): void {
    if (this.isClosed || !this.child.stdin.writable) throw new Error('app-server stdin is closed');
    this.child.stdin.write(text + '\n');
  }

  /** Stops reading and ends stdin. Process termination is the owner's job (CodexServer). */
  close(reason = 'closed'): void {
    if (this.isClosed) return;
    try {
      this.child.stdin.end();
    } catch {
      /* ignore */
    }
    this.finish(reason);
  }

  private onStdout(chunk: string): void {
    if (this.isClosed) return;
    let data = chunk;
    if (this.discarding) {
      const nl = data.indexOf('\n');
      if (nl < 0) return;
      this.discarding = false;
      data = data.slice(nl + 1);
    }
    this.buf += data;
    let start = 0;
    for (;;) {
      const nl = this.buf.indexOf('\n', start);
      if (nl < 0) break;
      const line = this.buf.slice(start, nl).trim();
      start = nl + 1;
      if (line.length > 0) {
        try {
          this.onMessage?.(line);
        } catch (e) {
          log.warn(`[${this.label}] message handler threw`, e);
        }
        if (this.isClosed) return;
      }
    }
    this.buf = this.buf.slice(start);
    if (this.buf.length > MAX_PENDING_LINE) {
      log.warn(`[${this.label}] discarding an oversized stdout line`);
      this.buf = '';
      this.discarding = true;
    }
  }

  private onStderr(chunk: string): void {
    this.stderrBuf += chunk;
    let nl: number;
    while ((nl = this.stderrBuf.indexOf('\n')) >= 0) {
      this.pushStderr(this.stderrBuf.slice(0, nl));
      this.stderrBuf = this.stderrBuf.slice(nl + 1);
    }
    if (this.stderrBuf.length > 64 * 1024) {
      this.pushStderr(this.stderrBuf);
      this.stderrBuf = '';
    }
  }

  private flushStderr(): void {
    if (this.stderrBuf) this.pushStderr(this.stderrBuf);
    this.stderrBuf = '';
  }

  private pushStderr(line: string): void {
    // eslint-disable-next-line no-control-regex
    const clean = line.replace(/\u001b\[[0-9;?]*[ -/]*[@-~]/g, '').trimEnd();
    if (!clean) return;
    const short = clean.length > MAX_LINE_LOG ? clean.slice(0, MAX_LINE_LOG) + '…' : clean;
    this.stderrLines.push(short);
    if (this.stderrLines.length > STDERR_KEEP_LINES) this.stderrLines.shift();
    // Debug level only: app-server logs may mention paths or commands.
    log.debug(`[${this.label}] ${short}`);
  }

  private finish(reason: string): void {
    if (this.isClosed) return;
    this.isClosed = true;
    const cb = this.onClose;
    this.onClose = null;
    try {
      cb?.(reason);
    } catch (e) {
      log.warn(`[${this.label}] close handler threw`, e);
    }
  }
}

export class WsTransport implements Transport {
  onMessage: ((text: string) => void) | null = null;
  onClose: ((reason: string) => void) | null = null;
  private isClosed = false;

  private constructor(
    private readonly ws: WebSocket,
    private readonly label: string,
  ) {
    ws.on('message', (data, isBinary) => {
      if (this.isClosed) return;
      if (isBinary) return;
      const textMsg = Array.isArray(data) ? Buffer.concat(data).toString('utf8') : data.toString();
      try {
        this.onMessage?.(textMsg);
      } catch (e) {
        log.warn(`[${this.label}] message handler threw`, e);
      }
    });
    ws.on('close', (code, reason) => this.finish(`socket closed (${code}${reason.length ? ` ${reason.toString()}` : ''})`));
    ws.on('error', (e) => {
      log.debug(`[${this.label}] socket error`, e.message);
      this.finish(`socket error: ${e.message}`);
    });
  }

  /**
   * Connect to a `codex app-server --listen unix://…` socket. Rejects with an error carrying the
   * errno `code` (ENOENT: no socket, ECONNREFUSED: stale socket) when nobody listens.
   */
  static connect(socketPath: string, timeoutMs: number, label = 'codex-shared'): Promise<WsTransport> {
    return new Promise((resolve, reject) => {
      let settled = false;
      const ws = new WebSocket(`ws+unix://${socketPath}:/`, {
        perMessageDeflate: false,
        handshakeTimeout: timeoutMs,
        maxPayload: 256 * 1024 * 1024,
      });
      const timer = setTimeout(() => fail(Object.assign(new Error('connect timed out'), { code: 'ETIMEDOUT' })), timeoutMs + 500);
      timer.unref?.();
      const fail = (e: Error): void => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        try {
          ws.terminate();
        } catch {
          /* ignore */
        }
        reject(e);
      };
      ws.once('open', () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        ws.removeAllListeners('error');
        resolve(new WsTransport(ws, label));
      });
      ws.once('error', (e) => fail(e));
      ws.once('unexpected-response', (_req, res) =>
        fail(new Error(`unexpected HTTP ${res.statusCode ?? '?'} from the app-server socket`)),
      );
    });
  }

  get closed(): boolean {
    return this.isClosed;
  }

  send(text: string): void {
    if (this.isClosed || this.ws.readyState !== WebSocket.OPEN) throw new Error('app-server socket is closed');
    this.ws.send(text);
  }

  close(reason = 'closed'): void {
    if (this.isClosed) return;
    try {
      this.ws.close(1000);
    } catch {
      /* ignore */
    }
    // Do not wait for the closing handshake: callers treat close() as immediate.
    const t = setTimeout(() => {
      try {
        this.ws.terminate();
      } catch {
        /* ignore */
      }
    }, 1000);
    t.unref?.();
    this.finish(reason);
  }

  private finish(reason: string): void {
    if (this.isClosed) return;
    this.isClosed = true;
    const cb = this.onClose;
    this.onClose = null;
    try {
      cb?.(reason);
    } catch (e) {
      log.warn(`[${this.label}] close handler threw`, e);
    }
  }
}
