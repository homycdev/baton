/**
 * Effort and ultracode on sessions Baton runs, queued messages, and Workflow / Agent cards through the
 * adapter (fake Agent SDK, synthetic transcripts and run folders; no Claude Code process).
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, afterEach, describe, it } from 'node:test';
import { ClaudeAdapter, type ClaudeAdapterOptions } from '../../adapters/claude/index.js';
import { Hub } from '../../hub.js';
import { BatonError, type Session, type TranscriptItem } from '../../protocol.js';
import {
  FakePresence,
  FakeSdk,
  RecordingConnection,
  appendLines,
  assistantLine,
  envelope,
  fakeProbe,
  journalLine,
  peerOrigin,
  peerUserLine,
  queuedLine,
  simpleConversation,
  taskNotificationText,
  tempDir,
  toolResultLine,
  userLine,
  waitFor,
  workflowScript,
  writeLines,
  type Ctx,
} from './helpers.js';

const HOUR = 3_600_000;
const SECRET = 'SYNTHETIC-SUBAGENT-PROMPT-never-on-the-phone';
const t = tempDir('bte-');
after(t.cleanup);
let counter = 0;

interface Env {
  root: string;
  home: string;
  cwd: string;
  sdk: FakeSdk;
  hub: Hub;
  conn: RecordingConnection;
  adapter: ClaudeAdapter;
  alive: Set<number>;
}

async function makeEnv(extra: Partial<ClaudeAdapterOptions> = {}, setup?: (env: { home: string; cwd: string; sdk: FakeSdk }) => void): Promise<Env> {
  const root = path.join(t.dir, `env${++counter}`);
  const home = path.join(root, 'claude-home');
  const cwd = path.join(root, 'project');
  fs.mkdirSync(path.join(home, 'projects'), { recursive: true });
  fs.mkdirSync(path.join(home, 'sessions'), { recursive: true });
  fs.mkdirSync(cwd, { recursive: true });
  fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ projects: { [cwd]: { hasTrustDialogAccepted: true } } }));
  const sdk = new FakeSdk();
  setup?.({ home, cwd, sdk });
  const alive = new Set<number>();
  const adapter = new ClaudeAdapter({
    presence: new FakePresence(true),
    hookHoldMs: 60_000,
    claudeHome: home,
    sdk,
    processProbe: fakeProbe(alive),
    cliVersionProbe: async () => '2.1.341',
    sessionEnv: async () => ({ PATH: '/usr/bin:/bin', HOME: root }),
    pollMs: HOUR,
    tailPollMs: HOUR,
    historyRescanMs: HOUR,
    watchFiles: false,
    ultracode: true,
    ...extra,
  });
  const hub = new Hub();
  const conn = new RecordingConnection();
  hub.attach(conn);
  hub.registerAdapter(adapter);
  await adapter.init(hub);
  return { root, home, cwd, sdk, hub, conn, adapter, alive };
}

function session(env: Env, id: string): Session {
  const s = env.hub.getSession(id);
  assert.ok(s, `session ${id}`);
  return s;
}

const flush = () => new Promise((r) => setImmediate(r));

function projectFile(home: string, cwd: string, id: string): string {
  return path.join(home, 'projects', cwd.replace(/[^a-zA-Z0-9]/g, '-'), `${id}.jsonl`);
}

function lastUpdate(env: Env, id: string): TranscriptItem | undefined {
  return env.conn.of('item.updated').filter((e) => e.item.id === id).at(-1)?.item;
}

function isConflict(e: unknown): boolean {
  return e instanceof BatonError && e.code === 'conflict';
}

describe('effort and ultracode on sessions Baton runs', () => {
  let env: Env;
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('offers efforts and ultracode, and starts with both', async () => {
    env = await makeEnv({}, ({ sdk }) => {
      sdk.defaultEffortValue = 'medium';
    });
    const info = env.adapter.info();
    assert.deepEqual(info.efforts, ['low', 'medium', 'high', 'xhigh', 'max']);
    assert.equal(info.defaultEffort, 'medium');
    assert.equal(info.ultracode, true);
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Audit the code base', effort: 'high', ultracode: true });
    const q = env.sdk.last();
    assert.equal(q.options.effort, 'high');
    assert.deepEqual(q.options.settings, { ultracode: true });
    assert.equal(s.effort, 'high');
    assert.equal(s.ultracode, true);
    assert.equal(s.capabilities.setEffort, true);
    assert.equal(s.capabilities.ultracode, true);
    // The CLI reports the level it will really use (e.g. capped for the model); ultracode is confirmed once.
    q.emit({ type: 'system', subtype: 'init', model: 'claude-opus-4-5', permissionMode: 'default', claude_code_version: '2.1.341', effort: 'xhigh', uuid: 'i1', session_id: s.nativeId });
    await waitFor(() => session(env, s.id).effort === 'xhigh', 2000, 'reported effort');
    q.emit({ type: 'system', subtype: 'init', model: 'claude-opus-4-5', permissionMode: 'default', claude_code_version: '2.1.341', uuid: 'i2', session_id: s.nativeId });
    await flush();
    assert.deepEqual(q.flagSettings, [{ ultracode: true }]);
    assert.equal(session(env, s.id).ultracode, true);
  });

  it('says so when Claude Code cannot turn ultracode on for the account or model', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Audit', ultracode: true });
    const q = env.sdk.last();
    q.refuseFlags = (f) => (f.ultracode ? 'apply_flag_settings: ultracode is not available for this session (dynamic workflows are off)' : undefined);
    q.emit({ type: 'system', subtype: 'init', model: 'claude-haiku-4-5', permissionMode: 'default', claude_code_version: '2.1.341', uuid: 'i1', session_id: s.nativeId });
    await waitFor(() => session(env, s.id).ultracode === false, 2000, 'ultracode off');
    const notice = env.conn.of('notice').find((x) => x.title.startsWith('Ultracode is off'));
    assert.match(notice?.body ?? '', /dynamic workflows are off/);
  });

  it('changes effort and ultracode as session settings from the next turn', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Plan the release' });
    const q = env.sdk.last();
    assert.equal('settings' in q.options, false, 'no ultracode unless asked');
    assert.equal(q.options.effort, undefined);
    await env.adapter.setEffort(s.nativeId, 'low');
    await env.adapter.setUltracode(s.nativeId, true);
    await env.adapter.setEffort(s.nativeId, 'max'); // keeps ultracode on, which an effort change alone would turn off
    await env.adapter.setUltracode(s.nativeId, false);
    await env.adapter.setEffort(s.nativeId, 'medium');
    assert.deepEqual(q.flagSettings, [
      { effortLevel: 'low' },
      { ultracode: true },
      { effortLevel: 'max', ultracode: true },
      { ultracode: false },
      { effortLevel: 'medium' },
    ]);
    await flush();
    assert.equal(session(env, s.id).effort, 'medium');
    assert.equal(session(env, s.id).ultracode, false);

    q.refuseFlags = (f) => (f.ultracode ? 'apply_flag_settings: ultracode is not available for this session' : undefined);
    await assert.rejects(env.adapter.setUltracode(s.nativeId, true), (e: unknown) => isConflict(e) && /not available for this session/.test((e as Error).message));
    await flush();
    assert.equal(session(env, s.id).ultracode, false, 'a refused change changes nothing');

    await assert.rejects(env.adapter.setEffort(s.nativeId, 'turbo'), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await assert.rejects(env.adapter.setUltracode(s.nativeId, 'yes' as unknown as boolean), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
  });

  it('applies settings chosen while a session sleeps when it next starts', async () => {
    env = await makeEnv();
    const SID = 'cccccccc-0000-4000-8000-000000000001';
    writeLines(projectFile(env.home, env.cwd, SID), simpleConversation({ sessionId: SID, cwd: env.cwd }));
    await env.adapter.refresh();
    await env.adapter.takeover(SID);
    await env.adapter.setUltracode(SID, true);
    await env.adapter.setEffort(SID, 'xhigh');
    assert.equal(env.sdk.queries.length, 0, 'nothing started');
    await env.adapter.send(SID, 'continue');
    const q = env.sdk.last();
    assert.equal(q.options.resume, SID);
    assert.equal(q.options.effort, 'xhigh');
    assert.deepEqual(q.options.settings, { ultracode: true });
    assert.deepEqual(q.flagSettings, []);
  });

  it('refuses where it cannot apply', async () => {
    env = await makeEnv({ ultracode: false });
    assert.equal(env.adapter.info().ultracode, false);
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: 'x', ultracode: true }), (e: unknown) => e instanceof BatonError && e.code === 'unsupported');
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Fix the bug', effort: 'low' });
    assert.equal(s.capabilities.ultracode, false);
    assert.equal(s.capabilities.setEffort, true);
    await assert.rejects(env.adapter.setUltracode(s.nativeId, true), (e: unknown) => e instanceof BatonError && e.code === 'unsupported');
    const PAST = 'cccccccc-0000-4000-8000-000000000002';
    writeLines(projectFile(env.home, env.cwd, PAST), simpleConversation({ sessionId: PAST, cwd: env.cwd }));
    await env.adapter.refresh();
    assert.equal(session(env, `claude:${PAST}`).capabilities.setEffort, false);
    await assert.rejects(env.adapter.setEffort(PAST, 'high'), (e: unknown) => e instanceof BatonError && e.code === 'not_controllable');
  });

  it('marks messages sent while Claude works as queued', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Long task' });
    env.hub.subscribe(env.conn, s.id);
    await env.adapter.send(s.nativeId, 'and update the changelog');
    const q = env.sdk.last();
    q.emit({ type: 'result', subtype: 'success', is_error: false, result: 'ok', session_id: s.nativeId, uuid: 'r1' });
    await waitFor(() => session(env, s.id).status === 'idle', 2000, 'idle');
    await env.adapter.send(s.nativeId, 'thanks, now commit');
    const users = env.conn.of('item.added').filter((e) => e.item.kind === 'user').map((e) => [e.item.text, e.item.via ?? null]);
    assert.deepEqual(users, [
      ['and update the changelog', 'queued'],
      ['thanks, now commit', null],
    ]);
  });

  it('shows a message sent while Claude worked once when the chat is opened again, where Claude took it in', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Run the test suite' });
    const q = env.sdk.last();
    await env.adapter.send(s.nativeId, 'and update the changelog');
    await waitFor(() => q.inputs.length === 2, 2000, 'both messages');
    const prompt = String(q.inputs[0]!.uuid);
    const sentAt = Date.now();
    // Claude Code's transcript: the prompt under its id, a long test run, the message taken in three minutes
    // later (a queued line with an id of its own), then the reply.
    const ctx: Ctx = { sessionId: s.nativeId, cwd: env.cwd };
    const when = (line: string, ms: number) => JSON.stringify({ ...(JSON.parse(line) as object), timestamp: new Date(ms).toISOString() });
    writeLines(projectFile(env.home, env.cwd, s.nativeId), [
      when(userLine(ctx, prompt, 'Run the test suite', 0), sentAt - 1000),
      when(assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_t', name: 'Bash', input: { command: 'npm test' } }, 0, 0), sentAt - 900),
      when(queuedLine(ctx, 'q-cli', 'and update the changelog', 0), sentAt + 180_000),
      when(toolResultLine(ctx, 'u-2', 'toolu_t', 'Tests: 12 passed', 0), sentAt + 181_000),
      when(assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Tests pass; changelog updated.' }, 0, 0, { stop: 'end_turn' }), sentAt + 200_000),
    ]);
    const page = await env.adapter.loadTranscript(s.nativeId, 50);
    assert.deepEqual(
      page.items.filter((i) => i.kind === 'user').map((i) => [i.id, i.text, i.via ?? null]),
      [
        [prompt, 'Run the test suite', null],
        ['q-cli', 'and update the changelog', 'queued'],
      ],
    );
    assert.equal(page.items.at(-1)?.text, 'Tests pass; changelog updated.', 'nothing after the reply');
  });

  it('turning ultracode off just as the process reports in leaves it off', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Audit', ultracode: true });
    const q = env.sdk.last();
    // A settings change reaches Claude Code at once and is answered a moment later.
    q.applyFlagSettings = (f) => {
      q.flagSettings.push(f);
      return new Promise<void>((r) => setTimeout(r, 50));
    };
    const off = env.adapter.setUltracode(s.nativeId, false);
    q.emit({ type: 'system', subtype: 'init', model: 'claude-opus-4-5', permissionMode: 'default', claude_code_version: '2.1.341', uuid: 'i1', session_id: s.nativeId });
    await off;
    await new Promise((r) => setTimeout(r, 100));
    assert.deepEqual(q.flagSettings, [{ ultracode: false }], 'not turned back on');
    assert.equal(session(env, s.id).ultracode, false);
  });

  it('reads the default effort from the environment and the user settings', async () => {
    const prev = process.env.CLAUDE_CODE_EFFORT_LEVEL;
    try {
      delete process.env.CLAUDE_CODE_EFFORT_LEVEL;
      env = await makeEnv({ sdk: undefined }, ({ home }) => fs.writeFileSync(path.join(home, 'settings.json'), JSON.stringify({ effortLevel: 'high' })));
      assert.equal(env.adapter.info().defaultEffort, 'high');
      await env.adapter.dispose();
      process.env.CLAUDE_CODE_EFFORT_LEVEL = 'low';
      env = await makeEnv({}, ({ sdk }) => {
        sdk.defaultEffortValue = 'max';
      });
      assert.equal(env.adapter.info().defaultEffort, 'low', 'the environment overrides settings');
      await env.adapter.dispose();
      delete process.env.CLAUDE_CODE_EFFORT_LEVEL;
      env = await makeEnv();
      assert.equal(env.adapter.info().defaultEffort, undefined, "left to the model's default");
    } finally {
      if (prev === undefined) delete process.env.CLAUDE_CODE_EFFORT_LEVEL;
      else process.env.CLAUDE_CODE_EFFORT_LEVEL = prev;
    }
  });
});

describe('workflow and agent cards of sessions Baton runs', () => {
  let env: Env;
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('shows a workflow live from its run folder and keeps the process up while it runs', async () => {
    env = await makeEnv({ maxManaged: 1 });
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Audit with agents', ultracode: true });
    env.hub.subscribe(env.conn, s.id);
    const q = env.sdk.last();
    const base = { parent_tool_use_id: null, session_id: s.nativeId };
    const script = workflowScript('audit', ['Scan', 'Report']);
    q.emit({ ...base, type: 'assistant', uuid: 'a1', message: { id: 'msg_W', content: [{ type: 'tool_use', id: 'toolu_wf', name: 'Workflow', input: { script } }] } });
    await waitFor(() => env.conn.of('item.added').some((e) => e.item.id === 'toolu_wf'), 2000, 'card');
    const added = env.conn.of('item.added').find((e) => e.item.id === 'toolu_wf')!.item;
    assert.equal(added.tool?.kind, 'workflow');
    assert.equal(added.tool?.title, 'Workflow: audit');
    assert.deepEqual(added.tool?.orchestration?.phases.map((p) => [p.title, p.status]), [['Scan', 'pending'], ['Report', 'pending']]);
    const runId = 'wf_feed0001-abc';
    q.emit({ ...base, type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_wf', content: 'Workflow launched in the background' }] }, tool_use_result: { status: 'async_launched', taskId: 'wt1', taskType: 'local_workflow', workflowName: 'audit', runId } });
    q.emit({ type: 'system', subtype: 'task_started', task_id: 'wt1', tool_use_id: 'toolu_wf', task_type: 'local_workflow', workflow_name: 'audit', description: 'audit', uuid: 'ts1', session_id: s.nativeId });
    q.emit({ type: 'result', subtype: 'success', is_error: false, result: 'Launched.', session_id: s.nativeId, uuid: 'r1' });
    await waitFor(() => session(env, s.id).status === 'idle', 2000, 'idle while the workflow runs');
    const launched = lastUpdate(env, 'toolu_wf')!;
    assert.equal(launched.tool?.status, 'ok');
    assert.equal(launched.tool?.orchestration?.status, 'running');

    // Claude Code writes the transcript and the run folder; the next tick reads them.
    const transcript = projectFile(env.home, env.cwd, s.nativeId);
    writeLines(transcript, [userLine({ sessionId: s.nativeId, cwd: env.cwd }, 'u-1', 'Audit with agents', 0)]);
    const run = path.join(transcript.slice(0, -'.jsonl'.length), 'subagents', 'workflows', runId);
    fs.mkdirSync(run, { recursive: true });
    fs.writeFileSync(
      path.join(run, 'journal.jsonl'),
      [journalLine({ type: 'launched' }), journalLine({ type: 'started', agentId: 'a1111111111111111', key: 'v1:a', label: 'Scan the API', phase: 'Scan' })].join('\n') + '\n',
    );
    const agentCtx: Ctx = { sessionId: s.nativeId, cwd: env.cwd };
    writeLines(path.join(run, 'agent-a1111111111111111.jsonl'), [
      userLine(agentCtx, 'ag-u', SECRET, 1, { isSidechain: true }),
      assistantLine(agentCtx, 'ag-a', 'msg_ag', { type: 'tool_use', id: 'toolu_s', name: 'Bash', input: { command: 'npm audit' } }, 0, 2),
    ]);
    await env.adapter.refresh();
    let o = lastUpdate(env, 'toolu_wf')?.tool?.orchestration;
    assert.equal(o?.agentsTotal, 1);
    assert.equal(o?.agents[0]?.activity, 'npm audit');
    assert.deepEqual(o?.phases.map((p) => [p.title, p.status, p.done, p.total]), [['Scan', 'running', 0, 1], ['Report', 'pending', 0, 0]]);
    const page = await env.adapter.loadTranscript(s.nativeId, 50);
    assert.equal(page.items.find((i) => i.id === 'toolu_wf')?.tool?.orchestration?.agents[0]?.label, 'Scan the API', 'a snapshot carries the live detail');

    // The idle session is not put to sleep for another one while its workflow runs.
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: 'Second' }), isConflict);

    q.emit({ type: 'system', subtype: 'task_notification', task_id: 'wt1', tool_use_id: 'toolu_wf', status: 'completed', output_file: '/tmp/o', summary: 'Audit finished', uuid: 'tn1', session_id: s.nativeId });
    fs.appendFileSync(path.join(run, 'journal.jsonl'), `${journalLine({ type: 'result', agentId: 'a1111111111111111', key: 'v1:a', result: { text: SECRET } })}\n`);
    await waitFor(() => lastUpdate(env, 'toolu_wf')?.tool?.orchestration?.status === 'completed', 2000, 'completed card');
    await env.adapter.refresh();
    o = lastUpdate(env, 'toolu_wf')?.tool?.orchestration;
    assert.equal(o?.agents[0]?.status, 'done');
    assert.equal(o?.agentsDone, 1);
    const second = await env.adapter.start({ cwd: env.cwd, prompt: 'Second' });
    assert.equal(second.status, 'running', 'with the workflow done, the idle session could sleep');
    assert.ok(!JSON.stringify(env.conn.events).includes(SECRET), "nothing from an agent's prompt or result reached the phone");
  });

  it('shows an Agent call with its sub-agent activity, at most about once a second', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Explore' });
    env.hub.subscribe(env.conn, s.id);
    const q = env.sdk.last();
    const base = { parent_tool_use_id: null, session_id: s.nativeId };
    // The call's own input is the main conversation's (shown as the tool's input, as before); what the
    // sub-agent itself writes reaches the phone only as one short activity line.
    q.emit({ ...base, type: 'assistant', uuid: 'a1', message: { id: 'msg_A', content: [{ type: 'tool_use', id: 'toolu_ag', name: 'Agent', input: { description: 'Explore the repo', prompt: 'Look around', subagent_type: 'Explore' } }] } });
    await waitFor(() => env.conn.of('item.added').some((e) => e.item.id === 'toolu_ag'), 2000, 'agent card');
    const sub = (n: number, block: Record<string, unknown>) =>
      q.emit({ type: 'assistant', parent_tool_use_id: 'toolu_ag', session_id: s.nativeId, uuid: `sa${n}`, message: { id: `msg_s${n}`, content: [block], usage: { input_tokens: 1000 * n, output_tokens: 10 } } });
    sub(1, { type: 'tool_use', id: 'ts1', name: 'Grep', input: { pattern: 'TODO' } });
    await waitFor(() => lastUpdate(env, 'toolu_ag')?.tool?.orchestration?.agents[0]?.activity === 'Search "TODO"', 2000, 'first activity');
    const count = env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_ag').length;
    sub(2, { type: 'tool_use', id: 'ts2', name: 'Read', input: { file_path: path.join(env.cwd, 'src', 'a.ts') } });
    sub(3, { type: 'text', text: `Found the entry point ${'and much more '.repeat(20)}${SECRET}` });
    await flush();
    assert.equal(env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_ag').length, count, 'held back within the second');
    await waitFor(() => (lastUpdate(env, 'toolu_ag')?.tool?.orchestration?.agents[0]?.activity ?? '').startsWith('Found the entry point'), 3000, 'trailing update');
    assert.ok(lastUpdate(env, 'toolu_ag')!.tool!.orchestration!.agents[0]!.activity!.length <= 120);
    assert.equal(env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_ag').length, count + 1, 'one update for both');
    assert.equal(lastUpdate(env, 'toolu_ag')?.tool?.orchestration?.agents[0]?.tokens, 3010);
    q.emit({ ...base, type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_ag', content: [{ type: 'text', text: 'Report' }] }] }, tool_use_result: { status: 'completed', agentId: 'a1', totalTokens: 52000, totalDurationMs: 9000, totalToolUseCount: 3, content: [], prompt: SECRET } });
    await waitFor(() => lastUpdate(env, 'toolu_ag')?.tool?.orchestration?.status === 'completed', 2000, 'done');
    const done = lastUpdate(env, 'toolu_ag')!.tool!.orchestration!;
    assert.equal(done.agents[0]?.status, 'done');
    assert.equal(done.agents[0]?.tokens, 52000);
    assert.equal(done.agentsDone, 1);
    assert.ok(!JSON.stringify(env.conn.events).includes(SECRET));
  });

  it('ends running cards when the process goes away', async () => {
    env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Work in the background' });
    env.hub.subscribe(env.conn, s.id);
    const q = env.sdk.last();
    const base = { parent_tool_use_id: null, session_id: s.nativeId };
    q.emit({ ...base, type: 'assistant', uuid: 'a1', message: { id: 'msg_B', content: [{ type: 'tool_use', id: 'toolu_bg', name: 'Agent', input: { description: 'Background check', run_in_background: true } }] } });
    q.emit({ ...base, type: 'user', message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_bg', content: 'started' }] }, tool_use_result: { status: 'async_launched', agentId: 'a2', description: 'Background check', prompt: 'x', outputFile: '/tmp/o' } });
    await waitFor(() => lastUpdate(env, 'toolu_bg')?.tool?.status === 'ok', 2000, 'launched');
    assert.equal(lastUpdate(env, 'toolu_bg')?.tool?.orchestration?.status, 'running');
    q.fail(new Error('the process crashed'));
    await waitFor(() => lastUpdate(env, 'toolu_bg')?.tool?.orchestration?.status === 'cancelled', 2000, 'cancelled card');
    assert.equal(lastUpdate(env, 'toolu_bg')?.tool?.orchestration?.agents[0]?.status, 'failed');
  });
});

describe('observed sessions', () => {
  const LIVE = 'dddddddd-0000-4000-8000-000000000001';
  const OLD = 'dddddddd-0000-4000-8000-000000000002';
  let env: Env;
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('streams nudges, queued messages and workflow progress of a watched session', async () => {
    const cwd = '/work/observed';
    const ctx: Ctx = { sessionId: LIVE, cwd, entrypoint: 'claude-desktop' };
    const runId = 'wf_0b5e7ed0-001';
    let transcript = '';
    env = await makeEnv({}, ({ home }) => {
      fs.writeFileSync(
        path.join(home, 'sessions', '777.json'),
        JSON.stringify({ pid: 777, sessionId: LIVE, cwd, startedAt: Date.now() - 60_000, version: '2.1.345', kind: 'interactive', entrypoint: 'claude-desktop', status: 'busy' }),
      );
      transcript = projectFile(home, cwd, LIVE);
      writeLines(transcript, [
        userLine(ctx, 'u-1', 'Review the whole repo', 0),
        assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_wf', name: 'Workflow', input: { script: workflowScript('review', ['Read', 'Judge']) } }, 0, 1, { stop: 'tool_use', extra: { effort: 'high' } }),
        toolResultLine(ctx, 'u-2', 'toolu_wf', 'launched', 2, { toolUseResult: { status: 'async_launched', taskId: 'wr1', runId, workflowName: 'review' } }),
      ]);
      const run = path.join(transcript.slice(0, -'.jsonl'.length), 'subagents', 'workflows', runId);
      fs.mkdirSync(run, { recursive: true });
      fs.writeFileSync(path.join(run, 'journal.jsonl'), `${journalLine({ type: 'launched' })}\n${journalLine({ type: 'started', agentId: 'a1000000000000001', label: 'Read module A', phase: 'Read' })}\n`);
    });
    env.alive.add(777);
    await env.adapter.refresh();
    const sid = `claude:${LIVE}`;
    const s = session(env, sid);
    assert.equal(s.control, 'observed');
    assert.equal(s.effort, 'high', 'the effort its last reply used');
    assert.equal(s.capabilities.setEffort, false);
    env.hub.subscribe(env.conn, sid);
    const page = await env.adapter.loadTranscript(LIVE, 50);
    const card = page.items.find((i) => i.id === 'toolu_wf')?.tool?.orchestration;
    assert.equal(card?.name, 'review');
    assert.equal(card?.agentsTotal, 1);
    assert.equal(card?.agents[0]?.label, 'Read module A');

    const run = path.join(transcript.slice(0, -'.jsonl'.length), 'subagents', 'workflows', runId);
    fs.appendFileSync(path.join(run, 'journal.jsonl'), `${journalLine({ type: 'result', agentId: 'a1000000000000001', result: {} })}\n${journalLine({ type: 'started', agentId: 'a1000000000000002', label: 'Judge module A', phase: 'Judge' })}\n`);
    appendLines(transcript, [
      queuedLine(ctx, 'q-1', 'focus on security', 3),
      queuedLine(ctx, 'q-n', envelope('Baton', 'skip the docs folder'), 4, { origin: peerOrigin('Baton', 'skip the docs folder') }),
    ]);
    await env.adapter.refresh();
    const added = env.conn.of('item.added').filter((e) => e.sessionId === sid).map((e) => [e.item.id, e.item.via ?? null, e.item.from ?? null, e.item.text]);
    assert.deepEqual(added, [
      ['q-1', 'queued', null, 'focus on security'],
      ['q-n', 'nudge', 'Baton', 'skip the docs folder'],
    ]);
    let o = lastUpdate(env, 'toolu_wf')?.tool?.orchestration;
    assert.deepEqual(o?.phases.map((p) => [p.title, p.status, p.done, p.total]), [['Read', 'done', 1, 1], ['Judge', 'running', 0, 1]]);
    const updates = env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_wf').length;
    await env.adapter.refresh();
    assert.equal(env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_wf').length, updates, 'unchanged cards are not resent');

    appendLines(transcript, [
      userLine(ctx, 'u-3', taskNotificationText('wr1', 'toolu_wf', 'completed', 'Review done'), 30, { origin: { kind: 'task-notification' } }),
      peerUserLine(ctx, 'u-4', 'Baton', 'great, open a PR', 40),
    ]);
    await env.adapter.refresh();
    o = lastUpdate(env, 'toolu_wf')?.tool?.orchestration;
    assert.equal(o?.status, 'completed');
    assert.deepEqual(o?.agents.map((a) => a.status), ['done', 'done'], 'an agent whose result is not read yet ended with the completed run');
    const last = env.conn.of('item.added').filter((e) => e.sessionId === sid).at(-1)?.item;
    assert.deepEqual([last?.id, last?.via, last?.from, last?.text], ['u-4', 'nudge', 'Baton', 'great, open a PR']);
  });

  it('shows a run cut short when its session is gone', async () => {
    const cwd = '/work/old';
    const ctx: Ctx = { sessionId: OLD, cwd };
    env = await makeEnv({}, ({ home }) => {
      const file = projectFile(home, cwd, OLD);
      writeLines(file, [
        userLine(ctx, 'u-1', 'Run the agents', 0),
        assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_wf', name: 'Workflow', input: { name: 'deep-research' } }, 0, 1, { stop: 'tool_use' }),
        toolResultLine(ctx, 'u-2', 'toolu_wf', 'launched', 2, { toolUseResult: { status: 'async_launched', taskId: 'w9', runId: 'wf_00000000-dead', workflowName: 'deep-research' } }),
      ]);
      const run = path.join(file.slice(0, -'.jsonl'.length), 'subagents', 'workflows', 'wf_00000000-dead');
      fs.mkdirSync(run, { recursive: true });
      const journal = path.join(run, 'journal.jsonl');
      fs.writeFileSync(journal, `${journalLine({ type: 'launched' })}\n${journalLine({ type: 'started', agentId: 'a2000000000000001', label: 'Search', phase: 'Search' })}\n`);
      const old = new Date(Date.now() - HOUR);
      fs.utimesSync(journal, old, old);
    });
    await env.adapter.refresh();
    assert.equal(session(env, `claude:${OLD}`).control, 'history');
    assert.equal(session(env, `claude:${OLD}`).effort, undefined, 'nothing runs in a past session');
    const page = await env.adapter.loadTranscript(OLD, 50);
    const card = page.items.find((i) => i.id === 'toolu_wf');
    assert.equal(card?.tool?.title, 'Workflow: deep-research');
    assert.equal(card?.tool?.orchestration?.status, 'cancelled');
    assert.equal(card?.tool?.orchestration?.agents[0]?.status, 'failed');
  });
});
