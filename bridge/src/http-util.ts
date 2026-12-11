import type { IncomingMessage, ServerResponse } from 'node:http';

export class BodyTooLargeError extends Error {
  constructor(readonly limit: number) {
    super(`Request body exceeds ${limit} bytes`);
    this.name = 'BodyTooLargeError';
  }
}

/**
 * Read a request body, rejecting with BodyTooLargeError past `limit` bytes. An oversized body is still
 * drained (and discarded) up to `hardLimit` so the client can read the error response instead of
 * failing with a broken pipe; past `hardLimit` reading stops at once.
 */
export function readBody(req: IncomingMessage, limit: number, hardLimit: number = limit * 8): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    let settled = false;
    const settle = (fn: () => void): void => {
      if (settled) return;
      settled = true;
      fn();
    };
    const declared = Number(req.headers['content-length']);
    if (Number.isFinite(declared) && declared > hardLimit) {
      req.pause();
      settle(() => reject(new BodyTooLargeError(limit)));
      return;
    }
    const chunks: Buffer[] = [];
    let size = 0;
    let tooLarge = Number.isFinite(declared) && declared > limit;
    req.on('data', (chunk: Buffer) => {
      size += chunk.length;
      if (size > hardLimit) {
        req.pause();
        settle(() => reject(new BodyTooLargeError(limit)));
        return;
      }
      if (size > limit) {
        tooLarge = true;
        chunks.length = 0;
      }
      if (!tooLarge) chunks.push(chunk);
    });
    req.on('end', () => settle(() => (tooLarge ? reject(new BodyTooLargeError(limit)) : resolve(Buffer.concat(chunks)))));
    req.on('error', (e) => settle(() => reject(e)));
    req.on('aborted', () => settle(() => reject(new Error('Request aborted'))));
    req.on('close', () => settle(() => reject(new Error('Request closed before the body was complete'))));
  });
}

/** Parse a JSON body. Empty body → undefined. Throws SyntaxError for invalid JSON. */
export async function readJson(req: IncomingMessage, limit: number): Promise<unknown> {
  const buf = await readBody(req, limit);
  if (buf.length === 0) return undefined;
  return JSON.parse(buf.toString('utf8')) as unknown;
}

export function sendJson(
  res: ServerResponse,
  status: number,
  body: unknown,
  headers: Record<string, string> = {},
): void {
  if (res.headersSent || res.destroyed) return;
  const payload = JSON.stringify(body);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(payload),
    'Cache-Control': 'no-store',
    ...headers,
  });
  res.end(payload);
}

export function sendEmpty(res: ServerResponse, status: number, headers: Record<string, string> = {}): void {
  if (res.headersSent || res.destroyed) return;
  res.writeHead(status, { 'Content-Length': 0, 'Cache-Control': 'no-store', ...headers });
  res.end();
}

/** Path part of the request URL (no query string). */
export function requestPath(req: IncomingMessage): string {
  const url = req.url ?? '/';
  const q = url.indexOf('?');
  return q >= 0 ? url.slice(0, q) : url;
}
