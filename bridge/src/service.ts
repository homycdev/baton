import { execFile } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { ensureDirSync, errnoCode, writeFileAtomicSync } from './fsutil.js';

/** launchd label / plist name. */
export const SERVICE_LABEL = 'dev.baton.bridge';
/** systemd user unit name. */
export const SYSTEMD_UNIT = 'baton-bridge.service';

export interface ServiceSpec {
  /** Absolute path of the node binary. */
  nodePath: string;
  /** Absolute path of the CLI script (dist/cli.js). */
  cliPath: string;
  /** PATH for the daemon (agents are spawned from it). */
  pathEnv: string;
  /** Combined stdout/stderr log file. */
  logFile: string;
  /** Extra environment (e.g. BATON_HOME when not the default). */
  env?: Record<string, string>;
}

export interface CommandResult {
  code: number;
  stdout: string;
  stderr: string;
}

/** Runs a command; injectable so tests never execute launchctl/systemctl. */
export type CommandRunner = (cmd: string, args: string[]) => Promise<CommandResult>;

export const defaultRunner: CommandRunner = (cmd, args) =>
  new Promise((resolve) => {
    execFile(cmd, args, { timeout: 30_000, maxBuffer: 4 * 1024 * 1024 }, (err, stdout, stderr) => {
      const code = err ? (typeof (err as { code?: unknown }).code === 'number' ? (err as { code: number }).code : 1) : 0;
      resolve({ code, stdout: String(stdout ?? ''), stderr: String(stderr ?? (err ? err.message : '')) });
    });
  });

// ------------------------------------------------------------------------------- text generation

function xml(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&apos;');
}

function serviceEnv(spec: ServiceSpec, kind: 'launchd' | 'systemd'): Record<string, string> {
  return { PATH: spec.pathEnv, ...(spec.env ?? {}), BATON_SERVICE: kind };
}

/** The LaunchAgent plist (~/Library/LaunchAgents/dev.baton.bridge.plist). */
export function launchdPlist(spec: ServiceSpec): string {
  const args = [spec.nodePath, spec.cliPath, 'start'].map((a) => `    <string>${xml(a)}</string>`).join('\n');
  const env = Object.entries(serviceEnv(spec, 'launchd'))
    .map(([k, v]) => `    <key>${xml(k)}</key>\n    <string>${xml(v)}</string>`)
    .join('\n');
  return `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>${SERVICE_LABEL}</string>
  <key>ProgramArguments</key>
  <array>
${args}
  </array>
  <key>EnvironmentVariables</key>
  <dict>
${env}
  </dict>
  <key>RunAtLoad</key>
  <true/>
  <key>KeepAlive</key>
  <true/>
  <key>ThrottleInterval</key>
  <integer>10</integer>
  <key>ProcessType</key>
  <string>Interactive</string>
  <key>StandardOutPath</key>
  <string>${xml(spec.logFile)}</string>
  <key>StandardErrorPath</key>
  <string>${xml(spec.logFile)}</string>
</dict>
</plist>
`;
}

/** Quote one ExecStart argument / Environment assignment for systemd (and escape `%` specifiers). */
function systemdQuote(s: string): string {
  return `"${s.replace(/\\/g, '\\\\').replace(/"/g, '\\"').replace(/%/g, '%%').replace(/\n/g, ' ')}"`;
}

/** The systemd user unit (~/.config/systemd/user/baton-bridge.service). */
export function systemdUnit(spec: ServiceSpec): string {
  const exec = [spec.nodePath, spec.cliPath, 'start'].map(systemdQuote).join(' ');
  const env = Object.entries(serviceEnv(spec, 'systemd'))
    .map(([k, v]) => `Environment=${systemdQuote(`${k}=${v}`)}`)
    .join('\n');
  const log = spec.logFile.replace(/%/g, '%%');
  return `[Unit]
Description=Baton bridge (control Claude Code and Codex from your phone)

[Service]
Type=simple
ExecStart=${exec}
${env}
Restart=always
RestartSec=10
StandardOutput=append:${log}
StandardError=append:${log}

[Install]
WantedBy=default.target
`;
}

// ------------------------------------------------------------------------------- environment

/** Extract PATH printed between markers (login shells may print banners around it). */
export function parseMarkedPath(output: string): string | null {
  const m = /__BATON_PATH__(.*?)__BATON_PATH__/s.exec(output);
  const p = m?.[1]?.trim();
  return p ? p : null;
}

/** Prepend `dir` to a PATH string unless already present. */
export function ensureInPath(pathEnv: string, dir: string): string {
  const parts = pathEnv.split(':').filter(Boolean);
  return parts.includes(dir) ? parts.join(':') : [dir, ...parts].join(':');
}

/**
 * PATH as the user's login shell sets it up (nvm, Homebrew, ~/.local/bin, …), so a service started at
 * login finds `claude`, `codex` and `node` like a terminal does. Falls back to the current PATH.
 */
export async function loginShellPath(run: CommandRunner = defaultRunner): Promise<string> {
  const shell = process.env.SHELL && path.isAbsolute(process.env.SHELL) ? process.env.SHELL : '/bin/sh';
  const script = 'printf "__BATON_PATH__%s__BATON_PATH__" "$PATH"';
  for (const flags of [['-ilc'], ['-lc']]) {
    try {
      const res = await run(shell, [...flags, script]);
      const p = parseMarkedPath(res.stdout);
      if (p) return p;
    } catch {
      /* try the next variant */
    }
  }
  return process.env.PATH ?? '/usr/bin:/bin:/usr/sbin:/sbin';
}

/**
 * Whether links in `dir` may vanish: per-shell or per-boot places such as fnm's multishell links
 * (`…/fnm_multishells/<pid>_<time>/bin`, under $XDG_RUNTIME_DIR on Linux), /run/user and temp folders.
 */
export function isEphemeralDir(dir: string, env: NodeJS.ProcessEnv = process.env): boolean {
  const d = path.resolve(dir);
  if (d.split(path.sep).includes('fnm_multishells')) return true;
  const roots = [env.XDG_RUNTIME_DIR, '/run/user', os.tmpdir(), '/tmp', '/private/tmp', '/var/folders', '/private/var/folders'];
  return roots.some((r) => !!r && path.isAbsolute(r) && (d === path.resolve(r) || d.startsWith(path.resolve(r) + path.sep)));
}

/**
 * A path to the running node binary that survives upgrades. Homebrew runs node from a versioned
 * directory (`/opt/homebrew/Cellar/node/25.1.0_1/bin/node`) that the next `brew upgrade` deletes,
 * which would leave the service unable to start; a PATH entry that resolves to the same binary
 * keeps working. A real directory (`/opt/homebrew/bin`) is preferred; a linked one counts when it
 * lasts (Homebrew's keg-only `/opt/homebrew/opt/node@22/bin`, Nix profiles) but not when it is
 * ephemeral (fnm's per-shell links, gone after a reboot). Shims and other nodes on PATH are skipped,
 * and `execPath` is kept when it is on PATH itself (nvm) or nothing matches.
 */
export function stableNodePath(
  execPath: string,
  pathEnv: string,
  realpath: (p: string) => string = (p) => fs.realpathSync(p),
  env: NodeJS.ProcessEnv = process.env,
): string {
  let target: string;
  try {
    target = realpath(execPath);
  } catch {
    return execPath;
  }
  let linked: string | undefined;
  for (const entry of pathEnv.split(':')) {
    if (!path.isAbsolute(entry)) continue;
    const dir = path.resolve(entry);
    const candidate = path.join(dir, 'node');
    if (candidate === execPath) return execPath;
    try {
      if (realpath(candidate) !== target) continue;
      if (realpath(dir) === dir) return candidate;
      if (!linked && !isEphemeralDir(dir, env)) linked = candidate;
    } catch {
      /* no node in this directory */
    }
  }
  return linked ?? execPath;
}

export async function buildServiceSpec(opts: {
  cliPath: string;
  logFile: string;
  batonHome?: string;
  run?: CommandRunner;
}): Promise<ServiceSpec> {
  const loginPath = await loginShellPath(opts.run);
  const nodePath = stableNodePath(process.execPath, loginPath);
  const pathEnv = ensureInPath(loginPath, path.dirname(nodePath));
  return {
    nodePath,
    cliPath: opts.cliPath,
    pathEnv,
    logFile: opts.logFile,
    env: opts.batonHome ? { BATON_HOME: opts.batonHome } : undefined,
  };
}

// ------------------------------------------------------------------------------- install / status

export interface ServiceStatus {
  supported: boolean;
  installed: boolean;
  running: boolean;
  pid?: number;
  unitPath?: string;
  detail?: string;
}

export function launchAgentPath(home: string = os.homedir()): string {
  return path.join(home, 'Library', 'LaunchAgents', `${SERVICE_LABEL}.plist`);
}

export function systemdUnitPath(env: NodeJS.ProcessEnv = process.env, home: string = os.homedir()): string {
  const base = env.XDG_CONFIG_HOME && path.isAbsolute(env.XDG_CONFIG_HOME) ? env.XDG_CONFIG_HOME : path.join(home, '.config');
  return path.join(base, 'systemd', 'user', SYSTEMD_UNIT);
}

function uidTarget(): string {
  const uid = typeof process.getuid === 'function' ? process.getuid() : 0;
  return `gui/${uid}`;
}

async function must(run: CommandRunner, cmd: string, args: string[]): Promise<CommandResult> {
  const res = await run(cmd, args);
  if (res.code !== 0) throw new Error(`${cmd} ${args.join(' ')} failed: ${(res.stderr || res.stdout).trim() || `exit ${res.code}`}`);
  return res;
}

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

/**
 * (Re)load the LaunchAgent from `file`. `launchctl bootout` returns before the running instance is
 * gone, and a `bootstrap` issued meanwhile fails with "5: Input/output error", which leaves no bridge
 * running at all. So wait until the label is unloaded (at most `timeoutMs`), and retry the bootstrap
 * twice before giving up.
 */
export async function reloadLaunchAgent(
  file: string,
  run: CommandRunner = defaultRunner,
  opts: { target?: string; pollMs?: number; timeoutMs?: number } = {},
): Promise<void> {
  const target = opts.target ?? uidTarget();
  const service = `${target}/${SERVICE_LABEL}`;
  const pollMs = opts.pollMs ?? 200;
  await run('launchctl', ['bootout', service]); // not loaded yet is fine
  const deadline = Date.now() + (opts.timeoutMs ?? 15_000);
  while (Date.now() < deadline && (await run('launchctl', ['print', service])).code === 0) await sleep(pollMs);
  let res = await run('launchctl', ['bootstrap', target, file]);
  for (let attempt = 1; res.code !== 0 && attempt < 3; attempt++) {
    await sleep(pollMs * 5);
    res = await run('launchctl', ['bootstrap', target, file]);
  }
  if (res.code !== 0) {
    throw new Error(`launchctl bootstrap ${target} ${file} failed: ${(res.stderr || res.stdout).trim() || `exit ${res.code}`}`);
  }
}

/** Write the unit and (re)load it. Returns the unit file path. */
export async function installService(spec: ServiceSpec, run: CommandRunner = defaultRunner): Promise<string> {
  ensureDirSync(path.dirname(spec.logFile), 0o700);
  if (process.platform === 'darwin') {
    const file = launchAgentPath();
    fs.mkdirSync(path.dirname(file), { recursive: true });
    writeFileAtomicSync(file, launchdPlist(spec), 0o644);
    await reloadLaunchAgent(file, run);
    return file;
  }
  if (process.platform === 'linux') {
    const file = systemdUnitPath();
    fs.mkdirSync(path.dirname(file), { recursive: true });
    writeFileAtomicSync(file, systemdUnit(spec), 0o644);
    await must(run, 'systemctl', ['--user', 'daemon-reload']);
    await must(run, 'systemctl', ['--user', 'enable', '--now', SYSTEMD_UNIT]);
    await run('systemctl', ['--user', 'restart', SYSTEMD_UNIT]);
    return file;
  }
  throw new Error(`Running Baton as a service is not supported on ${process.platform}`);
}

/** Stop and remove the unit. Resolves false when nothing was installed. */
export async function uninstallService(run: CommandRunner = defaultRunner): Promise<boolean> {
  if (process.platform === 'darwin') {
    const file = launchAgentPath();
    await run('launchctl', ['bootout', `${uidTarget()}/${SERVICE_LABEL}`]);
    return removeIfExists(file);
  }
  if (process.platform === 'linux') {
    const file = systemdUnitPath();
    await run('systemctl', ['--user', 'disable', '--now', SYSTEMD_UNIT]);
    const removed = removeIfExists(file);
    await run('systemctl', ['--user', 'daemon-reload']);
    return removed;
  }
  throw new Error(`Running Baton as a service is not supported on ${process.platform}`);
}

function removeIfExists(file: string): boolean {
  try {
    fs.unlinkSync(file);
    return true;
  } catch (e) {
    if (errnoCode(e) === 'ENOENT') return false;
    throw e;
  }
}

/** Parse `launchctl print gui/<uid>/<label>`. */
export function parseLaunchctlPrint(out: string): { running: boolean; pid?: number } {
  const state = /^\s*state = (\w+)/m.exec(out)?.[1];
  const pid = Number(/^\s*pid = (\d+)/m.exec(out)?.[1]);
  return { running: state === 'running', pid: Number.isFinite(pid) && pid > 0 ? pid : undefined };
}

/** Parse `systemctl --user show <unit> -p ActiveState -p MainPID -p LoadState`. */
export function parseSystemctlShow(out: string): { loaded: boolean; running: boolean; pid?: number } {
  const props = new Map(
    out
      .split('\n')
      .map((l) => l.trim())
      .filter((l) => l.includes('='))
      .map((l) => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)] as const),
  );
  const pid = Number(props.get('MainPID'));
  return {
    loaded: props.get('LoadState') === 'loaded',
    running: props.get('ActiveState') === 'active',
    pid: Number.isFinite(pid) && pid > 0 ? pid : undefined,
  };
}

export async function serviceStatus(run: CommandRunner = defaultRunner): Promise<ServiceStatus> {
  if (process.platform === 'darwin') {
    const file = launchAgentPath();
    const installed = fs.existsSync(file);
    const res = await run('launchctl', ['print', `${uidTarget()}/${SERVICE_LABEL}`]);
    if (res.code !== 0) return { supported: true, installed, running: false, unitPath: file, detail: installed ? 'not loaded' : undefined };
    return { supported: true, installed, unitPath: file, ...parseLaunchctlPrint(res.stdout) };
  }
  if (process.platform === 'linux') {
    const file = systemdUnitPath();
    const installed = fs.existsSync(file);
    const res = await run('systemctl', ['--user', 'show', SYSTEMD_UNIT, '-p', 'ActiveState', '-p', 'MainPID', '-p', 'LoadState']);
    if (res.code !== 0) return { supported: true, installed, running: false, unitPath: file, detail: res.stderr.trim() || undefined };
    const s = parseSystemctlShow(res.stdout);
    return { supported: true, installed, running: s.running, pid: s.pid, unitPath: file };
  }
  return { supported: false, installed: false, running: false };
}
