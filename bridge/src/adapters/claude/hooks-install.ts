/**
 * Consented install/uninstall of Baton's Claude Code hooks (research E.4): the `baton-hook` relay
 * script plus entries merged into `<claudeHome>/settings.json`. Never replaces other hooks, keeps a
 * timestamped backup, writes atomically, and aborts on a file it cannot parse.
 */
import { randomBytes } from 'node:crypto';
import { constants as fsc, existsSync, promises as fs, readFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { BatonError } from '../../protocol.js';
import { settingsPath as settingsFile } from './paths.js';
import { errorCode, errorMessage, isRecord } from './util.js';
import { oldestVersion, versionAtLeast } from './version.js';

export interface HookEventSpec {
  event: string;
  timeout: number;
  async: boolean;
}

/** Events every supported CLI (≥ 2.1.132) knows, with the timeouts from research E.4. */
export const BASE_HOOK_EVENTS: readonly HookEventSpec[] = [
  { event: 'PermissionRequest', timeout: 3600, async: false },
  { event: 'Notification', timeout: 10, async: true },
  { event: 'UserPromptSubmit', timeout: 10, async: true },
  { event: 'PostToolUse', timeout: 10, async: true },
  { event: 'PostToolUseFailure', timeout: 10, async: true },
  { event: 'Stop', timeout: 10, async: true },
  { event: 'StopFailure', timeout: 10, async: true },
  { event: 'SessionStart', timeout: 10, async: true },
  { event: 'SessionEnd', timeout: 2, async: false },
];

export const INTERRUPT_HOOK: HookEventSpec = { event: 'Interrupt', timeout: 10, async: true };
export const INTERRUPT_MIN_VERSION = '2.1.335';
export const RELAY_NAME = 'baton-hook';

/** Hook events to write: only what the oldest local CLI supports. */
export function hookEventsFor(cliVersions: readonly string[]): HookEventSpec[] {
  const oldest = oldestVersion([...cliVersions]);
  const events = [...BASE_HOOK_EVENTS];
  if (oldest && versionAtLeast(oldest, INTERRUPT_MIN_VERSION)) events.push(INTERRUPT_HOOK);
  return events;
}

function singleQuote(s: string): string {
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

function escapeDouble(s: string): string {
  return s.replace(/[\\"$`]/g, (c) => `\\${c}`);
}

/** The POSIX sh relay. Always exits 0; prints the daemon's answer only for a decision. */
export function relayScript(socketPath: string): string {
  return `#!/bin/sh
# Baton hook relay, installed by Baton for "Approve from phone".
# Remove it with "baton hooks uninstall"; it only forwards hook JSON to the local Baton bridge.
# Usage: ${RELAY_NAME} <HookEventName>   stdin: hook JSON   stdout: decision JSON or nothing. Always exits 0.
EVENT="$1"
case "$EVENT" in
  ''|*[!A-Za-z]*) cat >/dev/null 2>&1; exit 0 ;;
esac
SOCK=${singleQuote(socketPath)}
case "$EVENT" in
  PermissionRequest) MAX=3590 ;;
  SessionEnd)        MAX=1 ;;
  *)                 MAX=5 ;;
esac
if [ ! -S "$SOCK" ] || ! command -v curl >/dev/null 2>&1; then
  cat >/dev/null 2>&1
  exit 0
fi
OUT=$(curl --silent --fail --max-time "$MAX" --unix-socket "$SOCK" \\
  -H 'Content-Type: application/json' \\
  -H "X-Baton-Managed: \${BATON_MANAGED_SESSION:-}" \\
  --data-binary @- "http://localhost/hooks/$EVENT" 2>/dev/null) || exit 0
[ -n "$OUT" ] && printf '%s\\n' "$OUT"
exit 0
`;
}

/** The shell command written into settings.json (`"$HOME/…/baton-hook" <Event>` when under home). */
export function hookCommand(scriptPath: string, event: string, homeDir = os.homedir()): string {
  const abs = path.resolve(scriptPath);
  const rel = path.relative(homeDir, abs);
  const quoted = rel && !rel.startsWith('..') && !path.isAbsolute(rel) ? `"$HOME/${escapeDouble(rel.split(path.sep).join('/'))}"` : `"${escapeDouble(abs)}"`;
  return `${quoted} ${event}`;
}

/** First word of a shell command, unquoted, with `$HOME`/`${HOME}`/`~` expanded. */
export function commandTarget(command: string, homeDir = os.homedir()): string | undefined {
  const s = command.trim();
  if (!s) return undefined;
  let word = '';
  let i = 0;
  if (s[0] === '"' || s[0] === "'") {
    const q = s[0];
    i = 1;
    while (i < s.length && s[i] !== q) {
      if (q === '"' && s[i] === '\\' && i + 1 < s.length) i++;
      word += s[i];
      i++;
    }
  } else {
    while (i < s.length && !/\s/.test(s[i]!)) word += s[i++];
  }
  if (word.startsWith('$HOME/')) word = path.join(homeDir, word.slice(6));
  else if (word.startsWith('${HOME}/')) word = path.join(homeDir, word.slice(8));
  else if (word.startsWith('~/')) word = path.join(homeDir, word.slice(2));
  return word || undefined;
}

export interface OwnershipMatcher {
  scriptPath?: string;
  homeDir?: string;
}

/**
 * Whether a hook handler is one of Baton's: its command runs our script path or any `baton-hook`
 * relay (a stale entry from an earlier install location would otherwise relay every event twice).
 */
export function isBatonHandler(h: unknown, m: OwnershipMatcher = {}): boolean {
  if (!isRecord(h) || h.type !== 'command' || typeof h.command !== 'string') return false;
  const target = commandTarget(h.command, m.homeDir);
  if (!target) return false;
  if (m.scriptPath && path.resolve(target) === path.resolve(m.scriptPath)) return true;
  return path.basename(target) === RELAY_NAME;
}

interface MergeResult {
  settings: Record<string, unknown>;
  changed: boolean;
  removed: number;
}

function desiredHandler(spec: HookEventSpec, scriptPath: string, homeDir?: string): Record<string, unknown> {
  return {
    type: 'command',
    command: hookCommand(scriptPath, spec.event, homeDir),
    timeout: spec.timeout,
    ...(spec.async ? { async: true } : {}),
  };
}

function sameJson(a: unknown, b: unknown): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}

function badShape(what: string): BatonError {
  return new BatonError('conflict', `${what} has an unexpected shape; fix it by hand, then try again. Nothing was changed.`);
}

/**
 * Merge Baton's entries into a parsed settings object (pure). With `specs` empty, removes ours.
 * Keeps an identical existing entry in place so repeated installs do not churn the file.
 */
export function mergeHooks(
  original: Record<string, unknown>,
  specs: readonly HookEventSpec[],
  m: { scriptPath?: string; homeDir?: string; installPath?: string },
): MergeResult {
  const settings = structuredClone(original);
  const rawHooks = settings.hooks;
  if (rawHooks !== undefined && !isRecord(rawHooks)) throw badShape('The "hooks" setting');
  const hooks: Record<string, unknown> = rawHooks ? { ...rawHooks } : {};
  const desired = new Map(specs.map((s) => [s.event, s]));
  const owner: OwnershipMatcher = { scriptPath: m.scriptPath, homeDir: m.homeDir };
  let removed = 0;

  for (const event of desired.keys()) {
    if (hooks[event] !== undefined && !Array.isArray(hooks[event])) throw badShape(`The "hooks.${event}" setting`);
  }

  for (const [event, value] of Object.entries(hooks)) {
    if (!Array.isArray(value)) continue; // not ours to touch
    const spec = desired.get(event);
    const want = spec && m.installPath ? desiredHandler(spec, m.installPath, m.homeDir) : undefined;
    let kept = false;
    let touched = false;
    const next: unknown[] = [];
    for (const group of value) {
      if (!isRecord(group) || !Array.isArray(group.hooks)) {
        next.push(group);
        continue;
      }
      const ours = group.hooks.filter((h) => isBatonHandler(h, owner));
      if (!ours.length) {
        next.push(group);
        continue;
      }
      if (want && !kept && group.hooks.length === 1 && group.matcher === undefined && sameJson(group.hooks[0], want)) {
        kept = true;
        next.push(group);
        continue;
      }
      touched = true;
      removed += ours.length;
      const rest = group.hooks.filter((h) => !isBatonHandler(h, owner));
      if (rest.length) next.push({ ...group, hooks: rest });
    }
    if (want && !kept) {
      next.push({ hooks: [want] });
      touched = true;
    }
    if (!touched) continue;
    if (next.length) hooks[event] = next;
    else delete hooks[event];
  }

  if (m.installPath) {
    for (const spec of specs) {
      if (hooks[spec.event] === undefined) hooks[spec.event] = [{ hooks: [desiredHandler(spec, m.installPath, m.homeDir)] }];
    }
  }

  if (Object.keys(hooks).length) settings.hooks = hooks;
  else if (rawHooks !== undefined && Object.keys(rawHooks).length) delete settings.hooks; // emptied by our removal
  return { settings, changed: !sameJson(settings, original), removed };
}

interface LoadedSettings {
  exists: boolean;
  text: string;
  settings: Record<string, unknown>;
  mode?: number;
}

async function loadSettings(file: string): Promise<LoadedSettings> {
  let text: string;
  let mode: number | undefined;
  try {
    const [buf, st] = await Promise.all([fs.readFile(file), fs.stat(file)]);
    text = buf.toString('utf8');
    mode = st.mode & 0o777;
  } catch (e) {
    if (errorCode(e) === 'ENOENT') return { exists: false, text: '', settings: {} };
    throw new BatonError('internal', `Could not read ${file}: ${errorMessage(e)}`);
  }
  if (!text.trim()) return { exists: true, text, settings: {}, mode };
  let parsed: unknown;
  try {
    parsed = JSON.parse(text.replace(/^﻿/, ''));
  } catch (e) {
    throw new BatonError('conflict', `${file} is not valid JSON (${errorMessage(e)}). Fix it, then try again. Nothing was changed.`);
  }
  if (!isRecord(parsed)) throw badShape(file);
  return { exists: true, text, settings: parsed, mode };
}

function stamp(now: Date): string {
  const p = (n: number) => String(n).padStart(2, '0');
  return `${now.getFullYear()}${p(now.getMonth() + 1)}${p(now.getDate())}-${p(now.getHours())}${p(now.getMinutes())}${p(now.getSeconds())}`;
}

async function backup(file: string, now: Date): Promise<string> {
  const base = `${file}.baton-backup-${stamp(now)}`;
  for (let i = 0; i < 100; i++) {
    const candidate = i === 0 ? base : `${base}-${i}`;
    try {
      await fs.copyFile(file, candidate, fsc.COPYFILE_EXCL);
      return candidate;
    } catch (e) {
      if (errorCode(e) !== 'EEXIST') throw new BatonError('internal', `Could not back up ${file}: ${errorMessage(e)}`);
    }
  }
  throw new BatonError('internal', `Could not back up ${file}: too many backups`);
}

/** Write via temp file + rename in the same directory. */
export async function atomicWrite(file: string, content: string, mode: number): Promise<void> {
  const tmp = path.join(path.dirname(file), `.${path.basename(file)}.baton-${process.pid}-${randomBytes(4).toString('hex')}.tmp`);
  let fh: fs.FileHandle | undefined;
  try {
    fh = await fs.open(tmp, 'wx', mode);
    await fh.writeFile(content, 'utf8');
    await fh.chmod(mode);
    await fh.sync();
    await fh.close();
    fh = undefined;
    await fs.rename(tmp, file);
  } catch (e) {
    await fh?.close().catch(() => undefined);
    await fs.unlink(tmp).catch(() => undefined);
    throw e;
  }
}

function serialize(settings: Record<string, unknown>, previous: string): string {
  const json = JSON.stringify(settings, null, 2);
  return previous && !previous.endsWith('\n') ? json : `${json}\n`;
}

export interface ApplyResult {
  settingsPath: string;
  backupPath?: string;
  changed: boolean;
  removed: number;
}

/**
 * Read–merge–write with a concurrent-writer guard: if the file changes between our read and our
 * rename, start over (Claude Code itself may write settings, e.g. from /config).
 */
export async function applyHooks(
  claudeHome: string,
  specs: readonly HookEventSpec[],
  m: { scriptPath?: string; homeDir?: string; installPath?: string; now?: Date },
): Promise<ApplyResult> {
  const file = settingsFile(claudeHome);
  for (let attempt = 0; attempt < 3; attempt++) {
    const loaded = await loadSettings(file);
    const merged = mergeHooks(loaded.settings, specs, m);
    if (!merged.changed) return { settingsPath: file, changed: false, removed: 0 };
    if (!loaded.exists && !m.installPath) return { settingsPath: file, changed: false, removed: 0 };
    await fs.mkdir(claudeHome, { recursive: true, mode: 0o700 });
    const current = await fs.readFile(file, 'utf8').catch((e: unknown) => (errorCode(e) === 'ENOENT' ? undefined : Promise.reject(e)));
    if ((current ?? '') !== loaded.text || (current !== undefined) !== loaded.exists) continue;
    const backupPath = loaded.exists && loaded.text.trim() ? await backup(file, m.now ?? new Date()) : undefined;
    // Write through a symlinked settings file (dotfiles setups) instead of replacing the link.
    const target = loaded.exists ? await fs.realpath(file).catch(() => file) : file;
    await atomicWrite(target, serialize(merged.settings, loaded.text), loaded.mode ?? 0o644);
    return { settingsPath: file, backupPath, changed: true, removed: merged.removed };
  }
  throw new BatonError('conflict', `${file} keeps changing; try again in a moment. Nothing was changed.`);
}

/** Throws what applyHooks would for this file (unparsable, unexpected shape) without writing anything. */
export async function checkSettings(
  claudeHome: string,
  specs: readonly HookEventSpec[],
  m: { scriptPath?: string; homeDir?: string; installPath?: string },
): Promise<void> {
  const loaded = await loadSettings(settingsFile(claudeHome));
  mergeHooks(loaded.settings, specs, m);
}

/** Install the relay script (0755). */
export async function writeRelayScript(scriptPath: string, socketPath: string): Promise<void> {
  const abs = path.resolve(scriptPath);
  await fs.mkdir(path.dirname(abs), { recursive: true, mode: 0o755 });
  await atomicWrite(abs, relayScript(socketPath), 0o755);
}

/**
 * Synchronous check used by status displays. With `m.scriptPath`, only entries that run that very
 * relay count, and only while it exists: entries left by an earlier install location (another
 * BATON_HOME, a moved bridge) relay to a bridge that is gone, so they read as "not installed" and the
 * next install replaces them (mergeHooks treats every `baton-hook` entry as ours).
 */
export function hooksInstalledSync(claudeHome: string, m: OwnershipMatcher = {}): boolean {
  let parsed: unknown;
  try {
    parsed = JSON.parse(readFileSync(settingsFile(claudeHome), 'utf8').replace(/^﻿/, ''));
  } catch {
    return false;
  }
  if (!isRecord(parsed) || !isRecord(parsed.hooks)) return false;
  const groups = parsed.hooks.PermissionRequest;
  if (!Array.isArray(groups)) return false;
  const live = (h: unknown): boolean => {
    if (!isBatonHandler(h, m)) return false;
    if (!m.scriptPath) return true;
    const target = isRecord(h) && typeof h.command === 'string' ? commandTarget(h.command, m.homeDir) : undefined;
    return target !== undefined && path.resolve(target) === path.resolve(m.scriptPath);
  };
  if (!groups.some((g) => isRecord(g) && Array.isArray(g.hooks) && g.hooks.some(live))) return false;
  return !m.scriptPath || existsSync(m.scriptPath);
}
