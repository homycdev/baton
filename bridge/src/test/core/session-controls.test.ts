import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { Session } from '../../protocol.js';
import { FakeAdapter, TestClient, makeSession, pairDevice, startTestBridge, tempDir, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };

describe('effort and Ultracode', () => {
  let t: TestBridge;
  let c: TestClient;
  let cwd: string;
  let cleanupCwd: () => void;
  const calls: string[] = [];

  before(async () => {
    t = await startTestBridge({ codex: new FakeAdapter('codex', ['t1']) });
    ({ dir: cwd, cleanup: cleanupCwd } = tempDir());
    const { token } = await pairDevice(t.bridge);
    c = await TestClient.connect(`ws://127.0.0.1:${t.bridge.port}/ws`, token);
    await c.call('hello', HELLO);
    const hub = t.claude.hub!;
    const caps = makeSession('claude', 'x').capabilities;
    hub.upsertSession(makeSession('claude', 'ctl', { capabilities: { ...caps, setEffort: true, ultracode: true } }));
    hub.upsertSession(makeSession('claude', 'watching', { control: 'observed', capabilities: { ...caps, setEffort: false, ultracode: false } }));
  });
  after(async () => {
    c.close();
    await t.stop();
    cleanupCwd();
  });

  const code = async (method: string, params: unknown): Promise<string | true> => {
    const res = await c.request(method, params);
    return res.ok ? true : res.error.code;
  };

  it('session.setEffort goes to the adapter with the native id, validated against AgentInfo.efforts', async () => {
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 'high' }), 'unsupported', 'the adapter has no setEffort');
    t.claude.setEffort = async (nativeId, effort) => {
      calls.push(`effort ${nativeId} ${effort}`);
    };
    t.claude.infoPatch = { efforts: ['low', 'medium', 'high', 'xhigh'], defaultEffort: 'medium' };
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 'high' }), true);
    assert.deepEqual(calls, ['effort ctl high']);
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 'ludicrous' }), 'bad_request');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 'x'.repeat(65) }), 'bad_request');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl' }), 'bad_request');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 3 }), 'bad_request');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:watching', effort: 'high' }), 'not_controllable');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:s1', effort: 'high' }), 'not_controllable', 'capability absent = false');
    assert.equal(await code('session.setEffort', { sessionId: 'claude:nope', effort: 'high' }), 'not_found');
    assert.equal(calls.length, 1, 'nothing else reached the adapter');
    // An agent that does not list efforts leaves the value to its adapter.
    t.claude.infoPatch = {};
    assert.equal(await code('session.setEffort', { sessionId: 'claude:ctl', effort: 'custom' }), true);
    assert.deepEqual(calls.at(-1), 'effort ctl custom');
  });

  it('session.setUltracode needs a boolean, the adapter method and the capability', async () => {
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:ctl', enabled: true }), 'unsupported');
    t.claude.setUltracode = async (nativeId, enabled) => {
      calls.push(`ultracode ${nativeId} ${enabled}`);
    };
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:ctl', enabled: true }), true);
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:ctl', enabled: false }), true);
    assert.deepEqual(calls.slice(-2), ['ultracode ctl true', 'ultracode ctl false']);
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:ctl' }), 'bad_request');
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:ctl', enabled: 'on' }), 'bad_request');
    assert.equal(await code('session.setUltracode', { sessionId: 'claude:watching', enabled: true }), 'not_controllable');
    assert.equal(await code('session.setUltracode', { sessionId: 'codex:t1', enabled: true }), 'unsupported', 'Codex has no setUltracode here');
  });

  it('session.start passes effort and ultracode on, and refuses what the agent cannot do', async () => {
    t.claude.infoPatch = { efforts: ['low', 'medium', 'high'] };
    const refused = await code('session.start', { agent: 'claude', cwd, prompt: 'Plan it', ultracode: true });
    assert.equal(refused, 'unsupported', 'AgentInfo.ultracode is not set');
    assert.equal(await code('session.start', { agent: 'claude', cwd, prompt: 'Plan it', effort: 'max' }), 'bad_request');
    t.claude.infoPatch = { efforts: ['low', 'medium', 'high'], ultracode: true };
    const before = t.claude.startCalls.length;
    const res = await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd, prompt: 'Plan it', effort: 'high', ultracode: true, model: 'm1' });
    assert.equal(t.claude.startCalls.length, before + 1);
    const opts = t.claude.startCalls.at(-1)!;
    assert.equal(opts.effort, 'high');
    assert.equal(opts.ultracode, true);
    assert.equal(opts.model, 'm1');
    assert.equal(opts.cwd, cwd);
    assert.equal(res.session.cwd, cwd);
    // ultracode: false is passed on as such; leaving it out leaves it out.
    await c.call('session.start', { agent: 'claude', cwd, prompt: 'x', ultracode: false });
    assert.equal(t.claude.startCalls.at(-1)!.ultracode, false);
    await c.call('session.start', { agent: 'claude', cwd, prompt: 'x' });
    assert.equal('ultracode' in t.claude.startCalls.at(-1)!, false);
    t.claude.infoPatch = {};
  });
});
