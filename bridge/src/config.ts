import { randomBytes } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { ensureDirSync, readFileIfExists, writeFileAtomicSync } from './fsutil.js';
import { log } from './log.js';
import { BatonError, DEFAULT_PORT, type AwayMode, type BridgeSettings } from './protocol.js';

/** A paired phone. Only the SHA-256 of its bearer token is stored. */
export interface DeviceRecord {
  id: string;
  name: string;
  model: string;
  platform: string;
  appVersion: string;
  /** Lowercase hex SHA-256 of the device token. */
  tokenHash: string;
  pairedAt: number;
  lastSeenAt?: number;
}

export interface BatonConfig {
  version: 1;
  machineId: string;
  name: string;
  port: number;
  settings: BridgeSettings;
  devices: DeviceRecord[];
}

export const DEFAULT_SETTINGS: Readonly<BridgeSettings> = Object.freeze({
  awayMode: 'auto',
  awayIdleSeconds: 120,
  codexSharedServer: false,
});

export const AWAY_IDLE_MIN_SECONDS = 30;
export const AWAY_IDLE_MAX_SECONDS = 24 * 60 * 60;
export const NAME_MAX = 64;
const DEVICE_FIELD_MAX = 80;
const TOUCH_SAVE_DELAY_MS = 5_000;

const AWAY_MODES: readonly AwayMode[] = ['auto', 'on', 'off'];

export class ConfigError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ConfigError';
  }
}

/** Default machine name: the host name without a trailing `.local`. */
export function defaultMachineName(hostname: string = os.hostname()): string {
  const name = hostname.replace(/\.local\.?$/i, '').trim();
  return name || 'computer';
}

export function newMachineId(): string {
  return `m_${randomBytes(8).toString('hex')}`;
}

export function sanitizeName(raw: unknown, fallback: string): string {
  if (typeof raw !== 'string') return fallback;
  // eslint-disable-next-line no-control-regex
  const cleaned = raw.replace(/[\u0000-\u001f\u007f]/g, ' ').replace(/\s+/g, ' ').trim();
  // Count characters, not UTF-16 units: an emoji must never be cut in half.
  return cleaned ? Array.from(cleaned).slice(0, NAME_MAX).join('').trim() : fallback;
}

/** Control characters, line/paragraph separators and bidirectional overrides (they could disguise a name). */
const NAME_FORBIDDEN = /[\p{Cc}\u2028\u2029\u202a-\u202e\u2066-\u2069]/u;

/**
 * A new machine name for `machine.rename` / `baton rename`: trimmed (inner runs of white space become
 * one space), 1–64 characters, no control characters. `""` (or only white space) means the default,
 * the host name. Throws `bad_request` otherwise.
 */
export function validateMachineName(raw: unknown, hostname: string = os.hostname()): string {
  if (typeof raw !== 'string') throw new BatonError('bad_request', 'The name must be a string');
  if (NAME_FORBIDDEN.test(raw)) throw new BatonError('bad_request', 'The name must not contain control characters or line breaks');
  const name = raw.replace(/\s+/g, ' ').trim();
  if (!name) return defaultMachineName(hostname);
  if (Array.from(name).length > NAME_MAX) throw new BatonError('bad_request', `The name is too long (at most ${NAME_MAX} characters)`);
  if (!/[\p{L}\p{N}\p{P}\p{S}]/u.test(name)) throw new BatonError('bad_request', 'The name needs at least one visible character');
  return name;
}

export function isValidPort(port: unknown): port is number {
  return typeof port === 'number' && Number.isInteger(port) && port >= 1 && port <= 65535;
}

function clampIdle(v: unknown, fallback: number): number {
  if (typeof v !== 'number' || !Number.isFinite(v)) return fallback;
  return Math.max(AWAY_IDLE_MIN_SECONDS, Math.min(AWAY_IDLE_MAX_SECONDS, Math.round(v)));
}

function shortField(v: unknown, fallback = ''): string {
  if (typeof v !== 'string') return fallback;
  // eslint-disable-next-line no-control-regex
  const s = v.replace(/[\u0000-\u001f\u007f]/g, ' ').trim();
  return s ? s.slice(0, DEVICE_FIELD_MAX) : fallback;
}

function finiteOr(v: unknown, fallback: number | undefined): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) && v > 0 ? v : fallback;
}

export function normalizeSettings(raw: unknown): BridgeSettings {
  const s = raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : {};
  const awayMode = AWAY_MODES.includes(s.awayMode as AwayMode) ? (s.awayMode as AwayMode) : DEFAULT_SETTINGS.awayMode;
  return {
    awayMode,
    awayIdleSeconds: clampIdle(s.awayIdleSeconds, DEFAULT_SETTINGS.awayIdleSeconds),
    codexSharedServer: typeof s.codexSharedServer === 'boolean' ? s.codexSharedServer : DEFAULT_SETTINGS.codexSharedServer,
  };
}

function normalizeDevice(raw: unknown): DeviceRecord | undefined {
  if (!raw || typeof raw !== 'object') return undefined;
  const d = raw as Record<string, unknown>;
  if (typeof d.id !== 'string' || !/^[\w-]{1,64}$/.test(d.id)) return undefined;
  if (typeof d.tokenHash !== 'string' || !/^[0-9a-f]{64}$/.test(d.tokenHash)) return undefined;
  const rec: DeviceRecord = {
    id: d.id,
    name: shortField(d.name, 'Phone'),
    model: shortField(d.model),
    platform: shortField(d.platform, 'android'),
    appVersion: shortField(d.appVersion),
    tokenHash: d.tokenHash,
    pairedAt: finiteOr(d.pairedAt, Date.now())!,
  };
  const seen = finiteOr(d.lastSeenAt, undefined);
  if (seen !== undefined) rec.lastSeenAt = seen;
  return rec;
}

/** Validate a parsed config.json; invalid or missing fields fall back to defaults. */
export function normalizeConfig(raw: unknown, hostname: string = os.hostname()): BatonConfig {
  const c = raw && typeof raw === 'object' && !Array.isArray(raw) ? (raw as Record<string, unknown>) : {};
  const machineId =
    typeof c.machineId === 'string' && /^m_[\w-]{4,64}$/.test(c.machineId) ? c.machineId : newMachineId();
  const devices: DeviceRecord[] = [];
  const seenIds = new Set<string>();
  if (Array.isArray(c.devices)) {
    for (const entry of c.devices) {
      const d = normalizeDevice(entry);
      if (d && !seenIds.has(d.id)) {
        seenIds.add(d.id);
        devices.push(d);
      }
    }
  }
  return {
    version: 1,
    machineId,
    name: sanitizeName(c.name, defaultMachineName(hostname)),
    port: isValidPort(c.port) ? c.port : DEFAULT_PORT,
    settings: normalizeSettings(c.settings),
    devices,
  };
}

/** Read config.json without creating or rewriting anything (CLI status views). undefined if absent. */
export function readConfigFile(file: string, hostname?: string): BatonConfig | undefined {
  const text = readFileIfExists(file);
  if (text === undefined) return undefined;
  try {
    return normalizeConfig(JSON.parse(text), hostname);
  } catch (e) {
    throw new ConfigError(`${file} is not valid JSON (${(e as Error).message})`);
  }
}

/**
 * `~/.baton/config.json` (mode 0600 inside a 0700 directory). All writes are atomic. The daemon is
 * the only writer while it runs; the CLI talks to it over the control socket instead of editing.
 */
export class ConfigStore {
  private data: BatonConfig;
  private touchTimer?: NodeJS.Timeout;
  private dirtyTouch = false;

  private constructor(
    readonly file: string,
    data: BatonConfig,
  ) {
    this.data = data;
  }

  /**
   * Load (or create) the config file. A file that exists but is not valid JSON is never replaced
   * silently: it holds the machine id and paired devices, so we stop with an explanation instead.
   */
  static load(file: string, opts: { hostname?: string } = {}): ConfigStore {
    ensureDirSync(path.dirname(file), 0o700);
    const text = readFileIfExists(file);
    if (text === undefined) {
      const store = new ConfigStore(file, normalizeConfig({}, opts.hostname));
      store.save();
      log.info(`created ${file}`);
      return store;
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch (e) {
      throw new ConfigError(
        `${file} is not valid JSON (${(e as Error).message}). Fix it, or move it away to start over (paired phones will need to pair again).`,
      );
    }
    const normalized = normalizeConfig(parsed, opts.hostname);
    const store = new ConfigStore(file, normalized);
    // Persist normalization (new machine id, dropped invalid devices, tightened permissions).
    if (JSON.stringify(normalized) !== JSON.stringify(parsed)) store.save();
    else store.save({ ifPermissionsWrong: true });
    return store;
  }

  get machineId(): string {
    return this.data.machineId;
  }

  get name(): string {
    return this.data.name;
  }

  get port(): number {
    return this.data.port;
  }

  /** A copy of the current settings. */
  get settings(): BridgeSettings {
    return { ...this.data.settings };
  }

  /** A deep copy of the whole config. */
  snapshot(): BatonConfig {
    return JSON.parse(JSON.stringify(this.data)) as BatonConfig;
  }

  setName(name: string): string {
    const next = sanitizeName(name, this.data.name);
    if (next !== this.data.name) this.commit({ ...this.data, name: next });
    return next;
  }

  setPort(port: number): void {
    if (!isValidPort(port)) throw new ConfigError(`Invalid port ${port}`);
    if (port !== this.data.port) this.commit({ ...this.data, port });
  }

  /** Validate, apply and persist a settings patch. Returns the new settings. */
  updateSettings(patch: Partial<BridgeSettings>): BridgeSettings {
    const merged = normalizeSettings({ ...this.data.settings, ...stripUndefined(patch) });
    if (JSON.stringify(merged) !== JSON.stringify(this.data.settings)) this.commit({ ...this.data, settings: merged });
    return this.settings;
  }

  devices(): DeviceRecord[] {
    return this.data.devices.map((d) => ({ ...d }));
  }

  getDevice(id: string): DeviceRecord | undefined {
    const d = this.data.devices.find((x) => x.id === id);
    return d ? { ...d } : undefined;
  }

  /** Internal view for token checks (avoid copying on every connection attempt). */
  deviceHashes(): ReadonlyArray<Pick<DeviceRecord, 'id' | 'tokenHash'>> {
    return this.data.devices;
  }

  addDevice(input: Omit<DeviceRecord, 'pairedAt' | 'lastSeenAt'> & { pairedAt?: number }): DeviceRecord {
    const rec = normalizeDevice({ ...input, pairedAt: input.pairedAt ?? Date.now() });
    if (!rec) throw new ConfigError('Invalid device record');
    if (this.data.devices.some((d) => d.id === rec.id)) throw new ConfigError(`Duplicate device id ${rec.id}`);
    this.commit({ ...this.data, devices: [...this.data.devices, rec] });
    return { ...rec };
  }

  /** Forget a device. Throws (and changes nothing) when config.json cannot be written. */
  removeDevice(id: string): DeviceRecord | undefined {
    const removed = this.data.devices.find((d) => d.id === id);
    if (!removed) return undefined;
    this.commit({ ...this.data, devices: this.data.devices.filter((d) => d !== removed) });
    return { ...removed };
  }

  /** Record that a device was seen. Persisted lazily (a few seconds later, or on flush). */
  touchDevice(id: string, ts: number = Date.now()): void {
    const d = this.data.devices.find((x) => x.id === id);
    if (!d) return;
    d.lastSeenAt = ts;
    this.dirtyTouch = true;
    if (this.touchTimer) return;
    this.touchTimer = setTimeout(() => {
      this.touchTimer = undefined;
      this.flush();
    }, TOUCH_SAVE_DELAY_MS);
    this.touchTimer.unref();
  }

  /** Write pending lazy updates now. */
  flush(): void {
    if (this.touchTimer) {
      clearTimeout(this.touchTimer);
      this.touchTimer = undefined;
    }
    if (!this.dirtyTouch) return;
    try {
      this.save();
    } catch (e) {
      log.warn(`could not save ${this.file}`, e);
    }
  }

  dispose(): void {
    this.flush();
  }

  /**
   * Persist `next`, then make it the current state: when the write fails (disk full, read-only
   * volume) memory keeps matching the file, so nothing is half applied (a revoked phone that is
   * still listed can be revoked again, not one that is gone from the list but back after a restart).
   */
  private commit(next: BatonConfig): void {
    writeFileAtomicSync(this.file, JSON.stringify(next, null, 2) + '\n', 0o600);
    this.data = next;
    this.dirtyTouch = false; // device records are shared with `next`: pending lastSeenAt went out too
  }

  private save(opts: { ifPermissionsWrong?: boolean } = {}): void {
    if (opts.ifPermissionsWrong) {
      // Content is already canonical; only fix the mode if someone loosened it.
      try {
        if ((fs.statSync(this.file).mode & 0o777) !== 0o600) fs.chmodSync(this.file, 0o600);
      } catch (e) {
        log.warn(`could not check permissions of ${this.file}`, e);
      }
      return;
    }
    this.dirtyTouch = false;
    writeFileAtomicSync(this.file, JSON.stringify(this.data, null, 2) + '\n', 0o600);
  }
}

function stripUndefined<T extends object>(o: T): Partial<T> {
  const out: Partial<T> = {};
  for (const [k, v] of Object.entries(o)) if (v !== undefined) (out as Record<string, unknown>)[k] = v;
  return out;
}
