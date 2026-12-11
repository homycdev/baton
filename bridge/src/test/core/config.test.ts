import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { afterEach, beforeEach, describe, it } from 'node:test';
import { ConfigError, ConfigStore, defaultMachineName, normalizeConfig, readConfigFile } from '../../config.js';
import { batonPaths, resolveBatonHome } from '../../paths.js';
import { tempDir } from './helpers.js';

const HASH = 'a'.repeat(64);

function mode(p: string): number {
  return fs.statSync(p).mode & 0o777;
}

describe('config', () => {
  let dir: string;
  let cleanup: () => void;
  let file: string;

  beforeEach(() => {
    ({ dir, cleanup } = tempDir());
    file = path.join(dir, 'home', 'config.json');
  });
  afterEach(() => cleanup());

  it('creates a private home directory and a 0600 config with defaults', () => {
    const store = ConfigStore.load(file, { hostname: 'Studio.local' });
    assert.equal(mode(path.dirname(file)), 0o700);
    assert.equal(mode(file), 0o600);
    assert.match(store.machineId, /^m_[0-9a-f]{16}$/);
    assert.equal(store.name, 'Studio');
    assert.equal(store.port, 22866);
    assert.deepEqual(store.settings, { awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false });
    const onDisk = JSON.parse(fs.readFileSync(file, 'utf8'));
    assert.equal(onDisk.machineId, store.machineId);
    assert.deepEqual(onDisk.devices, []);
  });

  it('keeps the machine id across loads and leaves no temp files behind', () => {
    const a = ConfigStore.load(file);
    a.setName('Work laptop');
    const b = ConfigStore.load(file);
    assert.equal(b.machineId, a.machineId);
    assert.equal(b.name, 'Work laptop');
    assert.deepEqual(fs.readdirSync(path.dirname(file)), ['config.json']);
  });

  it('refuses to overwrite a config that is not valid JSON', () => {
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, '{"machineId": "m_1234abcd",');
    assert.throws(() => ConfigStore.load(file), ConfigError);
    assert.equal(fs.readFileSync(file, 'utf8'), '{"machineId": "m_1234abcd",');
    assert.throws(() => readConfigFile(file), ConfigError);
  });

  it('normalizes invalid fields and drops broken devices', () => {
    const cfg = normalizeConfig(
      {
        machineId: 'nope',
        name: '  ',
        port: 99999,
        settings: { awayMode: 'sometimes', awayIdleSeconds: 3, codexSharedServer: 'yes' },
        devices: [
          { id: 'dev_1', name: 'P', tokenHash: HASH, pairedAt: 5 },
          { id: 'dev_1', name: 'dup', tokenHash: HASH },
          { id: 'dev_2', tokenHash: 'not-a-hash' },
          { id: '../evil', tokenHash: HASH },
          'garbage',
        ],
      },
      'host.local',
    );
    assert.match(cfg.machineId, /^m_/);
    assert.equal(cfg.name, 'host');
    assert.equal(cfg.port, 22866);
    assert.deepEqual(cfg.settings, { awayMode: 'auto', awayIdleSeconds: 30, codexSharedServer: false });
    assert.deepEqual(
      cfg.devices.map((d) => d.id),
      ['dev_1'],
    );
    assert.equal(cfg.devices[0]!.pairedAt, 5);
  });

  it('tightens loosened permissions on load', () => {
    ConfigStore.load(file);
    fs.chmodSync(file, 0o644);
    fs.chmodSync(path.dirname(file), 0o755);
    ConfigStore.load(file);
    assert.equal(mode(file), 0o600);
    assert.equal(mode(path.dirname(file)), 0o700);
  });

  it('validates and persists settings', () => {
    const store = ConfigStore.load(file);
    const s = store.updateSettings({ awayMode: 'on', awayIdleSeconds: 10_000_000 });
    assert.equal(s.awayMode, 'on');
    assert.equal(s.awayIdleSeconds, 86_400);
    store.updateSettings({ codexSharedServer: true, awayMode: undefined });
    const reloaded = ConfigStore.load(file);
    assert.deepEqual(reloaded.settings, { awayMode: 'on', awayIdleSeconds: 86_400, codexSharedServer: true });
  });

  it('adds, touches and removes devices', () => {
    const store = ConfigStore.load(file);
    store.addDevice({ id: 'dev_abc', name: 'Pixel', model: 'Pixel 10', platform: 'android', appVersion: '1.0', tokenHash: HASH });
    assert.throws(() => store.addDevice({ id: 'dev_abc', name: 'x', model: '', platform: '', appVersion: '', tokenHash: HASH }));
    store.touchDevice('dev_abc', 1234);
    store.flush();
    assert.equal(readConfigFile(file)?.devices[0]?.lastSeenAt, 1234);
    assert.equal(store.removeDevice('dev_abc')?.name, 'Pixel');
    assert.equal(store.removeDevice('dev_abc'), undefined);
    assert.equal(readConfigFile(file)?.devices.length, 0);
  });

  it('rejects invalid ports and sanitizes names', () => {
    const store = ConfigStore.load(file);
    assert.throws(() => store.setPort(0), ConfigError);
    store.setPort(3000);
    assert.equal(ConfigStore.load(file).port, 3000);
    assert.equal(store.setName('My\u0000 Mac\n\n'), 'My Mac');
    assert.equal(defaultMachineName('box.local'), 'box');
  });
});

describe('paths', () => {
  it('honours BATON_HOME and lays out files under it', () => {
    assert.equal(resolveBatonHome({ BATON_HOME: '/tmp/bt-home' }), '/tmp/bt-home');
    assert.ok(resolveBatonHome({}).endsWith(`${path.sep}.baton`));
    const p = batonPaths('/x');
    assert.equal(p.configFile, '/x/config.json');
    assert.equal(p.hookSocket, '/x/run/hook.sock');
    assert.equal(p.controlSocket, '/x/run/control.sock');
    assert.equal(p.certFile, '/x/tls/cert.pem');
    assert.equal(p.keyFile, '/x/tls/key.pem');
    assert.equal(p.hookScript, '/x/bin/baton-hook');
  });
});
