/**
 * The live-session registry `<claudeHome>/sessions/<pid>.json` (research C.2 / C.5): one small file
 * per running Claude Code process. Strictly read-only: stale files are skipped, never deleted, and
 * sibling `<pid>.<hex>.key` files are never opened.
 */
import { execFile } from 'node:child_process';
import { promises as fs } from 'node:fs';
import path from 'node:path';
import type { Origin, SessionStatus } from '../../protocol.js';
import { isRecord, num, str, text } from './util.js';

export interface RegistryEntry {
  /** Process id (from the file name). */
  pid: number;
  sessionId: string;
  cwd?: string;
  startedAt?: number;
  procStart?: string;
  version?: string;
  kind?: string;
  entrypoint?: string;
  name?: string;
  /** busy | idle | waiting (newer CLIs). */
  status?: string;
  waitingFor?: string;
  updatedAt?: number;
  statusUpdatedAt?: number;
  messagingSocketPath?: string;
  bridgeSessionId?: string;
}

/** Process probes, injectable for tests. */
export interface ProcessProbe {
  isAlive(pid: number): boolean;
  /** `LC_ALL=C TZ=UTC ps -o lstart= -p <pid>`, trimmed; undefined when ps fails. */
  startTime(pid: number): Promise<string | undefined>;
}

export const systemProbe: ProcessProbe = {
  isAlive(pid: number): boolean {
    try {
      process.kill(pid, 0);
      return true;
    } catch (e) {
      return isRecord(e) && e.code === 'EPERM';
    }
  },
  startTime(pid: number): Promise<string | undefined> {
    if (process.platform === 'win32') return Promise.resolve(undefined);
    return new Promise((resolve) => {
      try {
        execFile(
          'ps',
          ['-o', 'lstart=', '-p', String(pid)],
          { env: { ...process.env, LC_ALL: 'C', TZ: 'UTC' }, timeout: 1500, windowsHide: true },
          (err, stdout) => {
            const out = String(stdout ?? '').trim();
            resolve(err || !out ? undefined : out);
          },
        );
      } catch {
        resolve(undefined);
      }
    });
  },
};

export const REGISTRY_FILE_RE = /^(\d+)\.json$/;
const MAX_REGISTRY_FILE = 256 * 1024;

/** Parse one registry file; undefined when it is not usable (partial write, wrong shape). */
export function parseRegistryEntry(fileName: string, raw: string): RegistryEntry | undefined {
  const m = REGISTRY_FILE_RE.exec(fileName);
  if (!m) return undefined;
  let o: unknown;
  try {
    o = JSON.parse(raw);
  } catch {
    return undefined;
  }
  if (!isRecord(o)) return undefined;
  const sessionId = text(o.sessionId);
  if (!sessionId) return undefined;
  const pid = Number(m[1]);
  if (!Number.isSafeInteger(pid) || pid <= 0) return undefined;
  return {
    pid,
    sessionId,
    cwd: text(o.cwd),
    startedAt: num(o.startedAt),
    procStart: text(o.procStart)?.trim(),
    version: text(o.version),
    kind: text(o.kind),
    entrypoint: text(o.entrypoint),
    name: text(o.name),
    status: text(o.status),
    waitingFor: text(o.waitingFor),
    updatedAt: num(o.updatedAt),
    statusUpdatedAt: num(o.statusUpdatedAt),
    messagingSocketPath: text(o.messagingSocketPath),
    bridgeSessionId: text(o.bridgeSessionId),
  };
}

/** Registry `status` → Session.status (undefined when the CLI does not report one). */
export function registryStatus(status: string | undefined): SessionStatus | undefined {
  switch (status) {
    case 'busy':
      return 'running';
    case 'waiting':
      return 'waiting';
    case 'idle':
      return 'idle';
    default:
      return undefined;
  }
}

/** Registry / transcript `entrypoint` → Session.origin. */
export function originFromEntrypoint(entrypoint: string | undefined): Origin {
  if (!entrypoint) return 'unknown';
  const e = entrypoint.toLowerCase();
  if (e === 'cli') return 'cli';
  if (e === 'claude-desktop' || e === 'desktop') return 'desktop';
  if (e.startsWith('sdk')) return 'exec';
  if (/vscode|jetbrains|intellij|cursor|windsurf|zed|emacs|vim|ide/.test(e)) return 'ide';
  return 'unknown';
}

/** Entry points that have no interactive UI of their own (`claude -p`, SDK apps). */
export function isHeadlessEntrypoint(entrypoint: string | undefined): boolean {
  return !!entrypoint && entrypoint.toLowerCase().startsWith('sdk');
}

/**
 * Scans the registry directory and returns the live entries keyed by session id. Liveness =
 * pid alive and (no procStart, or ps failed, or ps start time equals procStart), exactly like
 * Claude Code's own reader; a verified (pid, procStart) pair is cached so `ps` runs once per process.
 */
export class RegistryScanner {
  private readonly verified = new Map<string, boolean>();
  private readonly lastGood = new Map<string, RegistryEntry>();

  constructor(
    private readonly dir: string,
    private readonly probe: ProcessProbe = systemProbe,
  ) {}

  async scan(): Promise<Map<string, RegistryEntry>> {
    let names: string[];
    try {
      names = await fs.readdir(this.dir);
    } catch {
      this.lastGood.clear();
      return new Map();
    }
    const seenFiles = new Set<string>();
    const live = new Map<string, RegistryEntry>();
    await Promise.all(
      names.map(async (name) => {
        if (!REGISTRY_FILE_RE.test(name)) return;
        seenFiles.add(name);
        const entry = await this.readEntry(name);
        if (!entry || entry.kind === 'daemon') return; // the background supervisor is not a conversation
        if (!(await this.isLive(entry))) return;
        const prev = live.get(entry.sessionId);
        if (!prev || (entry.startedAt ?? 0) >= (prev.startedAt ?? 0)) live.set(entry.sessionId, entry);
      }),
    );
    for (const name of [...this.lastGood.keys()]) if (!seenFiles.has(name)) this.lastGood.delete(name);
    const pids = new Set([...seenFiles].map((n) => n.slice(0, -5)));
    for (const k of [...this.verified.keys()]) if (!pids.has(k.slice(0, k.indexOf('|')))) this.verified.delete(k);
    return live;
  }

  private async readEntry(name: string): Promise<RegistryEntry | undefined> {
    let raw: string;
    try {
      const file = path.join(this.dir, name);
      const st = await fs.stat(file);
      if (!st.isFile() || st.size > MAX_REGISTRY_FILE) return undefined;
      raw = await fs.readFile(file, 'utf8');
    } catch {
      return this.lastGood.get(name);
    }
    const entry = parseRegistryEntry(name, raw);
    if (entry) {
      this.lastGood.set(name, entry);
      return entry;
    }
    // Most likely a partial write: keep the previous good content for this file until next tick.
    return this.lastGood.get(name);
  }

  private async isLive(entry: RegistryEntry): Promise<boolean> {
    if (!this.probe.isAlive(entry.pid)) {
      for (const k of [...this.verified.keys()]) if (k.startsWith(`${entry.pid}|`)) this.verified.delete(k);
      return false;
    }
    if (!entry.procStart) return true;
    const key = `${entry.pid}|${entry.procStart}`;
    const cached = this.verified.get(key);
    if (cached !== undefined) return cached;
    const started = await this.probe.startTime(entry.pid);
    if (started === undefined) return true; // ps failed: be lenient, as Claude Code is
    const ok = started === entry.procStart;
    this.verified.set(key, ok);
    return ok;
  }
}
