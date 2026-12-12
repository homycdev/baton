/**
 * Shared mode ("Codex terminal control"): Baton runs `codex app-server --listen unix://` on the
 * default control socket (here: the fake, in a throwaway CODEX_HOME), attaches to threads loaded
 * there, and on disable stops the server only when it started it and nothing else uses it.
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { describe, it } from 'node:test';
import { FakePresence, T1, T2, startHarness, threadFixture, tick, waitFor, type Harness } from './helpers.js';

// The fake's CODEX_HOME lives under os.tmpdir(); a Unix socket path must fit in sun_path.
const SOCKET_MAX = process.platform === 'darwin' ? 103 : 107;
const socketTooLong = Buffer.byteLength(path.join(os.tmpdir(), 'bc-XXXXXX', 'app-server-control', 'app-server-control.sock')) > SOCKET_MAX;
const needsSocket = socketTooLong ? 'TMPDIR is too long for the shared control socket (set a shorter TMPDIR to run)' : false;

function alive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

function socketOf(h: Harness): string {
  return path.join(h.env.codexHome, 'app-server-control', 'app-server-control.sock');
}

function pidFileOf(h: Harness): string {
  return path.join(h.env.batonHome, 'run', 'codex-app-server.pid');
}

async function killLeftover(pid: number | undefined): Promise<void> {
  if (!pid || !alive(pid)) return;
  process.kill(pid, 'SIGTERM');
  for (let i = 0; i < 100 && alive(pid); i++) await tick(20);
}

describe('codex adapter: shared mode', () => {
  it('private mode never binds the default control socket', async () => {
    const h = await startHarness({ threads: [threadFixture(T1)] });
    try {
      await h.env.control.waitProcess(1, 'stdio');
      await waitFor(() => !!h.hub.getSession(`codex:${T1}`), 8000, 'discovery');
      assert.equal(fs.existsSync(socketOf(h)), false);
      assert.equal(h.env.control.processes.some((p) => p.mode === 'shared'), false);
    } finally {
      await h.dispose();
    }
  });

  it('attaches to terminal threads, routes new work there, and leaves a used server running on disable', { skip: needsSocket }, async () => {
    const seed = { threads: [threadFixture(T1), threadFixture(T2, { source: 'cli', cwd: '/work/project-b' })], loaded: [T1] };
    const h = await startHarness(seed, {}, true);
    let sharedPid: number | undefined;
    try {
      const shared = await h.env.control.waitProcess(1, 'shared', 10_000);
      sharedPid = shared.pid;
      assert.ok(Buffer.byteLength(socketOf(h)) <= 103, 'test CODEX_HOME is short enough');
      await waitFor(() => fs.existsSync(socketOf(h)), 5000, 'socket');
      const rec = JSON.parse(fs.readFileSync(pidFileOf(h), 'utf8')) as Record<string, unknown>;
      assert.equal(rec.pid, shared.pid);
      assert.equal(rec.socketPath, socketOf(h));
      const init = await shared.waitCall('initialize');
      assert.equal(((init.params as Record<string, unknown>).clientInfo as Record<string, unknown>).name, 'baton_bridge');

      // The thread loaded in the shared server (a terminal session) becomes managed.
      await waitFor(() => h.hub.getSession(`codex:${T1}`)?.control === 'managed', 8000, 'T1 managed');
      const resume = await shared.waitCall('thread/resume');
      assert.equal((resume.params as Record<string, unknown>).threadId, T1);
      const s1 = h.hub.getSession(`codex:${T1}`);
      assert.equal(s1?.capabilities.send, true);
      assert.match(s1?.resumeCommand ?? '', /codex resume/, 'shared sessions can be reopened in a terminal');
      assert.equal(h.hub.getSession(`codex:${T2}`)?.control, 'history');

      // A terminal opens another thread later: picked up by the loaded-thread poll.
      shared.load(T2);
      await waitFor(() => h.hub.getSession(`codex:${T2}`)?.control === 'managed', 5000, 'T2 managed');

      // New Baton sessions start on the shared server.
      const s = await h.adapter.start({ cwd: '/work/new', prompt: 'hello' });
      await shared.waitCall('thread/start');
      assert.equal(s.origin, 'baton');
      await shared.waitCall('turn/start');
      shared.notify('turn/completed', { threadId: s.nativeId, turn: { id: 'turn-1', items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 2, durationMs: 1 } });
      await waitFor(() => h.hub.getSession(s.id)?.status === 'idle', 5000, 'idle');

      // Disable: terminal threads are still loaded → the server keeps running.
      await h.adapter.setSharedServer(false);
      await waitFor(() => h.hub.getSession(`codex:${T1}`)?.control !== 'managed', 5000, 'T1 released');
      assert.equal(alive(shared.pid), true, 'a server terminals still use is left running');
      assert.equal(fs.existsSync(socketOf(h)), true);
      // Back to a private stdio server.
      await h.env.control.waitProcess(1, 'stdio', 10_000);
      await waitFor(() => h.adapter.info().available, 5000, 'available');
    } finally {
      await killLeftover(sharedPid);
      await h.dispose();
    }
  });

  it('stops the server it started when only Baton used it, and moves Baton sessions back to private', { skip: needsSocket }, async () => {
    const h = await startHarness({ threads: [] }, {}, true);
    let sharedPid: number | undefined;
    try {
      const shared = await h.env.control.waitProcess(1, 'shared', 10_000);
      sharedPid = shared.pid;
      await shared.waitCall('initialize');
      await waitFor(() => h.adapter.info().available, 8000, 'available');
      const s = await h.adapter.start({ cwd: '/work/solo', prompt: 'only baton' });
      await shared.waitCall('thread/start');
      await shared.waitCall('turn/start');
      // Finish the turn so the server is idle.
      shared.notify('turn/completed', { threadId: s.nativeId, turn: { id: 'turn-1', items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 2, durationMs: 1 } });
      await waitFor(() => h.hub.getSession(s.id)?.status === 'idle', 5000, 'idle');

      const stdioBefore = h.env.control.processes.filter((p) => p.mode === 'stdio').length;
      await h.adapter.setSharedServer(false);
      await waitFor(() => !alive(shared.pid), 10_000, 'shared server stopped');
      assert.equal(fs.existsSync(socketOf(h)), false, 'socket removed');
      assert.equal(fs.existsSync(pidFileOf(h)), false, 'pidfile removed');
      const priv = await h.env.control.waitProcess(stdioBefore + 1, 'stdio', 10_000);
      const resume = await priv.waitCall('thread/resume', 1, 10_000);
      assert.equal((resume.params as Record<string, unknown>).threadId, s.nativeId);
      await waitFor(() => h.hub.getSession(s.id)?.control === 'managed', 5000, 'managed on private');
    } finally {
      await h.dispose();
      await killLeftover(sharedPid);
    }
  });

  it('stops a server that only starts draining on the first SIGTERM (codex does)', { skip: needsSocket }, async () => {
    const h = await startHarness({ threads: [], drainOnSigterm: true }, {}, true);
    let sharedPid: number | undefined;
    try {
      const shared = await h.env.control.waitProcess(1, 'shared', 10_000);
      sharedPid = shared.pid;
      await shared.waitCall('initialize');
      await waitFor(() => h.adapter.info().available, 8000, 'available');
      const started = Date.now();
      await h.adapter.setSharedServer(false);
      await waitFor(() => !alive(shared.pid), 6000, 'shared server stopped');
      assert.ok(Date.now() - started < 5000, 'within the bridge shutdown budget');
      assert.equal(fs.existsSync(pidFileOf(h)), false, 'pidfile removed');
    } finally {
      await h.dispose();
      await killLeftover(sharedPid);
    }
  });

  it('lets a running turn finish when the bridge stops: one SIGTERM, no escalation', { skip: needsSocket }, async () => {
    const h = await startHarness({ threads: [], drainOnSigterm: true }, {}, true);
    let sharedPid: number | undefined;
    try {
      const shared = await h.env.control.waitProcess(1, 'shared', 10_000);
      sharedPid = shared.pid;
      await shared.waitCall('initialize');
      await waitFor(() => h.adapter.info().available, 8000, 'available');
      const s = await h.adapter.start({ cwd: '/work/solo', prompt: 'a long turn' });
      await shared.waitCall('turn/start');
      await waitFor(() => h.hub.getSession(s.id)?.status === 'running', 5000, 'running');
      // The bridge stops while the turn is still running.
      const started = Date.now();
      await h.adapter.dispose();
      assert.ok(Date.now() - started < 1400, 'no wait for a second signal');
      await tick(100);
      assert.ok(alive(shared.pid), 'draining: codex finishes the turn, then exits by itself');
      assert.equal(fs.existsSync(pidFileOf(h)), true, 'pidfile kept so a bridge started meanwhile can adopt it');
    } finally {
      await h.dispose();
      await killLeftover(sharedPid);
    }
  });

  it('re-attaches to a running shared server after a bridge restart (pidfile adoption)', { skip: needsSocket }, async () => {
    const h = await startHarness({ threads: [threadFixture(T1)] }, {}, true);
    let sharedPid: number | undefined;
    try {
      const shared = await h.env.control.waitProcess(1, 'shared', 10_000);
      sharedPid = shared.pid;
      await shared.waitCall('initialize');
      // Keep a terminal thread loaded so dispose leaves the server running.
      shared.load(T1);
      await tick(50);
      await h.adapter.dispose();
      assert.equal(alive(shared.pid), true);

      // A new adapter instance (same homes) attaches instead of spawning a second server.
      const { CodexAdapter } = await import('../../adapters/codex/index.js');
      const { Hub } = await import('../../hub.js');
      const hub = new Hub();
      const adapter = new CodexAdapter({
        presence: new FakePresence(),
        codexHome: h.env.codexHome,
        codexBinary: h.env.binary,
        batonHome: h.env.batonHome,
        pathOverride: process.env.PATH ?? '/usr/bin:/bin',
        childEnv: { FAKE_CODEX_SEED: h.env.seedFile, FAKE_CODEX_CONTROL: h.env.control.socketPath },
        lockProbe: h.probe,
        reconnectDelaysMs: [50, 100, 200],
        pollIntervalMs: 60_000,
        loadedPollMs: 100,
        startDelayMs: 0,
        initWaitMs: 10_000,
        watchFs: false,
        sharedStartTimeoutMs: 8000,
      });
      hub.registerAdapter(adapter);
      try {
        await adapter.init(hub);
        await adapter.setSharedServer(true);
        await waitFor(() => shared.calls('initialize').length >= 2, 8000, 'second initialize on the same server');
        assert.equal(h.env.control.processes.filter((p) => p.mode === 'shared').length, 1, 'no second listener');
        await waitFor(() => hub.getSession(`codex:${T1}`)?.control === 'managed', 8000, 'T1 managed after restart');
      } finally {
        await adapter.dispose();
      }
    } finally {
      await killLeftover(sharedPid);
      await h.env.cleanup();
    }
  });
});
