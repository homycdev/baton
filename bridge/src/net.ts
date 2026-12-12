import { execFile } from 'node:child_process';
import { existsSync } from 'node:fs';
import os from 'node:os';
import { log } from './log.js';

export type InterfaceMap = NodeJS.Dict<os.NetworkInterfaceInfo[]>;

export interface TailscaleInfo {
  /** MagicDNS name without the trailing dot, e.g. `laptop.tailnet-abc.ts.net`. */
  dnsName?: string;
  ips: string[];
}

export interface NetDeps {
  interfaces?: () => InterfaceMap;
  hostname?: () => string;
  /** Tailscale status (MagicDNS name); resolve null when Tailscale is absent or not running. */
  tailscale?: () => Promise<TailscaleInfo | null>;
  /** macOS Bonjour name (`scutil --get LocalHostName`), without `.local`; null when unknown. */
  localHostName?: () => Promise<string | null>;
}

const MAX_HOSTS = 6;

/** Interfaces that never carry the user's LAN: container/VM bridges and virtual Ethernet pairs. */
const VIRTUAL_IFACE = /^(docker\d*|br-|veth|virbr|vmnet|vboxnet|cni|flannel|cali|weave|lxc|lxdbr|podman|kube|vnic|bridge\d+)/i;
/** Names of physical LAN interfaces, preferred first. */
const PHYSICAL_IFACE = /^(en|eth|wlan|wl|wifi|wlp|enp|eno|ens)/i;

function ipv4Octets(ip: string): number[] | null {
  const parts = ip.split('.');
  if (parts.length !== 4) return null;
  const nums = parts.map((p) => (/^\d{1,3}$/.test(p) ? Number(p) : NaN));
  return nums.every((n) => n >= 0 && n <= 255) ? nums : null;
}

/** RFC 1918 private IPv4 (10/8, 172.16/12, 192.168/16). */
export function isPrivateIPv4(ip: string): boolean {
  const o = ipv4Octets(ip);
  if (!o) return false;
  const [a, b] = o as [number, number, number, number];
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

/** Tailscale's CGNAT range 100.64.0.0/10. */
export function isTailscaleIPv4(ip: string): boolean {
  const o = ipv4Octets(ip);
  return !!o && o[0] === 100 && o[1]! >= 64 && o[1]! <= 127;
}

function isFamily4(info: os.NetworkInterfaceInfo): boolean {
  // Node < 18.4 reported family as the number 4.
  return info.family === 'IPv4' || (info.family as unknown) === 4;
}

/** Private LAN IPv4 addresses, physical interfaces first, virtual bridges skipped. */
export function lanAddresses(ifaces: InterfaceMap): string[] {
  const ranked: { ip: string; rank: number; order: number }[] = [];
  let order = 0;
  for (const [name, infos] of Object.entries(ifaces)) {
    if (!infos || VIRTUAL_IFACE.test(name)) continue;
    for (const info of infos) {
      if (info.internal || !isFamily4(info) || !isPrivateIPv4(info.address)) continue;
      const rank = PHYSICAL_IFACE.test(name) ? (name === 'en0' || name === 'eth0' ? 0 : 1) : 2;
      ranked.push({ ip: info.address, rank, order: order++ });
    }
  }
  ranked.sort((a, b) => a.rank - b.rank || a.order - b.order);
  return [...new Set(ranked.map((r) => r.ip))];
}

/** Tailscale IPv4 addresses found on local interfaces. */
export function tailscaleAddresses(ifaces: InterfaceMap): string[] {
  const out: string[] = [];
  for (const infos of Object.values(ifaces)) {
    for (const info of infos ?? []) {
      if (!info.internal && isFamily4(info) && isTailscaleIPv4(info.address)) out.push(info.address);
    }
  }
  return [...new Set(out)];
}

/** `<hostname>.local` (mDNS names are a single label). */
export function mdnsHostName(hostname: string, localHostName?: string | null): string | null {
  const label = (localHostName || hostname.split('.')[0] || '').trim();
  if (!label || !/^[A-Za-z0-9-]+$/.test(label)) return null;
  return `${label}.local`;
}

/** Parse `tailscale status --json`. */
export function parseTailscaleStatus(json: string): TailscaleInfo | null {
  let j: unknown;
  try {
    j = JSON.parse(json);
  } catch {
    return null;
  }
  if (!j || typeof j !== 'object') return null;
  const root = j as { BackendState?: unknown; Self?: { DNSName?: unknown; TailscaleIPs?: unknown } };
  if (typeof root.BackendState === 'string' && root.BackendState !== 'Running') return null;
  const self = root.Self;
  if (!self || typeof self !== 'object') return null;
  const dns = typeof self.DNSName === 'string' ? self.DNSName.replace(/\.$/, '').trim() : '';
  const ips = Array.isArray(self.TailscaleIPs)
    ? self.TailscaleIPs.filter((ip): ip is string => typeof ip === 'string' && isTailscaleIPv4(ip))
    : [];
  return { dnsName: dns && /^[A-Za-z0-9.-]+$/.test(dns) ? dns : undefined, ips };
}

/**
 * Environment for the probes. The macOS Tailscale executable acts as the CLI or opens the app
 * depending on terminal variables (TERM, SHLVL, …), which a launchd service does not have;
 * TAILSCALE_BE_CLI=1 always picks the CLI, so the periodic address check never launches the app.
 * Other tools ignore it.
 */
export function probeEnv(base: NodeJS.ProcessEnv = process.env): NodeJS.ProcessEnv {
  return { ...base, TAILSCALE_BE_CLI: '1' };
}

function run(cmd: string, args: string[], timeoutMs: number): Promise<string> {
  return new Promise((resolve, reject) => {
    execFile(cmd, args, { timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024, windowsHide: true, env: probeEnv() }, (err, stdout) => {
      if (err) reject(err);
      else resolve(String(stdout));
    });
  });
}

const TAILSCALE_BINARIES = ['tailscale', '/Applications/Tailscale.app/Contents/MacOS/Tailscale'];

/** Read-only `tailscale status --json` with a short timeout; null when unavailable. */
export async function probeTailscale(timeoutMs = 1500): Promise<TailscaleInfo | null> {
  for (const bin of TAILSCALE_BINARIES) {
    if (bin.startsWith('/') && !existsSync(bin)) continue;
    try {
      return parseTailscaleStatus(await run(bin, ['status', '--json'], timeoutMs));
    } catch (e) {
      const code = (e as NodeJS.ErrnoException).code;
      if (code === 'ENOENT') continue;
      // Installed but not running / logged out: no MagicDNS name.
      log.debug('tailscale status failed', (e as Error).message);
      return null;
    }
  }
  return null;
}

/** macOS: the Bonjour host name (`scutil --get LocalHostName`). */
export async function probeLocalHostName(timeoutMs = 1000): Promise<string | null> {
  if (process.platform !== 'darwin') return null;
  try {
    const name = (await run('scutil', ['--get', 'LocalHostName'], timeoutMs)).trim();
    return /^[A-Za-z0-9-]+$/.test(name) ? name : null;
  } catch {
    return null;
  }
}

/**
 * Addresses the phone can try, in preference order: private LAN IPv4s, Tailscale 100.x and the
 * MagicDNS name, then `<hostname>.local` (docs/PROTOCOL.md §1.1).
 */
export async function candidateHosts(deps: NetDeps = {}): Promise<string[]> {
  const ifaces = (deps.interfaces ?? os.networkInterfaces)();
  const hostname = (deps.hostname ?? os.hostname)();
  const [ts, localName] = await Promise.all([
    (deps.tailscale ?? probeTailscale)().catch(() => null),
    (deps.localHostName ?? probeLocalHostName)().catch(() => null),
  ]);
  const hosts: string[] = [...lanAddresses(ifaces)];
  const tsIps = [...tailscaleAddresses(ifaces), ...(ts?.ips ?? [])];
  hosts.push(...tsIps);
  if (ts?.dnsName) hosts.push(ts.dnsName);
  const local = mdnsHostName(hostname, localName);
  if (local) hosts.push(local);
  const unique = [...new Set(hosts)];
  if (unique.length > MAX_HOSTS) {
    // Keep the best LAN address(es) but never drop the Tailscale / .local fallbacks.
    const tail = unique.filter((h) => !isPrivateIPv4(h));
    const lan = unique.filter((h) => isPrivateIPv4(h)).slice(0, Math.max(1, MAX_HOSTS - tail.length));
    return [...lan, ...tail].slice(0, MAX_HOSTS);
  }
  return unique;
}
