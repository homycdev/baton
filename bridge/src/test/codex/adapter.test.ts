/**
 * Codex adapter against the fake app-server: handshake, discovery (thread/list → sessions,
 * control levels via lock probing), transcripts (thread/turns/list paging), and crash recovery.
 */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { Session } from '../../protocol.js';
import { T1, T2, T3, T4, startHarness, threadFixture, waitFor, type Harness } from './helpers.js';

function session(h: Harness, id: string): Session | undefined {
  return h.hub.getSession(`codex:${id}`);
}

const SUB = '019b1111-0000-7000-8000-0000000000aa';

const seed = {
  threads: [
    threadFixture(T1, { name: 'Named thread', updatedAt: 1_765_400_400 }),
    threadFixture(T2, { source: 'vscode', preview: 'Desktop work', cwd: '/work/project-b', gitInfo: null, updatedAt: 1_765_400_300 }),
    threadFixture(T3, { source: 'exec', preview: '', updatedAt: 1_765_400_200 }),
    threadFixture(T4, { source: { custom: 'x' }, preview: 'Custom', updatedAt: 1_765_400_150 }),
    threadFixture(SUB, {
      source: { subAgent: { thread_spawn: { parent_thread_id: T1, depth: 1, agent_path: null, agent_nickname: null, agent_role: null } } },
      parentThreadId: T1,
      updatedAt: 1_765_400_500,
    }),
  ],
  turns: {},
};

describe('codex adapter: handshake and discovery', () => {
  let h: Harness;

  before(async () => {
    h = await startHarness(seed);
    h.probe.holders.set(T2, [{ pid: 4242, command: 'codex' }]);
    await waitFor(() => !!session(h, T1) && !!session(h, T2), 8000, 'sessions');
  });

  after(async () => {
    await h.dispose();
  });

  it('runs initialize with experimentalApi and opt-outs, then initialized', async () => {
    const fake = h.env.control.latest('stdio');
    const init = await fake.waitCall('initialize');
    const params = init.params as Record<string, unknown>;
    const clientInfo = params.clientInfo as Record<string, unknown>;
    assert.equal(clientInfo.name, 'baton_bridge');
    assert.equal(clientInfo.title, 'Baton');
    const caps = params.capabilities as Record<string, unknown>;
    assert.equal(caps.experimentalApi, true);
    assert.ok((caps.optOutNotificationMethods as string[]).includes('item/reasoning/textDelta'));
    assert.ok((caps.optOutNotificationMethods as string[]).includes('account/updated'));
    await fake.waitCall('initialized');
    const order = fake.inbox.map((m) => m.msg.method);
    assert.ok(order.indexOf('initialize') < order.indexOf('initialized'));
    assert.equal(init.jsonrpc, undefined);
  });

  it('reports availability, version, models, modes and efforts', async () => {
    await waitFor(() => h.adapter.info().models.length > 0, 5000, 'models');
    const info = h.adapter.info();
    assert.equal(info.available, true);
    assert.equal(info.version, '0.146.0');
    assert.deepEqual(
      info.models.map((m) => m.id),
      ['gpt-test'],
    );
    assert.equal(info.models[0].isDefault, true);
    assert.deepEqual(
      info.modes.map((m) => m.id),
      ['untrusted', 'on-request', 'never', 'plan'],
    );
    assert.equal(info.modes.find((m) => m.isDefault)?.id, 'on-request');
    assert.deepEqual(info.efforts, ['low', 'high']);
    assert.equal(info.defaultEffort, 'low', "the default model's default effort");
    assert.equal(info.ultracode, undefined, 'no ultra effort in this catalog');
  });

  it('lists threads of all sources and providers from the state DB, newest first', async () => {
    const fake = h.env.control.latest('stdio');
    const list = await fake.waitCall('thread/list');
    const p = list.params as Record<string, unknown>;
    assert.deepEqual(p.modelProviders, []);
    assert.equal(p.sortKey, 'updated_at');
    assert.equal(p.sortDirection, 'desc');
    assert.equal(p.useStateDbOnly, true);
    assert.ok((p.sourceKinds as string[]).includes('cli'));
    assert.ok((p.sourceKinds as string[]).includes('exec'));
  });

  it('maps thread fields to sessions', () => {
    const s1 = session(h, T1);
    assert.ok(s1);
    assert.equal(s1.title, 'Named thread');
    assert.equal(s1.agent, 'codex');
    assert.equal(s1.nativeId, T1);
    assert.equal(s1.cwd, '/work/project-a');
    assert.equal(s1.projectName, 'project-a');
    assert.equal(s1.gitBranch, 'main');
    assert.equal(s1.origin, 'cli');
    assert.equal(s1.createdAt, 1_765_400_000_000);
    assert.equal(s1.updatedAt, 1_765_400_400_000);
    assert.equal(s1.control, 'history');
    assert.equal(s1.status, 'ended');
    assert.equal(s1.resumeCommand, `cd '/work/project-a' && codex resume ${T1}`);
    assert.deepEqual(s1.capabilities, { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false, setEffort: false, ultracode: false });

    const s3 = session(h, T3);
    assert.ok(s3);
    assert.equal(s3.title, 'Codex session');
    assert.equal(s3.origin, 'exec');
    assert.equal(session(h, T4)?.origin, 'unknown');
  });

  it('marks threads whose writer lock another process holds as observed', async () => {
    await waitFor(() => session(h, T2)?.control === 'observed', 5000, 'observed');
    const s2 = session(h, T2);
    assert.ok(s2);
    assert.equal(s2.origin, 'desktop');
    assert.equal(s2.title, 'Desktop work');
    assert.equal(s2.gitBranch, undefined);
    assert.equal(s2.status, 'idle');
    assert.equal(s2.resumeCommand, undefined);
    assert.equal(s2.capabilities.takeover, true);
    assert.equal(s2.capabilities.send, false);
  });

  it('hides sub-agent threads', () => {
    assert.equal(session(h, SUB), undefined);
  });

  it('groups projects from the thread list', async () => {
    const projects = await h.adapter.projects();
    const a = projects.find((p) => p.path === '/work/project-a');
    assert.ok(a);
    assert.equal(a.name, 'project-a');
    assert.equal(a.sessionCount, 3);
    assert.deepEqual(a.agents, ['codex']);
    assert.ok(projects.some((p) => p.path === '/work/project-b'));
  });

  it('takeover of a history thread resumes it as managed', async () => {
    const s = await h.adapter.takeover(T1);
    assert.equal(s.id, `codex:${T1}`);
    assert.equal(s.control, 'managed');
    assert.equal(s.capabilities.send, true);
    const fake = h.env.control.latest('stdio');
    const resume = await fake.waitCall('thread/resume');
    assert.equal((resume.params as Record<string, unknown>).threadId, T1);
    assert.equal((resume.params as Record<string, unknown>).excludeTurns, true);
    assert.equal(s.model, 'gpt-test');
    assert.equal(s.mode, 'on-request');
  });

  it('takeover of an observed thread forks it into a new Baton session', async () => {
    const s = await h.adapter.takeover(T2);
    assert.notEqual(s.id, `codex:${T2}`);
    assert.equal(s.control, 'managed');
    assert.equal(s.origin, 'baton');
    assert.equal(s.title, 'Desktop work');
    const fake = h.env.control.latest('stdio');
    const fork = await fake.waitCall('thread/fork');
    assert.equal((fork.params as Record<string, unknown>).threadId, T2);
    assert.equal(session(h, T2)?.control, 'observed');
  });

  it('observed → history when the lock holder goes away', async () => {
    h.probe.holders.clear();
    // Trigger a control refresh as the lock-dir watcher would.
    await (h.adapter as unknown as { recomputeControl(force: boolean): Promise<void> }).recomputeControl(true);
    await waitFor(() => session(h, T2)?.control === 'history', 5000, 'history');
    assert.equal(session(h, T2)?.status, 'ended');
  });
});
