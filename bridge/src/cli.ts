#!/usr/bin/env node
import fs from 'node:fs';
import { createInterface } from 'node:readline/promises';
import { parseArgs } from 'node:util';
import { claudeHooksInstalled, installClaudeHooks, uninstallClaudeHooks } from './adapters/claude/index.js';
import { awayDescription, fingerprintLines, renderBanner, renderDevices, renderPairing, terminalStyle, type Style } from './banner.js';
import { Bridge, stopOnSignals } from './bridge.js';
import { ConfigError, ConfigStore, readConfigFile, validateMachineName } from './config.js';
import { ControlClient, DaemonNotRunningError, type BridgeStatus, type DeviceSummary } from './control.js';
import { log } from './log.js';
import { batonPaths, resolveBatonHome, tildify, type BatonPaths } from './paths.js';
import { BatonError } from './protocol.js';
import { buildServiceSpec, installService, serviceStatus, uninstallService } from './service.js';
import { SocketInUseError } from './unix-socket.js';
import { BRIDGE_VERSION } from './version.js';

const HELP = `Baton bridge ${BRIDGE_VERSION} — control the Claude Code and Codex sessions on this computer from your phone.

Usage
  baton [start] [--port N] [--name NAME] [--host ADDR] [--insecure] [--no-mdns] [--verbose]
                                   run the bridge in the foreground
  baton pair [--json]              show a one-time pairing QR code (bridge must be running)
  baton status [--json]            is the bridge running? addresses, phones, agents
  baton devices [--json]           list paired phones
  baton devices revoke <id>        unpair a phone and disconnect it
  baton rename <name>              rename this computer for every phone (--reset: back to the host name)
  baton hooks install [--yes]      let the phone answer permission prompts of terminal sessions
  baton hooks uninstall            remove exactly Baton's hook entries again
  baton hooks status
  baton service install            start the bridge at login (launchd / systemd --user)
  baton service uninstall
  baton service status
  baton --version | help

Environment
  BATON_HOME   state directory (default ~/.baton)
  BATON_LOG    log level: debug, info, warn, error (default info)
`;

class UsageError extends Error {}

type Exit = number | 'running';

function out(s = ''): void {
  process.stdout.write(s + '\n');
}

function controlClient(paths: BatonPaths): ControlClient {
  return new ControlClient(paths.controlSocket);
}

function notRunningHint(st: Style): string {
  return `${st.warn('The Baton bridge is not running.')} Start it with ${st.bold('baton start')} (or ${st.bold('baton service install')} to run it at login).`;
}

function parse<T extends Record<string, { type: 'string' | 'boolean'; short?: string }>>(args: string[], options: T) {
  try {
    return parseArgs({ args, options, allowPositionals: true, strict: true });
  } catch (e) {
    throw new UsageError((e as Error).message);
  }
}

// ------------------------------------------------------------------------------- start

async function cmdStart(args: string[]): Promise<Exit> {
  const { values, positionals } = parse(args, {
    port: { type: 'string', short: 'p' },
    name: { type: 'string', short: 'n' },
    host: { type: 'string' },
    insecure: { type: 'boolean' },
    'no-mdns': { type: 'boolean' },
    verbose: { type: 'boolean' },
  });
  if (positionals.length) throw new UsageError(`Unexpected argument: ${positionals[0]}`);
  let port: number | undefined;
  if (values.port !== undefined) {
    port = Number(values.port);
    if (!Number.isInteger(port) || port < 0 || port > 65535) throw new UsageError(`Invalid port: ${values.port}`);
  }
  if (values.verbose) log.setLevel('debug');
  const st = terminalStyle();
  const interactive = !!process.stdout.isTTY;

  let bridge: Bridge | undefined;
  process.on('unhandledRejection', (reason) => log.error('unhandled promise rejection', reason));
  process.on('uncaughtException', (err) => {
    log.error('uncaught exception; shutting down', err);
    const done = (): never => process.exit(1);
    if (!bridge) done();
    setTimeout(done, 5_000); // a shutdown that hangs must not keep a broken process alive
    bridge?.stop().finally(done);
  });

  try {
    bridge = await Bridge.start({
      port,
      name: values.name,
      host: values.host,
      insecure: values.insecure,
      mdns: !values['no-mdns'],
    });
  } catch (e) {
    if (e instanceof SocketInUseError) {
      out(`${st.warn('A Baton bridge is already running on this computer.')} See ${st.bold('baton status')}; get a pairing code with ${st.bold('baton pair')}.`);
      return 1;
    }
    throw e;
  }
  const b = bridge;
  stopOnSignals(b, (code) => process.exit(code));

  try {
    const status = await b.status();
    out(
      renderBanner(
        {
          machine: status.machine,
          settings: status.settings,
          port: status.port,
          secure: status.secure,
          fingerprint: status.fingerprint,
          hosts: status.hosts,
          devices: status.devices,
        },
        st,
      ),
    );
    if (status.devices === 0) {
      if (interactive) out(renderPairing(await b.createPairing(), st));
      else out(`  No phone paired yet. Run ${st.bold('baton pair')} in a terminal to get a pairing QR code.\n`);
    }
    if (interactive) out(`  ${st.dim('Press Ctrl+C to stop.')}\n`);
  } catch (e) {
    await b.stop().catch(() => undefined);
    throw e;
  }

  b.on('paired', (d) => out(`  ${st.ok('✓')} Paired ${st.bold(d.name)}${d.model && d.model !== d.name ? ` (${d.model})` : ''}`));
  b.on('connected', (d) => out(`  ${st.ok('●')} ${d.name} connected`));
  b.on('disconnected', (d) => {
    if (!d.connected) out(`  ${st.dim('○')} ${st.dim(`${d.name} disconnected`)}`);
  });
  return 'running';
}

// ------------------------------------------------------------------------------- pair

async function cmdPair(args: string[], paths: BatonPaths): Promise<Exit> {
  const { values } = parse(args, { json: { type: 'boolean' }, 'no-qr': { type: 'boolean' } });
  const st = terminalStyle();
  try {
    const info = await controlClient(paths).pair();
    if (values.json) out(JSON.stringify(info, null, 2));
    else out('\n' + renderPairing(info, st, { qr: !values['no-qr'] }));
    return 0;
  } catch (e) {
    if (e instanceof DaemonNotRunningError) {
      out(notRunningHint(st));
      return 1;
    }
    throw e;
  }
}

// ------------------------------------------------------------------------------- status

function uptime(ms: number): string {
  const s = Math.floor(ms / 1000);
  if (s < 60) return `${s} s`;
  if (s < 3600) return `${Math.floor(s / 60)} min`;
  if (s < 86_400) return `${Math.floor(s / 3600)} h ${Math.floor((s % 3600) / 60)} min`;
  return `${Math.floor(s / 86_400)} d ${Math.floor((s % 86_400) / 3600)} h`;
}

function renderStatus(s: BridgeStatus, st: Style): string {
  const scheme = s.secure ? 'https' : 'http';
  const lines = [
    '',
    `  ${st.ok('●')} ${st.bold('Baton bridge is running')} ${st.dim(`· ${s.version} · pid ${s.pid} · up ${uptime(Date.now() - s.startedAt)}${s.managedBy ? ` · ${s.managedBy} service` : ''}`)}`,
    `    ${s.machine.name} ${st.dim(`(${s.machine.id})`)}`,
    '',
    `    ${st.dim('Listening    ')}${s.hosts.map((h) => `${scheme}://${h}:${s.port}`).join(st.dim(', '))}`,
    `    ${st.dim('Fingerprint  ')}${fingerprintLines(s.fingerprint)[0] ?? ''}`,
    ...fingerprintLines(s.fingerprint).slice(1).map((l) => `                 ${l}`),
    `    ${st.dim('Phones       ')}${s.devices} paired, ${s.connections} connected`,
    `    ${st.dim('Presence     ')}${s.presence.away ? st.warn('away') : 'at the computer'} ${st.dim(`· ${awayDescription(s.settings)}`)}`,
    `    ${st.dim('Agents       ')}Claude Code ${s.machine.agents.claude.available ? st.ok(s.machine.agents.claude.version ?? 'available') : st.dim(s.machine.agents.claude.error ?? 'not found')}   Codex ${s.machine.agents.codex.available ? st.ok(s.machine.agents.codex.version ?? 'available') : st.dim(s.machine.agents.codex.error ?? 'not found')}`,
    `    ${st.dim('Approvals    ')}${s.machine.hooksInstalled ? st.ok('hooks installed') : st.dim('hooks not installed (baton hooks install)')}`,
    '',
  ];
  return lines.join('\n');
}

async function cmdStatus(args: string[], paths: BatonPaths): Promise<Exit> {
  const { values } = parse(args, { json: { type: 'boolean' } });
  const st = terminalStyle();
  try {
    const s = await controlClient(paths).status();
    out(values.json ? JSON.stringify({ running: true, ...s }, null, 2) : renderStatus(s, st));
    return 0;
  } catch (e) {
    if (!(e instanceof DaemonNotRunningError)) throw e;
  }
  const cfg = readConfigFile(paths.configFile);
  if (values.json) {
    out(JSON.stringify({ running: false, name: cfg?.name, port: cfg?.port, devices: cfg?.devices.length ?? 0 }, null, 2));
    return 1;
  }
  out('');
  out(`  ${st.dim('○')} ${notRunningHint(st)}`);
  if (cfg) out(`    ${cfg.name} ${st.dim(`· port ${cfg.port} · ${cfg.devices.length} phone(s) paired · ${tildify(paths.home)}`)}`);
  out('');
  return 1;
}

// ------------------------------------------------------------------------------- devices

function resolveDevice(devices: DeviceSummary[], ref: string): DeviceSummary {
  const exact = devices.find((d) => d.id === ref);
  if (exact) return exact;
  const lower = ref.toLowerCase();
  const matches = devices.filter((d) => d.id.startsWith(ref) || d.name.toLowerCase() === lower);
  if (matches.length === 1) return matches[0]!;
  if (matches.length > 1) throw new UsageError(`"${ref}" matches ${matches.length} phones; use the full id`);
  throw new UsageError(`No paired phone matches "${ref}" (see baton devices)`);
}

async function cmdDevices(args: string[], paths: BatonPaths): Promise<Exit> {
  const { values, positionals } = parse(args, { json: { type: 'boolean' } });
  const st = terminalStyle();
  const client = controlClient(paths);
  let running = true;
  let devices: DeviceSummary[];
  try {
    devices = await client.devices();
  } catch (e) {
    if (!(e instanceof DaemonNotRunningError)) throw e;
    running = false;
    devices = (readConfigFile(paths.configFile)?.devices ?? []).map((d) => ({
      id: d.id,
      name: d.name,
      model: d.model,
      platform: d.platform,
      appVersion: d.appVersion,
      pairedAt: d.pairedAt,
      lastSeenAt: d.lastSeenAt,
      connected: false,
    }));
  }

  const [sub, ref] = positionals;
  if (sub === undefined || sub === 'list') {
    out(values.json ? JSON.stringify(devices, null, 2) : '\n' + renderDevices(devices, st));
    return 0;
  }
  if (sub !== 'revoke') throw new UsageError(`Unknown devices command: ${sub}`);
  if (!ref) throw new UsageError('Usage: baton devices revoke <id>');
  const device = resolveDevice(devices, ref);
  if (running) {
    if (!(await client.revoke(device.id))) throw new UsageError(`No paired phone ${device.id}`);
  } else {
    if (!(await revokeOffline(paths, device.id, client))) throw new UsageError(`No paired phone ${device.id}`);
  }
  out(`  ${st.ok('✓')} Unpaired ${st.bold(device.name)} ${st.dim(`(${device.id})`)}${running ? st.dim(' and closed its connections') : ''}`);
  return 0;
}

/**
 * Revoke with no bridge answering on the control socket: edit config.json directly. A bridge that
 * started meanwhile may have read the old device list (it loads config.json right after taking the
 * control socket), so ask it to revoke too; otherwise it would accept the phone and later write
 * the device back. Resolves false when the device was not paired.
 */
export async function revokeOffline(paths: BatonPaths, id: string, client: Pick<ControlClient, 'revoke'>): Promise<boolean> {
  const store = ConfigStore.load(paths.configFile);
  const removed = store.removeDevice(id);
  store.dispose();
  try {
    await client.revoke(id);
  } catch (e) {
    if (!(e instanceof DaemonNotRunningError)) throw e;
  }
  return !!removed;
}

// ------------------------------------------------------------------------------- rename

/**
 * `baton rename` with no bridge answering on the control socket: change config.json directly, then
 * tell a bridge that started meanwhile (it may have read the old name). Returns the saved name.
 */
export async function renameOffline(paths: BatonPaths, raw: string, client: Pick<ControlClient, 'renameMachine'>): Promise<string> {
  const store = ConfigStore.load(paths.configFile);
  const name = store.setName(validateMachineName(raw));
  store.dispose();
  try {
    return (await client.renameMachine(raw)).name;
  } catch (e) {
    if (!(e instanceof DaemonNotRunningError)) throw e;
  }
  return name;
}

async function cmdRename(args: string[], paths: BatonPaths): Promise<Exit> {
  const { values, positionals } = parse(args, { reset: { type: 'boolean' }, json: { type: 'boolean' } });
  const st = terminalStyle();
  if (values.reset && positionals.length) throw new UsageError('Give a new name or --reset, not both');
  if (!values.reset && positionals.length === 0) throw new UsageError('Usage: baton rename <name>   (or baton rename --reset for the host name)');
  const raw = values.reset ? '' : positionals.join(' ');
  try {
    validateMachineName(raw);
  } catch (e) {
    if (e instanceof BatonError) throw new UsageError(e.message);
    throw e;
  }
  const client = controlClient(paths);
  let name: string;
  let running = true;
  try {
    name = (await client.renameMachine(raw)).name;
  } catch (e) {
    if (!(e instanceof DaemonNotRunningError)) throw e;
    running = false;
    name = await renameOffline(paths, raw, client);
  }
  if (values.json) out(JSON.stringify({ name, running }, null, 2));
  else {
    out(`  ${st.ok('✓')} This computer is now called ${st.bold(name)}`);
    out(`    ${st.dim(running ? 'Connected phones show the new name now.' : 'Phones see it when the bridge runs again.')}`);
  }
  return 0;
}

// ------------------------------------------------------------------------------- hooks

function hooksExplanation(paths: BatonPaths, st: Style): string {
  return [
    '',
    `  ${st.bold('Approve from phone')} — let your phone answer Claude Code permission prompts of sessions`,
    `  running in a terminal, an IDE or the desktop app (Baton's own sessions don't need this).`,
    '',
    `  This will:`,
    `   • write a small relay script to ${st.bold(tildify(paths.hookScript))}`,
    `   • add Baton's hook entries to ${st.bold('~/.claude/settings.json')}:`,
    `       PermissionRequest   asks the phone when you are away from the computer`,
    `       Notification, Stop, UserPromptSubmit, SessionStart, …   keep the phone in sync (non-blocking)`,
    `   • keep all your existing settings and hooks, and write a timestamped backup next to the file first`,
    '',
    `  When the bridge isn't running the relay does nothing and Claude Code behaves as before.`,
    `  Undo any time with ${st.bold('baton hooks uninstall')} (removes exactly Baton's entries).`,
    '',
  ].join('\n');
}

async function confirm(question: string): Promise<boolean> {
  const rl = createInterface({ input: process.stdin, output: process.stdout });
  try {
    const answer = (await rl.question(question)).trim().toLowerCase();
    return answer === 'y' || answer === 'yes';
  } finally {
    rl.close();
  }
}

async function cmdHooks(args: string[], paths: BatonPaths): Promise<Exit> {
  const { values, positionals } = parse(args, { yes: { type: 'boolean', short: 'y' } });
  const st = terminalStyle();
  const sub = positionals[0] ?? 'status';
  const client = controlClient(paths);

  if (sub === 'status') {
    // Same check as the bridge: only entries that run this BATON_HOME's relay count.
    const installed = claudeHooksInstalled(undefined, { scriptPath: paths.hookScript });
    const running = await client.isRunning();
    out('');
    out(`    ${st.dim('Hooks        ')}${installed ? st.ok('installed in ~/.claude/settings.json') : st.dim('not installed')}`);
    out(`    ${st.dim('Relay script ')}${fs.existsSync(paths.hookScript) ? tildify(paths.hookScript) : st.dim('missing')}`);
    out(`    ${st.dim('Bridge       ')}${running ? st.ok('running') : st.warn('not running — prompts stay on the computer')}`);
    out('');
    return 0;
  }

  if (sub === 'install') {
    out(hooksExplanation(paths, st));
    if (!values.yes) {
      if (!process.stdin.isTTY) {
        out(`  ${st.warn('Not changed.')} Re-run with ${st.bold('--yes')} to confirm non-interactively.`);
        return 1;
      }
      if (!(await confirm('  Install the hooks? [y/N] '))) {
        out(`  ${st.dim('Nothing changed.')}`);
        return 1;
      }
    }
    let result: { settingsPath?: string; backupPath?: string; events?: string[] };
    try {
      result = await client.installHooks();
    } catch (e) {
      if (!(e instanceof DaemonNotRunningError)) throw e;
      result = await installClaudeHooks({ scriptPath: paths.hookScript, socketPath: paths.hookSocket });
    }
    out(`  ${st.ok('✓')} Hooks installed${result.settingsPath ? ` in ${tildify(result.settingsPath)}` : ''}`);
    if (result.backupPath) out(`    ${st.dim(`backup: ${tildify(result.backupPath)}`)}`);
    if (result.events?.length) out(`    ${st.dim(`events: ${result.events.join(', ')}`)}`);
    out(`    ${st.dim('Sessions started from now on use them. Sessions already open pick them up after a restart.')}`);
    return 0;
  }

  if (sub === 'uninstall') {
    let removed: boolean | undefined;
    try {
      removed = (await client.uninstallHooks()).removed;
    } catch (e) {
      if (!(e instanceof DaemonNotRunningError)) throw e;
      removed = await uninstallClaudeHooks();
    }
    out(removed ? `  ${st.ok('✓')} Removed Baton's hook entries from ~/.claude/settings.json` : `  ${st.dim('No Baton hooks were installed.')}`);
    return 0;
  }
  throw new UsageError(`Unknown hooks command: ${sub}`);
}

// ------------------------------------------------------------------------------- service

async function waitForDaemon(client: ControlClient, timeoutMs: number): Promise<BridgeStatus | null> {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    try {
      return await client.status();
    } catch {
      await new Promise((r) => setTimeout(r, 300));
    }
  }
  return null;
}

async function cmdService(args: string[], paths: BatonPaths): Promise<Exit> {
  const { positionals } = parse(args, {});
  const st = terminalStyle();
  const sub = positionals[0] ?? 'status';
  const client = controlClient(paths);

  if (sub === 'install') {
    try {
      const s = await client.status();
      if (!s.managedBy) {
        out(`  ${st.warn(`A bridge is already running in a terminal (pid ${s.pid}).`)} Stop it (Ctrl+C) and run this again.`);
        return 1;
      }
    } catch (e) {
      if (!(e instanceof DaemonNotRunningError)) throw e;
    }
    const cliPath = fs.realpathSync(process.argv[1] ?? '');
    const home = resolveBatonHome();
    const spec = await buildServiceSpec({
      cliPath,
      logFile: paths.logFile,
      batonHome: process.env.BATON_HOME ? home : undefined,
    });
    const unit = await installService(spec);
    out(`  ${st.ok('✓')} Installed ${tildify(unit)}`);
    out(`    ${st.dim(`logs: ${tildify(paths.logFile)}`)}`);
    const s = await waitForDaemon(client, 8_000);
    if (s) {
      out(`  ${st.ok('●')} Bridge is running (pid ${s.pid}).${s.devices === 0 ? ` Pair your phone with ${st.bold('baton pair')}.` : ''}`);
    } else {
      out(`  ${st.warn('The service did not come up yet.')} Check the log file above or ${st.bold('baton service status')}.`);
    }
    return 0;
  }

  if (sub === 'uninstall') {
    const removed = await uninstallService();
    out(removed ? `  ${st.ok('✓')} Service removed; the bridge no longer starts at login.` : `  ${st.dim('No Baton service was installed.')}`);
    return 0;
  }

  if (sub === 'status') {
    const s = await serviceStatus();
    if (!s.supported) {
      out(`  ${st.dim(`Services are not supported on ${process.platform}.`)}`);
      return 1;
    }
    out('');
    out(`    ${st.dim('Service      ')}${s.installed ? tildify(s.unitPath ?? '') : st.dim('not installed')}`);
    out(`    ${st.dim('State        ')}${s.running ? st.ok(`running${s.pid ? ` (pid ${s.pid})` : ''}`) : st.dim(s.detail ?? 'not running')}`);
    out('');
    return s.running ? 0 : 1;
  }
  throw new UsageError(`Unknown service command: ${sub}`);
}

// ------------------------------------------------------------------------------- main

export async function main(argv: string[]): Promise<Exit> {
  const [first, ...rest] = argv;
  if (first === undefined) return cmdStart([]);
  if (first === '--version' || first === '-v' || first === 'version') {
    out(BRIDGE_VERSION);
    return 0;
  }
  if (first === 'help' || first === '--help' || first === '-h') {
    out(HELP);
    return 0;
  }
  if (first.startsWith('-')) return cmdStart(argv);
  const paths = batonPaths();
  switch (first) {
    case 'start':
      return cmdStart(rest);
    case 'pair':
      return cmdPair(rest, paths);
    case 'status':
      return cmdStatus(rest, paths);
    case 'devices':
      return cmdDevices(rest, paths);
    case 'rename':
      return cmdRename(rest, paths);
    case 'hooks':
      return cmdHooks(rest, paths);
    case 'service':
      return cmdService(rest, paths);
    default:
      throw new UsageError(`Unknown command: ${first}`);
  }
}

function isMainModule(): boolean {
  const entry = process.argv[1];
  if (!entry) return false;
  try {
    return fs.realpathSync(entry) === fs.realpathSync(new URL(import.meta.url));
  } catch {
    return false;
  }
}

if (isMainModule()) {
  main(process.argv.slice(2)).then(
    (code) => {
      if (code !== 'running') process.exitCode = code;
    },
    (e: unknown) => {
      const st = terminalStyle(process.stderr);
      if (e instanceof UsageError) {
        process.stderr.write(`${st.err('error:')} ${e.message}\n\nRun "baton help" for usage.\n`);
        process.exitCode = 2;
      } else if (e instanceof ConfigError) {
        process.stderr.write(`${st.err('error:')} ${e.message}\n`);
        process.exitCode = 1;
      } else {
        const msg = e instanceof Error ? e.message : String(e);
        process.stderr.write(`${st.err('error:')} ${msg}\n`);
        log.debug(e);
        process.exitCode = 1;
      }
    },
  );
}
