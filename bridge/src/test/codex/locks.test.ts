/** Writer-lock detection: parsers, the system probe on real flocks, and the coalescing monitor. */
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { LockMonitor, SystemLockProbe, parseLsof, parseProcLocks, threadIdFromLockName, type LockProbe, type LockSnapshot } from '../../adapters/codex/locks.js';
import { T1, T2, tempDir } from './helpers.js';

describe('codex writer locks: parsing', () => {
  it('thread ids from lock file names', () => {
    assert.equal(threadIdFromLockName(`${T1}.lock`), T1);
    assert.equal(threadIdFromLockName('.coordination.lock'), undefined);
    assert.equal(threadIdFromLockName(`${T1}.lock.tmp`), undefined);
    assert.equal(threadIdFromLockName('x.lock'), undefined);
  });

  it('lsof -F pcn output', () => {
    const out = ['p101', 'ccodex', `n/home/u/.codex/thread-writer-locks/${T1}.lock`, `n/home/u/.codex/thread-writer-locks/${T2}.lock`, 'p202', 'cnode', `n/home/u/.codex/thread-writer-locks/${T1}.lock`, ''].join('\n');
    const m = parseLsof(out);
    assert.deepEqual(m.get(`/home/u/.codex/thread-writer-locks/${T1}.lock`), [
      { pid: 101, command: 'codex' },
      { pid: 202, command: 'node' },
    ]);
    assert.deepEqual(m.get(`/home/u/.codex/thread-writer-locks/${T2}.lock`), [{ pid: 101, command: 'codex' }]);
    assert.equal(parseLsof('').size, 0);
  });

  it('/proc/locks output (FLOCK holders by inode, waiters ignored)', () => {
    const out = [
      '1: FLOCK  ADVISORY  WRITE 1234 fd:01:131074 0 EOF',
      '1: -> FLOCK  ADVISORY  WRITE 999 fd:01:131074 0 EOF',
      '2: POSIX  ADVISORY  READ 77 00:2e:5555 0 EOF',
      'garbage line',
    ].join('\n');
    const m = parseProcLocks(out);
    assert.deepEqual(m.get(131074), [1234]);
    assert.deepEqual(m.get(5555), [77]);
    assert.equal(m.size, 2);
  });
});

describe('codex writer locks: system probe', () => {
  let dir = '';
  let cleanup = () => undefined as void;
  before(() => {
    ({ dir, cleanup } = tempDir('bcl-'));
  });
  after(() => cleanup());

  it('no lock directory → nothing held (reliable)', async () => {
    const snap = await new SystemLockProbe().probe(path.join(dir, 'missing'));
    assert.equal(snap.holders.size, 0);
    assert.equal(snap.reliable, true);
  });

  it('stale lock files are not held; a live flock holder is found', async (t) => {
    const lockDir = path.join(dir, 'thread-writer-locks');
    fs.mkdirSync(lockDir, { recursive: true });
    fs.writeFileSync(path.join(lockDir, `${T1}.lock`), '');
    fs.writeFileSync(path.join(lockDir, `${T2}.lock`), '');
    fs.writeFileSync(path.join(lockDir, '.coordination.lock'), '');
    const probe = new SystemLockProbe();
    const stale = await probe.probe(lockDir);
    assert.deepEqual([...stale.files].sort(), [T1, T2].sort());
    if (!stale.reliable) {
      t.skip('no lsof or /proc/locks on this machine');
      return;
    }
    assert.equal(stale.holders.size, 0);

    // A child that holds T2's lock open (lsof reports open files; flock holders keep it open).
    const holder = heldOpen(path.join(lockDir, `${T2}.lock`));
    if (!holder) {
      t.skip('no way to hold a file open here');
      return;
    }
    try {
      let snap = await probe.probe(lockDir);
      for (let i = 0; i < 50 && !snap.holders.has(T2); i++) {
        await new Promise((r) => setTimeout(r, 100));
        snap = await probe.probe(lockDir);
      }
      assert.equal(snap.holders.has(T1), false);
      assert.ok(snap.holders.get(T2)?.some((h) => h.pid === holder.pid));
    } finally {
      holder.kill('SIGKILL');
    }
  });
});

/** Start a process that keeps `file` open (and flock'ed where flock(1) exists). */
function heldOpen(file: string): ReturnType<typeof spawn> | undefined {
  const hasFlock = spawnSync('sh', ['-c', 'command -v flock'], { encoding: 'utf8' }).status === 0;
  const script = hasFlock ? 'exec flock -x "$0" sleep 30' : 'exec sleep 30 3<"$0"';
  try {
    const child = spawn('sh', ['-c', script, file], { stdio: 'ignore' });
    child.on('error', () => undefined);
    return child.pid ? child : undefined;
  } catch {
    return undefined;
  }
}

describe('codex writer locks: monitor', () => {
  class CountingProbe implements LockProbe {
    calls = 0;
    held = new Map<string, { pid: number }[]>();
    async probe(): Promise<LockSnapshot> {
      this.calls++;
      await new Promise((r) => setTimeout(r, 20));
      return { holders: new Map(this.held), files: new Set(this.held.keys()), reliable: true, at: Date.now() };
    }
  }

  it('coalesces concurrent probes and caches within the interval', async () => {
    const probe = new CountingProbe();
    const mon = new LockMonitor(probe, '/x', 200);
    const [a, b, c] = await Promise.all([mon.get(), mon.get(), mon.get()]);
    assert.equal(probe.calls, 1);
    assert.equal(a, b);
    assert.equal(b, c);
    await mon.get();
    assert.equal(probe.calls, 1, 'cached');
    mon.dispose();
  });

  it('force probes again (after a short gap) and sees new holders', async () => {
    const probe = new CountingProbe();
    const mon = new LockMonitor(probe, '/x', 200);
    await mon.get();
    probe.held.set(T1, [{ pid: 9 }]);
    const snap = await mon.get(true);
    assert.equal(probe.calls, 2);
    assert.ok(snap.holders.has(T1));
    // A forced request during a probe that started earlier gets a fresh probe after it.
    const p1 = mon.get(true);
    await new Promise((r) => setTimeout(r, 60));
    probe.held.clear();
    const p2 = mon.get(true);
    const [s1, s2] = await Promise.all([p1, p2]);
    assert.ok(s1.holders.has(T1) || s1.holders.size === 0);
    assert.equal(s2.holders.size, 0);
    mon.dispose();
  });

  it('a failing probe keeps the last snapshot', async () => {
    let fail = false;
    const probe: LockProbe = {
      probe: async () => {
        if (fail) throw new Error('boom');
        return { holders: new Map([[T1, [{ pid: 1 }]]]), files: new Set([T1]), reliable: true, at: Date.now() };
      },
    };
    const mon = new LockMonitor(probe, '/x', 10);
    await mon.get();
    fail = true;
    await new Promise((r) => setTimeout(r, 20));
    const snap = await mon.get(true);
    assert.ok(snap.holders.has(T1));
    mon.dispose();
  });
});
