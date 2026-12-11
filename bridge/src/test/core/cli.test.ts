import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { awayDescription, fingerprintLines, makeStyle, qr, renderBanner, renderDevices, renderPairing } from '../../banner.js';
import { main } from '../../cli.js';
import type { PairingInfo } from '../../control.js';
import type { MachineInfo } from '../../protocol.js';

const FP = 'ab'.repeat(32);
const plain = makeStyle(false);

const MACHINE: MachineInfo = {
  id: 'm_1',
  name: 'Studio',
  hostname: 'Studio.local',
  os: 'macos',
  arch: 'arm64',
  bridgeVersion: '0.1.0',
  protocol: 1,
  agents: {
    claude: { available: true, version: '2.1.341', models: [], modes: [] },
    codex: { available: false, error: 'codex not found on PATH', models: [], modes: [] },
  },
  away: false,
  hooksInstalled: false,
};

const PAIRING: PairingInfo = {
  code: '7KQ2-M9XD',
  expiresAt: Date.now() + 10 * 60_000,
  link: `baton://pair?v=1&id=m_1&name=Studio&code=7KQ2-M9XD&fp=${FP}&port=22866&hosts=192.168.1.2`,
  hosts: ['192.168.1.2'],
  fingerprint: FP,
  port: 22866,
  machineId: 'm_1',
  name: 'Studio',
};

describe('CLI output', () => {
  it('groups the fingerprint like AB:CD:…', () => {
    const lines = fingerprintLines(FP);
    assert.equal(lines.length, 2);
    assert.equal(lines[0], Array(16).fill('AB').join(':'));
    assert.equal(fingerprintLines(FP, 8).length, 4);
  });

  it('renders the banner without colour codes when styling is off', () => {
    const text = renderBanner(
      {
        machine: MACHINE,
        settings: { awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false },
        port: 22866,
        secure: true,
        fingerprint: FP,
        hosts: ['192.168.1.2', 'Studio.local'],
        devices: 0,
      },
      plain,
    );
    assert.ok(!text.includes('\x1b['));
    assert.match(text, /https:\/\/192\.168\.1\.2:22866/);
    assert.match(text, /https:\/\/Studio\.local:22866/);
    assert.match(text, /Claude Code 2\.1\.341 ✓/);
    assert.match(text, /codex not found on PATH/);
    assert.match(text, /none paired yet/);
    assert.match(text, /baton hooks install/);
  });

  it('renders a scannable QR plus the code and link', () => {
    const text = renderPairing(PAIRING, plain);
    assert.match(text, /7KQ2-M9XD/);
    assert.ok(text.includes(PAIRING.link));
    assert.ok(text.includes('▀') || text.includes('▄'), 'contains half-block QR modules');
    assert.ok(!renderPairing(PAIRING, plain, { qr: false }).includes('▄'));
    assert.ok(qr('hello').split('\n').length > 5);
  });

  it('describes away mode and devices', () => {
    assert.match(awayDescription({ awayMode: 'auto', awayIdleSeconds: 300, codexSharedServer: false }), /5 min/);
    assert.match(awayDescription({ awayMode: 'on', awayIdleSeconds: 120, codexSharedServer: false }), /^on/);
    assert.match(renderDevices([], plain), /baton pair/);
    const list = renderDevices(
      [{ id: 'dev_1', name: 'Pixel', model: 'Pixel 10 Pro', platform: 'android', appVersion: '1.0', pairedAt: 0, connected: true }],
      plain,
    );
    assert.match(list, /Pixel \(Pixel 10 Pro\)\s+dev_1/);
    assert.match(list, /● connected/);
  });

  it('rejects unknown commands and bad flags as usage errors', async () => {
    await assert.rejects(main(['frobnicate']), /Unknown command/);
    await assert.rejects(main(['start', '--port', 'abc']), /Invalid port/);
    await assert.rejects(main(['start', '--bogus']), /bogus/);
  });
});
