/** Codex missing or broken: available:false with a clear error, no crash loop, actions refused cleanly. */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { describe, it } from 'node:test';
import { CodexAdapter } from '../../adapters/codex/index.js';
import { Hub } from '../../hub.js';
import { FakeLockProbe, FakePresence, tempDir, tick } from './helpers.js';

function adapterFor(dir: string, binary: string, pathValue: string): CodexAdapter {
  return new CodexAdapter({
    presence: new FakePresence(),
    codexHome: path.join(dir, 'home'),
    codexBinary: binary || undefined,
    batonHome: path.join(dir, 'b'),
    pathOverride: pathValue,
    lockProbe: new FakeLockProbe(),
    reconnectDelaysMs: [20, 20, 20],
    startDelayMs: 0,
    initWaitMs: 5000,
    watchFs: false,
    pollIntervalMs: 60_000,
  });
}

describe('codex adapter: unavailable', () => {
  it('codex not found → available:false with a clear error, refuses work', async () => {
    const { dir, cleanup } = tempDir('bcu-');
    const hub = new Hub();
    // An explicit path that does not exist (a PATH search would also look in the usual install
    // directories and could find a real codex on this machine).
    const adapter = adapterFor(dir, path.join(dir, 'missing', 'codex'), path.join(dir, 'empty-bin'));
    hub.registerAdapter(adapter);
    try {
      await adapter.init(hub);
      await adapter.setSharedServer(false);
      const info = adapter.info();
      assert.equal(info.available, false);
      assert.match(info.error ?? '', /Codex CLI not found/);
      assert.deepEqual(await adapter.projects(), []);
      await assert.rejects(adapter.start({ cwd: dir, prompt: 'hi' }), (e: unknown) => (e as { code?: string }).code === 'agent_unavailable');
    } finally {
      await adapter.dispose();
      cleanup();
    }
  });

  it('a binary that cannot run → available:false with its error; a crashing app-server does not spin', async () => {
    const { dir, cleanup } = tempDir('bcu-');
    // --version fails.
    const broken = path.join(dir, 'codex-broken');
    fs.writeFileSync(broken, '#!/bin/sh\necho "boom" >&2\nexit 3\n', { mode: 0o755 });
    const hub = new Hub();
    const a1 = adapterFor(dir, broken, '/usr/bin:/bin');
    hub.registerAdapter(a1);
    try {
      await a1.init(hub);
      await a1.setSharedServer(false);
      assert.equal(a1.info().available, false);
      assert.ok(a1.info().error);
    } finally {
      await a1.dispose();
    }

    // --version works, but app-server exits at once: bounded retries, then backoff (no busy loop).
    const crashy = path.join(dir, 'codex-crashy');
    const counter = path.join(dir, 'spawns');
    fs.writeFileSync(crashy, `#!/bin/sh\nif [ "$1" = "--version" ]; then echo "codex-cli 0.146.0"; exit 0; fi\necho x >> '${counter}'\necho "fatal: cannot start" >&2\nexit 1\n`, { mode: 0o755 });
    const hub2 = new Hub();
    const a2 = adapterFor(dir, crashy, '/usr/bin:/bin');
    hub2.registerAdapter(a2);
    try {
      await a2.init(hub2);
      await a2.setSharedServer(false);
      await tick(1500);
      const spawns = fs.existsSync(counter) ? fs.readFileSync(counter, 'utf8').split('\n').filter(Boolean).length : 0;
      assert.ok(spawns >= 1, 'tried to start');
      assert.ok(spawns <= 15, `bounded restarts (${spawns})`);
      const info = a2.info();
      assert.equal(info.available, false);
      assert.match(info.error ?? '', /cannot start|exited|closed/i);
    } finally {
      await a2.dispose();
      cleanup();
    }
  });
});
