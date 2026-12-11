import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import { afterEach, beforeEach, describe, it } from 'node:test';
import {
  ControlClient,
  ControlRequestError,
  ControlServer,
  DaemonNotRunningError,
  type BridgeStatus,
  type ControlHandlers,
  type DeviceSummary,
} from '../../control.js';
import { BatonError, type MachineInfo } from '../../protocol.js';
import { tempDir } from './helpers.js';

const MACHINE = { id: 'm_x', name: 'Box', hooksInstalled: false } as MachineInfo;

function handlers(): ControlHandlers & { devicesList: DeviceSummary[] } {
  const devicesList: DeviceSummary[] = [
    { id: 'dev_1', name: 'Pixel', model: 'Pixel 10', platform: 'android', appVersion: '1.0', pairedAt: 1, connected: true },
  ];
  return {
    devicesList,
    status: async () => ({ pid: 42, machine: MACHINE }) as unknown as BridgeStatus,
    createPairing: async () => ({
      code: 'ABCD-EFGH',
      expiresAt: 2,
      link: 'baton://pair?v=1',
      hosts: ['h'],
      fingerprint: 'f',
      port: 1,
      machineId: 'm_x',
      name: 'Box',
    }),
    devices: () => devicesList,
    revokeDevice: (id) => {
      const i = devicesList.findIndex((d) => d.id === id);
      if (i < 0) return false;
      devicesList.splice(i, 1);
      return true;
    },
    installHooks: async () => ({ settingsPath: '/s', events: ['PermissionRequest'], machine: { ...MACHINE, hooksInstalled: true } }),
    uninstallHooks: async () => ({ removed: true, machine: MACHINE }),
    renameMachine: (name) => {
      if (name.includes('\n')) throw new BatonError('bad_request', 'The name must not contain control characters or line breaks');
      return { ...MACHINE, name: name.trim() || 'Box' };
    },
  };
}

describe('control socket', () => {
  let dir: string;
  let cleanup: () => void;
  let socketPath: string;
  let server: ControlServer;
  let h: ReturnType<typeof handlers>;

  beforeEach(async () => {
    ({ dir, cleanup } = tempDir());
    socketPath = path.join(dir, 'run', 'control.sock');
    h = handlers();
    server = new ControlServer(socketPath, h);
    await server.start();
  });

  afterEach(async () => {
    await server.close();
    cleanup();
  });

  it('serves status, pairing, devices, revoke and hooks', async () => {
    const c = new ControlClient(socketPath);
    assert.equal(fs.statSync(socketPath).mode & 0o777, 0o600);
    assert.equal(await c.isRunning(), true);
    assert.equal((await c.status()).pid, 42);
    assert.equal((await c.pair()).code, 'ABCD-EFGH');
    assert.deepEqual(
      (await c.devices()).map((d) => d.id),
      ['dev_1'],
    );
    assert.equal(await c.revoke('dev_nope'), false);
    assert.equal(await c.revoke('dev_1'), true);
    assert.equal(h.devicesList.length, 0);
    assert.equal((await c.installHooks()).machine.hooksInstalled, true);
    assert.equal((await c.uninstallHooks()).removed, true);
    assert.equal((await c.renameMachine('  Studio  ')).name, 'Studio');
    assert.equal((await c.renameMachine('')).name, 'Box');
    await assert.rejects(c.renameMachine('two\nlines'), (e: unknown) => {
      assert.ok(e instanceof ControlRequestError);
      assert.equal(e.status, 400);
      assert.equal(e.code, 'bad_request');
      assert.match(e.message, /control characters/);
      return true;
    });
  });

  it('answers 400 to a rename without a name', async () => {
    const res = await new Promise<{ status: number; body: string }>((resolve, reject) => {
      const req = http.request({ socketPath, path: '/machine/rename', method: 'POST', headers: { 'Content-Type': 'application/json' } }, (r) => {
        let body = '';
        r.on('data', (c: Buffer) => (body += c.toString('utf8')));
        r.on('end', () => resolve({ status: r.statusCode ?? 0, body }));
      });
      req.on('error', reject);
      req.end(JSON.stringify({ name: 42 }));
    });
    assert.equal(res.status, 400);
    assert.match(res.body, /bad_request/);
  });

  it('passes expected errors through with their code and message', async () => {
    await server.close();
    server = new ControlServer(socketPath, {
      ...h,
      createPairing: async () => {
        throw new BatonError('conflict', 'The bridge is still starting; try again in a moment.');
      },
      installHooks: async () => {
        throw new Error('disk on fire');
      },
    });
    await server.start();
    const c = new ControlClient(socketPath);
    await assert.rejects(c.pair(), (e: unknown) => {
      assert.ok(e instanceof ControlRequestError);
      assert.equal(e.status, 409);
      assert.equal(e.code, 'conflict');
      assert.match(e.message, /still starting/);
      return true;
    });
    await assert.rejects(c.installHooks(), (e: unknown) => e instanceof ControlRequestError && e.status === 500 && /disk on fire/.test(e.message));
  });

  it('reports a daemon that is not running', async () => {
    const missing = new ControlClient(path.join(dir, 'run', 'missing.sock'));
    await assert.rejects(missing.status(), DaemonNotRunningError);
    assert.equal(await missing.isRunning(), false);

    // A stale socket file (no listener) is "not running" too.
    const tmp = path.join(dir, 'run', 'tmp.sock');
    const stale = path.join(dir, 'run', 'stale.sock');
    const s = net.createServer();
    await new Promise<void>((resolve) => s.listen(tmp, resolve));
    fs.renameSync(tmp, stale);
    await new Promise<void>((resolve) => s.close(() => resolve()));
    await assert.rejects(new ControlClient(stale).pair(), DaemonNotRunningError);
  });

  it('removes its socket on close', async () => {
    await server.close();
    assert.equal(fs.existsSync(socketPath), false);
    server = new ControlServer(socketPath, h);
    await server.start();
  });
});
