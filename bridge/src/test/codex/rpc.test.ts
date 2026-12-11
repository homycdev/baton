/** RpcConnection over an in-memory transport. */
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { ERR_OVERLOADED, RpcClosedError, RpcConnection, RpcError, RpcTimeoutError, type Transport } from '../../adapters/codex/rpc.js';

class MemTransport implements Transport {
  sent: Record<string, unknown>[] = [];
  closed = false;
  onMessage: ((text: string) => void) | null = null;
  onClose: ((reason: string) => void) | null = null;
  send(text: string): void {
    if (this.closed) throw new Error('closed');
    this.sent.push(JSON.parse(text) as Record<string, unknown>);
  }
  close(reason = 'closed'): void {
    if (this.closed) return;
    this.closed = true;
    this.onClose?.(reason);
  }
  deliver(msg: unknown): void {
    this.onMessage?.(typeof msg === 'string' ? msg : JSON.stringify(msg));
  }
  drop(reason: string): void {
    this.closed = true;
    this.onClose?.(reason);
  }
}

function setup(opts: ConstructorParameters<typeof RpcConnection>[2] = {}) {
  const t = new MemTransport();
  const notes: [string, unknown][] = [];
  const reqs: [unknown, string, unknown][] = [];
  const closes: string[] = [];
  const conn = new RpcConnection(
    t,
    {
      onNotification: (m, p) => notes.push([m, p]),
      onRequest: (id, m, p) => reqs.push([id, m, p]),
      onClose: (r) => closes.push(r),
    },
    opts,
  );
  return { t, conn, notes, reqs, closes };
}

describe('codex RpcConnection', () => {
  it('sends requests without a jsonrpc member and matches out-of-order responses', async () => {
    const { t, conn } = setup();
    const a = conn.request('a/one', { x: 1 });
    const b = conn.request('b/two');
    assert.deepEqual(t.sent[0], { id: 1, method: 'a/one', params: { x: 1 } });
    assert.deepEqual(t.sent[1], { id: 2, method: 'b/two' });
    t.deliver({ id: 2, result: 'second' });
    t.deliver({ id: 1, result: { ok: true } });
    assert.deepEqual(await a, { ok: true });
    assert.equal(await b, 'second');
    assert.equal(conn.pendingCount, 0);
  });

  it('error responses reject with RpcError', async () => {
    const { t, conn } = setup();
    const p = conn.request('x');
    t.deliver({ id: 1, error: { code: -32600, message: 'Not initialized' } });
    await assert.rejects(p, (e: unknown) => e instanceof RpcError && e.code === -32600 && e.message === 'Not initialized' && e.method === 'x');
  });

  it('routes notifications and server requests; answers go back by id', () => {
    const { t, conn, notes, reqs } = setup();
    t.deliver({ method: 'turn/started', params: { threadId: 'a' } });
    t.deliver({ id: 0, method: 'item/commandExecution/requestApproval', params: { itemId: 'c' } });
    assert.deepEqual(notes, [['turn/started', { threadId: 'a' }]]);
    assert.deepEqual(reqs, [[0, 'item/commandExecution/requestApproval', { itemId: 'c' }]]);
    conn.respond(0, { decision: 'accept' });
    conn.respondError(5, -32601, 'nope');
    conn.notify('initialized');
    assert.deepEqual(t.sent, [{ id: 0, result: { decision: 'accept' } }, { id: 5, error: { code: -32601, message: 'nope' } }, { method: 'initialized' }]);
  });

  it('ignores junk lines and unknown response ids', () => {
    const { t, notes } = setup();
    t.deliver('not json');
    t.deliver('[1,2]');
    t.deliver({ id: 99, result: 1 });
    t.deliver({ foo: 'bar' });
    assert.equal(notes.length, 0);
  });

  it('times out requests', async () => {
    const { conn } = setup({ timeoutMs: 30 });
    await assert.rejects(conn.request('slow'), RpcTimeoutError);
    assert.equal(conn.pendingCount, 0);
  });

  it('retries -32001 overload with backoff, then gives up', async () => {
    const { t, conn } = setup({ overloadRetryDelaysMs: [5, 5] });
    const p = conn.request('busy');
    t.deliver({ id: 1, error: { code: ERR_OVERLOADED, message: 'Server overloaded' } });
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(t.sent.length, 2);
    t.deliver({ id: 2, result: 'ok' });
    assert.equal(await p, 'ok');

    const q = conn.request('busy2');
    for (let i = 0; i < 3; i++) {
      await new Promise((r) => setTimeout(r, 15));
      const last = t.sent.at(-1) as { id: number };
      t.deliver({ id: last.id, error: { code: ERR_OVERLOADED, message: 'Server overloaded' } });
    }
    await assert.rejects(q, (e: unknown) => e instanceof RpcError && e.code === ERR_OVERLOADED);

    const r = conn.request('busy3', undefined, { retryOverload: false });
    t.deliver({ id: (t.sent.at(-1) as { id: number }).id, error: { code: ERR_OVERLOADED, message: 'Server overloaded' } });
    await assert.rejects(r, RpcError);
  });

  it('rejects pending and new requests when the transport closes; onClose fires once', async () => {
    const { t, conn, closes } = setup();
    const p = conn.request('pending');
    t.drop('process exited (code 1)');
    await assert.rejects(p, (e: unknown) => e instanceof RpcClosedError && /process exited/.test(e.message));
    await assert.rejects(conn.request('late'), RpcClosedError);
    assert.equal(conn.closed, true);
    conn.close();
    assert.deepEqual(closes, ['process exited (code 1)']);
    assert.equal(conn.respond(1, {}), false);
  });
});
