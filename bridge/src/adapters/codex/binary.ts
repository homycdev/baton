/**
 * Locating the `codex` CLI, reading its version, and building the environment for the app-server
 * children. A bridge started by launchd/systemd has a minimal PATH; agent commands run inside the
 * app-server's environment (§7.7), so the children get the user's login-shell PATH.
 */
import { execFile } from 'node:child_process';
import { promises as fsp, constants as fsConstants } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { log } from '../../log.js';
import { parseVersion } from './util.js';

const START = '__BATON_CODEX_PATH_START__';
const END = '__BATON_CODEX_PATH_END__';

let loginPathCache: Promise<string> | undefined;

/** Directories where `codex` commonly lives even when they are missing from PATH. */
function fallbackDirs(): string[] {
  if (process.platform === 'win32') return [];
  const home = os.homedir();
  return [
    '/opt/homebrew/bin',
    '/usr/local/bin',
    path.join(home, '.local', 'bin'),
    path.join(home, '.npm-global', 'bin'),
    path.join(home, '.volta', 'bin'),
    path.join(home, '.bun', 'bin'),
    path.join(home, 'bin'),
    '/usr/bin',
    '/bin',
    '/usr/sbin',
    '/sbin',
  ];
}

function uniqueJoin(parts: string[]): string {
  return [...new Set(parts.filter(Boolean))].join(path.delimiter);
}

function probeLoginShell(timeoutMs: number): Promise<string | undefined> {
  if (process.platform === 'win32') return Promise.resolve(undefined);
  const shell = process.env.SHELL && path.isAbsolute(process.env.SHELL) ? process.env.SHELL : '/bin/sh';
  return new Promise((resolve) => {
    try {
      execFile(
        shell,
        ['-ilc', `printf '%s%s%s' '${START}' "$PATH" '${END}'`],
        {
          timeout: timeoutMs,
          windowsHide: true,
          env: { ...process.env, TERM: 'dumb' },
          maxBuffer: 1024 * 1024,
        },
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

/** The login shell's PATH merged with the bridge's PATH and common tool directories (cached). */
export function loginShellPath(timeoutMs = 4000): Promise<string> {
  loginPathCache ??= probeLoginShell(timeoutMs).then((shellPath) => {
    const base = [...(process.env.PATH ?? '').split(path.delimiter), ...fallbackDirs()];
    if (!shellPath) return uniqueJoin(base);
    return uniqueJoin([...shellPath.split(path.delimiter), ...base]);
  });
  return loginPathCache;
}

async function isExecutableFile(p: string): Promise<boolean> {
  try {
    const st = await fsp.stat(p);
    if (!st.isFile()) return false;
    await fsp.access(p, fsConstants.X_OK);
    return true;
  } catch {
    return false;
  }
}

/**
 * Absolute path of the codex binary: `explicit` if given (absolute, or a bare name searched on
 * PATH), else `codex` on `searchPath` and the fallback directories. Undefined when not found.
 */
export async function resolveCodexBinary(explicit: string | undefined, searchPath: string): Promise<string | undefined> {
  const dirs = [...searchPath.split(path.delimiter), ...fallbackDirs()].filter(Boolean);
  const names = process.platform === 'win32' ? ['codex.exe', 'codex.cmd', 'codex'] : ['codex'];
  if (explicit) {
    if (explicit.includes('/') || explicit.includes('\\')) {
      const abs = path.resolve(explicit.startsWith('~/') ? path.join(os.homedir(), explicit.slice(2)) : explicit);
      return (await isExecutableFile(abs)) ? abs : undefined;
    }
    names.splice(0, names.length, explicit);
  }
  for (const dir of [...new Set(dirs)]) {
    for (const name of names) {
      const p = path.join(dir, name);
      if (await isExecutableFile(p)) return p;
    }
  }
  return undefined;
}

export interface CodexVersionInfo {
  version?: string;
  error?: string;
}

/** `codex --version` → `0.146.0`. */
export function readCodexVersion(binary: string, env: NodeJS.ProcessEnv, timeoutMs = 15_000): Promise<CodexVersionInfo> {
  return new Promise((resolve) => {
    try {
      execFile(binary, ['--version'], { timeout: timeoutMs, env, windowsHide: true, maxBuffer: 256 * 1024 }, (err, stdout, stderr) => {
        const out = `${String(stdout ?? '')}\n${String(stderr ?? '')}`;
        const version = parseVersion(out);
        if (version) return resolve({ version });
        if (err) return resolve({ error: `\`${path.basename(binary)} --version\` failed: ${err.message.split('\n')[0]}` });
        resolve({ error: 'could not parse the codex version' });
      });
    } catch (e) {
      resolve({ error: `cannot run ${binary}: ${(e as Error).message}` });
    }
  });
}

/** `$CODEX_HOME` for the children, or `~/.codex`. */
export function resolveCodexHome(explicit?: string): string {
  if (explicit) return path.resolve(explicit);
  const env = process.env.CODEX_HOME?.trim();
  if (env) return path.resolve(env);
  return path.join(os.homedir(), '.codex');
}

/** Environment for codex children: the bridge env + PATH + CODEX_HOME (+ test extras). */
export function codexChildEnv(opts: {
  pathValue: string;
  codexHome?: string;
  extra?: Record<string, string>;
}): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = { ...process.env, PATH: opts.pathValue };
  if (opts.codexHome) env.CODEX_HOME = opts.codexHome;
  // Never let a debugger flag from the bridge leak into codex (it is not a Node process, but an
  // npm-installed codex is a Node shim).
  delete env.NODE_OPTIONS;
  if (opts.extra) Object.assign(env, opts.extra);
  return env;
}

export function logVersionSkew(version: string | undefined, bindings: string): void {
  if (!version) return;
  if (version !== bindings) {
    log.warn(
      `codex ${version} differs from the ${bindings} protocol bindings Baton was built with; ` +
        'unknown fields and events are ignored, but some features may not work',
    );
  }
}
