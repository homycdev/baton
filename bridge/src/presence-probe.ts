import { execFile } from 'node:child_process';
import os from 'node:os';

/** One reading of "is the user at this computer". null = unknown. */
export interface PresenceSample {
  idleSeconds: number | null;
  locked: boolean | null;
}

export type PresenceProbe = () => Promise<PresenceSample>;

const UNKNOWN: PresenceSample = { idleSeconds: null, locked: null };

function run(cmd: string, args: string[], timeoutMs = 3000): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile(cmd, args, { timeout: timeoutMs, maxBuffer: 8 * 1024 * 1024, windowsHide: true }, (err, stdout) => {
      if (err) reject(err);
      else resolve(String(stdout));
    });
  });
}

// ------------------------------------------------------------------------------------------- macOS

/** Seconds since the last keyboard/mouse input, from `ioreg -c IOHIDSystem` (`HIDIdleTime`, ns). */
export function parseMacIdle(ioregOutput: string): number | null {
  let best: number | null = null;
  for (const m of ioregOutput.matchAll(/"HIDIdleTime"\s*=\s*(\d+)/g)) {
    const ns = Number(m[1]);
    if (!Number.isFinite(ns)) continue;
    const s = ns / 1e9;
    best = best === null ? s : Math.min(best, s);
  }
  return best;
}

/**
 * Screen lock state from `ioreg -n Root -d1`: `IOConsoleLocked`, and in `IOConsoleUsers` the entry for
 * `uid` (`CGSSessionScreenIsLocked`, `kCGSSessionOnConsoleKey`). A user who is not on the console
 * (fast user switching, login window) counts as locked. null when the output says nothing.
 */
export function parseMacLock(ioregRootOutput: string, uid: number): boolean | null {
  // Blank out quoted values (user names, build strings) so only keys and scalar values remain.
  const text = ioregRootOutput.replace(/=\s*"(?:[^"\\\n]|\\.)*"/g, '=""');
  if (/"IOConsoleLocked"\s*=\s*Yes/.test(text)) return true;
  const usersLine = /"IOConsoleUsers"\s*=\s*\((.*)\)\s*$/m.exec(text);
  if (!usersLine?.[1]) return /"IOConsoleLocked"\s*=\s*No/.test(text) ? false : null;
  const mine = topLevelDicts(usersLine[1]).find((d) =>
    new RegExp(`"kCGSSessionUserIDKey"\\s*=\\s*${uid}(?!\\d)`).test(d),
  );
  if (!mine) return true;
  if (/"kCGSSessionOnConsoleKey"\s*=\s*No/.test(mine)) return true;
  return /"CGSSessionScreenIsLocked"\s*=\s*Yes/.test(mine);
}

/** `{…},{…}` → the top-level `{…}` substrings (quoted strings were blanked by the caller). */
function topLevelDicts(s: string): string[] {
  const out: string[] = [];
  let depth = 0;
  let start = -1;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (ch === '{') {
      if (depth === 0) start = i;
      depth++;
    } else if (ch === '}' && depth > 0) {
      depth--;
      if (depth === 0 && start >= 0) out.push(s.slice(start, i + 1));
    }
  }
  return out;
}

async function macProbe(): Promise<PresenceSample> {
  const uid = typeof process.getuid === 'function' ? process.getuid() : -1;
  const [idleOut, rootOut] = await Promise.allSettled([
    run('ioreg', ['-r', '-c', 'IOHIDSystem', '-d', '1', '-k', 'HIDIdleTime']),
    run('ioreg', ['-n', 'Root', '-d', '1']),
  ]);
  return {
    idleSeconds: idleOut.status === 'fulfilled' ? parseMacIdle(idleOut.value) : null,
    locked: rootOut.status === 'fulfilled' ? parseMacLock(rootOut.value, uid) : null,
  };
}

// ------------------------------------------------------------------------------------------- Linux

/** Parse `loginctl show-session … -p IdleHint -p IdleSinceHint -p LockedHint`. */
export function parseLoginctl(output: string, nowMs: number): PresenceSample {
  const props = new Map<string, string>();
  for (const line of output.split('\n')) {
    const i = line.indexOf('=');
    if (i > 0) props.set(line.slice(0, i).trim(), line.slice(i + 1).trim());
  }
  const locked = props.has('LockedHint') ? props.get('LockedHint') === 'yes' : null;
  let idleSeconds: number | null = null;
  const idleHint = props.get('IdleHint');
  if (idleHint === 'no') idleSeconds = 0;
  else if (idleHint === 'yes') {
    const sinceUs = Number(props.get('IdleSinceHint'));
    idleSeconds = Number.isFinite(sinceUs) && sinceUs > 0 ? Math.max(0, (nowMs - sinceUs / 1000) / 1000) : null;
  }
  return { idleSeconds, locked };
}

async function linuxSessionId(): Promise<string | null> {
  const fromEnv = process.env.XDG_SESSION_ID?.trim();
  if (fromEnv) return fromEnv;
  const uid = typeof process.getuid === 'function' ? process.getuid() : null;
  if (uid === null) return null;
  try {
    const id = (await run('loginctl', ['show-user', String(uid), '-p', 'Display', '--value'], 2000)).trim();
    return /^[\w-]+$/.test(id) ? id : null;
  } catch {
    return null;
  }
}

async function linuxProbe(): Promise<PresenceSample> {
  let idleSeconds: number | null = null;
  let locked: boolean | null = null;
  if (process.env.DISPLAY) {
    try {
      const ms = Number((await run('xprintidle', [], 2000)).trim());
      if (Number.isFinite(ms) && ms >= 0) idleSeconds = ms / 1000;
    } catch {
      /* not installed / no X server */
    }
  }
  const sid = await linuxSessionId();
  if (sid) {
    try {
      const out = await run('loginctl', ['show-session', sid, '-p', 'IdleHint', '-p', 'IdleSinceHint', '-p', 'LockedHint'], 2000);
      const sample = parseLoginctl(out, Date.now());
      locked = sample.locked;
      if (idleSeconds === null) idleSeconds = sample.idleSeconds;
    } catch {
      /* no systemd-logind */
    }
  }
  return { idleSeconds, locked };
}

/** The OS-specific probe. Unsupported platforms report "unknown" (treated as present). */
export function defaultPresenceProbe(platform: NodeJS.Platform = os.platform()): PresenceProbe {
  if (platform === 'darwin') return macProbe;
  if (platform === 'linux') return linuxProbe;
  return async () => UNKNOWN;
}
