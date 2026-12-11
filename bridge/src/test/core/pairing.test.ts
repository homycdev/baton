import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { describe, it } from 'node:test';
import { findDeviceByToken, hashToken, parseBearer } from '../../auth.js';
import {
  CODE_ALPHABET,
  PairingCodes,
  buildPairingLink,
  generatePairingCode,
  handlePairRequest,
  normalizePairingCode,
  parsePairRequest,
} from '../../pairing.js';
import type { MachineInfo } from '../../protocol.js';
import { RateLimiter, remoteKey } from '../../rate-limit.js';

function clock(start = 1_000_000) {
  let t = start;
  return { now: () => t, advance: (ms: number) => (t += ms) };
}

const MACHINE = { id: 'm_test', name: 'Test' } as MachineInfo;

describe('pairing codes', () => {
  it('look like XXXX-XXXX in Crockford base32', () => {
    const seen = new Set<string>();
    for (let i = 0; i < 500; i++) {
      const c = generatePairingCode();
      assert.match(c, /^[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}$/);
      seen.add(c);
    }
    assert.ok(seen.size > 495);
    assert.equal(CODE_ALPHABET.length, 32);
    for (const ch of 'ILOU') assert.ok(!CODE_ALPHABET.includes(ch));
  });

  it('normalize user input (case, spaces, dashes, look-alikes)', () => {
    assert.equal(normalizePairingCode('7kq2-m9xd'), '7KQ2M9XD');
    assert.equal(normalizePairingCode(' 7KQ2 M9XD '), '7KQ2M9XD');
    assert.equal(normalizePairingCode('O1IL-ABCD'), '0111ABCD');
    assert.equal(normalizePairingCode('UUUU-UUUU'), null);
    assert.equal(normalizePairingCode('ABC'), null);
    assert.equal(normalizePairingCode(42), null);
  });

  it('are single use', () => {
    const codes = new PairingCodes();
    const { code } = codes.create();
    assert.deepEqual(codes.redeem(code.toLowerCase(), '10.0.0.2'), { ok: true });
    assert.deepEqual(codes.redeem(code, '10.0.0.2'), { ok: false, error: 'invalid_code' });
  });

  it('expire after 10 minutes', () => {
    const c = clock();
    const codes = new PairingCodes({ now: c.now });
    const a = codes.create();
    const b = codes.create();
    assert.equal(a.expiresAt - c.now(), 10 * 60 * 1000);
    c.advance(10 * 60 * 1000 - 1);
    assert.deepEqual(codes.redeem(a.code, '10.0.0.2'), { ok: true });
    c.advance(2);
    assert.deepEqual(codes.redeem(b.code, '10.0.0.3'), { ok: false, error: 'expired' });
    assert.equal(codes.activeCount(), 0);
  });

  it('reject unknown codes', () => {
    const codes = new PairingCodes();
    codes.create();
    assert.deepEqual(codes.redeem('ZZZZ-ZZZZ', '10.0.0.2'), { ok: false, error: 'invalid_code' });
    assert.deepEqual(codes.redeem('bad', '10.0.0.2'), { ok: false, error: 'invalid_code' });
  });

  it('rate limit attempts per remote address (5 per minute)', () => {
    const c = clock();
    const codes = new PairingCodes({ now: c.now });
    const { code } = codes.create();
    for (let i = 0; i < 5; i++) assert.equal((codes.redeem('ZZZZ-ZZZZ', '192.168.1.9') as { error?: string }).error, 'invalid_code');
    const limited = codes.redeem(code, '192.168.1.9');
    assert.equal(limited.ok, false);
    assert.equal((limited as { error: string }).error, 'rate_limited');
    // IPv4-mapped IPv6 is the same client.
    assert.equal((codes.redeem(code, '::ffff:192.168.1.9') as { error?: string }).error, 'rate_limited');
    // Another address is unaffected, and the valid code still works.
    c.advance(1);
    assert.deepEqual(codes.redeem(code, '192.168.1.10'), { ok: true });
    c.advance(60_000);
    assert.equal((codes.redeem('ZZZZ-ZZZZ', '192.168.1.9') as { error?: string }).error, 'invalid_code');
  });

  it('never lock out the right code because other addresses guessed wrong', () => {
    const c = clock();
    const codes = new PairingCodes({ now: c.now });
    const { code } = codes.create();
    // 6 addresses × 5 wrong guesses used to exhaust a global 30-per-minute budget for everyone.
    for (let a = 1; a <= 6; a++) for (let i = 0; i < 5; i++) codes.redeem('ZZZZ-ZZZZ', `192.168.1.${a}`);
    const fresh = codes.create();
    assert.deepEqual(codes.redeem(fresh.code, '192.168.1.77'), { ok: true });
    // The code that was outstanding during the attack was cancelled (a wrong guess cap, not a lockout).
    assert.deepEqual(codes.redeem(code, '192.168.1.78'), { ok: false, error: 'expired' });
  });

  it('cancel the outstanding codes after too many wrong ones; a new code works at once', () => {
    const c = clock();
    const codes = new PairingCodes({ now: c.now, maxFailures: 4 });
    const { code } = codes.create();
    for (let i = 0; i < 3; i++) codes.redeem('ZZZZ-ZZZZ', `10.0.0.${i}`);
    assert.equal(codes.activeCount(), 1, 'below the cap nothing changes');
    codes.redeem('ZZZZ-ZZZZ', '10.0.0.9');
    assert.equal(codes.activeCount(), 0);
    assert.deepEqual(codes.redeem(code, '10.0.0.10'), { ok: false, error: 'expired' });
    const next = codes.create();
    assert.deepEqual(codes.redeem(next.code, '10.0.0.11'), { ok: true });
  });
});

describe('rate limiter', () => {
  it('slides its window and reports retry-after', () => {
    const c = clock(0);
    const rl = new RateLimiter({ limit: 2, windowMs: 1000, now: c.now });
    assert.ok(rl.hit('a').allowed);
    c.advance(400);
    assert.ok(rl.hit('a').allowed);
    const denied = rl.hit('a');
    assert.equal(denied.allowed, false);
    assert.equal(denied.retryAfterMs, 600);
    c.advance(601);
    assert.ok(rl.hit('a').allowed);
  });

  it('keys IPv6 clients by /64', () => {
    assert.equal(remoteKey('2001:db8:1:2:aaaa::1'), '2001:db8:1:2::/64');
    assert.equal(remoteKey('2001:db8:1:2:bbbb::9'), '2001:db8:1:2::/64');
    assert.equal(remoteKey('::ffff:10.1.2.3'), '10.1.2.3');
    assert.equal(remoteKey(undefined), 'unknown');
  });

  it('keys link-local and Tailscale IPv6 clients by full address (they share one /64)', () => {
    assert.equal(remoteKey('fe80::1%en0'), 'fe80::1');
    assert.notEqual(remoteKey('fe80::1%en0'), remoteKey('fe80::2%en0'));
    assert.notEqual(remoteKey('fd7a:115c:a1e0:ab12:4843:cd96:6258:1'), remoteKey('fd7a:115c:a1e0:ab12:4843:cd96:6258:2'));
  });
});

describe('POST /pair handler', () => {
  function deps(codes: PairingCodes) {
    const created: { device: unknown; tokenHash: string }[] = [];
    return {
      created,
      deps: {
        codes,
        createDevice: (device: unknown, tokenHash: string) => {
          created.push({ device, tokenHash });
          return 'dev_123';
        },
        machineInfo: () => MACHINE,
      },
    };
  }

  it('exchanges a valid code for a token whose hash is stored', () => {
    const codes = new PairingCodes();
    const { code } = codes.create();
    const d = deps(codes);
    const out = handlePairRequest(
      { code, device: { name: 'Pixel 10 Pro', model: 'Pixel 10 Pro', platform: 'android', appVersion: '1.0.0' } },
      '10.0.0.5',
      d.deps,
    );
    assert.equal(out.status, 200);
    const body = out.body as { token: string; deviceId: string; machine: MachineInfo };
    assert.match(body.token, /^[A-Za-z0-9_-]{43}$/);
    assert.equal(body.deviceId, 'dev_123');
    assert.equal(body.machine.id, 'm_test');
    assert.equal(d.created[0]!.tokenHash, createHash('sha256').update(body.token).digest('hex'));
    assert.deepEqual(d.created[0]!.device, { name: 'Pixel 10 Pro', model: 'Pixel 10 Pro', platform: 'android', appVersion: '1.0.0' });
  });

  it('maps failures to the protocol status codes', () => {
    const c = clock();
    const codes = new PairingCodes({ now: c.now });
    const { code } = codes.create();
    const d = deps(codes);
    assert.deepEqual(handlePairRequest({ code: 'ZZZZ-ZZZZ' }, '10.0.0.1', d.deps), { status: 401, body: { error: 'invalid_code' } });
    assert.equal(handlePairRequest({ nope: true }, '10.0.0.1', d.deps).status, 400);
    assert.equal(handlePairRequest(undefined, '10.0.0.1', d.deps).status, 400);
    c.advance(11 * 60 * 1000);
    assert.deepEqual(handlePairRequest({ code }, '10.0.0.2', d.deps), { status: 410, body: { error: 'expired' } });
    // The earlier attempts from 10.0.0.1 fell out of the 1-minute window; use up a fresh one.
    for (let i = 0; i < 5; i++) handlePairRequest({ code: 'ZZZZ-ZZZZ' }, '10.0.0.1', d.deps);
    const limited = handlePairRequest({ code: 'ZZZZ-ZZZZ' }, '10.0.0.1', d.deps);
    assert.equal(limited.status, 429);
    assert.deepEqual(limited.body, { error: 'rate_limited' });
    assert.ok(Number(limited.headers?.['Retry-After']) >= 1);
    assert.equal(d.created.length, 0);
  });

  it('sanitizes device fields', () => {
    const parsed = parsePairRequest({ code: 'x', device: { name: '\u0000'.repeat(3), model: 'M'.repeat(500) } });
    assert.equal(parsed?.device.model.length, 80);
    assert.equal(parsed?.device.name, parsed?.device.model);
    assert.equal(parsed?.device.platform, 'android');
  });
});

describe('pairing link', () => {
  it('follows docs/PROTOCOL.md §1.1', () => {
    const fp = 'ab'.repeat(32);
    const link = buildPairingLink({
      machineId: 'm_0123abcd',
      name: "Homyc's Mac & Co",
      code: '7KQ2-M9XD',
      fingerprint: fp.toUpperCase(),
      port: 22866,
      hosts: ['192.168.1.20', '100.100.1.2', 'mac.tail-net.ts.net', 'Mac.local'],
    });
    assert.ok(link.startsWith('baton://pair?v=1&id=m_0123abcd&'));
    const u = new URL(link);
    assert.equal(u.protocol, 'baton:');
    assert.equal(u.searchParams.get('v'), '1');
    assert.equal(u.searchParams.get('name'), "Homyc's Mac & Co");
    assert.equal(u.searchParams.get('code'), '7KQ2-M9XD');
    assert.equal(u.searchParams.get('fp'), fp);
    assert.equal(u.searchParams.get('port'), '22866');
    assert.deepEqual(u.searchParams.get('hosts')?.split(','), ['192.168.1.20', '100.100.1.2', 'mac.tail-net.ts.net', 'Mac.local']);
    assert.equal(u.searchParams.get('tls'), null);
    assert.equal(new URL(buildPairingLink({ machineId: 'm_1', name: 'x', code: 'c', fingerprint: fp, port: 1, hosts: ['h'], insecure: true })).searchParams.get('tls'), '0');
  });
});

describe('auth tokens', () => {
  it('parses bearer headers', () => {
    assert.equal(parseBearer('Bearer abc-_123'), 'abc-_123');
    assert.equal(parseBearer('bearer   abc'), 'abc');
    assert.equal(parseBearer(['Bearer x', 'Bearer y']), 'x');
    assert.equal(parseBearer('Basic abc'), null);
    assert.equal(parseBearer('Bearer'), null);
    assert.equal(parseBearer(undefined), null);
    assert.equal(parseBearer(`Bearer ${'a'.repeat(600)}`), null);
  });

  it('finds the device by token hash', () => {
    const devices = [
      { id: 'a', tokenHash: hashToken('one') },
      { id: 'b', tokenHash: hashToken('two') },
    ];
    assert.equal(findDeviceByToken(devices, 'two')?.id, 'b');
    assert.equal(findDeviceByToken(devices, 'three'), undefined);
    assert.equal(findDeviceByToken(devices, ''), undefined);
  });
});
