import type { EventEmitter } from 'node:events';
import os from 'node:os';
import { Bonjour, type Service } from 'bonjour-service';
import { log } from './log.js';

export interface MdnsOptions {
  machineId: string;
  name: string;
  port: number;
  /** Full certificate fingerprint; the TXT record carries its first 16 hex chars. */
  fingerprint: string;
  hostname?: string;
  /** Re-announce when the machine's IPv4 addresses change (default every 30 s check). */
  watchIntervalMs?: number;
  /** Injected for tests. */
  createBonjour?: (onError: (e: unknown) => void) => BonjourLike;
  interfaces?: () => NodeJS.Dict<os.NetworkInterfaceInfo[]>;
}

/** The subset of bonjour-service the advertiser uses. */
export interface BonjourLike {
  publish(opts: {
    name: string;
    type: string;
    protocol?: 'tcp' | 'udp';
    port: number;
    host?: string;
    txt?: Record<string, string>;
    disableIPv6?: boolean;
  }): Pick<Service, 'on'> | unknown;
  unpublishAll(cb?: () => void): void;
  destroy(cb?: () => void): void;
}

export const SERVICE_TYPE = 'baton';

/** TXT record per docs/PROTOCOL.md §1.1: `id`, `name`, `fp` (first 16 hex), `v=1`. */
export function txtRecord(o: { machineId: string; name: string; fingerprint: string }): Record<string, string> {
  return {
    id: o.machineId,
    name: truncateBytes(o.name, 200),
    fp: o.fingerprint.toLowerCase().slice(0, 16),
    v: '1',
  };
}

/** DNS-SD instance name: human readable and unique per machine (≤ 63 bytes). */
export function instanceName(name: string, machineId: string): string {
  const suffix = ` (${machineId.slice(-4)})`;
  return truncateBytes(name.replace(/\./g, '-'), 63 - Buffer.byteLength(suffix)) + suffix;
}

function truncateBytes(s: string, maxBytes: number): string {
  if (Buffer.byteLength(s) <= maxBytes) return s;
  let out = '';
  for (const ch of s) {
    if (Buffer.byteLength(out + ch) > maxBytes) break;
    out += ch;
  }
  return out;
}

function ipv4Signature(ifaces: NodeJS.Dict<os.NetworkInterfaceInfo[]>): string {
  const ips: string[] = [];
  for (const infos of Object.values(ifaces)) {
    for (const i of infos ?? []) if (!i.internal && i.family === 'IPv4') ips.push(i.address);
  }
  return ips.sort().join(',');
}

function defaultBonjour(onError: (e: unknown) => void): BonjourLike {
  const bonjour = new Bonjour({}, onError);
  // multicast-dns emits 'error' (EACCES/EADDRINUSE) and 'warning' on its EventEmitter; an unhandled
  // 'error' event would crash the process.
  const mdns = (bonjour as unknown as { server?: { mdns?: EventEmitter } }).server?.mdns;
  mdns?.on('error', onError);
  mdns?.on('warning', (e: unknown) => log.debug('mDNS warning', e instanceof Error ? e.message : e));
  return bonjour as unknown as BonjourLike;
}

/**
 * Advertises `_baton._tcp` so the app can find paired machines whose address changed and show nearby
 * unpaired ones. Best effort: multicast may be unavailable (VPNs, sandboxes); failures are logged once
 * and never stop the bridge.
 */
export class MdnsAdvertiser {
  private bonjour?: BonjourLike;
  private watchTimer?: NodeJS.Timeout;
  private signature = '';
  private failed = false;
  private stopped = false;
  private started = false;
  private name: string;
  /** Re-announcements run one after another, so no Bonjour instance is ever left behind. */
  private chain: Promise<void> = Promise.resolve();

  constructor(private readonly opts: MdnsOptions) {
    this.name = opts.name;
  }

  /** The machine was renamed: announce the new instance name and TXT `name` (the old one says goodbye). */
  rename(name: string): Promise<void> {
    if (name === this.name) return this.chain;
    this.name = name;
    if (!this.started || this.stopped) return this.chain;
    log.debug('machine renamed; re-announcing mDNS service');
    return this.republish();
  }

  start(): void {
    this.stopped = false;
    this.started = true;
    this.publish();
    const getIfaces = this.opts.interfaces ?? os.networkInterfaces;
    this.signature = safe(() => ipv4Signature(getIfaces()), '');
    this.watchTimer = setInterval(() => {
      const sig = safe(() => ipv4Signature(getIfaces()), this.signature);
      if (sig === this.signature) return;
      this.signature = sig;
      log.debug('network addresses changed; re-announcing mDNS service');
      void this.republish();
    }, this.opts.watchIntervalMs ?? 30_000);
    this.watchTimer.unref();
  }

  async stop(): Promise<void> {
    this.stopped = true;
    if (this.watchTimer) clearInterval(this.watchTimer);
    this.watchTimer = undefined;
    await this.chain;
    await this.teardown();
  }

  private publish(): void {
    if (this.stopped) return;
    try {
      const onError = (e: unknown): void => this.onError(e);
      this.bonjour = (this.opts.createBonjour ?? defaultBonjour)(onError);
      const host = `${(this.opts.hostname ?? os.hostname()).split('.')[0] || 'baton'}.local`;
      this.bonjour.publish({
        name: instanceName(this.name, this.opts.machineId),
        type: SERVICE_TYPE,
        protocol: 'tcp',
        port: this.opts.port,
        host,
        txt: txtRecord({ machineId: this.opts.machineId, name: this.name, fingerprint: this.opts.fingerprint }),
        disableIPv6: true,
      });
      log.debug(`mDNS: advertising _${SERVICE_TYPE}._tcp on port ${this.opts.port}`);
    } catch (e) {
      this.onError(e);
    }
  }

  private republish(): Promise<void> {
    this.chain = this.chain.then(async () => {
      await this.teardown();
      this.publish();
    });
    return this.chain;
  }

  private teardown(): Promise<void> {
    const b = this.bonjour;
    this.bonjour = undefined;
    if (!b) return Promise.resolve();
    return new Promise((resolve) => {
      const timer = setTimeout(finish, 1500);
      timer.unref();
      let done = false;
      function finish(): void {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve();
      }
      try {
        b.unpublishAll(() => {
          try {
            b.destroy(finish);
          } catch {
            finish();
          }
        });
      } catch {
        try {
          b.destroy(finish);
        } catch {
          finish();
        }
      }
    });
  }

  private onError(e: unknown): void {
    if (this.failed) {
      log.debug('mDNS error', e instanceof Error ? e.message : e);
      return;
    }
    this.failed = true;
    log.warn(`mDNS advertising unavailable (${e instanceof Error ? e.message : String(e)}); pairing by QR still works`);
  }
}

function safe<T>(fn: () => T, fallback: T): T {
  try {
    return fn();
  } catch {
    return fallback;
  }
}
