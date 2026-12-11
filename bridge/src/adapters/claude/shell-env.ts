/**
 * A realistic PATH for managed sessions. A daemon started by launchd/systemd gets a minimal PATH,
 * and the SDK's `env` replaces the child environment, so Claude's Bash tool would not find node,
 * git or Homebrew tools (research A.2). Resolved once from the user's login shell.
 */
import { execFile } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';

const START = '__BATON_PATH_START__';
const END = '__BATON_PATH_END__';

let cached: Promise<string> | undefined;

function fallbackPath(): string {
  const home = os.homedir();
  const extra =
    process.platform === 'win32'
      ? []
      : ['/opt/homebrew/bin', '/opt/homebrew/sbin', '/usr/local/bin', path.join(home, '.local', 'bin'), '/usr/bin', '/bin', '/usr/sbin', '/sbin'];
  const parts = [...(process.env.PATH ?? '').split(path.delimiter), ...extra].filter(Boolean);
  return [...new Set(parts)].join(path.delimiter);
}

function probeLoginShell(timeoutMs: number): Promise<string | undefined> {
  if (process.platform === 'win32') return Promise.resolve(undefined);
  const shell = process.env.SHELL && path.isAbsolute(process.env.SHELL) ? process.env.SHELL : '/bin/sh';
  return new Promise((resolve) => {
    try {
      execFile(
        shell,
        ['-ilc', `printf '%s%s%s' '${START}' "$PATH" '${END}'`],
        { timeout: timeoutMs, windowsHide: true, env: process.env, maxBuffer: 1024 * 1024 },
        (_err, stdout) => {
          const out = String(stdout ?? '');
          const s = out.lastIndexOf(START);
          const e = out.lastIndexOf(END);
          resolve(s >= 0 && e > s ? out.slice(s + START.length, e).trim() || undefined : undefined);
        },
      );
    } catch {
      resolve(undefined);
    }
  });
}

/** PATH from the login shell merged with the daemon's PATH and common tool directories. */
export function loginShellPath(timeoutMs = 4000): Promise<string> {
  cached ??= probeLoginShell(timeoutMs).then((shellPath) => {
    const base = fallbackPath();
    if (!shellPath) return base;
    const parts = [...shellPath.split(path.delimiter), ...base.split(path.delimiter)].filter(Boolean);
    return [...new Set(parts)].join(path.delimiter);
  });
  return cached;
}
