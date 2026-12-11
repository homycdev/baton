/** Small, dependency-free helpers shared by the Claude adapter modules. */
import os from 'node:os';
import path from 'node:path';

export function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

export function str(v: unknown): string | undefined {
  return typeof v === 'string' ? v : undefined;
}

/** A string with at least one non-whitespace character. */
export function text(v: unknown): string | undefined {
  return typeof v === 'string' && v.trim().length > 0 ? v : undefined;
}

export function num(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined;
}

export function bool(v: unknown): boolean | undefined {
  return typeof v === 'boolean' ? v : undefined;
}

/** Epoch ms from an ISO string or a number (seconds or milliseconds). */
export function parseTime(v: unknown): number | undefined {
  if (typeof v === 'number' && Number.isFinite(v) && v > 0) return v < 1e11 ? Math.round(v * 1000) : Math.round(v);
  if (typeof v === 'string' && v.length > 0) {
    const t = Date.parse(v);
    return Number.isNaN(t) ? undefined : t;
  }
  return undefined;
}

/** Collapse whitespace to single spaces and cut to `max` characters (with an ellipsis). */
export function oneLine(s: string, max: number): string {
  const flat = s.replace(/\s+/g, ' ').trim();
  return flat.length <= max ? flat : flat.slice(0, Math.max(1, max - 1)).trimEnd() + '…';
}

/** First non-empty line, cut to `max`. */
export function firstLine(s: string, max: number): string {
  const line = s.split(/\r?\n/).find((l) => l.trim().length > 0) ?? '';
  return oneLine(line, max);
}

/** POSIX single-quote shell quoting. */
export function shellQuote(s: string): string {
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

/** JSON with object keys sorted recursively: equal values give equal strings. */
export function stableJson(v: unknown): string {
  return JSON.stringify(sortKeys(v)) ?? 'undefined';
}

function sortKeys(v: unknown, depth = 0): unknown {
  if (depth > 64) return null;
  if (Array.isArray(v)) return v.map((x) => sortKeys(x, depth + 1));
  if (isRecord(v)) {
    const out: Record<string, unknown> = {};
    for (const k of Object.keys(v).sort()) out[k] = sortKeys(v[k], depth + 1);
    return out;
  }
  return v;
}

export function errorMessage(e: unknown): string {
  if (e instanceof Error) return e.message;
  if (typeof e === 'string') return e;
  try {
    return JSON.stringify(e);
  } catch {
    return String(e);
  }
}

export function errorCode(e: unknown): string | undefined {
  return isRecord(e) && typeof e.code === 'string' ? e.code : undefined;
}

// CSI sequences, and OSC sequences up to BEL or ST. The OSC body excludes ESC and BEL, so an
// unterminated `ESC ]` costs a scan to the next ESC only (linear time on agent-controlled output).
// eslint-disable-next-line no-control-regex
const ANSI_RE = /\u001b\[[0-9;?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)/g;

export function stripAnsi(s: string): string {
  return s.replace(ANSI_RE, '');
}

/** `~/…` for paths inside the home directory. */
export function homeAbbrev(p: string): string {
  const home = os.homedir();
  if (p === home) return '~';
  if (home && p.startsWith(home + path.sep)) return '~' + p.slice(home.length);
  return p;
}

/** Path relative to `cwd` when inside it, else home-abbreviated absolute path. */
export function displayPath(p: string, cwd?: string): string {
  if (!p) return p;
  if (cwd && path.isAbsolute(p)) {
    const root = path.resolve(cwd);
    const abs = path.resolve(p);
    if (abs.startsWith(root + path.sep)) return abs.slice(root.length + 1);
  }
  return homeAbbrev(p);
}

export function basenameOr(p: string | undefined, fallback: string): string {
  if (!p) return fallback;
  const b = path.basename(p);
  return b || fallback;
}

/** Run `fn` over `items` with at most `limit` in flight. */
export async function mapLimit<T, R>(items: T[], limit: number, fn: (item: T) => Promise<R>): Promise<R[]> {
  const out = new Array<R>(items.length);
  let next = 0;
  const workers = Array.from({ length: Math.min(limit, items.length) }, async () => {
    while (next < items.length) {
      const i = next++;
      out[i] = await fn(items[i]);
    }
  });
  await Promise.all(workers);
  return out;
}

/** A promise with its resolver exposed. */
export function deferred<T>(): { promise: Promise<T>; resolve: (v: T) => void } {
  let resolve!: (v: T) => void;
  const promise = new Promise<T>((r) => (resolve = r));
  return { promise, resolve };
}

/** Serialises async work per key (e.g. per transcript file). */
export class KeyedMutex {
  private readonly tails = new Map<string, Promise<unknown>>();

  run<T>(key: string, fn: () => Promise<T>): Promise<T> {
    const prev = this.tails.get(key) ?? Promise.resolve();
    const result = prev.then(fn, fn);
    const tail = result.then(
      () => undefined,
      () => undefined,
    );
    this.tails.set(key, tail);
    void tail.then(() => {
      if (this.tails.get(key) === tail) this.tails.delete(key);
    });
    return result;
  }
}
