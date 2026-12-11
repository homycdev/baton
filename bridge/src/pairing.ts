import { randomInt, timingSafeEqual } from 'node:crypto';
import { generateToken, hashToken } from './auth.js';
import { log } from './log.js';
import type { MachineInfo } from './protocol.js';
import { RateLimiter, remoteKey } from './rate-limit.js';

/** Crockford base32: no I, L, O, U. */
export const CODE_ALPHABET = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
export const PAIRING_CODE_TTL_MS = 10 * 60 * 1000;
const CODE_LENGTH = 8;
/** Expired codes are remembered this long so a late attempt gets `expired` instead of `invalid_code`. */
const EXPIRED_MEMORY_MS = 60 * 60 * 1000;
const MAX_CODES = 16;

/** A new code like `7KQ2-M9XD`. */
export function generatePairingCode(): string {
  let s = '';
  for (let i = 0; i < CODE_LENGTH; i++) s += CODE_ALPHABET[randomInt(CODE_ALPHABET.length)];
  return `${s.slice(0, 4)}-${s.slice(4)}`;
}

/**
 * Canonical 8-character form of user input, or null if it cannot be a code. Case-insensitive,
 * ignores spaces and dashes, and applies Crockford's decoding of look-alikes (O→0, I/L→1).
 */
export function normalizePairingCode(input: unknown): string | null {
  if (typeof input !== 'string' || input.length > 64) return null;
  const s = input
    .toUpperCase()
    .replace(/[\s-]/g, '')
    .replace(/O/g, '0')
    .replace(/[IL]/g, '1');
  if (s.length !== CODE_LENGTH) return null;
  for (const ch of s) if (!CODE_ALPHABET.includes(ch)) return null;
  return s;
}

export type PairingError = 'invalid_code' | 'expired' | 'rate_limited';

export type RedeemResult = { ok: true } | { ok: false; error: PairingError; retryAfterMs?: number };

interface CodeEntry {
  code: string;
  createdAt: number;
  expiresAt: number;
}

export interface PairingCodesOptions {
  ttlMs?: number;
  now?: () => number;
  /** Attempts per remote address per minute (default 5). */
  perAddressPerMinute?: number;
  /**
   * Wrong codes (from all addresses together) after which every outstanding code is cancelled
   * (default 30). There is no global attempt limit: one peer must not be able to lock out the phone
   * that holds the right code; it can only burn codes, visibly, and `baton pair` makes a fresh one.
   */
  maxFailures?: number;
}

/** Outstanding one-time pairing codes: 10 minute expiry, single use, rate limited. */
export class PairingCodes {
  private entries: CodeEntry[] = [];
  private readonly ttlMs: number;
  private readonly now: () => number;
  private readonly perAddress: RateLimiter;
  private readonly maxFailures: number;
  /** Wrong codes since the newest code was created (or the outstanding ones were cancelled). */
  private failures = 0;

  constructor(opts: PairingCodesOptions = {}) {
    this.ttlMs = opts.ttlMs ?? PAIRING_CODE_TTL_MS;
    this.now = opts.now ?? Date.now;
    this.perAddress = new RateLimiter({ limit: opts.perAddressPerMinute ?? 5, windowMs: 60_000, now: this.now });
    this.maxFailures = Math.max(1, opts.maxFailures ?? 30);
  }

  /** Create a new code (display form `XXXX-XXXX`). Older outstanding codes stay valid. */
  create(): { code: string; expiresAt: number } {
    this.purge();
    const now = this.now();
    let display = generatePairingCode();
    while (this.entries.some((e) => e.code === normalizePairingCode(display))) display = generatePairingCode();
    const entry: CodeEntry = { code: normalizePairingCode(display)!, createdAt: now, expiresAt: now + this.ttlMs };
    this.entries.push(entry);
    while (this.entries.length > MAX_CODES) this.entries.shift();
    this.failures = 0;
    return { code: display, expiresAt: entry.expiresAt };
  }

  /** Count an attempt from `remoteAddress` against the per-address limit. */
  checkRate(remoteAddress: string | undefined): RedeemResult {
    const perAddress = this.perAddress.hit(remoteKey(remoteAddress));
    if (!perAddress.allowed) return { ok: false, error: 'rate_limited', retryAfterMs: perAddress.retryAfterMs };
    return { ok: true };
  }

  /**
   * Validate and consume `input`. Counts against the rate limits. Every stored code is compared in
   * constant time, without early exit.
   */
  redeem(input: unknown, remoteAddress: string | undefined): RedeemResult {
    const rate = this.checkRate(remoteAddress);
    if (!rate.ok) return rate;
    return this.consume(input);
  }

  /** Validate and consume without touching the rate limits (the caller already counted the attempt). */
  consume(input: unknown): RedeemResult {
    this.purge();
    const candidate = normalizePairingCode(input);
    if (!candidate) return { ok: false, error: 'invalid_code' };
    const presented = Buffer.from(candidate, 'ascii');
    let match: CodeEntry | undefined;
    for (const e of this.entries) {
      const stored = Buffer.from(e.code, 'ascii');
      if (timingSafeEqual(stored, presented) && !match) match = e;
    }
    if (!match) {
      this.failed();
      return { ok: false, error: 'invalid_code' };
    }
    this.entries = this.entries.filter((e) => e !== match);
    if (match.expiresAt <= this.now()) return { ok: false, error: 'expired' };
    return { ok: true };
  }

  /** A wrong code: after too many, cancel the outstanding codes (they answer `expired` from now on). */
  private failed(): void {
    if (++this.failures < this.maxFailures) return;
    this.failures = 0;
    const now = this.now();
    let cancelled = 0;
    for (const e of this.entries) {
      if (e.expiresAt > now) {
        e.expiresAt = now;
        cancelled++;
      }
    }
    if (cancelled) {
      log.warn(`${this.maxFailures} wrong pairing codes were tried; the outstanding pairing codes were cancelled. Run "baton pair" for a new one.`);
    }
  }

  /** Codes that can still be redeemed. */
  activeCount(): number {
    const now = this.now();
    return this.entries.filter((e) => e.expiresAt > now).length;
  }

  clear(): void {
    this.entries = [];
  }

  private purge(): void {
    const cutoff = this.now() - EXPIRED_MEMORY_MS;
    this.entries = this.entries.filter((e) => e.expiresAt > cutoff);
  }
}

export interface PairingLinkParams {
  machineId: string;
  name: string;
  code: string;
  fingerprint: string;
  port: number;
  hosts: string[];
  /** Development bridges (`--insecure`) add `tls=0`; apps that don't know the flag ignore it. */
  insecure?: boolean;
}

/** `baton://pair?v=1&id=…&name=…&code=…&fp=…&port=…&hosts=h1,h2` (docs/PROTOCOL.md §1.1). */
export function buildPairingLink(p: PairingLinkParams): string {
  const q = [
    'v=1',
    `id=${encodeURIComponent(p.machineId)}`,
    `name=${encodeURIComponent(p.name)}`,
    `code=${encodeURIComponent(p.code)}`,
    `fp=${encodeURIComponent(p.fingerprint.toLowerCase())}`,
    `port=${p.port}`,
    `hosts=${p.hosts.map((h) => encodeURIComponent(h)).join(',')}`,
  ];
  if (p.insecure) q.push('tls=0');
  return `baton://pair?${q.join('&')}`;
}

export interface PairDeviceInput {
  name: string;
  model: string;
  platform: string;
  appVersion: string;
}

const FIELD_MAX = 80;

function field(v: unknown, fallback: string): string {
  if (typeof v !== 'string') return fallback;
  // eslint-disable-next-line no-control-regex
  const s = v.replace(/[\u0000-\u001f\u007f]/g, ' ').trim();
  return s ? s.slice(0, FIELD_MAX) : fallback;
}

/** Parse a `POST /pair` body. Returns null when it is not a usable request. */
export function parsePairRequest(body: unknown): { code: string; device: PairDeviceInput } | null {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return null;
  const b = body as Record<string, unknown>;
  if (typeof b.code !== 'string') return null;
  const d = b.device && typeof b.device === 'object' && !Array.isArray(b.device) ? (b.device as Record<string, unknown>) : {};
  const model = field(d.model, '');
  return {
    code: b.code,
    device: {
      name: field(d.name, model || 'Phone'),
      model,
      platform: field(d.platform, 'android'),
      appVersion: field(d.appVersion, ''),
    },
  };
}

export interface PairResponse {
  status: number;
  body: unknown;
  headers?: Record<string, string>;
}

export interface PairDeps {
  codes: PairingCodes;
  /** Persist a new device whose token hashes to `tokenHash`; returns its id. */
  createDevice(device: PairDeviceInput, tokenHash: string): string;
  machineInfo(): MachineInfo;
}

const ERROR_STATUS: Record<PairingError, number> = { invalid_code: 401, expired: 410, rate_limited: 429 };

/**
 * `POST /pair` (docs/PROTOCOL.md §1.1): rate limit, validate + consume the code, create a device with
 * a fresh 32-byte token (only its SHA-256 is stored), return `{token, deviceId, machine}`.
 */
export function handlePairRequest(body: unknown, remoteAddress: string | undefined, deps: PairDeps): PairResponse {
  const rate = deps.codes.checkRate(remoteAddress);
  if (!rate.ok) {
    const retry = Math.ceil((rate.retryAfterMs ?? 60_000) / 1000);
    return { status: 429, body: { error: 'rate_limited' }, headers: { 'Retry-After': String(retry) } };
  }
  const req = parsePairRequest(body);
  if (!req) return { status: 400, body: { error: 'bad_request' } };
  const result = deps.codes.consume(req.code);
  if (!result.ok) return { status: ERROR_STATUS[result.error], body: { error: result.error } };
  const token = generateToken();
  const deviceId = deps.createDevice(req.device, hashToken(token));
  return { status: 200, body: { token, deviceId, machine: deps.machineInfo() } };
}
