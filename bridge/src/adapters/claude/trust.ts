/**
 * Claude Code's workspace trust ("Do you trust the files in this folder?"), read-only from its
 * global config: a folder is trusted when it or one of its parents has
 * `projects[<dir>].hasTrustDialogAccepted: true`.
 *
 * SDK and `claude -p` sessions treat every folder as trusted (research B.1, E.6 #11), so a managed
 * session in a folder the user never trusted would run that repository's own settings (hooks, allow
 * rules, environment) before any phone approval. Managed sessions use this to load only the user's
 * settings there. Only the trust flags are read; nothing else from the file is kept or logged.
 */
import { promises as fs } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { isRecord } from './util.js';

const MAX_CONFIG_BYTES = 64 * 1024 * 1024;

/**
 * Where Claude Code keeps its global config: a legacy `<claudeHome>/.config.json` when present, else
 * `.claude.json` in $CLAUDE_CONFIG_DIR or the home directory. `override` replaces the latter (tests).
 */
export function globalConfigFiles(claudeHome: string, override?: string): string[] {
  const env = process.env.CLAUDE_CONFIG_DIR;
  const main = override ?? path.join(env && env.trim() ? path.resolve(env) : os.homedir(), '.claude.json');
  return [path.join(claudeHome, '.config.json'), main];
}

export class WorkspaceTrust {
  private cache: { key: string; trusted: Set<string> } | undefined;

  constructor(private readonly files: string[]) {}

  /** Whether Claude Code would treat `cwd` as trusted. Unknown (no or unreadable config) is untrusted. */
  async isTrusted(cwd: string): Promise<boolean> {
    const trusted = await this.trustedDirs();
    if (trusted.size === 0) return false;
    const starts = new Set([path.resolve(cwd)]);
    try {
      starts.add(await fs.realpath(cwd));
    } catch {
      /* missing folder: the resolved path only */
    }
    for (const start of starts) {
      for (let dir = start; ; ) {
        if (trusted.has(dir)) return true;
        const parent = path.dirname(dir);
        if (parent === dir) break;
        dir = parent;
      }
    }
    return false;
  }

  private async trustedDirs(): Promise<Set<string>> {
    for (const file of this.files) {
      let st;
      try {
        st = await fs.stat(file);
      } catch {
        continue; // the legacy file usually does not exist
      }
      if (!st.isFile() || st.size > MAX_CONFIG_BYTES) return new Set();
      const key = `${file}|${st.ino}|${st.size}|${st.mtimeMs}`;
      if (this.cache?.key === key) return this.cache.trusted;
      const trusted = new Set<string>();
      try {
        const parsed: unknown = JSON.parse(await fs.readFile(file, 'utf8'));
        const projects = isRecord(parsed) && isRecord(parsed.projects) ? parsed.projects : {};
        for (const [dir, v] of Object.entries(projects)) {
          if (isRecord(v) && v.hasTrustDialogAccepted === true && path.isAbsolute(dir)) trusted.add(path.resolve(dir));
        }
      } catch {
        return new Set(); // mid-write or not JSON: untrusted this time, read again next time
      }
      this.cache = { key, trusted };
      return trusted;
    }
    return new Set();
  }
}
