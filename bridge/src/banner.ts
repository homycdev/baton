import qrcode from 'qrcode-terminal';
import type { DeviceSummary, PairingInfo } from './control.js';
import type { AgentInfo, BridgeSettings, MachineInfo } from './protocol.js';
import { formatFingerprint } from './tls.js';

/** Minimal ANSI styling, off when not a TTY or when NO_COLOR is set. */
export interface Style {
  bold(s: string): string;
  dim(s: string): string;
  accent(s: string): string;
  ok(s: string): string;
  warn(s: string): string;
  err(s: string): string;
}

export function makeStyle(enabled: boolean): Style {
  const wrap = (open: string, close: string) => (s: string) => (enabled ? `\x1b[${open}m${s}\x1b[${close}m` : s);
  return {
    bold: wrap('1', '22'),
    dim: wrap('2', '22'),
    accent: wrap('38;5;141', '39'),
    ok: wrap('32', '39'),
    warn: wrap('33', '39'),
    err: wrap('31', '39'),
  };
}

export function terminalStyle(stream: NodeJS.WriteStream = process.stdout): Style {
  return makeStyle(!!stream.isTTY && !process.env.NO_COLOR && process.env.TERM !== 'dumb');
}

/** The fingerprint as `AB:CD:…` split over lines of `perLine` bytes. */
export function fingerprintLines(fp: string, perLine = 16): string[] {
  const groups = formatFingerprint(fp).split(':');
  const lines: string[] = [];
  for (let i = 0; i < groups.length; i += perLine) lines.push(groups.slice(i, i + perLine).join(':'));
  return lines;
}

export function qr(text: string): string {
  let out = '';
  qrcode.generate(text, { small: true }, (s) => {
    out = s;
  });
  return out;
}

function urlFor(host: string, port: number, secure: boolean): string {
  return `${secure ? 'https' : 'http'}://${host}:${port}`;
}

function agentLine(label: string, a: AgentInfo, st: Style): string {
  if (a.available) return `${label} ${a.version ? a.version + ' ' : ''}${st.ok('✓')}`;
  return `${label} ${st.dim(a.error ? `– ${a.error}` : '– not found')}`;
}

export function awayDescription(s: BridgeSettings): string {
  if (s.awayMode === 'on') return 'on (phone gets every approval right away)';
  if (s.awayMode === 'off') return 'off (approvals stay on the computer)';
  const idle = s.awayIdleSeconds % 60 === 0 ? `${s.awayIdleSeconds / 60} min` : `${s.awayIdleSeconds} s`;
  return `auto (away after ${idle} idle or when the screen is locked)`;
}

export interface BannerInput {
  machine: MachineInfo;
  settings: BridgeSettings;
  port: number;
  secure: boolean;
  fingerprint: string;
  hosts: string[];
  devices: number;
}

const LABEL_WIDTH = 13;

function row(label: string, value: string, st: Style): string {
  return `    ${st.dim(label.padEnd(LABEL_WIDTH))}${value}`;
}

function cont(value: string): string {
  return `    ${' '.repeat(LABEL_WIDTH)}${value}`;
}

/** The startup banner printed by `baton start`. */
export function renderBanner(b: BannerInput, st: Style): string {
  const lines: string[] = [''];
  lines.push(`  ${st.accent('◆')} ${st.bold('Baton bridge')} ${st.dim(b.machine.bridgeVersion)}`);
  lines.push(`    ${b.machine.name} ${st.dim(`· ${b.machine.os} ${b.machine.arch}`)}`);
  lines.push('');
  const urls = b.hosts.map((h) => urlFor(h, b.port, b.secure));
  lines.push(row('Listening', urls[0] ?? urlFor('0.0.0.0', b.port, b.secure), st));
  for (const u of urls.slice(1)) lines.push(cont(st.dim(u)));
  if (!b.secure) lines.push(cont(st.warn('insecure: plain HTTP/WS, development only')));
  const fp = fingerprintLines(b.fingerprint);
  lines.push(row('Fingerprint', fp[0] ?? '', st));
  for (const l of fp.slice(1)) lines.push(cont(l));
  lines.push(
    row('Agents', `${agentLine('Claude Code', b.machine.agents.claude, st)}   ${agentLine('Codex', b.machine.agents.codex, st)}`, st),
  );
  lines.push(row('Away mode', awayDescription(b.settings), st));
  lines.push(
    row(
      'Approvals',
      b.machine.hooksInstalled
        ? `${st.ok('on')} ${st.dim('for terminal and desktop Claude sessions')}`
        : `${st.dim('Baton sessions only –')} ${st.bold('baton hooks install')} ${st.dim('adds terminal sessions')}`,
      st,
    ),
  );
  lines.push(row('Phones', b.devices === 0 ? 'none paired yet' : `${b.devices} paired`, st));
  lines.push('');
  return lines.join('\n');
}

function clock(ts: number): string {
  return new Date(ts).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
}

/** QR code, code and link for `baton pair` / first run. */
export function renderPairing(p: PairingInfo, st: Style, opts: { qr?: boolean; now?: number } = {}): string {
  const lines: string[] = [];
  lines.push(`  ${st.bold('Pair your phone')} ${st.dim('— in Baton: Computers › Pair a computer › Scan QR')}`);
  lines.push('');
  if (opts.qr !== false) {
    for (const l of qr(p.link).split('\n')) lines.push(`    ${l}`);
    lines.push('');
  }
  const minutes = Math.max(0, Math.round((p.expiresAt - (opts.now ?? Date.now())) / 60_000));
  lines.push(row('Code', `${st.bold(st.accent(p.code))}  ${st.dim(`single use, expires ${clock(p.expiresAt)} (in ${minutes} min)`)}`, st));
  lines.push(row('Link', p.link, st));
  const fp = fingerprintLines(p.fingerprint);
  lines.push(row('Fingerprint', fp[0] ?? '', st));
  for (const l of fp.slice(1)) lines.push(cont(l));
  lines.push('');
  return lines.join('\n');
}

function ago(ts: number | undefined, now = Date.now()): string {
  if (!ts) return 'never';
  const s = Math.max(0, Math.round((now - ts) / 1000));
  if (s < 60) return 'just now';
  if (s < 3600) return `${Math.round(s / 60)} min ago`;
  if (s < 86_400) return `${Math.round(s / 3600)} h ago`;
  return `${Math.round(s / 86_400)} d ago`;
}

export function renderDevices(devices: DeviceSummary[], st: Style, now = Date.now()): string {
  if (devices.length === 0) return `  ${st.dim('No phones paired yet. Run')} ${st.bold('baton pair')}${st.dim('.')}\n`;
  const lines = devices.map((d) => {
    const state = d.connected ? st.ok('● connected') : st.dim(`○ last seen ${ago(d.lastSeenAt, now)}`);
    const model = d.model && d.model !== d.name ? st.dim(` (${d.model})`) : '';
    const app = d.appVersion ? st.dim(` · app ${d.appVersion}`) : '';
    return `  ${st.bold(d.name)}${model}  ${st.dim(d.id)}\n    ${state}${app} ${st.dim(`· paired ${new Date(d.pairedAt).toLocaleDateString()}`)}`;
  });
  return lines.join('\n') + '\n';
}
