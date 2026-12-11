import net from 'node:net';

export interface RateLimitResult {
  allowed: boolean;
  /** When not allowed: how long until the next attempt is allowed. */
  retryAfterMs: number;
}

/** Sliding-window limiter: at most `limit` hits per key within `windowMs`. */
export class RateLimiter {
  private readonly hits = new Map<string, number[]>();
  private readonly limit: number;
  private readonly windowMs: number;
  private readonly now: () => number;
  private readonly maxKeys: number;

  constructor(opts: { limit: number; windowMs: number; now?: () => number; maxKeys?: number }) {
    this.limit = opts.limit;
    this.windowMs = opts.windowMs;
    this.now = opts.now ?? Date.now;
    this.maxKeys = opts.maxKeys ?? 10_000;
  }

  /** Record an attempt for `key` (only if allowed) and report whether it was allowed. */
  hit(key: string): RateLimitResult {
    const now = this.now();
    const cutoff = now - this.windowMs;
    const list = (this.hits.get(key) ?? []).filter((t) => t > cutoff);
    if (list.length >= this.limit) {
      this.hits.set(key, list);
      return { allowed: false, retryAfterMs: Math.max(1, list[0]! + this.windowMs - now) };
    }
    list.push(now);
    this.hits.set(key, list);
    if (this.hits.size > this.maxKeys) this.prune(cutoff);
    return { allowed: true, retryAfterMs: 0 };
  }

  reset(): void {
    this.hits.clear();
  }

  private prune(cutoff: number): void {
    for (const [k, list] of this.hits) {
      if (list.every((t) => t <= cutoff)) this.hits.delete(k);
    }
    // Still too many distinct keys: drop the oldest entries (Map iterates in insertion order).
    for (const k of this.hits.keys()) {
      if (this.hits.size <= this.maxKeys) break;
      this.hits.delete(k);
    }
  }
}

/**
 * Rate-limit key for a remote address: the IPv4 address itself (also for IPv4-mapped IPv6), or the
 * /64 prefix of an IPv6 address (a single host can trivially rotate through its /64). Link-local
 * (fe80::/10) and Tailscale (fd7a:115c:a1e0::/48) addresses are keyed in full: every host on the
 * link, or every node of the tailnet, shares one /64 there.
 */
export function remoteKey(address: string | undefined): string {
  if (!address) return 'unknown';
  let a = address.trim();
  const zone = a.indexOf('%');
  if (zone >= 0) a = a.slice(0, zone);
  const mapped = /^::ffff:(\d{1,3}(?:\.\d{1,3}){3})$/i.exec(a);
  if (mapped?.[1]) return mapped[1];
  if (net.isIPv4(a)) return a;
  if (net.isIPv6(a)) {
    const lower = a.toLowerCase();
    if (/^fe[89ab][0-9a-f]:/.test(lower) || /^fd7a:115c:a1e0:/.test(lower)) return lower;
    return ipv6Prefix64(a);
  }
  return a.slice(0, 64);
}

function ipv6Prefix64(a: string): string {
  const [head = '', tail = ''] = a.split('::');
  const h = head ? head.split(':') : [];
  const t = tail ? tail.split(':') : [];
  const missing = a.includes('::') ? 8 - h.length - t.length : 0;
  const groups = [...h, ...Array<string>(Math.max(0, missing)).fill('0'), ...t];
  return groups
    .slice(0, 4)
    .map((g) => (g || '0').toLowerCase().replace(/^0+(?=.)/, ''))
    .join(':') + '::/64';
}
