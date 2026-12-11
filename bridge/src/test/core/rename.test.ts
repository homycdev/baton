import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { main } from '../../cli.js';
import { defaultMachineName, validateMachineName } from '../../config.js';
import { ControlClient } from '../../control.js';
import type { BonjourLike } from '../../mdns.js';
import type { MachineInfo } from '../../protocol.js';
import { TestClient, pairDevice, startTestBridge, tempDir, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };
const RLO = String.fromCharCode(0x202e);

class FakeBonjour implements BonjourLike {
  published: Parameters<BonjourLike['publish']>[0][] = [];
  destroyed = 0;
  publish(opts: Parameters<BonjourLike['publish']>[0]) {
    this.published.push(opts);
    return {};
  }
  unpublishAll(cb?: () => void) {
    cb?.();
  }
  destroy(cb?: () => void) {
    this.destroyed++;
    cb?.();
  }
}

async function captureStdout<T>(fn: () => Promise<T>): Promise<{ result: T; text: string }> {
  const write = process.stdout.write.bind(process.stdout);
  let text = '';
  process.stdout.write = ((chunk: string | Uint8Array) => {
    text += typeof chunk === 'string' ? chunk : Buffer.from(chunk).toString('utf8');
    return true;
  }) as typeof process.stdout.write;
  try {
    return { result: await fn(), text };
  } finally {
    process.stdout.write = write;
  }
}

const machineOf = (e: { data: unknown }) => (e.data as { machine: MachineInfo }).machine;

describe('machine names', () => {
  it('validates new names', () => {
    assert.equal(validateMachineName('  Work   laptop '), 'Work laptop');
    assert.equal(validateMachineName('', 'Studio.local'), 'Studio');
    assert.equal(validateMachineName('   ', 'Studio.local'), 'Studio');
    assert.equal(validateMachineName('🦊'.repeat(64)), '🦊'.repeat(64), '64 characters, not 64 UTF-16 units');
    assert.throws(() => validateMachineName('🦊'.repeat(65)), /too long/);
    assert.throws(() => validateMachineName('two\nlines'), /control characters/);
    assert.throws(() => validateMachineName('tab\there'), /control characters/);
    assert.throws(() => validateMachineName(`${RLO}kcabkool`), /control characters/);
    assert.throws(() => validateMachineName(42), /string/);
    assert.throws(() => validateMachineName(String.fromCharCode(0x200b, 0x200b)), /visible/);
    assert.equal(validateMachineName('Dev 👩‍💻'), 'Dev 👩‍💻', 'emoji sequences are fine');
  });
});

describe('machine.rename', () => {
  let t: TestBridge;
  let c: TestClient;
  const bonjours: FakeBonjour[] = [];

  before(async () => {
    t = await startTestBridge({
      mdns: true,
      mdnsDeps: {
        createBonjour: () => {
          const b = new FakeBonjour();
          bonjours.push(b);
          return b;
        },
        interfaces: () => ({}),
        hostname: 'testhost.local',
      },
    });
    const { token } = await pairDevice(t.bridge);
    c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
    await c.call('hello', HELLO);
  });
  after(async () => {
    c.close();
    await t.stop();
  });

  it('renames the computer for every phone: saved, re-announced over mDNS, broadcast', async () => {
    assert.equal(bonjours.length, 1);
    const res = await c.call<{ machine: MachineInfo }>('machine.rename', { name: '  Work   laptop  ' });
    assert.equal(res.machine.name, 'Work laptop');
    assert.equal(res.machine.id, t.bridge.config.machineId);
    const evt = await c.waitForEvent('machine.updated', (e) => machineOf(e).name === 'Work laptop');
    assert.equal(machineOf(evt).hostname, os.hostname());
    assert.equal(JSON.parse(fs.readFileSync(t.bridge.paths.configFile, 'utf8')).name, 'Work laptop');
    assert.equal((await c.call<{ machine: MachineInfo }>('hello', HELLO)).machine.name, 'Work laptop');
    for (let i = 0; i < 50 && bonjours.length < 2; i++) await new Promise((r) => setTimeout(r, 10));
    assert.equal(bonjours.length, 2, 're-published');
    assert.equal(bonjours[0]!.destroyed, 1, 'the old announcement was withdrawn');
    const p = bonjours[1]!.published[0]!;
    assert.match(p.name, /^Work laptop \([0-9a-f]{4}\)$/);
    assert.equal(p.txt?.name, 'Work laptop');
    assert.equal(p.txt?.id, t.bridge.config.machineId);
  });

  it('"" restores the host name; the same name again changes nothing', async () => {
    const reset = await c.call<{ machine: MachineInfo }>('machine.rename', { name: '' });
    assert.equal(reset.machine.name, defaultMachineName(os.hostname()));
    const count = c.events.filter((e) => e.event === 'machine.updated').length;
    const published = bonjours.length;
    await c.call('machine.rename', { name: reset.machine.name });
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(c.events.filter((e) => e.event === 'machine.updated').length, count);
    assert.equal(bonjours.length, published);
  });

  it('refuses names that are too long, multi-line, disguised or not strings', async () => {
    for (const name of ['x'.repeat(65), 'a\nb', `${RLO}evil`, 7, null]) {
      const res = await c.request('machine.rename', { name });
      assert.equal(!res.ok && res.error.code, 'bad_request', String(name));
    }
    assert.equal(t.bridge.config.name, defaultMachineName(os.hostname()), 'unchanged');
  });

  it('`baton rename` goes through the control socket of the running bridge', async () => {
    const machine = await new ControlClient(t.bridge.paths.controlSocket).renameMachine('Studio');
    assert.equal(machine.name, 'Studio');
    await c.waitForEvent('machine.updated', (e) => machineOf(e).name === 'Studio');
    const prev = process.env.BATON_HOME;
    process.env.BATON_HOME = t.home;
    try {
      const { result, text } = await captureStdout(() => main(['rename', 'Desk', 'Mac']));
      assert.equal(result, 0);
      assert.match(text, /Desk Mac/);
      assert.equal(t.bridge.config.name, 'Desk Mac');
      await c.waitForEvent('machine.updated', (e) => machineOf(e).name === 'Desk Mac');
      const json = await captureStdout(() => main(['rename', '--reset', '--json']));
      assert.deepEqual(JSON.parse(json.text), { name: defaultMachineName(os.hostname()), running: true });
      await assert.rejects(main(['rename']), /Usage/);
      await assert.rejects(main(['rename', '--reset', 'x']), /not both/);
      await assert.rejects(main(['rename', 'a\tb']), /control characters/);
    } finally {
      if (prev === undefined) delete process.env.BATON_HOME;
      else process.env.BATON_HOME = prev;
    }
  });
});

describe('baton rename without a running bridge', () => {
  it('writes the name into config.json for the next start', async () => {
    const { dir, cleanup } = tempDir();
    const prev = process.env.BATON_HOME;
    process.env.BATON_HOME = path.join(dir, 'home');
    try {
      const { result, text } = await captureStdout(() => main(['rename', 'Offline box']));
      assert.equal(result, 0);
      assert.match(text, /when the bridge runs again/);
      const cfg = JSON.parse(fs.readFileSync(path.join(dir, 'home', 'config.json'), 'utf8'));
      assert.equal(cfg.name, 'Offline box');
      const t = await startTestBridge({ home: path.join(dir, 'home') });
      try {
        assert.equal(t.bridge.machineInfo().name, 'Offline box');
      } finally {
        await t.stop();
      }
    } finally {
      if (prev === undefined) delete process.env.BATON_HOME;
      else process.env.BATON_HOME = prev;
      cleanup();
    }
  });
});
