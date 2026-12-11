/** Locations inside the Claude config directory (~/.claude or $CLAUDE_CONFIG_DIR). Read-only. */
import { existsSync, promises as fs } from 'node:fs';
import os from 'node:os';
import path from 'node:path';

export function resolveClaudeHome(override?: string): string {
  const env = process.env.CLAUDE_CONFIG_DIR;
  return path.resolve(override ?? (env && env.trim() ? env : path.join(os.homedir(), '.claude')));
}

export function projectsDir(home: string): string {
  return path.join(home, 'projects');
}

export function registryDir(home: string): string {
  return path.join(home, 'sessions');
}

export function settingsPath(home: string): string {
  return path.join(home, 'settings.json');
}

/** Claude Code's project directory name: every non-alphanumeric character becomes `-`. */
export function projectDirName(cwd: string): string {
  return cwd.replace(/[^a-zA-Z0-9]/g, '-');
}

/**
 * Native session ids arrive from the phone and end up in file paths: accept only plain ids
 * (Claude uses UUIDs) so nothing like `../` can reach the filesystem.
 */
export function isSafeSessionId(id: string): boolean {
  return /^[A-Za-z0-9][A-Za-z0-9_-]{7,127}$/.test(id);
}

export function expandTilde(p: string): string {
  if (p === '~') return os.homedir();
  if (p.startsWith('~/')) return path.join(os.homedir(), p.slice(2));
  return p;
}

export function isInside(child: string, parent: string): boolean {
  const c = path.resolve(child);
  const p = path.resolve(parent);
  return c.startsWith(p + path.sep);
}

/**
 * A transcript path reported by a hook, accepted only when it is a `.jsonl` file inside
 * `<home>/projects/` (the hook socket is local, but never let it point us at arbitrary files).
 */
export function acceptTranscriptPath(home: string, reported: unknown): string | undefined {
  if (typeof reported !== 'string' || reported.length === 0 || reported.length > 4096) return undefined;
  const abs = path.resolve(expandTilde(reported));
  if (!abs.endsWith('.jsonl') || !isInside(abs, projectsDir(home))) return undefined;
  return abs;
}

/** Find `<home>/projects/<dir>/<sessionId>.jsonl`, trying the cwd-derived directory first. */
export async function findTranscript(home: string, sessionId: string, cwd?: string): Promise<string | undefined> {
  if (!isSafeSessionId(sessionId)) return undefined;
  const root = projectsDir(home);
  const file = `${sessionId}.jsonl`;
  if (cwd) {
    const direct = path.join(root, projectDirName(cwd), file);
    if (existsSync(direct)) return direct;
  }
  let dirs: string[];
  try {
    dirs = await fs.readdir(root);
  } catch {
    return undefined;
  }
  for (const d of dirs) {
    const candidate = path.join(root, d, file);
    if (existsSync(candidate)) return candidate;
  }
  return undefined;
}
