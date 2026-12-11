/**
 * Writer-lock detection (docs/research/codex-protocol.md §3.8, §9.2).
 *
 * Every Codex process that has a thread loaded holds an exclusive `flock` on
 * `$CODEX_HOME/thread-writer-locks/<threadId>.lock` (deleted on clean unload, left behind after a
 * crash but then unlocked). Who holds it decides the control level: another process → `observed`,
 * nobody → `history`. Baton never takes these locks itself; it only asks the OS who holds them:
 *   - `lsof -F pcn -- <files>` (macOS, most Linux installs);
 *   - `/proc/locks` + inode numbers on Linux when lsof is missing.
 * Probing is cheap (no process is spawned when there are no lock files), coalesced, and
 * rate-limited.
 */
import { execFile } from 'node:child_process';
import { promises as fsp } from 'node:fs';
import path from 'node:path';
import { log } from '../../log.js';
import { errnoCode } from './util.js';

export interface LockHolder {
  pid: number;
  command?: string;
}

export interface LockSnapshot {
  /** threadId → processes holding its writer lock (only threads with a lock file and a holder). */
  holders: Map<string, LockHolder[]>;
  /** Thread ids that have a lock file (held or stale). */
  files: Set<string>;
  /** False when holders could not be determined (no lsof and no /proc/locks). */
  reliable: boolean;
  at: number;
}

/** Injectable for tests. */
export interface LockProbe {
  probe(lockDir: string): Promise<LockSnapshot>;
}

const LOCK_SUFFIX = '.lock';
const MAX_FILES_PER_CALL = 200;

/** Thread id from a lock file name (`<threadId>.lock`); undefined for `.coordination.lock` & co. */
export function threadIdFromLockName(name: string): string | undefined {
  if (!name.endsWith(LOCK_SUFFIX) || name.startsWith('.')) return undefined;
  const id = name.slice(0, -LOCK_SUFFIX.length);
  return /^[0-9A-Za-z][0-9A-Za-z_-]{6,}$/.test(id) ? id : undefined;
}

/** Parse `lsof -F pcn` output into path → holders. */
export function parseLsof(out: string): Map<string, LockHolder[]> {
  const result = new Map<string, LockHolder[]>();
  let pid: number | undefined;
  let command: string | undefined;
  for (const line of out.split('\n')) {
    if (!line) continue;
    const tag = line[0];
    const val = line.slice(1);
    if (tag === 'p') {
      const n = Number.parseInt(val, 10);
      pid = Number.isFinite(n) ? n : undefined;
      command = undefined;
    } else if (tag === 'c') {
      command = val;
    } else if (tag === 'n' && pid !== undefined) {
      const list = result.get(val) ?? [];
      if (!list.some((h) => h.pid === pid)) list.push(command ? { pid, command } : { pid });
      result.set(val, list);
    }
  }
  return result;
}

/** Parse `/proc/locks` into inode → pids of FLOCK holders. */
export function parseProcLocks(out: string): Map<number, number[]> {
  const result = new Map<number, number[]>();
  for (const line of out.split('\n')) {
    // "1: FLOCK  ADVISORY  WRITE 1234 fd:01:131074 0 EOF" (blocked waiters are prefixed "->")
    const m = /^\d+:\s+(FLOCK|POSIX|OFDLCK)\s+\S+\s+\S+\s+(-?\d+)\s+[0-9a-fA-F]+:[0-9a-fA-F]+:(\d+)\s/.exec(line.trim());
    if (!m) continue;
    const pid = Number.parseInt(m[2], 10);
    const inode = Number.parseInt(m[3], 10);
    if (!(pid > 0) || !Number.isFinite(inode)) continue;
    const list = result.get(inode) ?? [];
    if (!list.includes(pid)) list.push(pid);
    result.set(inode, list);
  }
  return result;
}

function runLsof(files: string[]): Promise<{ out: string; missing: boolean }> {
  return new Promise((resolve) => {
    execFile(
      'lsof',
      ['-n', '-P', '-w', '-F', 'pcn', '--', ...files],
      { timeout: 5000, windowsHide: true, maxBuffer: 4 * 1024 * 1024, env: { ...process.env, LC_ALL: 'C' } },
      (err, stdout) => {
        if (err && errnoCode(err) === 'ENOENT') return resolve({ out: '', missing: true });
        // Exit status 1 = none of the files is open: a normal answer.
        resolve({ out: String(stdout ?? ''), missing: false });
      },
    );
  });
}

/** The default probe: lsof, falling back to /proc/locks. Read-only. */
export class SystemLockProbe implements LockProbe {
  private lsofMissing = false;

  async probe(lockDir: string): Promise<LockSnapshot> {
    const at = Date.now();
    let names: string[];
    try {
      names = await fsp.readdir(lockDir);
    } catch {
      return { holders: new Map(), files: new Set(), reliable: true, at };
    }
    const byPath = new Map<string, string>();
    for (const name of names) {
      const id = threadIdFromLockName(name);
      if (id) byPath.set(path.join(lockDir, name), id);
    }
    const files = new Set(byPath.values());
    const holders = new Map<string, LockHolder[]>();
    if (byPath.size === 0) return { holders, files, reliable: true, at };

    if (!this.lsofMissing && process.platform !== 'win32') {
      const paths = [...byPath.keys()];
      let ok = true;
      for (let i = 0; i < paths.length; i += MAX_FILES_PER_CALL) {
        const chunk = paths.slice(i, i + MAX_FILES_PER_CALL);
        const { out, missing } = await runLsof(chunk);
        if (missing) {
          this.lsofMissing = true;
          ok = false;
          log.debug('codex: lsof not found; using /proc/locks for writer-lock detection');
          break;
        }
        const parsed = parseLsof(out);
        for (const [p, hs] of parsed) {
          // lsof prints the real path (e.g. /private/var vs /var on macOS): match by base name.
          const id = byPath.get(p) ?? threadIdFromLockName(path.basename(p));
          if (id && files.has(id)) holders.set(id, [...(holders.get(id) ?? []), ...hs]);
        }
      }
      if (ok) return { holders, files, reliable: true, at };
    }

    if (process.platform === 'linux') {
      try {
        const locks = parseProcLocks(await fsp.readFile('/proc/locks', 'utf8'));
        for (const [p, id] of byPath) {
          try {
            const st = await fsp.stat(p);
            const pids = locks.get(st.ino);
            if (pids?.length) holders.set(id, pids.map((pid) => ({ pid })));
          } catch {
            /* vanished */
          }
        }
        return { holders, files, reliable: true, at };
      } catch {
        /* no /proc/locks */
      }
    }
    return { holders, files, reliable: false, at };
  }
}

/**
 * Coalescing, rate-limited cache in front of a {@link LockProbe}: concurrent callers share one
 * probe, and results younger than `minIntervalMs` are reused. `force` (lock-dir change events,
 * takeover) asks for a probe that starts after the call; it waits out `minIntervalMs / 4` since
 * the previous probe instead of returning stale data.
 */
export class LockMonitor {
  private last: LockSnapshot | undefined;
  private next: Promise<LockSnapshot> | undefined;
  private nextStartsAt = 0;
  private disposed = false;

  constructor(
    private readonly probeImpl: LockProbe,
    private readonly lockDir: string,
    private readonly minIntervalMs = 2000,
  ) {}

  get snapshot(): LockSnapshot | undefined {
    return this.last;
  }

  get(force = false): Promise<LockSnapshot> {
    const now = Date.now();
    if (this.last && !force && now - this.last.at < this.minIntervalMs) return Promise.resolve(this.last);
    if (this.disposed) return Promise.resolve(this.last ?? { holders: new Map(), files: new Set(), reliable: false, at: now });
    if (this.next) {
      if (!force || this.nextStartsAt >= now) return this.next;
      // The pending probe started before this request: run another one after it.
      return this.next.then(() => this.get(true));
    }
    const minGap = force ? this.minIntervalMs / 4 : this.minIntervalMs;
    const age = this.last ? now - this.last.at : Infinity;
    const delay = Math.max(0, minGap - age);
    this.nextStartsAt = now + delay;
    const p = (delay > 0 ? new Promise<void>((r) => setTimeout(r, delay).unref?.()) : Promise.resolve())
      .then(() => this.probeImpl.probe(this.lockDir))
      .catch((e: unknown): LockSnapshot => {
        log.debug('codex: lock probe failed', e);
        return this.last ?? { holders: new Map(), files: new Set(), reliable: false, at: Date.now() };
      })
      .then((snap) => {
        this.last = snap;
        return snap;
      })
      .finally(() => {
        if (this.next === p) this.next = undefined;
      });
    this.next = p;
    return p;
  }

  dispose(): void {
    this.disposed = true;
  }
}
