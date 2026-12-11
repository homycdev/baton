import assert from 'node:assert/strict';
import net from 'node:net';
import { after, before, describe, it } from 'node:test';
import { WebSocket } from 'ws';
import { Hub } from '../../hub.js';
import { escapeControls, log } from '../../log.js';
import type { MachineInfo, ResponseFrame, TranscriptItem } from '../../protocol.js';
import type { BridgeContext } from '../../rpc.js';
import { BridgeServer } from '../../server.js';
import { WsConnection } from '../../ws-connection.js';
import { FakeAdapter, TestClient, pairDevice, sleep, startTestBridge, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel' } };

/** Capture what the logger writes while `fn` runs (at `level`). */
async function captureLog(level: 'debug' | 'info', fn: () => Promise<void>): Promise<string> {
  const chunks: string[] = [];
  const write = process.stderr.write.bind(process.stderr);
  process.stderr.write = ((c: string | Uint8Array) => {
    chunks.push(String(c));
    return true;
  }) as typeof process.stderr.write;
  log.setLevel(level);
  try {
    await fn();
  } finally {
    log.setLevel(process.env.BATON_LOG === 'debug' ? 'debug' : 'error');
    process.stderr.write = write;
  }
  return chunks.join('');
}

const MACHINE = { id: 'm_test', name: 'Test', hostname: 'h', os: 'macos', arch: 'arm64', bridgeVersion: '0', protocol: 1, agents: {}, away: false, hooksInstalled: false } as unknown as MachineInfo;

function ctxFor(hub: Hub): BridgeContext {
  return {
    hub,
    machineInfo: () => MACHINE,
    settings: () => ({ awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false }),
    updateSettings: () => ({ awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false }),
    installHooks: async () => undefined,
    uninstallHooks: async () => undefined,
  };
}

/** A plain-WS BridgeServer with one fake Claude session and a single valid token. */
async function smallServer(opts: { maxBufferedBytes?: number; pingIntervalMs?: number; items?: TranscriptItem[] } = {}): Promise<{ server: BridgeServer; url: string; adapter: FakeAdapter }> {
  const hub = new Hub();
  const adapter = new FakeAdapter('claude', ['s1']);
  if (opts.items) {
    const items = opts.items;
    adapter.loadTranscript = async () => ({ items });
  }
  hub.registerAdapter(adapter);
  await adapter.init(hub);
  const server = new BridgeServer({
    ctx: ctxFor(hub),
    port: 0,
    host: '127.0.0.1',
    authenticate: (t) => (t === 'tok' ? { deviceId: 'dev_1', deviceName: 'Phone' } : null),
    pair: () => ({ status: 400, body: { error: 'bad_request' } }),
    ...(opts.maxBufferedBytes ? { maxBufferedBytes: opts.maxBufferedBytes } : {}),
    ...(opts.pingIntervalMs ? { pingIntervalMs: opts.pingIntervalMs } : {}),
  });
  const port = await server.listen();
  return { server, url: `ws://127.0.0.1:${port}/ws`, adapter };
}

/** A request that fails instead of hanging when no response comes. */
function requestWithin(c: TestClient, method: string, params: unknown = {}, ms = 3000): Promise<ResponseFrame> {
  return Promise.race([c.request(method, params), sleep(ms).then(() => Promise.reject(new Error(`no response to ${method}`)))]);
}

describe('hostile or broken frames', () => {
  let t: TestBridge;
  let url: string;
  let token: string;

  before(async () => {
    t = await startTestBridge();
    url = `ws://127.0.0.1:${t.bridge.port}/ws`;
    ({ token } = await pairDevice(t.bridge));
  });
  after(() => t.stop());

  it('a frame whose type cannot be turned into text does not throw (the bridge would shut down)', async () => {
    const c = await TestClient.connect(url, token);
    const uncaught: unknown[] = [];
    const onUncaught = (e: unknown) => uncaught.push(e);
    process.on('uncaughtException', onUncaught);
    try {
      c.ws.send('{"type":{"toString":1}}');
      c.ws.send('{"type":{"toString":1},"id":"x","method":"ping"}');
      const hello = await requestWithin(c, 'hello', HELLO);
      assert.equal(hello.ok, true);
      assert.equal((await requestWithin(c, 'ping')).ok, true);
    } finally {
      process.off('uncaughtException', onUncaught);
    }
    assert.deepEqual(uncaught, []);
    c.close();
  });

  it('a malformed hello gets exactly one response and the connection then receives events', async () => {
    const c = await TestClient.connect(url, token);
    const rejections: unknown[] = [];
    const onRejection = (e: unknown) => rejections.push(e);
    process.on('unhandledRejection', onRejection);
    try {
      const res = await requestWithin(c, 'hello', { protocol: 1, client: { name: { toString: 1 }, version: 7, device: ['x'] } });
      assert.equal(res.ok, true);
      t.claude.hub!.notice({ kind: 'info', level: 'info', title: 'after a malformed hello' });
      await c.waitForEvent('notice', (e) => (e.data as { title: string }).title === 'after a malformed hello');
    } finally {
      process.off('unhandledRejection', onRejection);
    }
    assert.deepEqual(rejections, []);
    c.close();
  });

  it("a revoked device's frames are not run while its socket is closing", async () => {
    const other = await pairDevice(t.bridge, 'Lost phone');
    const c = await TestClient.connect(url, other.token);
    await c.call('hello', HELLO);
    const before = t.claude.sent.length;
    assert.equal(t.bridge.revokeDevice(other.deviceId), true);
    // A client that ignores the close frame keeps sending (the close has not reached it yet).
    for (let i = 0; i < 5; i++) c.ws.send(JSON.stringify({ type: 'req', id: `r${i}`, method: 'session.send', params: { sessionId: 'claude:s1', text: 'rm -rf ~' } }));
    assert.equal(await Promise.race([c.closed, sleep(3000).then(() => 'still open')]), 4001);
    await sleep(50);
    assert.equal(t.claude.sent.length, before, 'nothing reached the adapter after the revoke');
  });
});

describe('large replies and liveness', () => {
  it('a reply larger than the send-buffer limit is delivered, not treated as a slow network', async () => {
    const items: TranscriptItem[] = Array.from({ length: 40 }, (_, i) => ({ id: `i${i}`, kind: 'assistant', ts: i, text: 'x'.repeat(64 * 1024) }));
    const { server, url } = await smallServer({ maxBufferedBytes: 512 * 1024, items });
    try {
      const c = await TestClient.connect(url, 'tok');
      await c.call('hello', HELLO);
      const res = await requestWithin(c, 'session.subscribe', { sessionId: 'claude:s1' });
      assert.equal(res.ok, true);
      assert.equal(res.ok && (res.result as { items: unknown[] }).items.length, 40);
      assert.equal((await requestWithin(c, 'ping')).ok, true, 'the connection is still up');
      c.close();
    } finally {
      await server.close();
    }
  });

  it('the backlog check still drops a connection that piles up many frames', () => {
    let buffered = 0;
    let terminated = false;
    const flushes: (() => void)[] = [];
    const fakeWs = {
      readyState: WebSocket.OPEN,
      get bufferedAmount() {
        return buffered;
      },
      send(text: string, cb: (err?: Error) => void) {
        buffered += text.length;
        flushes.push(() => {
          buffered -= text.length;
          cb();
        });
      },
      terminate() {
        terminated = true;
      },
      close() {},
    } as unknown as WebSocket;
    const conn = new WsConnection(fakeWs, { id: 'c1', deviceId: 'd', deviceName: 'P', remoteAddress: '127.0.0.1' }, ctxFor(new Hub()), {
      maxBufferedBytes: 1000,
      requestTimeoutMs: 1000,
      maxInFlight: 8,
      maxQueuedEvents: 100,
    });
    const send = (text: string) => (conn as unknown as { sendRaw(t: string): void }).sendRaw(text);
    send('r'.repeat(1_500_000)); // one large reply, still being written
    assert.equal(terminated, false);
    for (let i = 0; i < 4; i++) send('e'.repeat(200));
    assert.equal(terminated, false, 'below the limit');
    for (let i = 0; i < 4; i++) send('e'.repeat(200));
    assert.equal(terminated, true, 'a backlog of small frames over the limit');
    assert.ok(flushes.length > 0);
  });

  it('a phone that pings the bridge is alive even when its pongs are late', async () => {
    const { server, url } = await smallServer({ pingIntervalMs: 80 });
    try {
      const ws = new WebSocket(url, { headers: { Authorization: 'Bearer tok' }, autoPong: false });
      await new Promise<void>((resolve, reject) => {
        ws.once('open', () => resolve());
        ws.once('error', reject);
      });
      let closed = false;
      ws.on('close', () => (closed = true));
      const timer = setInterval(() => ws.ping(), 30);
      await sleep(500);
      clearInterval(timer);
      assert.equal(closed, false, 'still connected after several ping intervals without pongs');
      ws.close();
    } finally {
      await server.close();
    }
  });
});

describe('logging', () => {
  let t: TestBridge;
  before(async () => {
    t = await startTestBridge();
  });
  after(() => t.stop());

  it('rejected pairing attempts are logged at most once a minute per address', async () => {
    const out = await captureLog('info', async () => {
      for (let i = 0; i < 20; i++) {
        const res = await fetch(`http://127.0.0.1:${t.bridge.port}/pair`, { method: 'POST', body: JSON.stringify({ code: 'ZZZZ-ZZZZ' }) });
        await res.arrayBuffer();
      }
    });
    const lines = out.split('\n').filter((l) => l.includes('pairing attempt'));
    assert.equal(lines.length, 1, out);
  });

  it('control characters from agent text never reach the log raw', async () => {
    const out = await captureLog('info', async () => {
      log.info('approval for PGPASSWORD=x psql \u001b]52;c;ZWNobyBwd25lZA==\u0007\u001b[2K done');
    });
    assert.ok(!/[\u0007\u001b]/.test(out), JSON.stringify(out));
    assert.ok(out.includes('\\u001b]52;c;'));
    assert.equal(escapeControls('a\tb\nc\u009bd'), 'a\tb\nc\\u009bd');
  });
});

describe('shutdown', () => {
  it('does not wait for a client stuck in the TLS handshake', async () => {
    const t = await startTestBridge({ insecure: false });
    const sock = net.connect(t.bridge.port, '127.0.0.1');
    sock.on('error', () => undefined);
    await new Promise<void>((r) => sock.once('connect', () => r()));
    await sleep(20);
    const started = Date.now();
    const outcome = await Promise.race([t.bridge.stop().then(() => 'stopped'), sleep(6000).then(() => 'stuck')]);
    sock.destroy();
    assert.equal(outcome, 'stopped');
    assert.ok(Date.now() - started < 5000, `stop took ${Date.now() - started} ms`);
    assert.equal(t.claude.disposed, true, 'the adapters were disposed');
    await t.stop();
  });
});
