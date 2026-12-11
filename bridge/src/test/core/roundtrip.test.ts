import assert from 'node:assert/strict';
import fs from 'node:fs';
import { after, before, describe, it } from 'node:test';
import { WebSocket } from 'ws';
import { Bridge } from '../../bridge.js';
import type { ApprovalOutcome } from '../../hub.js';
import type { Approval, EventFrame, HelloResult, Session, TranscriptItem } from '../../protocol.js';
import { FakeAdapter, TestClient, makeItem, makeSession, pairDevice, sleep, startTestBridge, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };

describe('full round trip', () => {
  let t: TestBridge;
  let url: string;
  let token: string;

  before(async () => {
    t = await startTestBridge();
    url = `ws://127.0.0.1:${t.bridge.port}/ws`;
    ({ token } = await pairDevice(t.bridge));
  });
  after(() => t.stop());

  it('requires hello first', async () => {
    const c = await TestClient.connect(url, token);
    const early = await c.request('sessions.list');
    assert.equal(early.ok, false);
    assert.equal(!early.ok && early.error.code, 'bad_request');
    const unknown = await c.request('hello.nope');
    assert.equal(!unknown.ok && unknown.error.code, 'bad_request');
    c.close();
  });

  it('hello → sessions.list → subscribe → live items → approval round trip', async () => {
    const c = await TestClient.connect(url, token);
    const hello = await c.call<HelloResult>('hello', HELLO);
    assert.equal(hello.protocol, 1);
    assert.equal(hello.machine.id, t.bridge.config.machineId);
    assert.equal(hello.machine.agents.claude.available, true);
    assert.equal(hello.machine.agents.claude.version, '9.9.9-test');
    assert.equal(hello.settings.awayMode, 'auto');
    assert.deepEqual(
      hello.sessions.map((s) => s.id),
      ['claude:s1'],
    );

    const list = await c.call<{ sessions: Session[] }>('sessions.list');
    assert.equal(list.sessions[0]!.id, 'claude:s1');

    const sub = await c.call<{ session: Session; items: TranscriptItem[]; cursor?: string }>('session.subscribe', {
      sessionId: 'claude:s1',
      limit: 50,
    });
    assert.equal(sub.session.id, 'claude:s1');
    assert.deepEqual(
      sub.items.map((i) => i.id),
      ['s1-u1', 's1-a1'],
    );
    assert.equal(sub.cursor, 'older');
    assert.ok(t.claude.watched.has('s1'));

    const hist = await c.call<{ items: TranscriptItem[] }>('session.history', { sessionId: 'claude:s1', cursor: 'older' });
    assert.equal(hist.items[0]!.id, 's1-u0');

    // Live transcript events reach the subscriber.
    const hub = t.claude.hub!;
    hub.addItem('claude:s1', makeItem('s1-a2', 'Working on it'));
    hub.appendDelta('claude:s1', 's1-a2', 'text', '…');
    const added = await c.waitForEvent('item.added');
    assert.deepEqual((added.data as { item: TranscriptItem }).item.id, 's1-a2');
    const delta = await c.waitForEvent('item.delta');
    assert.equal((delta.data as { text: string }).text, '…');

    // The adapter asks for an approval; the phone allows it; the adapter's promise resolves.
    const { outcome } = hub.requestApproval({
      sessionId: 'claude:s1',
      kind: 'command',
      title: 'Run command',
      summary: 'npm test',
      risk: 'medium',
      decisions: ['allow', 'deny'],
      source: 'managed',
    });
    const requested = await c.waitForEvent('approval.requested');
    const approval = (requested.data as { approval: Approval }).approval;
    assert.equal(approval.summary, 'npm test');
    const waiting = await c.waitForEvent(
      'session.updated',
      (e) => (e.data as { session: Session }).session.status === 'waiting',
    );
    assert.equal((waiting.data as { session: Session }).session.pendingApprovals, 1);

    const bad = await c.request('approval.respond', { approvalId: approval.id, decision: 'allowAlways' });
    assert.equal(!bad.ok && bad.error.code, 'bad_request');
    await c.call('approval.respond', { approvalId: approval.id, decision: 'allow', message: 'go' });
    const result: ApprovalOutcome = await outcome;
    assert.equal(result.decision, 'allow');
    assert.equal(result.message, 'go');
    const resolved = await c.waitForEvent('approval.resolved');
    assert.deepEqual(resolved.data, { approvalId: approval.id, sessionId: 'claude:s1', decision: 'allow', resolvedBy: 'phone' });
    const again = await c.request('approval.respond', { approvalId: approval.id, decision: 'allow' });
    assert.equal(!again.ok && again.error.code, 'not_found');

    // Sending goes to the adapter with the native id.
    await c.call('session.send', { sessionId: 'claude:s1', text: 'thanks' });
    assert.deepEqual(t.claude.sent.at(-1), { nativeId: 's1', text: 'thanks' });

    // seq increases by exactly 1 per event on this connection.
    const seqs = c.events.map((e: EventFrame) => e.seq);
    assert.deepEqual(
      seqs,
      seqs.map((_, i) => i + 1),
    );

    // Disconnecting unsubscribes (the adapter stops tailing).
    c.close();
    await c.closed;
    for (let i = 0; i < 50 && t.claude.watched.has('s1'); i++) await sleep(10);
    assert.ok(!t.claude.watched.has('s1'));
  });

  it('item events go only to subscribers; session events go to everyone', async () => {
    const a = await TestClient.connect(url, token);
    const b = await TestClient.connect(url, token);
    await a.call('hello', HELLO);
    await b.call('hello', HELLO);
    await a.call('session.subscribe', { sessionId: 'claude:s1' });
    const hub = t.claude.hub!;
    hub.upsertSession(makeSession('claude', 's2', { title: 'Second' }));
    hub.addItem('claude:s1', makeItem('only-a', 'x'));
    await a.waitForEvent('item.added', (e) => (e.data as { item: TranscriptItem }).item.id === 'only-a');
    await b.waitForEvent('session.updated', (e) => (e.data as { session: Session }).session.id === 'claude:s2');
    await a.waitForEvent('session.updated', (e) => (e.data as { session: Session }).session.id === 'claude:s2');
    assert.ok(!b.events.some((e) => e.event === 'item.added'));
    hub.removeSession('claude:s2');
    await b.waitForEvent('session.removed');
    a.close();
    b.close();
  });

  it('error mapping: BatonError codes pass through, other errors become internal', async () => {
    const c = await TestClient.connect(url, token);
    await c.call('hello', HELLO);
    const notFound = await c.request('session.send', { sessionId: 'claude:nope', text: 'x' });
    assert.equal(!notFound.ok && notFound.error.code, 'not_found');
    const unknownSession = await c.request('session.subscribe', { sessionId: 'weird' });
    assert.equal(!unknownSession.ok && unknownSession.error.code, 'not_found');
    const missingParam = await c.request('session.send', { sessionId: 'claude:s1' });
    assert.equal(!missingParam.ok && missingParam.error.code, 'bad_request');
    const badParams = await c.request('sessions.list', 'not an object');
    assert.equal(!badParams.ok && badParams.error.code, 'bad_request');
    const orig = t.claude.send;
    t.claude.send = async () => {
      throw new TypeError('kaboom');
    };
    const internal = await c.request('session.send', { sessionId: 'claude:s1', text: 'x' });
    t.claude.send = orig;
    assert.equal(!internal.ok && internal.error.code, 'internal');
    assert.match(!internal.ok ? internal.error.message : '', /kaboom/);
    c.close();
  });

  it('settings.update persists and broadcasts settings + machine (away)', async () => {
    const c = await TestClient.connect(url, token);
    await c.call('hello', HELLO);
    const res = await c.call<{ settings: { awayMode: string } }>('settings.update', { awayMode: 'on' });
    assert.equal(res.settings.awayMode, 'on');
    await c.waitForEvent('settings.updated');
    const machine = await c.waitForEvent('machine.updated', (e) => (e.data as { machine: { away: boolean } }).machine.away);
    assert.equal((machine.data as { machine: { away: boolean } }).machine.away, true);
    assert.equal(t.bridge.presence.isAway(), true);
    const onDisk = JSON.parse(fs.readFileSync(t.bridge.paths.configFile, 'utf8'));
    assert.equal(onDisk.settings.awayMode, 'on');

    await c.call('settings.update', { codexSharedServer: true });
    for (let i = 0; i < 50 && t.codex.sharedServer.at(-1) !== true; i++) await sleep(10);
    assert.deepEqual(t.codex.sharedServer, [false, true]);

    await c.call('settings.update', { awayMode: 'auto', codexSharedServer: false });
    const bad = await c.request('settings.update', { awayMode: 'sometimes' });
    assert.equal(!bad.ok && bad.error.code, 'bad_request');
    c.close();
  });

  it('hooks.install / hooks.uninstall go through the bridge and update the machine', async () => {
    const c = await TestClient.connect(url, token);
    await c.call('hello', HELLO);
    const res = await c.call<{ machine: { hooksInstalled: boolean } }>('hooks.install');
    assert.equal(res.machine.hooksInstalled, true);
    assert.equal(t.hooks.installs, 1);
    assert.equal(t.hooks.lastOpts?.scriptPath, t.bridge.paths.hookScript);
    assert.equal(t.hooks.lastOpts?.socketPath, t.bridge.paths.hookSocket);
    await c.waitForEvent('machine.updated', (e) => (e.data as { machine: { hooksInstalled: boolean } }).machine.hooksInstalled);
    const un = await c.call<{ machine: { hooksInstalled: boolean } }>('hooks.uninstall');
    assert.equal(un.machine.hooksInstalled, false);
    c.close();
  });

  it('events raised while hello is answered arrive right after its response', async () => {
    const ws = new WebSocket(url, { headers: { Authorization: `Bearer ${token}` } });
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve());
      ws.once('error', reject);
    });
    const frames: { type: string; seq?: number; event?: string }[] = [];
    ws.on('message', (d) => frames.push(JSON.parse(String(d))));
    // Raise an event while the bridge builds the hello snapshot (after the connection was attached
    // to the hub, before the response is written).
    const info = t.claude.info.bind(t.claude);
    let raised = false;
    t.claude.info = () => {
      if (!raised) {
        raised = true;
        t.claude.hub!.notice({ kind: 'info', level: 'info', title: 'during hello' });
      }
      return info();
    };
    try {
      ws.send(JSON.stringify({ type: 'req', id: 'h1', method: 'hello', params: HELLO }));
      for (let i = 0; i < 100 && !frames.some((f) => f.event === 'notice'); i++) await sleep(10);
    } finally {
      t.claude.info = info;
    }
    assert.ok(raised);
    const resIndex = frames.findIndex((f) => f.type === 'res');
    const noticeIndex = frames.findIndex((f) => f.event === 'notice');
    assert.ok(resIndex >= 0 && noticeIndex > resIndex, JSON.stringify(frames.map((f) => f.type + ':' + (f.event ?? ''))));
    ws.close();
  });

  it('unknown frames are ignored and bad JSON never crashes the bridge', async () => {
    const c = await TestClient.connect(url, token);
    c.ws.send('{not json');
    c.ws.send(JSON.stringify({ type: 'evt', event: 'x' }));
    c.ws.send(JSON.stringify(['array']));
    const hello = await c.call<HelloResult>('hello', HELLO);
    assert.equal(hello.protocol, 1);
    c.close();
  });

  it('records lastSeenAt and lists connected devices', async () => {
    const c = await TestClient.connect(url, token);
    await c.call('hello', HELLO);
    const devices = t.bridge.devices();
    const me = devices.find((d) => d.connected);
    assert.ok(me, 'one device is connected');
    assert.ok((me.lastSeenAt ?? 0) > Date.now() - 60_000);
    c.close();
  });
});

describe('bridge lifecycle', () => {
  it('stop() closes phone connections, disposes adapters and removes sockets', async () => {
    const t = await startTestBridge();
    const { token } = await pairDevice(t.bridge);
    const c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
    await c.call('hello', HELLO);
    const pending = t.claude.hub!.requestApproval({
      sessionId: 'claude:s1',
      kind: 'tool',
      title: 'Use WebFetch',
      summary: 'example.com',
      risk: 'low',
      decisions: ['allow', 'deny'],
      source: 'hook',
    });
    const { paths } = t.bridge;
    assert.ok(fs.existsSync(paths.hookSocket));
    assert.ok(fs.existsSync(paths.controlSocket));
    await t.bridge.stop();
    assert.equal((await pending.outcome).decision, 'cancelled');
    assert.equal(await c.closed, 1001);
    assert.equal(t.claude.disposed, true);
    assert.equal(t.codex.disposed, true);
    assert.equal(fs.existsSync(paths.hookSocket), false);
    assert.equal(fs.existsSync(paths.controlSocket), false);
    await t.stop();
  });

  it('refuses to start a second bridge on the same home', async () => {
    const t = await startTestBridge();
    const disposedBefore = t.claude.disposed;
    await assert.rejects(
      Bridge.start({
        paths: t.bridge.paths,
        port: 0,
        host: '127.0.0.1',
        insecure: true,
        mdns: false,
        adapters: { claude: t.claude, codex: t.codex },
        hooks: t.hooks,
        presenceProbe: async () => ({ idleSeconds: 0, locked: false }),
      }),
      /already running/,
    );
    assert.equal(t.claude.disposed, disposedBefore, 'a failed start leaves adapters it never started alone');
    // The first bridge still works.
    const res = await fetch(`http://127.0.0.1:${t.bridge.port}/`);
    assert.equal(res.status, 200);
    await t.stop();
  });

  it('builds a pairing link the Android parser accepts', async () => {
    const t = await startTestBridge();
    const p = await t.bridge.createPairing();
    const u = new URL(p.link);
    assert.equal(u.protocol, 'baton:');
    assert.equal(u.host, 'pair');
    assert.equal(u.searchParams.get('id'), t.bridge.config.machineId);
    assert.equal(u.searchParams.get('code'), p.code);
    assert.match(u.searchParams.get('fp') ?? '', /^[0-9a-f]{64}$/);
    assert.equal(u.searchParams.get('fp'), t.bridge.fingerprint);
    assert.equal(u.searchParams.get('port'), String(t.bridge.port));
    assert.equal(u.searchParams.get('tls'), '0');
    // Bound to loopback only: that is the only usable address.
    assert.equal(u.searchParams.get('hosts'), '127.0.0.1');
    await t.stop();

    const wide = await startTestBridge({ host: '0.0.0.0', insecure: false });
    const link = new URL((await wide.bridge.createPairing()).link);
    assert.deepEqual(link.searchParams.get('hosts')?.split(','), ['192.168.1.50', 'testhost.local']);
    assert.equal(link.searchParams.get('tls'), null);
    await wide.stop();
  });

  it('keeps running when an adapter fails to initialize', async () => {
    const broken = new FakeAdapter('claude');
    broken.init = async () => {
      throw new Error('claude exploded');
    };
    const t = await startTestBridge({ claude: broken });
    const info = t.bridge.machineInfo();
    assert.equal(info.agents.claude.available, false);
    assert.match(info.agents.claude.error ?? '', /claude exploded/);
    assert.equal(info.agents.codex.available, true);
    await t.stop();
  });
});
