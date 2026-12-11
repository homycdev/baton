import assert from 'node:assert/strict';
import { X509Certificate, createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { certFingerprint, ensureTls, formatFingerprint, validateTlsPair } from '../../tls.js';
import { tempDir } from './helpers.js';

describe('tls', () => {
  let dir: string;
  let cleanup: () => void;

  before(() => ({ dir, cleanup } = tempDir()));
  after(() => cleanup());

  it('generates a long-lived ECDSA P-256 certificate with a private key file', async () => {
    const tlsDir = path.join(dir, 'tls');
    const t = await ensureTls(tlsDir, { hostname: 'studio.local' });
    assert.equal(t.created, true);
    assert.equal(fs.statSync(tlsDir).mode & 0o777, 0o700);
    assert.equal(fs.statSync(path.join(tlsDir, 'key.pem')).mode & 0o777, 0o600);
    const cert = new X509Certificate(fs.readFileSync(path.join(tlsDir, 'cert.pem')));
    assert.equal(cert.publicKey.asymmetricKeyType, 'ec');
    assert.equal(cert.publicKey.asymmetricKeyDetails?.namedCurve, 'prime256v1');
    const years = (new Date(cert.validTo).getTime() - Date.now()) / (365.25 * 24 * 3600 * 1000);
    assert.ok(years > 19, `valid for ${years.toFixed(1)} years`);
    assert.ok(cert.subjectAltName?.includes('DNS:studio.local'));
    assert.equal(validateTlsPair(t.cert, t.key), null);
  });

  it('fingerprint is the lowercase hex SHA-256 of the DER certificate', async () => {
    const t = await ensureTls(path.join(dir, 'tls'));
    const expected = createHash('sha256').update(new X509Certificate(t.cert).raw).digest('hex');
    assert.equal(t.fingerprint, expected);
    assert.match(t.fingerprint, /^[0-9a-f]{64}$/);
    assert.equal(certFingerprint(t.cert), expected);
  });

  it('reuses the existing certificate on later runs', async () => {
    const a = await ensureTls(path.join(dir, 'tls'));
    const b = await ensureTls(path.join(dir, 'tls'));
    assert.equal(b.created, false);
    assert.equal(a.fingerprint, b.fingerprint);
  });

  it('regenerates when the key does not match the certificate', async () => {
    const tlsDir = path.join(dir, 'tls2');
    const a = await ensureTls(tlsDir);
    const other = await ensureTls(path.join(dir, 'tls3'));
    fs.writeFileSync(path.join(tlsDir, 'key.pem'), other.key);
    assert.match(validateTlsPair(a.cert, other.key) ?? '', /does not match/);
    const b = await ensureTls(tlsDir);
    assert.equal(b.created, true);
    assert.notEqual(b.fingerprint, a.fingerprint);
  });

  it('formats fingerprints as colon-separated pairs', () => {
    assert.equal(formatFingerprint('ab12cd'), 'AB:12:CD');
  });
});
