/**
 * Managed sessions against the fake app-server: start, live notifications → hub events,
 * steer vs start, interrupt, settings, rename, stop, and crash → reconnect → resume.
 */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { TranscriptItem } from '../../protocol.js';
import { startHarness, tick, waitFor, type FakeProcess, type Harness } from './helpers.js';

describe('codex adapter: managed sessions', () => {
  let h: Harness;
  let fake: FakeProcess;
  let sid = '';
  let tid = '';

  const items = (): TranscriptItem[] => [
    ...h.conn.of('item.added').filter((e) => e.sessionId === sid).map((e) => e.item),
  ];
  const updates = (): TranscriptItem[] => h.conn.of('item.updated').filter((e) => e.sessionId === sid).map((e) => e.item);
  const deltas = (itemId: string, field: 'text' | 'output'): string =>
    h.conn
      .of('item.delta')
      .filter((e) => e.sessionId === sid && e.itemId === itemId && e.field === field)
      .map((e) => e.text)
      .join('');

  before(async () => {
    h = await startHarness({ threads: [], turns: {} });
    fake = await h.env.control.waitProcess(1, 'stdio');
    await waitFor(() => h.adapter.info().available, 8000, 'available');
  });

  after(async () => {
    await h.dispose();
  });

  it('start: thread/start with the mode policy and effort, then turn/start with the prompt', async () => {
    const s = await h.adapter.start({ cwd: '/work/new-project', prompt: 'Add a README\nwith details', mode: 'untrusted', effort: 'high', model: 'gpt-test' });
    sid = s.id;
    tid = s.nativeId;
    assert.equal(s.control, 'managed');
    assert.equal(s.origin, 'baton');
    assert.equal(s.title, 'Add a README');
    assert.equal(s.projectName, 'new-project');
    assert.equal(s.mode, 'untrusted');
    assert.equal(s.status, 'running');
    assert.deepEqual(s.capabilities, { send: true, interrupt: true, setMode: true, setModel: true, takeover: false, rename: true, stop: true, nudge: false, setEffort: true, ultracode: false });
    assert.equal(s.effort, 'high');
    assert.equal(s.ultracode, undefined, 'no ultra effort in this catalog');
    const start = await fake.waitCall('thread/start');
    const sp = start.params as Record<string, unknown>;
    assert.equal(sp.cwd, '/work/new-project');
    assert.equal(sp.historyMode, 'paginated', 'full-fidelity history for reloads');
    assert.equal(sp.approvalPolicy, 'untrusted');
    assert.equal(sp.sandbox, 'workspace-write');
    assert.equal(sp.model, 'gpt-test');
    assert.deepEqual(sp.config, { model_reasoning_effort: 'high' });
    const turn = await fake.waitCall('turn/start');
    const tp = turn.params as Record<string, unknown>;
    assert.equal(tp.threadId, tid);
    assert.deepEqual(tp.input, [{ type: 'text', text: 'Add a README\nwith details', text_elements: [] }]);
    assert.match(String(tp.clientUserMessageId), /^baton-/);
  });

  it('streams items to a watching phone', async () => {
    h.hub.subscribe(h.conn, sid);
    h.conn.clear();
    const turnId = 'turn-1';
    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 1000, item: { type: 'agentMessage', id: 'msg1', text: '', phase: null, memoryCitation: null } });
    fake.notify('item/agentMessage/delta', { threadId: tid, turnId, itemId: 'msg1', delta: 'Hello ' });
    fake.notify('item/agentMessage/delta', { threadId: tid, turnId, itemId: 'msg1', delta: 'world' });
    await waitFor(() => deltas(`${turnId}:msg1`, 'text') === 'Hello world', 3000, 'text deltas');
    const added = items().find((i) => i.id === `${turnId}:msg1`);
    assert.ok(added);
    assert.equal(added.kind, 'assistant');
    assert.equal(added.streaming, true);
    assert.equal(added.turnId, turnId);
    fake.notify('item/completed', { threadId: tid, turnId, completedAtMs: 2000, item: { type: 'agentMessage', id: 'msg1', text: 'Hello world', phase: 'final_answer', memoryCitation: null } });
    await waitFor(() => updates().some((i) => i.id === `${turnId}:msg1` && !i.streaming), 3000, 'completed message');
    const done = updates().find((i) => i.id === `${turnId}:msg1`);
    assert.equal(done?.text, 'Hello world');
    assert.equal(done?.ts, 1000, 'ts stays at first sight');

    // Command with output deltas.
    const cmd = { type: 'commandExecution', id: 'cmd1', command: 'npm test', cwd: '/work/new-project', processId: null, source: 'agent', status: 'inProgress', commandActions: [], aggregatedOutput: null, exitCode: null, durationMs: null, pluginId: null, scriptPath: null };
    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 3000, item: cmd });
    fake.notify('item/commandExecution/outputDelta', { threadId: tid, turnId, itemId: 'cmd1', delta: 'ok 1\n' });
    await waitFor(() => deltas(`${turnId}:cmd1`, 'output') === 'ok 1\n', 3000, 'output delta');
    const started = items().find((i) => i.id === `${turnId}:cmd1`);
    assert.equal(started?.tool?.kind, 'shell');
    assert.equal(started?.tool?.status, 'running');
    assert.equal(started?.tool?.title, 'npm test');
    fake.notify('item/completed', { threadId: tid, turnId, completedAtMs: 4000, item: { ...cmd, status: 'completed', aggregatedOutput: 'ok 1\n', exitCode: 0, durationMs: 1200 } });
    await waitFor(() => updates().some((i) => i.id === `${turnId}:cmd1` && i.tool?.status === 'ok'), 3000, 'command done');
    const cmdDone = updates().find((i) => i.id === `${turnId}:cmd1` && i.tool?.status === 'ok');
    assert.equal(cmdDone?.tool?.exitCode, 0);
    assert.equal(cmdDone?.tool?.durationMs, 1200);
    assert.equal(cmdDone?.tool?.output, 'ok 1\n');

    // Reasoning appears on its first summary delta.
    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 5000, item: { type: 'reasoning', id: 'r1', summary: [], content: [] } });
    await tick(50);
    assert.equal(items().some((i) => i.id === `${turnId}:r1`), false);
    fake.notify('item/reasoning/summaryTextDelta', { threadId: tid, turnId, itemId: 'r1', delta: 'Thinking', summaryIndex: 0 });
    fake.notify('item/reasoning/summaryTextDelta', { threadId: tid, turnId, itemId: 'r1', delta: 'More', summaryIndex: 1 });
    await waitFor(() => deltas(`${turnId}:r1`, 'text') === 'Thinking\n\nMore', 3000, 'reasoning deltas');
    assert.equal(items().find((i) => i.id === `${turnId}:r1`)?.kind, 'reasoning');

    // Plan updates → todo item + progress.
    fake.notify('turn/plan/updated', {
      threadId: tid,
      turnId,
      explanation: null,
      plan: [
        { step: 'Read code', status: 'completed' },
        { step: 'Write README', status: 'inProgress' },
        { step: 'Review', status: 'pending' },
      ],
    });
    await waitFor(() => h.hub.getSession(sid)?.progress?.total === 3, 3000, 'progress');
    assert.deepEqual(h.hub.getSession(sid)?.progress, { done: 1, total: 3, current: 'Write README' });
    const plan = items().find((i) => i.id === `${turnId}:plan`);
    assert.equal(plan?.tool?.kind, 'todo');
    assert.equal(plan?.tool?.todos?.length, 3);
    assert.equal(plan?.tool?.todos?.[1].status, 'in_progress');

    // Token usage.
    fake.notify('thread/tokenUsage/updated', {
      threadId: tid,
      turnId,
      tokenUsage: {
        total: { totalTokens: 5000, inputTokens: 4000, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 1000, reasoningOutputTokens: 0 },
        last: { totalTokens: 50_000, inputTokens: 49_000, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 1000, reasoningOutputTokens: 0 },
        modelContextWindow: 200_000,
      },
    });
    await waitFor(() => h.hub.getSession(sid)?.usage?.contextPercent === 25, 3000, 'usage');
    assert.deepEqual(h.hub.getSession(sid)?.usage, { inputTokens: 4000, outputTokens: 1000, contextPercent: 25 });
    assert.equal(h.hub.getSession(sid)?.lastActivity, 'npm test');
  });

  it('send while a turn runs steers it with expectedTurnId', async () => {
    await h.adapter.send(tid, 'Also add a license');
    const steer = await fake.waitCall('turn/steer');
    const p = steer.params as Record<string, unknown>;
    assert.equal(p.threadId, tid);
    assert.equal(p.expectedTurnId, 'turn-1');
    assert.deepEqual(p.input, [{ type: 'text', text: 'Also add a license', text_elements: [] }]);
    assert.equal(fake.calls('turn/start').length, 1);
  });

  it('turn/completed → idle, notice with an excerpt, approvals cancelled', async () => {
    const before = h.conn.of('notice').length;
    fake.notify('turn/completed', { threadId: tid, turn: { id: 'turn-1', items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 2, durationMs: 1000 } });
    await waitFor(() => h.hub.getSession(sid)?.status === 'idle', 3000, 'idle');
    await waitFor(() => h.conn.of('notice').length > before, 3000, 'notice');
    const n = h.conn.of('notice').at(-1);
    assert.equal(n?.kind, 'turn_complete');
    assert.equal(n?.title, 'Codex finished · new-project');
    assert.equal(n?.body, 'Hello world');
    assert.equal(n?.sessionId, sid);
    assert.equal(h.hub.getSession(sid)?.turnStartedAt, undefined);
  });

  it('send while idle starts a new turn', async () => {
    await h.adapter.send(tid, 'Next task');
    await fake.waitCall('turn/start', 2);
    assert.equal(fake.calls('turn/steer').length, 1);
    await waitFor(() => h.hub.getSession(sid)?.status === 'running', 3000, 'running');
  });

  it('steer retries with the turn id from an expected-turn mismatch', async () => {
    // The fake thinks a different turn is active.
    fake.notify('turn/started', { threadId: tid, turn: { id: 'turn-x', items: [], itemsView: 'notLoaded', status: 'inProgress', error: null, startedAt: 3, completedAt: null, durationMs: null } });
    await waitFor(() => (h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId === 'turn-x', 3000, 'turn-x');
    (h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)!.activeTurnId = 'turn-stale';
    await h.adapter.send(tid, 'steer me');
    await fake.waitCall('turn/steer', 3);
    const steers = fake.calls('turn/steer').slice(-2).map((m) => (m.params as Record<string, unknown>).expectedTurnId);
    assert.deepEqual(steers, ['turn-stale', 'turn-x']);
  });

  it('interrupt sends turn/interrupt with the active turn', async () => {
    await h.adapter.interrupt(tid);
    const call = await fake.waitCall('turn/interrupt');
    assert.deepEqual(call.params, { threadId: tid, turnId: 'turn-x' });
    await waitFor(() => h.hub.getSession(sid)?.status === 'idle', 3000, 'idle after interrupt');
    await waitFor(() => items().some((i) => i.id === 'turn-x:interrupted'), 3000, 'interrupted item');
  });

  it('setMode / setModel use thread/settings/update; rename uses thread/name/set', async () => {
    await h.adapter.setMode(tid, 'never');
    const upd = await fake.waitCall('thread/settings/update');
    const p = upd.params as Record<string, unknown>;
    assert.equal(p.approvalPolicy, 'never');
    assert.deepEqual(p.sandboxPolicy, { type: 'dangerFullAccess' });
    assert.equal(h.hub.getSession(sid)?.mode, 'never');

    await h.adapter.setMode(tid, 'on-request');
    const upd2 = await fake.waitCall('thread/settings/update', 2);
    assert.deepEqual((upd2.params as Record<string, unknown>).sandboxPolicy, {
      type: 'workspaceWrite',
      writableRoots: [],
      networkAccess: true,
      excludeTmpdirEnvVar: false,
      excludeSlashTmp: false,
    });

    await h.adapter.setMode(tid, 'plan');
    const upd3 = await fake.waitCall('thread/settings/update', 3);
    assert.deepEqual((upd3.params as Record<string, unknown>).collaborationMode, {
      mode: 'plan',
      settings: { model: 'gpt-test', reasoning_effort: 'high', developer_instructions: null },
    });
    await waitFor(() => h.hub.getSession(sid)?.mode === 'plan', 3000, 'plan mode');

    await h.adapter.setModel(tid, 'gpt-other');
    const upd4 = await fake.waitCall('thread/settings/update', 4);
    assert.equal((upd4.params as Record<string, unknown>).model, 'gpt-other');

    await h.adapter.rename(tid, '  New title  ');
    const name = await fake.waitCall('thread/name/set');
    assert.deepEqual(name.params, { threadId: tid, name: 'New title' });
    assert.equal(h.hub.getSession(sid)?.title, 'New title');
    await assert.rejects(h.adapter.setMode(tid, 'bogus'), /Unknown Codex mode/);
  });

  it('a failed turn → error status, error item and notice', async () => {
    await h.adapter.send(tid, 'break something');
    const call = await fake.waitCall('turn/start', 3);
    assert.ok(call);
    await waitFor(() => h.hub.getSession(sid)?.status === 'running', 3000, 'running');
    const active = (h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId;
    assert.ok(active);
    fake.notify('turn/completed', { threadId: tid, turn: { id: active, items: [], itemsView: 'notLoaded', status: 'failed', error: { message: 'Rate limited', codexErrorInfo: null, additionalDetails: null }, startedAt: 1, completedAt: 2, durationMs: 5 } });
    await waitFor(() => h.hub.getSession(sid)?.status === 'error', 3000, 'error status');
    const err = items().find((i) => i.id === `${active}:error`);
    assert.equal(err?.kind, 'error');
    assert.equal(err?.text, 'Rate limited');
    assert.equal(h.conn.of('notice').at(-1)?.kind, 'error');
  });

  it('recovers from an app-server crash: reconnects and resumes the managed thread', async () => {
    const initsBefore = h.env.control.processes.length;
    fake.exit(1);
    const next = await h.env.control.waitProcess(initsBefore + 1, 'stdio', 10_000);
    assert.notEqual(next.pid, fake.pid);
    await next.waitCall('initialize');
    const resume = await next.waitCall('thread/resume', 1, 10_000);
    assert.equal((resume.params as Record<string, unknown>).threadId, tid);
    await waitFor(() => h.hub.getSession(sid)?.control === 'managed', 3000, 'managed again');
    fake = next;
    // Still controllable on the new connection.
    await h.adapter.send(tid, 'after crash');
    await fake.waitCall('turn/start', 1);
  });

  it('a message sent before the post-reconnect resume reattaches the thread first', async () => {
    const state = (h.adapter as unknown as { threads: Map<string, { subscribed: boolean }> }).threads.get(tid);
    assert.ok(state);
    state.subscribed = false;
    const resumes = fake.calls('thread/resume').length;
    const steers = fake.calls('turn/steer').length;
    const starts = fake.calls('turn/start').length;
    await h.adapter.send(tid, 'reattach please');
    assert.equal(state.subscribed, true);
    // The fake reports calls on a separate channel: wait for them to arrive.
    await fake.waitCall('thread/resume', resumes + 1);
    await waitFor(() => fake.calls('turn/steer').length + fake.calls('turn/start').length === steers + starts + 1, 3000, 'send after reattach');
    const order = fake.inbox
      .map((m) => m.msg.method)
      .filter((m) => m === 'thread/resume' || m === 'turn/steer' || m === 'turn/start')
      .slice(-2);
    assert.equal(order[0], 'thread/resume', 'resume before the message');
  });

  it('stop: interrupts, unsubscribes and turns the session into history', async () => {
    await waitFor(() => h.hub.getSession(sid)?.status === 'running', 3000, 'running');
    await h.adapter.stop(tid);
    await fake.waitCall('turn/interrupt');
    const unsub = await fake.waitCall('thread/unsubscribe');
    assert.deepEqual(unsub.params, { threadId: tid });
    const s = h.hub.getSession(sid);
    assert.equal(s?.control, 'history');
    assert.equal(s?.status, 'ended');
    assert.equal(s?.capabilities.takeover, true);
    await assert.rejects(h.adapter.send(tid, 'nope'), /not controlled/);
  });
});
