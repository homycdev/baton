/** Small dependency-free helpers shared by the Codex adapter modules. */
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

export function arr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

export function strArr(v: unknown): string[] {
  return arr(v).filter((x): x is string => typeof x === 'string');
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

const SAFE_WORD = /^[A-Za-z0-9_@%+=:,./-]+$/;

/** Join argv for display: quote only words that need it. */
export function shellJoin(argv: string[]): string {
  return argv.map((a) => (a.length > 0 && SAFE_WORD.test(a) ? a : shellQuote(a))).join(' ');
}

/**
 * Display form of an argv: `["/bin/zsh", "-lc", "<script>"]` → `<script>` (Codex wraps every agent
 * command in a login shell), anything else → shell-joined.
 */
export function displayCommand(argv: string[]): string {
  if (argv.length === 3 && /(^|\/)(ba|z|da|k|fi)?sh$/.test(argv[0]) && (argv[1] === '-lc' || argv[1] === '-c')) {
    return argv[2];
  }
  return shellJoin(argv);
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

/** Node errno code of an error, if any. */
export function errnoCode(e: unknown): string | undefined {
  return isRecord(e) && typeof e.code === 'string' ? e.code : undefined;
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

export function basenameOr(p: string | undefined | null, fallback: string): string {
  if (!p) return fallback;
  const b = path.basename(p);
  return b || fallback;
}

/** Epoch ms from Unix seconds (or ms, defensively) — the one place where Codex time units are converted. */
export function secondsToMs(v: unknown): number | undefined {
  const n = num(v);
  if (n === undefined || n <= 0) return undefined;
  return n < 1e11 ? Math.round(n * 1000) : Math.round(n);
}

export function sleep(ms: number, signal?: { aborted: boolean }): Promise<void> {
  return new Promise((resolve) => {
    if (signal?.aborted) return resolve();
    const t = setTimeout(resolve, ms);
    t.unref?.();
  });
}

/** A promise with its resolver exposed. */
export function deferred<T>(): { promise: Promise<T>; resolve: (v: T) => void; reject: (e: unknown) => void } {
  let resolve!: (v: T) => void;
  let reject!: (e: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

/** Serialises async work per key (e.g. per thread). */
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

/** Run `fn` over `items` with at most `limit` in flight. Errors are the caller's business. */
export async function mapLimit<T, R>(items: T[], limit: number, fn: (item: T) => Promise<R>): Promise<R[]> {
  const out = new Array<R>(items.length);
  let next = 0;
  const workers = Array.from({ length: Math.min(Math.max(1, limit), items.length) }, async () => {
    while (next < items.length) {
      const i = next++;
      out[i] = await fn(items[i]);
    }
  });
  await Promise.all(workers);
  return out;
}

/** Parse `codex-cli 0.146.0` (or any text containing a semver) into `0.146.0`. */
export function parseVersion(out: string): string | undefined {
  const m = /(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?/.exec(out);
  return m ? m[0] : undefined;
}

/** -1 / 0 / 1 comparing the numeric `major.minor.patch` parts. */
export function compareVersions(a: string, b: string): number {
  const pa = a.split(/[.-]/).slice(0, 3).map((x) => Number.parseInt(x, 10) || 0);
  const pb = b.split(/[.-]/).slice(0, 3).map((x) => Number.parseInt(x, 10) || 0);
  for (let i = 0; i < 3; i++) {
    if (pa[i] !== pb[i]) return pa[i] < pb[i] ? -1 : 1;
  }
  return 0;
}

/** Stable transcript id: Codex item ids are only guaranteed unique within a turn. */
export function transcriptId(turnId: string | undefined, itemId: string): string {
  return turnId ? `${turnId}:${itemId}` : itemId;
}

/** A random short id (for client message ids and epochs). */
export function shortId(): string {
  return Math.random().toString(36).slice(2, 10);
}
