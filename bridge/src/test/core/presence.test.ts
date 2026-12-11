import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { PresenceMonitor, evaluateAway } from '../../away.js';
import { parseLoginctl, parseMacIdle, parseMacLock, type PresenceSample } from '../../presence-probe.js';
import type { BridgeSettings } from '../../protocol.js';
import { sleep } from './helpers.js';

function settings(patch: Partial<BridgeSettings> = {}): BridgeSettings {
  return { awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false, ...patch };
}

describe('evaluateAway', () => {
  it('follows the mode and, for auto, idle time and lock state', () => {
    const idle = (s: number, locked = false): PresenceSample => ({ idleSeconds: s, locked });
    assert.equal(evaluateAway(idle(0), settings({ awayMode: 'on' })), true);
    assert.equal(evaluateAway(idle(9999, true), settings({ awayMode: 'off' })), false);
    assert.equal(evaluateAway(idle(119), settings()), false);
    assert.equal(evaluateAway(idle(120), settings()), true);
    assert.equal(evaluateAway(idle(5, true), settings()), true);
    assert.equal(evaluateAway({ idleSeconds: null, locked: null }, settings()), false);
    assert.equal(evaluateAway(null, settings()), false);
  });
});

describe('PresenceMonitor', () => {
  function monitor(initial: BridgeSettings, sample: () => PresenceSample | Promise<PresenceSample>, pollMs = 60_000) {
    let current = initial;
    const changes: boolean[] = [];
    let probes = 0;
    const m = new PresenceMonitor({
      settings: () => current,
      probe: async () => {
        probes++;
        return sample();
      },
      pollMs,
    });
    m.onChange((away) => changes.push(away));
    return {
      m,
      changes,
      probes: () => probes,
      set: (s: BridgeSettings) => {
        current = s;
      },
    };
  }

  it('on/off switch immediately without probing', async () => {
    const t = monitor(settings({ awayMode: 'on' }), () => ({ idleSeconds: 0, locked: false }));
    await t.m.start();
    assert.equal(t.m.isAway(), true);
    t.set(settings({ awayMode: 'off' }));
    await t.m.reconfigure();
    assert.equal(t.m.isAway(), false);
    assert.deepEqual(t.changes, [true, false]);
    assert.equal(t.probes(), 0);
    t.m.stop();
  });

  it('auto uses the idle threshold and lock state, emitting only real changes', async () => {
    let sample: PresenceSample = { idleSeconds: 10, locked: false };
    const t = monitor(settings(), () => sample);
    await t.m.start();
    assert.equal(t.m.isAway(), false);
    sample = { idleSeconds: 200, locked: false };
    await t.m.poll();
    assert.equal(t.m.isAway(), true);
    await t.m.poll();
    sample = { idleSeconds: 1, locked: true };
    await t.m.poll();
    assert.equal(t.m.isAway(), true);
    sample = { idleSeconds: 1, locked: false };
    await t.m.poll();
    assert.equal(t.m.isAway(), false);
    assert.deepEqual(t.changes, [true, false]);
    assert.deepEqual(t.m.snapshot(), { away: false, mode: 'auto', idleSeconds: 1, locked: false });
    t.m.stop();
  });

  it('re-evaluates the last reading when the threshold changes', async () => {
    const t = monitor(settings({ awayIdleSeconds: 600 }), () => ({ idleSeconds: 300, locked: false }));
    await t.m.start();
    assert.equal(t.m.isAway(), false);
    t.set(settings({ awayIdleSeconds: 120 }));
    const pending = t.m.reconfigure();
    assert.equal(t.m.isAway(), true, 'applied synchronously from the last reading');
    await pending;
    t.m.stop();
  });

  it('treats probe failures as present', async () => {
    const t = monitor(settings(), () => {
      throw new Error('ioreg missing');
    });
    await t.m.start();
    assert.equal(t.m.isAway(), false);
    t.m.stop();
  });

  it('polls on an interval while auto and stops when switched off', async () => {
    const t = monitor(settings(), () => ({ idleSeconds: 0, locked: false }), 20);
    await t.m.start();
    await sleep(110);
    const n = t.probes();
    assert.ok(n >= 3, `probed ${n} times`);
    t.set(settings({ awayMode: 'off' }));
    await t.m.reconfigure();
    await sleep(80);
    assert.equal(t.probes(), n);
    t.m.stop();
  });

  it('listeners can unsubscribe and a throwing listener does not break others', async () => {
    const t = monitor(settings({ awayMode: 'off' }), () => ({ idleSeconds: 0, locked: false }));
    const seen: boolean[] = [];
    t.m.onChange(() => {
      throw new Error('boom');
    });
    const off = t.m.onChange((a) => seen.push(a));
    await t.m.start();
    t.set(settings({ awayMode: 'on' }));
    await t.m.reconfigure();
    off();
    t.set(settings({ awayMode: 'off' }));
    await t.m.reconfigure();
    assert.deepEqual(seen, [true]);
    t.m.stop();
  });
});

describe('macOS probe parsing', () => {
  it('reads HIDIdleTime (ns)', () => {
    const out = `+-o IOHIDSystem  <class IOHIDSystem>\n    {\n      "IOClass" = "IOHIDSystem"\n      "HIDIdleTime" = 2957013232333\n    }\n`;
    assert.equal(Math.round(parseMacIdle(out)!), 2957);
    assert.equal(parseMacIdle('nothing here'), null);
  });

  const root = (users: string, locked?: 'Yes' | 'No') =>
    `+-o Root  <class IORegistryEntry>\n    {\n      "IOKitBuildVersion" = "Darwin Kernel \\"IOConsoleLocked\\" = Yes"\n${
      locked ? `      "IOConsoleLocked" = ${locked}\n` : ''
    }      "IOConsoleUsers" = (${users})\n    }\n`;

  it('detects the lock state of this user', () => {
    const me = (extra: string) =>
      `{"kCGSSessionOnConsoleKey"=Yes,"kCGSSessionUserNameKey"="a \\"CGSSessionScreenIsLocked\\"=Yes, name","kCGSSessionUserIDKey"=501${extra}}`;
    assert.equal(parseMacLock(root(me('')), 501), false);
    assert.equal(parseMacLock(root(me(',"CGSSessionScreenIsLocked"=Yes')), 501), true);
    assert.equal(parseMacLock(root(me(''), 'Yes'), 501), true);
    assert.equal(parseMacLock(root(me('').replace('OnConsoleKey"=Yes', 'OnConsoleKey"=No')), 501), true);
    assert.equal(parseMacLock(root(`{"kCGSSessionUserIDKey"=502,"kCGSSessionOnConsoleKey"=Yes}`), 501), true);
    assert.equal(parseMacLock(root(`{"kCGSSessionUserIDKey"=5010}`), 501), true);
    assert.equal(parseMacLock('no registry here', 501), null);
  });
});

describe('Linux probe parsing', () => {
  it('reads loginctl IdleHint / IdleSinceHint / LockedHint', () => {
    const now = 1_700_000_000_000;
    const since = (now - 300_000) * 1000;
    assert.deepEqual(parseLoginctl(`IdleHint=yes\nIdleSinceHint=${since}\nLockedHint=no\n`, now), { idleSeconds: 300, locked: false });
    assert.deepEqual(parseLoginctl('IdleHint=no\nIdleSinceHint=0\nLockedHint=yes\n', now), { idleSeconds: 0, locked: true });
    assert.deepEqual(parseLoginctl('', now), { idleSeconds: null, locked: null });
  });
});
