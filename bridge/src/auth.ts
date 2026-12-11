import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';

const TOKEN_BYTES = 32;
const TOKEN_MAX_LENGTH = 512;

/** A new device token: 32 random bytes, base64url (43 chars). */
export function generateToken(): string {
  return randomBytes(TOKEN_BYTES).toString('base64url');
}

/** Lowercase hex SHA-256 of a token; the only form the bridge stores. */
export function hashToken(token: string): string {
  return createHash('sha256').update(token, 'utf8').digest('hex');
}

/** Token from an `Authorization: Bearer <token>` header, or null. */
export function parseBearer(header: string | string[] | undefined): string | null {
  const value = Array.isArray(header) ? header[0] : header;
  if (typeof value !== 'string') return null;
  const m = /^\s*Bearer\s+([A-Za-z0-9._~+/=-]+)\s*$/i.exec(value);
  if (!m || !m[1] || m[1].length > TOKEN_MAX_LENGTH) return null;
  return m[1];
}

/**
 * Find the device whose stored hash matches `token`. Every stored hash is compared in constant time
 * (no early exit) so timing reveals nothing about which device, if any, matched.
 */
export function findDeviceByToken<T extends { tokenHash: string }>(devices: ReadonlyArray<T>, token: string): T | undefined {
  if (!token || token.length > TOKEN_MAX_LENGTH) return undefined;
  const presented = Buffer.from(hashToken(token), 'hex');
  let found: T | undefined;
  for (const d of devices) {
    const stored = Buffer.from(d.tokenHash, 'hex');
    if (stored.length === presented.length && timingSafeEqual(stored, presented) && !found) found = d;
  }
  return found;
}
