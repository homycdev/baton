/**
 * Live multi-agent runs against the fake app-server: a parent turn spawns a sub-agent (collab
 * items), the sub-agent's own thread reports progress (Codex sends it to the parent's subscribers),
 * and the phone gets a `task` card for the spawn plus one `workflow` card per turn, kept up to date.
 * Stored turns with collab items get the same cards with the agents' thread nicknames.
 */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { Orchestration, TranscriptItem } from '../../protocol.js';
import { T1, startHarness, threadFixture, waitFor, type FakeProcess, type Harness } from './helpers.js';

type Json = Record<string, unknown>;

const CHILD = '019c2222-0000-7000-8000-0000000000c1';
const STORED_CHILD = '019c2222-0000-7000-8000-0000000000c2';
/** A sub-agent thread the server knows (thread/read) but never announces or lists. */
const UNANNOUNCED = '019c2222-0000-7000-8000-0000000000c3';

function spawnItem(status: string, receivers: string[], states: Json): Json {
  return { type: 'collabAgentToolCall', id: 'spawn1', tool: 'spawnAgent', status, senderThreadId: 'parent', receiverThreadIds: receivers, prompt: 'Write tests for the parser', model: null, reasoningEffort: 'ultra', agentsStates: states };
}

function integers(o: Orchestration | undefined): boolean {
  if (!o) return false;
  const nums: unknown[] = [o.agentsDone, o.agentsTotal, o.startedAt, o.endedAt];
  for (const a of o.agents) nums.push(a.startedAt, a.endedAt, a.tokens);
  return nums.every((n) => n === undefined || Number.isSafeInteger(n));
}

describe('codex adapter: multi-agent runs', () => {
  let h: Harness;
  let fake: FakeProcess;
  let sid = '';
  let tid = '';
  let turnId = '';
  const events = (): TranscriptItem[] =>
    h.conn.events
      .filter((e) => (e.event === 'item.added' || e.event === 'item.updated') && (e.data as { sessionId: string }).sessionId === sid)
      .map((e) => (e.data as { item: TranscriptItem }).item);
  const latest = (id: string): TranscriptItem | undefined => events().filter((i) => i.id === id).at(-1);
  const card = (): Orchestration | undefined => latest(`${turnId}:agents`)?.tool?.orchestration;

  before(async () => {
    const storedTurn = {
      id: 'turn-s',
      status: 'completed',
      error: null,
      startedAt: 1_765_400_000,
      completedAt: 1_765_400_050,
      durationMs: 50_000,
      itemsView: 'full',
      items: [
        { type: 'userMessage', id: 'u', clientId: null, content: [{ type: 'text', text: 'go', text_elements: [] }] },
        { ...spawnItem('completed', [STORED_CHILD], { [STORED_CHILD]: { status: 'pendingInit', message: null } }), id: 'sp' },
        { type: 'collabAgentToolCall', id: 'wt', tool: 'wait', status: 'completed', senderThreadId: 'parent', receiverThreadIds: [STORED_CHILD], prompt: null, model: null, reasoningEffort: null, agentsStates: { [STORED_CHILD]: { status: 'completed', message: 'Wrote 8 tests' } } },
        { type: 'agentMessage', id: 'm', text: 'Done', phase: 'final_answer', memoryCitation: null },
      ],
    };
    h = await startHarness({
      threads: [
        threadFixture(T1),
        threadFixture(STORED_CHILD, {
          parentThreadId: T1,
          source: { subAgent: { thread_spawn: { parent_thread_id: T1, depth: 1, agent_path: '/root/tests', agent_nickname: 'Ramanujan', agent_role: 'worker' } } },
          agentNickname: 'Ramanujan',
          agentRole: 'worker',
        }),
        // Ephemeral: thread/list leaves it out, thread/read still answers.
        threadFixture(UNANNOUNCED, {
          ephemeral: true,
          source: { subAgent: { thread_spawn: { parent_thread_id: 'later', depth: 1, agent_path: null, agent_nickname: 'Noether', agent_role: 'reviewer' } } },
          agentNickname: 'Noether',
          agentRole: 'reviewer',
        }),
      ],
      turns: { [T1]: [storedTurn] },
    });
    fake = await h.env.control.waitProcess(1, 'stdio');
    await waitFor(() => h.adapter.info().available && !!h.hub.getSession(`codex:${T1}`), 8000, 'ready');
  });

  after(async () => {
    await h.dispose();
  });

  it('a spawn shows as a task card and the turn gets an agents (workflow) card right after it', async () => {
    const s = await h.adapter.start({ cwd: '/work/app', prompt: 'Use sub-agents' });
    sid = s.id;
    tid = s.nativeId;
    h.hub.subscribe(h.conn, sid);
    await waitFor(() => !!(h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId, 3000, 'turn');
    turnId = String((h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId);

    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 1_000_000, item: spawnItem('inProgress', [], {}) });
    await waitFor(() => !!latest(`${turnId}:spawn1`), 3000, 'spawn card');
    assert.equal(latest(`${turnId}:spawn1`)?.tool?.kind, 'task');
    assert.equal(latest(`${turnId}:spawn1`)?.tool?.orchestration, undefined, 'no agent yet');

    // The sub-agent's thread starts (the fake subscribes the parent's client to it, like Codex).
    fake.notify('thread/started', {
      thread: threadFixture(CHILD, {
        parentThreadId: tid,
        source: { subAgent: { thread_spawn: { parent_thread_id: tid, depth: 1, agent_path: '/root/parser_tests', agent_nickname: 'Euler', agent_role: 'explorer' } } },
        agentNickname: 'Euler',
        agentRole: 'explorer',
        status: { type: 'active', activeFlags: [] },
      }),
    });
    fake.notify('item/completed', { threadId: tid, turnId, completedAtMs: 1_000_050, item: spawnItem('completed', [CHILD], { [CHILD]: { status: 'pendingInit', message: null } }) });
    await waitFor(() => !!card(), 3000, 'agents card');
    const order = events().map((i) => i.id);
    const firstCard = order.indexOf(`${turnId}:agents`);
    assert.ok(firstCard > order.indexOf(`${turnId}:spawn1`), 'after the spawn item');
    const wf = latest(`${turnId}:agents`);
    assert.equal(wf?.tool?.kind, 'workflow');
    assert.equal(wf?.turnId, turnId);
    assert.equal(card()?.agentsTotal, 1);
    assert.equal(card()?.agents[0].id, CHILD);
    assert.equal(card()?.agents[0].label, 'Euler (explorer)');
    const spawnCard = latest(`${turnId}:spawn1`)?.tool;
    assert.equal(spawnCard?.orchestration?.agents[0].id, CHILD);
    assert.equal(spawnCard?.status, 'running', 'the agent works on after the spawn call returned');
    // The sub-agent never shows up as a session of its own.
    assert.equal(h.hub.getSession(`codex:${CHILD}`), undefined);
  });

  it('the sub-agent thread drives its card: running, activity, tokens, done', async () => {
    fake.notify('turn/started', { threadId: CHILD, turn: { id: 'child-turn-1', items: [], itemsView: 'notLoaded', status: 'inProgress', error: null, startedAt: 1, completedAt: null, durationMs: null } });
    fake.notify('item/started', {
      threadId: CHILD,
      turnId: 'child-turn-1',
      startedAtMs: 2,
      item: { type: 'commandExecution', id: 'c1', command: 'npm test -- parser', cwd: '/work/app', processId: null, source: 'agent', status: 'inProgress', commandActions: [], aggregatedOutput: null, exitCode: null, durationMs: null, pluginId: null, scriptPath: null },
    });
    fake.notify('thread/tokenUsage/updated', {
      threadId: CHILD,
      turnId: 'child-turn-1',
      tokenUsage: { total: { totalTokens: 4321, inputTokens: 4000, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 321, reasoningOutputTokens: 0 }, last: { totalTokens: 1, inputTokens: 1, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 0, reasoningOutputTokens: 0 }, modelContextWindow: 100_000 },
    });
    await waitFor(() => card()?.agents[0].status === 'running' && card()?.agents[0].tokens === 4321 && card()?.agents[0].activity === 'npm test -- parser', 3000, 'running agent');
    assert.equal(latest(`${turnId}:spawn1`)?.tool?.orchestration?.agents[0].activity, 'npm test -- parser');
    // Its progress is not mixed into the parent's session.
    assert.notEqual(h.hub.getSession(sid)?.lastActivity, 'npm test -- parser');

    fake.notify('item/completed', { threadId: CHILD, turnId: 'child-turn-1', completedAtMs: 3, item: { type: 'agentMessage', id: 'cm', text: 'Added 8 parser tests', phase: 'final_answer', memoryCitation: null } });
    fake.notify('turn/completed', { threadId: CHILD, turn: { id: 'child-turn-1', items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 4, durationMs: 3 } });
    await waitFor(() => card()?.agents[0].status === 'done', 3000, 'agent done');
    assert.equal(card()?.agentsDone, 1);
    assert.equal(card()?.agents[0].activity, 'Added 8 parser tests');
    assert.ok(card()?.agents[0].endedAt);
    assert.equal(card()?.status, 'running', 'the parent turn goes on');
    await waitFor(() => latest(`${turnId}:spawn1`)?.tool?.status === 'ok', 3000, 'spawn card done');
    assert.equal(latest(`${turnId}:spawn1`)?.tool?.orchestration?.status, 'completed');
  });

  it('the parent turn ending completes the run; every number is an integer', async () => {
    fake.notify('item/completed', { threadId: tid, turnId, completedAtMs: 5, item: { type: 'collabAgentToolCall', id: 'wait1', tool: 'wait', status: 'completed', senderThreadId: tid, receiverThreadIds: [CHILD], prompt: null, model: null, reasoningEffort: null, agentsStates: { [CHILD]: { status: 'completed', message: 'Added 8 parser tests' } } } });
    fake.notify('turn/completed', { threadId: tid, turn: { id: turnId, items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 6, durationMs: 5 } });
    await waitFor(() => card()?.status === 'completed', 3000, 'run completed');
    const wf = latest(`${turnId}:agents`);
    assert.equal(wf?.tool?.status, 'ok');
    assert.equal(wf?.tool?.title, 'Sub-agents · 1/1');
    assert.ok(card()?.endedAt);
    for (const i of events()) if (i.tool?.orchestration) assert.ok(integers(i.tool.orchestration), `integers in ${i.id}`);
    // One card per turn: added once, then only updated.
    assert.equal(h.conn.of('item.added').filter((e) => e.item.id === `${turnId}:agents`).length, 1);
  });

  it('reloading mid-session: the stored turn\'s cards carry what Baton saw live (progress, tokens)', async () => {
    // What Codex persisted for the turn: only the parent's items.
    fake.storeTurn(tid, {
      id: turnId,
      status: 'completed',
      error: null,
      startedAt: 1_765_400_000,
      completedAt: 1_765_400_010,
      durationMs: 10_000,
      itemsView: 'full',
      items: [
        { type: 'userMessage', id: 'u0', clientId: null, content: [{ type: 'text', text: 'Use sub-agents', text_elements: [] }] },
        spawnItem('completed', [CHILD], { [CHILD]: { status: 'pendingInit', message: null } }),
        { type: 'collabAgentToolCall', id: 'wait1', tool: 'wait', status: 'completed', senderThreadId: tid, receiverThreadIds: [CHILD], prompt: null, model: null, reasoningEffort: null, agentsStates: { [CHILD]: { status: 'completed', message: 'Added 8 parser tests' } } },
      ],
    });
    // The control message reaches the fake asynchronously: poll until the stored turn is served.
    let page = await h.adapter.loadTranscript(tid, 50);
    for (let i = 0; i < 50 && !page.items.some((x) => x.id === `${turnId}:agents`); i++) {
      await new Promise((r) => setTimeout(r, 20));
      page = await h.adapter.loadTranscript(tid, 50);
    }
    const reloaded = page.items.find((x) => x.id === `${turnId}:agents`)?.tool?.orchestration;
    assert.equal(reloaded?.agents[0].tokens, 4321, 'live progress, not only the stored snapshot');
    assert.equal(reloaded?.agents[0].label, 'Euler (explorer)');
    assert.equal(reloaded?.status, 'completed');
    const spawnCard = page.items.find((x) => x.id === `${turnId}:spawn1`);
    assert.equal(spawnCard?.tool?.orchestration?.agents[0].tokens, 4321);
    assert.equal(spawnCard?.ts, page.items.find((x) => x.id === `${turnId}:agents`)?.ts, 'stored places kept');
  });

  it('a sub-agent approval is asked on the parent session', async () => {
    fake.request('item/commandExecution/requestApproval', { threadId: CHILD, turnId: 'child-turn-2', itemId: 'x1', startedAtMs: 1, environmentId: null, command: 'rm -rf build', cwd: '/work/app' }, 9001);
    await waitFor(() => h.hub.pendingApprovals().some((a) => a.id.endsWith('_9001')), 3000, 'approval');
    const a = h.hub.pendingApprovals().find((x) => x.id.endsWith('_9001'));
    assert.equal(a?.sessionId, sid);
    h.hub.respondApproval(a!.id, 'deny');
    await fake.waitResponse(9001);
  });

  it('sub-agents Codex never announced (no thread/started, as 0.146 does): looked up, and their progress still counts', async () => {
    await h.adapter.send(tid, 'Again, with another agent');
    await waitFor(() => {
      const active = (h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId;
      return !!active && active !== turnId;
    }, 3000, 'second turn');
    turnId = String((h.adapter as unknown as { threads: Map<string, { activeTurnId?: string }> }).threads.get(tid)?.activeTurnId);
    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 10, item: { ...spawnItem('inProgress', [], {}), id: 'spawn2' } });
    // Codex reports the new agent's thread before the spawn call returns; Baton cannot place it yet.
    fake.notify('thread/status/changed', { threadId: UNANNOUNCED, status: { type: 'active', activeFlags: [] } }, true);
    fake.notify('item/completed', { threadId: tid, turnId, completedAtMs: 11, item: { ...spawnItem('completed', [UNANNOUNCED], { [UNANNOUNCED]: { status: 'pendingInit', message: null } }), id: 'spawn2' } });
    await waitFor(() => card()?.agents[0]?.id === UNANNOUNCED, 3000, 'agent on the card');
    // Its own notifications reach the parent's connection without the thread ever being announced.
    fake.notify('turn/started', { threadId: UNANNOUNCED, turn: { id: 'u-turn', items: [], itemsView: 'notLoaded', status: 'inProgress', error: null, startedAt: 1, completedAt: null, durationMs: null } }, true);
    fake.notify('item/started', { threadId: UNANNOUNCED, turnId: 'u-turn', startedAtMs: 12, item: { type: 'webSearch', id: 'w', query: 'parser grammar', action: null, results: null } }, true);
    fake.notify('thread/tokenUsage/updated', { threadId: UNANNOUNCED, turnId: 'u-turn', tokenUsage: { total: { totalTokens: 77, inputTokens: 70, cachedInputTokens: 0, cacheWriteInputTokens: 0, outputTokens: 7, reasoningOutputTokens: 0 }, last: null, modelContextWindow: null } }, true);
    await waitFor(() => card()?.agents[0].status === 'running' && card()?.agents[0].tokens === 77, 3000, 'running unannounced agent');
    assert.equal(card()?.agents[0].activity, 'Search the web: parser grammar');
    // thread/read told Baton who it is.
    await waitFor(() => card()?.agents[0].label === 'Noether (reviewer)', 3000, 'label from thread/read');
    assert.ok(fake.calls('thread/read').some((m) => (m.params as Json).threadId === UNANNOUNCED));
    fake.notify('turn/completed', { threadId: UNANNOUNCED, turn: { id: 'u-turn', items: [], itemsView: 'notLoaded', status: 'failed', error: { message: 'x', codexErrorInfo: null, additionalDetails: null }, startedAt: 1, completedAt: 2, durationMs: 1 } }, true);
    await waitFor(() => card()?.agents[0].status === 'failed', 3000, 'failed agent');
    assert.equal(h.hub.getSession(`codex:${UNANNOUNCED}`), undefined, 'never a session of its own');
    fake.notify('turn/completed', { threadId: tid, turn: { id: turnId, items: [], itemsView: 'notLoaded', status: 'completed', error: null, startedAt: 1, completedAt: 2, durationMs: 1 } });
    await waitFor(() => card()?.status === 'completed', 3000, 'second run completed');
  });

  it('stored turns: the same cards, labelled with the sub-agent thread nickname', async () => {
    const page = await h.adapter.loadTranscript(T1, 50);
    assert.deepEqual(
      page.items.map((i) => i.id),
      ['turn-s:u', 'turn-s:sp', 'turn-s:agents', 'turn-s:wt', 'turn-s:m'],
    );
    const o = page.items[2].tool?.orchestration;
    assert.equal(page.items[2].tool?.kind, 'workflow');
    assert.equal(o?.status, 'completed');
    assert.deepEqual(o?.agents.map((x) => [x.label, x.status, x.activity]), [['Ramanujan (worker)', 'done', 'Wrote 8 tests']]);
    assert.ok(integers(o));
    assert.equal(page.items[1].tool?.orchestration?.status, 'completed');
  });
});
