/** Rollout files: TurnItem translation, tail status, live tailing, session_meta, observed sessions. */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { after, before, describe, it } from 'node:test';
import {
  RolloutTailer,
  findLiveRollout,
  readRolloutMeta,
  readRolloutTail,
  sessionsDayDir,
  threadIdFromRolloutName,
  translateTurnItem,
  type RolloutEvent,
} from '../../adapters/codex/rollout.js';
import { mapThreadItem } from '../../adapters/codex/items.js';
import { T1, startHarness, tempDir, threadFixture, tick, waitFor, type Harness } from './helpers.js';

type Json = Record<string, unknown>;

let ordinal = 0;
function line(type: string, payload: Json, ts = '2026-12-11T10:00:00.000Z'): string {
  return JSON.stringify({ timestamp: ts, ordinal: ordinal++, type, payload }) + '\n';
}
const meta = (originator = 'codex_cli_rs') => line('session_meta', { id: T1, timestamp: '2026-12-11T10:00:00Z', cwd: '/work/app', originator, cli_version: '0.146.0', source: 'cli' });
const taskStarted = (turn: string) => line('event_msg', { type: 'task_started', turn_id: turn, started_at: 1_765_447_200, model_context_window: 200000 });
const taskComplete = (turn: string, last: string) => line('event_msg', { type: 'task_complete', turn_id: turn, last_agent_message: last, completed_at: 1_765_447_260, duration_ms: 60000 });
const itemCompleted = (turn: string, item: Json) => line('event_msg', { type: 'item_completed', thread_id: T1, turn_id: turn, started_at_ms: 1_765_447_201_000, completed_at_ms: 1_765_447_202_000, item });
const agentMsg = (id: string, text: string): Json => ({ type: 'AgentMessage', id, content: [{ type: 'Text', text }], phase: 'final_answer' });

describe('codex rollout: TurnItem translation', () => {
  it('translates every known variant to the v2 shape', () => {
    const cases: [Json, string, (m: Json) => void][] = [
      [{ type: 'UserMessage', id: 'u', content: [{ type: 'text', text: 'hi', text_elements: [] }] }, 'userMessage', (m) => assert.equal((m.content as Json[]).length, 1)],
      [agentMsg('a', 'hello'), 'agentMessage', (m) => assert.equal(m.text, 'hello')],
      [{ type: 'Reasoning', id: 'r', summary_text: ['s1'], raw_content: ['raw'] }, 'reasoning', (m) => assert.deepEqual(m.summary, ['s1'])],
      [
        { type: 'CommandExecution', id: 'c', command: ['/bin/zsh', '-lc', 'npm test'], cwd: '/w', parsed_cmd: [{ type: 'list_files', cmd: 'ls', path: 'src' }], source: 'agent', status: 'completed', exit_code: 0, duration: { secs: 1, nanos: 500_000_000 }, aggregated_output: 'ok', process_id: null },
        'commandExecution',
        (m) => {
          assert.equal(m.command, 'npm test');
          assert.equal(m.durationMs, 1500);
          assert.equal(m.exitCode, 0);
          assert.deepEqual(m.commandActions, [{ type: 'listFiles', command: 'ls', path: 'src' }]);
        },
      ],
      [
        { type: 'FileChange', id: 'f', changes: { '/w/a.ts': { type: 'update', unified_diff: '@@ -1 +1 @@\n-a\n+b', move_path: null }, '/w/b.ts': { type: 'add', content: 'new' } }, status: 'completed' },
        'fileChange',
        (m) => {
          const changes = m.changes as Json[];
          assert.equal(changes.length, 2);
          assert.deepEqual(changes[0], { path: '/w/a.ts', kind: { type: 'update', move_path: null }, diff: '@@ -1 +1 @@\n-a\n+b' });
          assert.deepEqual(changes[1], { path: '/w/b.ts', kind: { type: 'add' }, diff: 'new' });
        },
      ],
      [
        { type: 'McpToolCall', id: 'm', server: 'gh', tool: 'x', arguments: '{"a":1}', status: 'completed', result: { content: [{ type: 'text', text: 'bad' }], isError: true }, duration: { secs: 0, nanos: 2_000_000 } },
        'mcpToolCall',
        (m) => {
          assert.deepEqual(m.arguments, { a: 1 });
          assert.deepEqual(m.error, { message: 'bad' });
          assert.equal(m.status, 'failed');
          assert.equal(m.durationMs, 2);
        },
      ],
      [{ type: 'Extension', id: 'e', kind: 'web.search', query: 'zstd', action: { type: 'open_page', url: 'https://x' } }, 'webSearch', (m) => assert.equal(m.query, 'zstd')],
      [{ type: 'Extension', id: 'e2', kind: 'clock.sleep', duration_ms: 2000 }, 'sleep', (m) => assert.equal(m.durationMs, 2000)],
      [{ type: 'Extension', id: 'e3', kind: 'fancy.tool' }, 'dynamicToolCall', (m) => assert.equal(m.tool, 'fancy.tool')],
      [{ type: 'Plan', id: 'p', text: 'steps' }, 'plan', (m) => assert.equal(m.text, 'steps')],
      [{ type: 'WebSearch', id: 'w', query: 'q', action: null }, 'webSearch', () => undefined],
      [{ type: 'ImageView', id: 'iv', path: '/a.png' }, 'imageView', () => undefined],
      [{ type: 'SubAgentActivity', id: 's', kind: 'started', agent_thread_id: 'b', agent_path: 'rev' }, 'subAgentActivity', (m) => assert.equal(m.agentPath, 'rev')],
      [{ type: 'CollabAgentToolCall', id: 'k', tool: 'spawn_agent', status: 'completed', sender_thread_id: 'a', receiver_thread_ids: ['b'], prompt: 'p', agents_states: {} }, 'collabAgentToolCall', (m) => assert.equal(m.tool, 'spawnAgent')],
      [{ type: 'DynamicToolCall', id: 'd', namespace: null, tool: 't', arguments: {}, status: 'completed', content_items: [{ type: 'input_text', text: 'o' }], success: true, duration: null }, 'dynamicToolCall', (m) => assert.deepEqual(m.contentItems, [{ type: 'inputText', text: 'o' }])],
      [{ type: 'ImageGeneration', id: 'g', status: 'completed', revised_prompt: 'cat', result: 'b64', saved_path: '/c.png' }, 'imageGeneration', (m) => assert.equal(m.savedPath, '/c.png')],
      [{ type: 'HookPrompt', id: 'h', fragments: [{ text: 't', hook_run_id: 'r' }] }, 'hookPrompt', () => undefined],
      [{ type: 'EnteredReviewMode', id: 'er', review: 'x' }, 'enteredReviewMode', () => undefined],
      [{ type: 'ExitedReviewMode', id: 'xr', review: 'y' }, 'exitedReviewMode', () => undefined],
      [{ type: 'ContextCompaction', id: 'cc' }, 'contextCompaction', () => undefined],
    ];
    for (const [item, type, check] of cases) {
      const out = translateTurnItem(item);
      assert.ok(out, String(item.type));
      assert.equal(out.type, type, String(item.type));
      check(out);
      assert.ok(mapThreadItem(out, { turnId: 't', ts: 1 }) ?? out.type === 'reasoning', `maps ${type}`);
    }
    assert.equal(translateTurnItem({ type: 'Brand_New', id: 'z' })?.type, 'Brand_New');
    assert.equal(translateTurnItem(null), undefined);
  });

  it('translates the CommandExecution shape codex 0.146 writes to paginated rollouts', () => {
    // Field set observed in a real 0.146 rollout (values synthetic).
    const out = translateTurnItem({
      type: 'CommandExecution',
      id: 'call_1',
      process_id: '4242',
      command: ['/bin/zsh', '-lc', 'echo hi'],
      cwd: '/w',
      parsed_cmd: [{ type: 'unknown', cmd: 'echo hi' }],
      source: 'unified_exec_startup',
      status: 'completed',
      stdout: 'hi\n',
      stderr: '',
      aggregated_output: 'hi\n',
      exit_code: 0,
      duration: { secs: 2, nanos: 2500 },
      formatted_output: 'hi\n',
    });
    assert.ok(out);
    const mapped = mapThreadItem(out, { turnId: 't', ts: 1 });
    assert.equal(mapped?.tool?.kind, 'shell');
    assert.equal(mapped?.tool?.title, 'echo hi');
    assert.equal(mapped?.tool?.status, 'ok');
    assert.equal(mapped?.tool?.exitCode, 0);
    assert.equal(mapped?.tool?.durationMs, 2000);
    assert.equal(mapped?.tool?.output, 'hi\n');
  });

  it('parses rollout file names and day directories', () => {
    assert.equal(threadIdFromRolloutName(`rollout-2026-12-11T10-00-00-${T1}.jsonl`), T1);
    assert.equal(threadIdFromRolloutName(`rollout-2026-12-11T10-00-00-${T1}.jsonl.zst`), T1);
    assert.equal(threadIdFromRolloutName('notes.txt'), undefined);
    assert.equal(sessionsDayDir('/h', new Date(2026, 0, 5)), path.join('/h', 'sessions', '2026', '01', '05'));
  });
});

describe('codex rollout: files', () => {
  let dir = '';
  let cleanup = () => undefined as void;
  before(() => {
    ({ dir, cleanup } = tempDir('bcr-'));
  });
  after(() => cleanup());

  it('readRolloutTail derives running / idle, usage, model, mode and plan progress', async () => {
    const f = path.join(dir, 'tail.jsonl');
    fs.writeFileSync(
      f,
      meta() +
        line('turn_context', { turn_id: 'turn-1', cwd: '/work/app', model: 'gpt-5.5', effort: 'high', approval_policy: 'never', sandbox_policy: { type: 'danger-full-access' } }) +
        taskStarted('turn-1') +
        line('response_item', { type: 'function_call', name: 'update_plan', arguments: JSON.stringify({ plan: [{ step: 'a', status: 'completed' }, { step: 'b', status: 'in_progress' }] }), call_id: 'x' }) +
        itemCompleted('turn-1', { type: 'CommandExecution', id: 'c', command: ['bash', '-lc', 'make'], cwd: '/w', status: 'completed', exit_code: 0, aggregated_output: '' }) +
        line('event_msg', { type: 'token_count', info: { total_token_usage: { input_tokens: 100, output_tokens: 20, total_tokens: 120 }, last_token_usage: { total_tokens: 50_000 }, model_context_window: 100_000 }, rate_limits: null }),
    );
    const running = await readRolloutTail(f);
    assert.ok(running);
    assert.equal(running.activeTurnId, 'turn-1');
    assert.equal(running.turnStartedAt, 1_765_447_200_000);
    assert.equal(running.model, 'gpt-5.5');
    assert.equal(running.mode, 'never');
    assert.equal(running.effort, 'high');
    assert.deepEqual(running.usage, { inputTokens: 100, outputTokens: 20, contextPercent: 50 });
    assert.deepEqual(running.progress, { done: 1, total: 2, current: 'b' });
    assert.equal(running.lastActivity, 'make');
    fs.appendFileSync(f, itemCompleted('turn-1', agentMsg('m', 'All done')) + taskComplete('turn-1', 'All done'));
    const idle = await readRolloutTail(f);
    assert.equal(idle?.activeTurnId, undefined);
    assert.equal(idle?.lastTurnStatus, 'completed');
    assert.equal(idle?.lastAgentMessage, 'All done');
    assert.equal(idle?.lastActivity, 'All done');
    assert.equal(await readRolloutTail(path.join(dir, 'missing.jsonl')), undefined);
  });

  it('RolloutTailer: scans silently, then emits appended events, across partial lines', async () => {
    const f = path.join(dir, 'live.jsonl');
    fs.writeFileSync(f, meta() + taskStarted('turn-1') + itemCompleted('turn-1', agentMsg('old', 'old message')));
    const events: RolloutEvent[] = [];
    const tailer = new RolloutTailer(f, (e) => events.push(e), { pollMs: 20 });
    await tailer.start();
    try {
      assert.equal(events.length, 0, 'initial scan is silent');
      assert.equal(tailer.state.activeTurnId, 'turn-1');
      const next = itemCompleted('turn-1', agentMsg('new', 'new message'));
      fs.appendFileSync(f, next.slice(0, 25));
      tailer.kick();
      await tick(80);
      assert.equal(events.length, 0, 'partial line held back');
      fs.appendFileSync(f, next.slice(25) + taskComplete('turn-1', 'new message'));
      await waitFor(() => events.some((e) => e.kind === 'turnEnded'), 3000, 'turn end');
      const item = events.find((e) => e.kind === 'item');
      assert.ok(item && item.kind === 'item');
      assert.equal(item.turnId, 'turn-1');
      assert.equal(item.item.id, 'new');
      assert.equal(item.item.text, 'new message');
      const end = events.find((e) => e.kind === 'turnEnded');
      assert.ok(end && end.kind === 'turnEnded');
      assert.equal(end.status, 'completed');
      assert.equal(end.lastAgentMessage, 'new message');

      // Rewritten (truncated) file: start over without replaying it as new events.
      events.length = 0;
      fs.writeFileSync(f, meta() + taskStarted('turn-9'));
      tailer.kick();
      await waitFor(() => tailer.state.activeTurnId === 'turn-9', 3000, 'reset');
      assert.equal(events.length, 0);
      fs.appendFileSync(f, line('event_msg', { type: 'turn_aborted', turn_id: 'turn-9', reason: 'interrupted' }));
      await waitFor(() => events.some((e) => e.kind === 'turnEnded' && e.status === 'interrupted'), 3000, 'abort');
    } finally {
      tailer.stop();
    }
  });

  it('RolloutTailer: legacy rollouts (no item_completed) emit message events per turn', async () => {
    const f = path.join(dir, 'legacy.jsonl');
    fs.writeFileSync(f, meta());
    const events: RolloutEvent[] = [];
    const tailer = new RolloutTailer(f, (e) => events.push(e), { pollMs: 20 });
    await tailer.start();
    try {
      fs.appendFileSync(
        f,
        taskStarted('turn-1') +
          line('event_msg', { type: 'user_message', message: 'question', images: null }) +
          line('event_msg', { type: 'agent_message', message: 'legacy answer' }) +
          taskComplete('turn-1', 'legacy answer'),
      );
      tailer.kick();
      await waitFor(() => events.some((e) => e.kind === 'turnEnded'), 3000, 'turn end');
      const items = events.filter((e): e is Extract<RolloutEvent, { kind: 'item' }> => e.kind === 'item');
      assert.deepEqual(
        items.map((e) => e.item.type),
        ['userMessage', 'agentMessage'],
      );
      // Modern rollouts write both; legacy duplicates are dropped there.
      events.length = 0;
      const f2 = path.join(dir, 'modern.jsonl');
      fs.writeFileSync(f2, meta());
      const ev2: RolloutEvent[] = [];
      const t2 = new RolloutTailer(f2, (e) => ev2.push(e), { pollMs: 20 });
      await t2.start();
      fs.appendFileSync(
        f2,
        taskStarted('turn-1') +
          line('event_msg', { type: 'agent_message', message: 'dup' }) +
          itemCompleted('turn-1', agentMsg('m1', 'dup')) +
          taskComplete('turn-1', 'dup'),
      );
      t2.kick();
      await waitFor(() => ev2.some((e) => e.kind === 'turnEnded'), 3000, 'modern end');
      t2.stop();
      assert.equal(ev2.filter((e) => e.kind === 'item').length, 1);
    } finally {
      tailer.stop();
    }
  });

  it('readRolloutMeta reads session_meta from plain and zstd rollouts', async () => {
    const plain = path.join(dir, `rollout-2026-12-11T10-00-00-${T1}.jsonl`);
    fs.writeFileSync(plain, meta('codex_vscode') + taskStarted('t'));
    assert.deepEqual(await readRolloutMeta(plain), { originator: 'codex_vscode', source: 'cli', cliVersion: '0.146.0', cwd: '/work/app' });
    if (typeof zlib.zstdCompressSync === 'function') {
      const zst = `${plain}.zst`;
      fs.writeFileSync(zst, zlib.zstdCompressSync(Buffer.from(meta('Codex Desktop') + taskStarted('t'))));
      assert.equal((await readRolloutMeta(zst))?.originator, 'Codex Desktop');
    }
    assert.equal(await readRolloutMeta(path.join(dir, 'nope.jsonl')), undefined);
  });

  it('findLiveRollout prefers the thread path and searches recent day directories', async () => {
    const home = path.join(dir, 'home');
    const day = sessionsDayDir(home, new Date());
    fs.mkdirSync(day, { recursive: true });
    const f = path.join(day, `rollout-2026-12-11T10-00-00-${T1}.jsonl`);
    fs.writeFileSync(f, meta());
    assert.equal(await findLiveRollout(home, T1, '/nonexistent/x.jsonl'), f);
    assert.equal(await findLiveRollout(home, T1, f), f);
    assert.equal(await findLiveRollout(home, 'other-thread'), undefined);
  });
});

describe('codex adapter: observed sessions from rollouts', () => {
  let h: Harness;
  let file = '';

  before(async () => {
    h = await startHarness({ threads: [] });
    const first = await h.env.control.waitProcess(1, 'stdio');
    await waitFor(() => h.adapter.info().available, 8000, 'available');
    // A thread another process (pid 777) is writing.
    const day = sessionsDayDir(h.env.codexHome, new Date());
    fs.mkdirSync(day, { recursive: true });
    file = path.join(day, `rollout-2026-12-11T10-00-00-${T1}.jsonl`);
    fs.writeFileSync(file, meta('codex_cli_rs') + line('turn_context', { turn_id: 'turn-1', model: 'gpt-5.5', approval_policy: 'untrusted' }) + taskStarted('turn-1'));
    fs.writeFileSync(h.env.seedFile, JSON.stringify({ threads: [threadFixture(T1, { path: file })] }));
    h.probe.holders.set(T1, [{ pid: 777 }]);
    // The seed changed after the server started: restart discovery through a fresh server.
    first.exit(1);
    await waitFor(() => h.hub.getSession(`codex:${T1}`)?.control === 'observed', 10_000, 'observed');
  });

  after(async () => {
    await h.dispose();
  });

  it('shows rollout state for observed threads', async () => {
    await waitFor(() => h.hub.getSession(`codex:${T1}`)?.status === 'running', 3000, 'running');
    const s = h.hub.getSession(`codex:${T1}`);
    assert.equal(s?.model, 'gpt-5.5');
    assert.equal(s?.mode, 'untrusted');
    assert.equal(s?.origin, 'cli');
  });

  it('tails watched observed threads into the transcript and notices turn completion', async () => {
    const sid = `codex:${T1}`;
    h.hub.subscribe(h.conn, sid);
    await tick(150);
    h.conn.clear();
    fs.appendFileSync(file, itemCompleted('turn-1', agentMsg('m1', 'Observed answer')) + taskComplete('turn-1', 'Observed answer'));
    await waitFor(() => h.conn.of('item.added').some((e) => e.item.id === 'turn-1:m1'), 5000, 'tailed item');
    const item = h.conn.of('item.added').find((e) => e.item.id === 'turn-1:m1')?.item;
    assert.equal(item?.kind, 'assistant');
    assert.equal(item?.text, 'Observed answer');
    await waitFor(() => h.hub.getSession(sid)?.status === 'idle', 3000, 'idle');
    await waitFor(() => h.conn.of('notice').some((n) => n.kind === 'turn_complete' && n.sessionId === sid), 3000, 'notice');
    assert.equal(h.conn.of('notice').find((n) => n.sessionId === sid)?.body, 'Observed answer');
    h.hub.unsubscribe(h.conn, sid);
  });

  it('an observed "ultra" turn that delegates: effort, ultracode and the agents cards from the rollout', async () => {
    const sid = `codex:${T1}`;
    const agent = '019c3333-0000-7000-8000-0000000000d1';
    h.hub.subscribe(h.conn, sid);
    await tick(150);
    h.conn.clear();
    const collab = (id: string, tool: string, states: Json): Json => ({
      type: 'CollabAgentToolCall',
      id,
      tool,
      status: 'completed',
      sender_thread_id: T1,
      receiver_thread_ids: [agent],
      receiver_agents: [{ thread_id: agent, agent_nickname: 'Hypatia', agent_role: 'explorer' }],
      prompt: tool === 'spawn_agent' ? 'Map the parser module' : null,
      model: null,
      reasoning_effort: null,
      agents_states: states,
    });
    fs.appendFileSync(
      file,
      line('turn_context', { turn_id: 'turn-2', model: 'gpt-5.6-sol', approval_policy: 'untrusted', effort: 'ultra' }) +
        taskStarted('turn-2') +
        itemCompleted('turn-2', collab('sp1', 'spawn_agent', { [agent]: { status: 'pending_init', message: null } })) +
        itemCompleted('turn-2', collab('wt1', 'wait', { [agent]: { status: 'completed', message: 'Parser mapped' } })) +
        taskComplete('turn-2', 'Done'),
    );
    await waitFor(() => h.hub.getSession(sid)?.effort === 'ultra', 5000, 'ultra effort');
    const s = h.hub.getSession(sid);
    assert.equal(s?.ultracode, true, 'observed ultra turns show as ultracode');
    assert.equal(s?.capabilities.ultracode, false, 'but only Baton-run threads can switch it');
    assert.equal(s?.capabilities.setEffort, false);
    const cards = (): TranscriptItemLike[] => h.conn.events.filter((e) => e.event === 'item.added' || e.event === 'item.updated').map((e) => (e.data as { item: TranscriptItemLike }).item);
    await waitFor(() => cards().some((i) => i.id === 'turn-2:agents' && i.tool?.orchestration?.status === 'completed'), 5000, 'completed agents card');
    const last = cards().filter((i) => i.id === 'turn-2:agents').at(-1);
    assert.equal(last?.tool?.kind, 'workflow');
    assert.deepEqual(last?.tool?.orchestration?.agents.map((a) => [a.label, a.status, a.activity]), [['Hypatia (explorer)', 'done', 'Parser mapped']]);
    assert.equal(h.conn.of('item.added').filter((e) => e.item.id === 'turn-2:agents').length, 1);
    const spawn = cards().filter((i) => i.id === 'turn-2:sp1').at(-1);
    assert.equal(spawn?.tool?.kind, 'task');
    assert.equal(spawn?.tool?.orchestration?.status, 'completed', 'the spawn card follows the agent to the end');
    h.hub.unsubscribe(h.conn, sid);
  });
});

interface TranscriptItemLike {
  id: string;
  tool?: { kind: string; orchestration?: { status: string; agents: { label: string; status: string; activity?: string }[] } };
}
