/** Multi-agent runs → orchestration cards: the roster, spawn cards and stored-turn synthesis (pure). */
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { mapThreadItem } from '../../adapters/codex/items.js';
import { MAX_AGENTS, Roster, collabAgentStatus, hintFromSource, isSpawnedAgentSource, totalTokens } from '../../adapters/codex/orchestration.js';
import { parseThread } from '../../adapters/codex/sessions.js';
import { translateTurnItem } from '../../adapters/codex/rollout.js';
import { mapTurn } from '../../adapters/codex/transcript.js';
import type { Orchestration, TranscriptItem } from '../../protocol.js';

type Json = Record<string, unknown>;

const A = '019c0000-0000-7000-8000-00000000000a';
const B = '019c0000-0000-7000-8000-00000000000b';

function spawn(id: string, agent: string, prompt: string, state: string | null = 'pendingInit', status = 'completed'): Json {
  return {
    type: 'collabAgentToolCall',
    id,
    tool: 'spawnAgent',
    status,
    senderThreadId: 'parent',
    receiverThreadIds: [agent],
    prompt,
    model: null,
    reasoningEffort: null,
    agentsStates: state ? { [agent]: { status: state, message: null } } : {},
  };
}

function wait(id: string, states: Record<string, { status: string; message: string | null }>): Json {
  return { type: 'collabAgentToolCall', id, tool: 'wait', status: 'completed', senderThreadId: 'parent', receiverThreadIds: Object.keys(states), prompt: null, model: null, reasoningEffort: null, agentsStates: states };
}

/** Every number in an orchestration is a whole number (the phone decodes Long/Int). */
function assertIntegers(o: Orchestration): void {
  const nums: unknown[] = [o.agentsDone, o.agentsTotal, o.startedAt, o.endedAt];
  for (const p of o.phases) nums.push(p.done, p.total);
  for (const a of o.agents) nums.push(a.startedAt, a.endedAt, a.tokens);
  for (const n of nums) if (n !== undefined) assert.ok(Number.isSafeInteger(n), `integer: ${String(n)}`);
}

describe('codex orchestration: roster', () => {
  it('maps CollabAgentStatus to agent statuses (snake_case too; shutdown keeps a result)', () => {
    assert.equal(collabAgentStatus('pendingInit'), 'queued');
    assert.equal(collabAgentStatus('pending_init'), 'queued');
    assert.equal(collabAgentStatus('running'), 'running');
    assert.equal(collabAgentStatus('completed'), 'done');
    assert.equal(collabAgentStatus('errored'), 'failed');
    assert.equal(collabAgentStatus('notFound'), 'failed');
    assert.equal(collabAgentStatus('interrupted'), 'skipped');
    assert.equal(collabAgentStatus('shutdown', 'done'), 'done');
    assert.equal(collabAgentStatus('shutdown', 'running'), 'skipped');
    assert.equal(collabAgentStatus('teleported'), undefined);
  });

  it('spawn → wait → close: statuses, results as activity, counts, integer times', () => {
    const r = new Roster('turn-1');
    r.observeItem(spawn('s1', A, 'Write the tests for the parser'), 1000.4);
    r.observeItem(spawn('s2', B, 'Review the diff', 'running'), 1100);
    assert.equal(r.anchor, 's1');
    assert.equal(r.agents.get(A)?.status, 'queued');
    assert.equal(r.agents.get(B)?.status, 'running');
    r.observeItem(wait('w1', { [A]: { status: 'completed', message: 'Added 12 tests\nall green' }, [B]: { status: 'errored', message: 'Could not read the diff' } }), 2000);
    r.observeItem({ type: 'collabAgentToolCall', id: 'c1', tool: 'closeAgent', status: 'completed', senderThreadId: 'parent', receiverThreadIds: [A], prompt: null, model: null, reasoningEffort: null, agentsStates: { [A]: { status: 'shutdown', message: null } } }, 2100);
    const o = r.orchestration();
    assert.equal(o.status, 'running', 'the parent turn still runs');
    assert.equal(o.agentsTotal, 2);
    assert.equal(o.agentsDone, 2);
    assert.deepEqual(
      o.agents.map((a) => [a.id, a.label, a.status, a.activity]),
      [
        [A, 'Write the tests for the parser', 'done', 'Added 12 tests all green'],
        [B, 'Review the diff', 'failed', 'Could not read the diff'],
      ],
    );
    assert.equal(o.startedAt, 1000);
    assert.equal(o.agents[0].endedAt, 2000);
    assertIntegers(o);
    r.finish('completed', 2500.7);
    const fin = r.orchestration();
    assert.equal(fin.status, 'completed');
    assert.equal(fin.endedAt, 2501);
    assertIntegers(fin);
  });

  it('a stale pendingInit snapshot never moves an agent back; sub-agent threads drive live state', () => {
    const r = new Roster('t');
    r.observeItem(spawn('s1', A, 'p', 'running'), 10);
    r.observeItem(spawn('s1', A, 'p', 'pendingInit'), 11);
    assert.equal(r.agents.get(A)?.status, 'running');
    r.childActivity(A, 'npm test', 20);
    r.childTokens(A, 1234.6, 21);
    r.childTurnEnded(A, 'completed', 30);
    assert.equal(r.agents.get(A)?.status, 'done');
    // A follow-up turn of the same agent.
    r.childTurnStarted(A, 40);
    const a = r.orchestration().agents[0];
    assert.equal(a.status, 'running');
    assert.equal(a.endedAt, undefined);
    assert.equal(a.activity, 'npm test');
    assert.equal(a.tokens, 1235);
    r.childTurnEnded(A, 'interrupted', 50);
    assert.equal(r.agents.get(A)?.status, 'skipped');
    r.childFailed(A, 60);
    assert.equal(r.agents.get(A)?.status, 'failed');
  });

  it('an agent from an earlier turn, first seen being waited for, is running (not queued) until its state says otherwise', () => {
    const r = new Roster('turn-2');
    r.observeItem({ type: 'collabAgentToolCall', id: 'w', tool: 'wait', status: 'inProgress', senderThreadId: 'p', receiverThreadIds: [A], prompt: null, model: null, reasoningEffort: null, agentsStates: {} }, 10);
    assert.equal(r.agents.get(A)?.status, 'running');
    assert.equal(r.anchor, 'w');
    r.observeItem(wait('w', { [A]: { status: 'completed', message: 'ok' } }), 20);
    assert.equal(r.agents.get(A)?.status, 'done');
    // A failed call names no live agent.
    const q = new Roster('t');
    q.observeItem({ type: 'collabAgentToolCall', id: 'x', tool: 'sendInput', status: 'failed', senderThreadId: 'p', receiverThreadIds: [B], prompt: 'hi', model: null, reasoningEffort: null, agentsStates: {} }, 1);
    assert.equal(q.agents.get(B)?.status, 'queued');
  });

  it('labels: nickname (role) > task path > role > prompt > ordinal', () => {
    const r = new Roster('t');
    r.observeItem(spawn('s1', A, 'Investigate the flaky integration test in the payments service and report back'), 1);
    assert.equal(r.label(r.agents.get(A)!), 'Investigate the flaky integration test in the payments serv…');
    r.observeItem({ type: 'subAgentActivity', id: 'x', kind: 'started', agentThreadId: A, agentPath: '/root/flaky_test' }, 2);
    assert.equal(r.label(r.agents.get(A)!), 'flaky_test');
    r.hint(A, { nickname: 'Euler', role: 'explorer' });
    assert.equal(r.label(r.agents.get(A)!), 'Euler (explorer)');
    r.track(B, 3);
    assert.equal(r.label(r.agents.get(B)!), 'Sub-agent 2');
    assert.equal(r.agents.get(A)?.status, 'running', 'subAgentActivity started');
  });

  it('keeps at most 100 agents, the most recently active first', () => {
    const r = new Roster('t');
    for (let i = 0; i < 130; i++) r.track(`agent-${i}`, 1000 + i);
    r.childTurnStarted('agent-3', 5000);
    const o = r.orchestration();
    assert.equal(o.agents.length, MAX_AGENTS);
    assert.equal(o.agentsTotal, 130);
    assert.equal(o.agents[0].id, 'agent-3');
    assert.equal(o.agents[1].id, 'agent-129');
    assert.equal(o.agents.some((a) => a.id === 'agent-0'), false);
  });

  it('change tracking: takeDirty returns changed agents once', () => {
    const r = new Roster('t');
    assert.equal(r.changed, false);
    r.observeItem(spawn('s1', A, 'p'), 1);
    assert.equal(r.changed, true);
    assert.deepEqual(r.takeDirty(), [A]);
    assert.equal(r.changed, false);
    r.childActivity(A, 'same', 2);
    r.childActivity(A, 'same', 3);
    assert.deepEqual(r.takeDirty(), [A]);
    r.childActivity(A, 'same', 4);
    assert.equal(r.changed, false, 'no change, no update');
  });

  it('sources, thread hints and token totals', () => {
    const src = { subAgent: { thread_spawn: { parent_thread_id: 'p', depth: 1, agent_path: '/root/a', agent_nickname: 'Noether', agent_role: 'worker' } } };
    assert.deepEqual(hintFromSource(src), { nickname: 'Noether', role: 'worker', path: '/root/a' });
    assert.equal(isSpawnedAgentSource(src), true);
    assert.equal(isSpawnedAgentSource({ subAgent: { other: 'guardian' } }), false);
    assert.equal(isSpawnedAgentSource('cli'), false);
    const info = parseThread({ id: 'x', source: { subAgent: { thread_spawn: { parent_thread_id: 'p', depth: 1, agent_path: null, agent_nickname: null, agent_role: null } } }, agentNickname: 'Hopper', agentRole: 'explorer' });
    assert.deepEqual(info?.agent, { nickname: 'Hopper', role: 'explorer' });
    assert.equal(parseThread({ id: 'y', source: 'cli' })?.agent, undefined);
    assert.equal(totalTokens({ total: { totalTokens: 900, inputTokens: 1, outputTokens: 2 } }), 900);
    assert.equal(totalTokens({ total: { inputTokens: 100, outputTokens: 20 } }), 120);
    assert.equal(totalTokens(null), undefined);
  });
});

describe('codex orchestration: transcript items', () => {
  it('a spawn item is a task card following its agent; other collab items stay plain', () => {
    const r = new Roster('t1');
    const raw = spawn('s1', A, 'Write docs', 'running');
    r.observeItem(raw, 1000);
    let item = mapThreadItem(raw, { turnId: 't1', ts: 1000, roster: r });
    assert.equal(item?.tool?.kind, 'task');
    assert.equal(item?.tool?.status, 'running', 'the call returned; the agent still works');
    assert.equal(item?.tool?.orchestration?.name, 'Write docs');
    assert.equal(item?.tool?.orchestration?.agentsTotal, 1);
    assert.equal(item?.tool?.orchestration?.agents[0].status, 'running');
    r.childTurnEnded(A, 'completed', 2000);
    item = mapThreadItem(raw, { turnId: 't1', ts: 1000, roster: r });
    assert.equal(item?.tool?.status, 'ok');
    assert.equal(item?.tool?.orchestration?.status, 'completed');
    assert.equal(item?.tool?.orchestration?.agentsDone, 1);
    // Without a roster the item's own snapshot is used.
    const alone = mapThreadItem(spawn('s2', B, 'x', 'errored'), { turnId: 't1', ts: 5 });
    assert.equal(alone?.tool?.status, 'error');
    assert.equal(alone?.tool?.orchestration?.status, 'failed');
    // A failed spawn call without an agent id: a plain task card.
    const failed = mapThreadItem({ ...spawn('s3', B, 'x', null, 'failed'), receiverThreadIds: [] }, { turnId: 't1', ts: 5 });
    assert.equal(failed?.tool?.status, 'error');
    assert.equal(failed?.tool?.orchestration, undefined);
    const w = mapThreadItem(wait('w', { [A]: { status: 'completed', message: 'ok' } }), { turnId: 't1', ts: 5, roster: r });
    assert.equal(w?.tool?.kind, 'task');
    assert.equal(w?.tool?.orchestration, undefined);
  });

  it('the workflow card: one per turn with every agent', () => {
    const r = new Roster('t1');
    r.observeItem(spawn('s1', A, 'a', 'running'), 1000);
    r.observeItem(spawn('s2', B, 'b', 'running'), 1001);
    r.childTurnEnded(A, 'completed', 1500);
    const card = r.workflowItem(1000) as TranscriptItem;
    assert.equal(card.id, 't1:agents');
    assert.equal(card.turnId, 't1');
    assert.equal(card.kind, 'tool');
    assert.equal(card.tool?.kind, 'workflow');
    assert.equal(card.tool?.name, 'collab.agents');
    assert.equal(card.tool?.title, 'Sub-agents · 1/2');
    assert.equal(card.tool?.status, 'running');
    assert.equal(card.tool?.orchestration?.agents.length, 2);
    r.finish('interrupted', 2000);
    assert.equal(r.workflowItem(1000)?.tool?.orchestration?.status, 'cancelled');
    assert.equal(r.workflowItem(1000)?.tool?.status, 'error');
    assert.equal(new Roster('t2').workflowItem(1), undefined, 'no agents, no card');
  });

  it('stored turns: the card follows the item that brought the first agent; ids are stable', () => {
    const turn = {
      id: 'turn-7',
      status: 'completed',
      error: null,
      startedAt: 1_765_400_000,
      completedAt: 1_765_400_100,
      durationMs: 100_000,
      itemsView: 'full',
      items: [
        { type: 'userMessage', id: 'u', clientId: null, content: [{ type: 'text', text: 'go', text_elements: [] }] },
        { type: 'agentMessage', id: 'm0', text: 'Delegating', phase: 'commentary', memoryCitation: null },
        spawn('s1', A, 'Tests', 'pendingInit'),
        spawn('s2', B, 'Docs', 'running'),
        { type: 'subAgentActivity', id: 'act', kind: 'started', agentThreadId: A, agentPath: '/root/tests' },
        wait('w1', { [A]: { status: 'completed', message: 'done A' }, [B]: { status: 'completed', message: 'done B' } }),
        { type: 'agentMessage', id: 'm1', text: 'All done', phase: 'final_answer', memoryCitation: null },
      ],
    };
    const hints = (id: string) => (id === B ? { nickname: 'Lovelace', role: 'writer' } : undefined);
    const items = mapTurn(turn, { agentHints: hints });
    assert.deepEqual(
      items.map((i) => i.id),
      ['turn-7:u', 'turn-7:m0', 'turn-7:s1', 'turn-7:agents', 'turn-7:s2', 'turn-7:act', 'turn-7:w1', 'turn-7:m1'],
    );
    const card = items.find((i) => i.id === 'turn-7:agents');
    assert.equal(card?.ts, items.find((i) => i.id === 'turn-7:s1')?.ts);
    const o = card?.tool?.orchestration as Orchestration;
    assert.equal(o.status, 'completed');
    assert.equal(o.agentsDone, 2);
    assert.equal(o.endedAt, 1_765_400_100_000);
    assert.deepEqual(o.agents.map((a) => a.label), ['tests', 'Lovelace (writer)']);
    assertIntegers(o);
    // Spawn cards show the end state of their agents.
    assert.equal(items.find((i) => i.id === 'turn-7:s1')?.tool?.orchestration?.status, 'completed');
    assert.equal(items.find((i) => i.id === 'turn-7:s1')?.tool?.status, 'ok');
    // Deterministic: the same turn maps to the same items.
    assert.deepEqual(mapTurn(turn, { agentHints: hints }), items);
    // Turns without agents are untouched.
    assert.equal(mapTurn({ ...turn, items: turn.items.slice(0, 2) }).some((i) => i.tool?.kind === 'workflow'), false);
  });

  it('stored turns: agents nobody waited for stay as last seen; the run takes the turn outcome', () => {
    const turn = { id: 'turn-8', status: 'failed', error: { message: 'boom' }, startedAt: 100, completedAt: 200, durationMs: 1, itemsView: 'full', items: [spawn('s1', A, 'Tests', 'running')] };
    const items = mapTurn(turn);
    assert.deepEqual(items.map((i) => i.id), ['turn-8:s1', 'turn-8:agents', 'turn-8:error']);
    const card = items[1].tool;
    assert.equal(card?.orchestration?.status, 'failed');
    assert.equal(card?.status, 'error');
    assert.equal(card?.orchestration?.agents[0].status, 'running');
    const spawnCard = items[0].tool;
    assert.equal(spawnCard?.orchestration?.status, 'failed', 'nothing more will be learned about it');
    assert.equal(spawnCard?.status, 'error');
  });

  it('rollout collab items keep the receivers\' nicknames and roles', () => {
    const raw = translateTurnItem({
      type: 'CollabAgentToolCall',
      id: 'c1',
      tool: 'spawn_agent',
      status: 'completed',
      sender_thread_id: 'p',
      receiver_thread_ids: [A],
      receiver_agents: [{ thread_id: A, agent_nickname: 'Turing', agent_role: 'reviewer' }, { junk: true }],
      prompt: 'Review',
      agents_states: { [A]: { status: 'running', message: null } },
    });
    assert.ok(raw);
    assert.equal(raw.tool, 'spawnAgent');
    const r = new Roster('t');
    r.observeItem(raw, 1);
    assert.equal(r.label(r.agents.get(A)!), 'Turing (reviewer)');
    const item = mapThreadItem(raw, { turnId: 't', ts: 1, roster: r });
    assert.equal(item?.tool?.orchestration?.agents[0].label, 'Turing (reviewer)');
  });
});
