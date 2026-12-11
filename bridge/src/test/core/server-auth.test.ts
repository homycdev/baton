import assert from 'node:assert/strict';
import { X509Certificate, createHash } from 'node:crypto';
import https from 'node:https';
import type { TLSSocket } from 'node:tls';
import { after, before, describe, it } from 'node:test';
import { WebSocket } from 'ws';
import { TestClient, pairDevice, startTestBridge, upgradeStatus, type TestBridge } from './helpers.js';

describe('phone server (insecure)', () => {
  let t: TestBridge;
  let base: string;

  before(async () => {
    t = await startTestBridge();
    base = `127.0.0.1:${t.bridge.port}`;
  });
  after(() => t.stop());

  it('GET / is a liveness probe', async () => {
    const res = await fetch(`http://${base}/`);
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { name: 'baton-bridge', protocol: 1 });
    assert.equal((await fetch(`http://${base}/nope`)).status, 404);
    assert.equal((await fetch(`http://${base}/pair`)).status, 405);
    assert.equal((await fetch(`http://${base}/ws`)).status, 426);
  });

  it('rejects WebSocket upgrades without a valid token before upgrading', async () => {
    assert.equal(await upgradeStatus(`ws://${base}/ws`), 401);
    assert.equal(await upgradeStatus(`ws://${base}/ws`, { Authorization: 'Bearer not-a-real-token' }), 401);
    assert.equal(await upgradeStatus(`ws://${base}/ws`, { Authorization: 'Basic dXNlcjpwYXNz' }), 401);
    const { token } = await pairDevice(t.bridge);
    assert.equal(await upgradeStatus(`ws://${base}/elsewhere`, { Authorization: `Bearer ${token}` }), 404);
    assert.equal(await upgradeStatus(`ws://${base}/ws`, { Authorization: `Bearer ${token}` }), 101);
  });

  it('a revoked token is rejected and its open sockets are closed', async () => {
    const { token, deviceId } = await pairDevice(t.bridge, 'Old phone');
    const client = await TestClient.connect(`ws://${base}/ws`, token);
    await client.call('hello', { protocol: 1, client: { name: 'test', version: '0', platform: 'node', device: 'x' } });
    assert.equal(t.bridge.revokeDevice(deviceId), true);
    assert.equal(await client.closed, 4001);
    assert.equal(await upgradeStatus(`ws://${base}/ws`, { Authorization: `Bearer ${token}` }), 401);
    assert.equal(t.bridge.revokeDevice(deviceId), false);
  });

  it('pairing over HTTP stores only the token hash and rejects reuse of the code', async () => {
    const { code } = await t.bridge.createPairing();
    const body = JSON.stringify({ code, device: { name: 'P', model: 'M', platform: 'android', appVersion: '1' } });
    const first = await fetch(`http://${base}/pair`, { method: 'POST', body, headers: { 'Content-Type': 'application/json' } });
    assert.equal(first.status, 200);
    const { token, deviceId, machine } = (await first.json()) as { token: string; deviceId: string; machine: { id: string } };
    assert.equal(machine.id, t.bridge.config.machineId);
    const rec = t.bridge.config.getDevice(deviceId);
    assert.equal(rec?.tokenHash, createHash('sha256').update(token).digest('hex'));
    assert.ok(!JSON.stringify(t.bridge.config.snapshot()).includes(token));
    const again = await fetch(`http://${base}/pair`, { method: 'POST', body });
    assert.equal(again.status, 401);
    assert.deepEqual(await again.json(), { error: 'invalid_code' });
  });
});

describe('phone server (TLS)', () => {
  let t: TestBridge;

  before(async () => {
    t = await startTestBridge({ insecure: false });
  });
  after(() => t.stop());

  it('serves HTTPS with the pinned certificate and WSS with bearer auth', async () => {
    const fingerprint = await new Promise<string>((resolve, reject) => {
      const req = https.get({ host: '127.0.0.1', port: t.bridge.port, path: '/', rejectUnauthorized: false }, (res) => {
        const cert = (res.socket as TLSSocket).getPeerX509Certificate() as X509Certificate;
        res.resume();
        resolve(createHash('sha256').update(cert.raw).digest('hex'));
      });
      req.on('error', reject);
    });
    assert.equal(fingerprint, t.bridge.fingerprint);

    const { code } = await t.bridge.createPairing();
    const pairRes = await new Promise<{ token: string }>((resolve, reject) => {
      const req = https.request(
        { host: '127.0.0.1', port: t.bridge.port, path: '/pair', method: 'POST', rejectUnauthorized: false, headers: { 'Content-Type': 'application/json' } },
        (res) => {
          let data = '';
          res.on('data', (c) => (data += c));
          res.on('end', () => resolve(JSON.parse(data)));
        },
      );
      req.on('error', reject);
      req.end(JSON.stringify({ code, device: { name: 'P' } }));
    });
    const ws = new WebSocket(`wss://127.0.0.1:${t.bridge.port}/ws`, {
      headers: { Authorization: `Bearer ${pairRes.token}` },
      rejectUnauthorized: false,
    });
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve());
      ws.once('error', reject);
    });
    const res = await new Promise<{ ok: boolean; result: { protocol: number } }>((resolve) => {
      ws.once('message', (d) => resolve(JSON.parse(String(d))));
      ws.send(JSON.stringify({ type: 'req', id: 'h', method: 'hello', params: { protocol: 1, client: {} } }));
    });
    assert.equal(res.ok, true);
    assert.equal(res.result.protocol, 1);
    ws.close();
  });
});
