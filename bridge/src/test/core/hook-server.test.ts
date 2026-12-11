import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import { afterEach, beforeEach, describe, it } from 'node:test';
import { HookServer, type HookHandler } from '../../hook-server.js';
import { SocketInUseError } from '../../unix-socket.js';
import { sleep, tempDir } from './helpers.js';

interface Reply {
  status: number;
  body: string;
  contentType?: string;
}

function post(socketPath: string, event: string, body: string, headers: Record<string, string> = {}): Promise<Reply> {
  return new Promise((resolve, reject) => {
    const req = http.request(
      { socketPath, path: `/hooks/${event}`, method: 'POST', headers: { 'Content-Type': 'application/json', ...headers } },
      (res) => {
        let data = '';
        res.setEncoding('utf8');
        res.on('data', (c: string) => (data += c));
        res.on('end', () => resolve({ status: res.statusCode ?? 0, body: data, contentType: res.headers['content-type'] }));
      },
    );
    req.on('error', reject);
    req.end(body);
  });
}

class Handler implements HookHandler {
  calls: { event: string; payload: unknown; managedHint?: string; signal: AbortSignal }[] = [];
  impl: (event: string, payload: unknown, signal: AbortSignal) => Promise<unknown> = async () => null;
  handleHook(event: string, payload: unknown, opts: { managedHint?: string; signal: AbortSignal }): Promise<unknown> {
    this.calls.push({ event, payload, managedHint: opts.managedHint, signal: opts.signal });
    return this.impl(event, payload, opts.signal);
  }
}

describe('hook server', () => {
  let dir: string;
  let cleanup: () => void;
  let socketPath: string;
  let handler: Handler;
  let server: HookServer;

  beforeEach(async () => {
    ({ dir, cleanup } = tempDir());
    socketPath = path.join(dir, 'run', 'hook.sock');
    handler = new Handler();
    server = new HookServer({ socketPath, handler, maxBodyBytes: 4096 });
    await server.start();
  });

  afterEach(async () => {
    await server.close();
    cleanup();
  });

  it('listens on a 0600 socket inside a 0700 directory', () => {
    assert.ok(fs.lstatSync(socketPath).isSocket());
    assert.equal(fs.statSync(socketPath).mode & 0o777, 0o600);
    assert.equal(fs.statSync(path.dirname(socketPath)).mode & 0o777, 0o700);
  });

  it('PermissionRequest returns the adapter decision as JSON', async () => {
    const decision = { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow' } } };
    handler.impl = async () => decision;
    const r = await post(socketPath, 'PermissionRequest', JSON.stringify({ session_id: 's1', tool_name: 'Bash' }), {
      'X-Baton-Managed': 'abc',
    });
    assert.equal(r.status, 200);
    assert.match(r.contentType ?? '', /application\/json/);
    assert.deepEqual(JSON.parse(r.body), decision);
    assert.deepEqual(handler.calls[0]!.payload, { session_id: 's1', tool_name: 'Bash' });
    assert.equal(handler.calls[0]!.managedHint, 'abc');
  });

  it('PermissionRequest answers 200 with an empty body for "no decision" and on failure', async () => {
    handler.impl = async () => null;
    let r = await post(socketPath, 'PermissionRequest', '{}', { 'X-Baton-Managed': '' });
    assert.deepEqual([r.status, r.body], [200, '']);
    assert.equal(handler.calls[0]!.managedHint, undefined);
    handler.impl = async () => {
      throw new Error('adapter exploded');
    };
    r = await post(socketPath, 'PermissionRequest', '{}');
    assert.deepEqual([r.status, r.body], [200, '']);
    r = await post(socketPath, 'PermissionRequest', '{not json');
    assert.deepEqual([r.status, r.body], [200, '']);
    handler.impl = async () => 'a string is not a decision';
    r = await post(socketPath, 'PermissionRequest', '{}');
    assert.deepEqual([r.status, r.body], [200, '']);
  });

  it('observer events get 204 at once and are handled afterwards', async () => {
    let release!: () => void;
    const handled = new Promise<void>((resolve) => (release = resolve));
    handler.impl = async (event) => {
      if (event === 'Stop') release();
      return new Promise(() => undefined); // never settles: must not delay the reply
    };
    const r = await post(socketPath, 'Stop', JSON.stringify({ session_id: 's1' }));
    assert.deepEqual([r.status, r.body], [204, '']);
    await handled;
    assert.equal(handler.calls[0]!.event, 'Stop');
    assert.equal(handler.calls[0]!.signal.aborted, false);
    const bad = await post(socketPath, 'Notification', 'not json');
    assert.equal(bad.status, 204);
  });

  it('aborts the signal when the hook process disconnects', async () => {
    let seenSignal: AbortSignal | undefined;
    const aborted = new Promise<void>((resolve) => {
      handler.impl = (_e, _p, signal) => {
        seenSignal = signal;
        return new Promise((done) =>
          signal.addEventListener('abort', () => {
            resolve();
            done(null);
          }),
        );
      };
    });
    const req = http.request({ socketPath, path: '/hooks/PermissionRequest', method: 'POST' });
    req.on('error', () => undefined);
    req.end('{"session_id":"s1"}');
    while (!seenSignal) await sleep(5);
    assert.equal(server.heldCount(), 1);
    req.destroy();
    await aborted;
    assert.equal(seenSignal.aborted, true);
    await sleep(10);
    assert.equal(server.heldCount(), 0);
  });

  it('rejects other paths, methods and oversized bodies', async () => {
    const get = await new Promise<number>((resolve, reject) => {
      http.get({ socketPath, path: '/hooks/Stop' }, (res) => {
        res.resume();
        resolve(res.statusCode ?? 0);
      }).on('error', reject);
    });
    assert.equal(get, 404);
    assert.equal((await post(socketPath, '..%2Fetc', '{}')).status, 404);
    assert.equal((await post(socketPath, '%E0%A4%A', '{}')).status, 404);
    const big = await post(socketPath, 'PermissionRequest', JSON.stringify({ x: 'y'.repeat(10_000) }));
    assert.equal(big.status, 413);
    assert.equal(handler.calls.length, 0);
  });

  it('answers held requests with "no decision" on close', async () => {
    handler.impl = () => new Promise(() => undefined);
    const pending = post(socketPath, 'PermissionRequest', '{}');
    while (server.heldCount() === 0) await sleep(5);
    await server.close();
    const r = await pending;
    assert.deepEqual([r.status, r.body], [200, '']);
    server = new HookServer({ socketPath, handler });
    await server.start();
  });

  it('refuses to start while another bridge owns the socket', async () => {
    const second = new HookServer({ socketPath, handler });
    await assert.rejects(second.start(), SocketInUseError);
    // The live socket was left alone.
    const r = await post(socketPath, 'Stop', '{}');
    assert.equal(r.status, 204);
  });

  it('replaces a stale socket left by a crashed bridge', async () => {
    const stalePath = path.join(dir, 'run', 'stale.sock');
    // A socket file with nobody listening: bind elsewhere, move it into place, close the server.
    const tmpPath = path.join(dir, 'run', 'tmp.sock');
    const s = net.createServer();
    await new Promise<void>((resolve) => s.listen(tmpPath, resolve));
    fs.renameSync(tmpPath, stalePath);
    await new Promise<void>((resolve) => s.close(() => resolve()));
    assert.ok(fs.lstatSync(stalePath).isSocket());
    const fresh = new HookServer({ socketPath: stalePath, handler });
    await fresh.start();
    const r = await post(stalePath, 'Stop', '{}');
    assert.equal(r.status, 204);
    await fresh.close();
    assert.equal(fs.existsSync(stalePath), false);
  });
});
