/** Past sessions: transcript files under `<claudeHome>/projects/<dir>/<sessionId>.jsonl`. */
import { promises as fs } from 'node:fs';
import path from 'node:path';
import { isSafeSessionId, projectsDir } from './paths.js';
import { mapLimit } from './util.js';

export interface TranscriptFileInfo {
  sessionId: string;
  path: string;
  mtimeMs: number;
  size: number;
}

/** Every top-level transcript (subagent transcripts live in subdirectories and are skipped). */
export async function listTranscriptFiles(claudeHome: string): Promise<TranscriptFileInfo[]> {
  const root = projectsDir(claudeHome);
  let dirs: string[];
  try {
    dirs = (await fs.readdir(root, { withFileTypes: true })).filter((d) => d.isDirectory()).map((d) => d.name);
  } catch {
    return [];
  }
  const out: TranscriptFileInfo[] = [];
  await mapLimit(dirs, 8, async (name) => {
    const dir = path.join(root, name);
    let files: string[];
    try {
      files = await fs.readdir(dir);
    } catch {
      return;
    }
    for (const f of files) {
      if (!f.endsWith('.jsonl')) continue;
      const sessionId = f.slice(0, -'.jsonl'.length);
      if (!isSafeSessionId(sessionId)) continue;
      const file = path.join(dir, f);
      try {
        const st = await fs.stat(file);
        // mtimeMs is fractional on APFS/ext4; it ends up in Session.updatedAt/Project.lastUsed, which
        // the app decodes as Long (a fraction fails the whole frame).
        if (st.isFile() && st.size > 0) out.push({ sessionId, path: file, mtimeMs: Math.floor(st.mtimeMs), size: st.size });
      } catch {
        /* vanished */
      }
    }
  });
  return out;
}

export interface RecentOptions {
  limit: number;
  maxAgeDays: number;
  /** Always keep at least this many of the newest, whatever their age. */
  minKeep: number;
  now?: number;
}

/** Newest first, one file per session id, bounded by count and age. */
export function selectRecent(files: TranscriptFileInfo[], o: RecentOptions): TranscriptFileInfo[] {
  const now = o.now ?? Date.now();
  const cutoff = now - o.maxAgeDays * 86_400_000;
  const byId = new Map<string, TranscriptFileInfo>();
  for (const f of files) {
    const prev = byId.get(f.sessionId);
    if (!prev || f.mtimeMs > prev.mtimeMs) byId.set(f.sessionId, f);
  }
  const sorted = [...byId.values()].sort((a, b) => b.mtimeMs - a.mtimeMs);
  const out: TranscriptFileInfo[] = [];
  for (const f of sorted) {
    if (out.length >= o.limit) break;
    if (out.length >= o.minKeep && f.mtimeMs < cutoff) break;
    out.push(f);
  }
  return out;
}
