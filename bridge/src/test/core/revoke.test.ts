import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { describe, it } from 'node:test';
import { Bridge } from '../../bridge.js';
import { revokeOffline } from '../../cli.js';
import { ConfigStore } from '../../config.js';
import { ControlClient } from '../../control.js';
import { TestClient, pairDevice, sleep, startTestBridge, tempDir, upgradeStatus } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel' } };
const HASH = 'b'.repeat(64);
const asRoot = typeof process.getuid === 'function' && process.getuid() === 0;

/** The socket's close code, or 'still open' (a regression must fail, not hang). */
function closedWithin(c: TestClient, ms = 3000): Promise<number | string> {
  return Promise.race([c.closed, sleep(ms).then(() => 'still open')]);
}

describe('config writes', () => {
  it('a failed write changes nothing in memory', { skip: asRoot }, () => {
    const { dir, cleanup } = tempDir();
    const home = path.join(dir, 'home');
    try {
      const store = ConfigStore.load(path.join(home, 'config.json'));
      store.addDevice({ id: 'dev_a', name: 'A', model: '', platform: 'android', appVersion: '', tokenHash: HASH });
      fs.chmodSync(home, 0o500); // read-only directory: the atomic write cannot create its temp file
      try {
        assert.throws(() => store.removeDevice('dev_a'));
        assert.ok(store.getDevice('dev_a'), 'still listed, so the revoke can be retried');
        assert.throws(() => store.updateSettings({ awayMode: 'on' }));
        assert.equal(store.settings.awayMode, 'auto');
        assert.throws(() => store.addDevice({ id: 'dev_b', name: 'B', model: '', platform: 'android', appVersion: '', tokenHash: HASH }));
        assert.equal(store.getDevice('dev_b'), undefined, 'no ghost device');
      } finally {
        fs.chmodSync(home, 0o700);
      }
      assert.ok(store.removeDevice('dev_a'));
      assert.equal(ConfigStore.load(path.join(home, 'config.json')).getDevice('dev_a'), undefined);
    } finally {
      cleanup();
    }
  });
});

describe('revoking a device', () => {
  it('cuts the device off even when config.json cannot be written, and reports the error', { skip: asRoot }, async () => {
    const t = await startTestBridge();
    try {
      const { token, deviceId } = await pairDevice(t.bridge, 'Stolen phone');
      const c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
      await c.call('hello', HELLO);
      fs.chmodSync(t.home, 0o500);
      try {
        assert.throws(() => t.bridge.revokeDevice(deviceId));
      } finally {
        fs.chmodSync(t.home, 0o700);
      }
      assert.equal(await closedWithin(c), 4001, 'its open connection was closed');
      assert.equal(await upgradeStatus(`ws://127.0.0.1:${t.bridge.port}/ws`, { Authorization: `Bearer ${token}` }), 401, 'and it cannot reconnect');
      assert.ok(t.bridge.devices().some((d) => d.id === deviceId), 'still listed: the revoke can be retried');
      assert.equal(t.bridge.revokeDevice(deviceId), true);
      assert.equal(t.bridge.devices().some((d) => d.id === deviceId), false);
      assert.ok(!fs.readFileSync(t.bridge.paths.configFile, 'utf8').includes(deviceId));
    } finally {
      await t.stop();
    }
  });

  it('a bridge that is already running is not touched by a second start (config is loaded after the control socket)', async () => {
    const t = await startTestBridge();
    try {
      const file = t.bridge.paths.configFile;
      const raw = JSON.parse(fs.readFileSync(file, 'utf8')) as Record<string, unknown>;
      fs.writeFileSync(file, JSON.stringify({ ...raw, unknownField: 1 }, null, 2)); // a load would normalize and rewrite it
      const before = fs.readFileSync(file, 'utf8');
      await assert.rejects(
        Bridge.start({ paths: t.bridge.paths, port: 0, host: '127.0.0.1', insecure: true, mdns: false, adapters: { claude: t.claude, codex: t.codex }, hooks: t.hooks }),
        /already running/,
      );
      assert.equal(fs.readFileSync(file, 'utf8'), before);
    } finally {
      await t.stop();
    }
  });

  it('an offline revoke also reaches a bridge that started meanwhile with the old device list', async () => {
    const t = await startTestBridge();
    try {
      const { token, deviceId } = await pairDevice(t.bridge, 'Lost phone');
      const c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
      await c.call('hello', HELLO);
      // The CLI found no control socket, edited config.json, and a bridge holding the old list runs now.
      assert.equal(await revokeOffline(t.bridge.paths, deviceId, new ControlClient(t.bridge.paths.controlSocket)), true);
      assert.equal(await closedWithin(c), 4001);
      assert.equal(t.bridge.config.getDevice(deviceId), undefined);
      t.bridge.config.flush();
      assert.ok(!fs.readFileSync(t.bridge.paths.configFile, 'utf8').includes(deviceId), 'not written back');
      assert.equal(await revokeOffline(t.bridge.paths, deviceId, new ControlClient(t.bridge.paths.controlSocket)), false);
    } finally {
      await t.stop();
    }
  });
});
