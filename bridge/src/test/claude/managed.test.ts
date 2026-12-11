import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, afterEach, beforeEach, describe, it } from 'node:test';
import type { CanUseTool, PermissionResult } from '@anthropic-ai/claude-agent-sdk';
import { ClaudeAdapter, type ClaudeAdapterOptions } from '../../adapters/claude/index.js';
import { Hub } from '../../hub.js';
import { BatonError, type Session } from '../../protocol.js';
import { FakePresence, FakeSdk, RecordingConnection, fakeProbe, tempDir, waitFor, writeLines, simpleConversation } from './helpers.js';

const HOUR = 3_600_000;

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

const t = tempDir('btm-');
after(t.cleanup);
let counter = 0;

async function makeEnv(extra: Partial<ClaudeAdapterOptions> = {}): Promise<Env> {
  const root = path.join(t.dir, `env${++counter}`);
  const home = path.join(root, 'claude-home');
  const cwd = path.join(root, 'project');
  fs.mkdirSync(path.join(home, 'projects'), { recursive: true });
  fs.mkdirSync(path.join(home, 'sessions'), { recursive: true });
  fs.mkdirSync(cwd, { recursive: true });
  // The user trusted the project folder in Claude Code (its global config, read for workspace trust).
  fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ projects: { [cwd]: { hasTrustDialogAccepted: true } } }));
  const sdk = new FakeSdk();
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

function canUse(env: Env): CanUseTool {
  const fn = env.sdk.last().options.canUseTool;
  assert.ok(fn, 'canUseTool is wired');
  return fn;
}

function askTool(env: Env, toolName: string, input: Record<string, unknown>, opts: { requestId: string; toolUseID?: string; suggestions?: unknown[]; signal?: AbortSignal }): Promise<PermissionResult> {
  return Promise.resolve(
    canUse(env)(toolName, input, {
      signal: opts.signal ?? new AbortController().signal,
      toolUseID: opts.toolUseID ?? `toolu_${opts.requestId}`,
      requestId: opts.requestId,
      ...(opts.suggestions ? { suggestions: opts.suggestions as never } : {}),
    }) as Promise<PermissionResult>,
  );
}

describe('managed sessions', () => {
  let env: Env;
  beforeEach(async () => {
    env = await makeEnv();
  });
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('starts with CLI-parity options and runs the first prompt', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Add a README with setup steps', mode: 'acceptEdits', model: 'opus', effort: 'high' });
    assert.equal(s.control, 'managed');
    assert.equal(s.origin, 'baton');
    assert.equal(s.status, 'running');
    assert.equal(s.title, 'Add a README with setup steps');
    assert.equal(s.mode, 'acceptEdits');
    assert.equal(s.capabilities.send, true);
    assert.equal(s.capabilities.takeover, false);
    const q = env.sdk.last();
    const o = q.options;
    assert.equal(o.cwd, env.cwd);
    assert.equal(o.sessionId, s.nativeId);
    assert.equal(o.resume, undefined);
    assert.deepEqual(o.settingSources, ['user', 'project', 'local']);
    assert.deepEqual(o.systemPrompt, { type: 'preset', preset: 'claude_code' });
    assert.equal(o.permissionMode, 'acceptEdits');
    assert.equal(o.includePartialMessages, true);
    assert.equal(o.model, 'opus');
    assert.equal(o.effort, 'high');
    assert.equal(o.env?.BATON_MANAGED_SESSION, s.nativeId);
    assert.equal(o.env?.PATH, '/usr/bin:/bin');
    assert.equal('pathToClaudeCodeExecutable' in o, false);
    await waitFor(() => q.inputs.length === 1, 2000, 'first prompt');
    assert.deepEqual(q.promptTexts(), ['Add a README with setup steps']);
  });

  it('rejects bad start parameters', async () => {
    await assert.rejects(env.adapter.start({ cwd: path.join(env.cwd, 'missing'), prompt: 'x' }), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: '   ' }), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: 'x', mode: 'yolo' }), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: 'x', effort: 'extreme' }), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    assert.equal(env.sdk.queries.length, 0);
  });

  it('streams text deltas into one item and finalizes it with the assistant message', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Say hello' });
    env.hub.subscribe(env.conn, s.id);
    const q = env.sdk.last();
    const base = { parent_tool_use_id: null, session_id: s.nativeId };
    q.emit({ type: 'system', subtype: 'init', model: 'claude-opus-4-5', permissionMode: 'default', claude_code_version: '2.1.341', uuid: 'i1', session_id: s.nativeId });
    q.emit({ ...base, type: 'stream_event', uuid: 'e1', event: { type: 'message_start', message: { id: 'msg_A' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e2', event: { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e3', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'Hel' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e4', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'lo!' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e5', event: { type: 'content_block_stop', index: 0 } });
    q.emit({ ...base, type: 'assistant', uuid: 'a1', message: { id: 'msg_A', role: 'assistant', model: 'claude-opus-4-5', content: [{ type: 'text', text: 'Hello!' }], usage: { input_tokens: 1000, output_tokens: 10 } } });
    await waitFor(() => env.conn.of('item.updated').some((e) => e.item.id === 'msg_A#0' && e.item.streaming === false), 2000, 'final item');
    const added = env.conn.of('item.added').find((e) => e.item.id === 'msg_A#0');
    assert.equal(added?.item.streaming, true);
    assert.equal(env.conn.of('item.delta').filter((d) => d.itemId === 'msg_A#0').map((d) => d.text).join(''), 'Hello!');
    assert.equal(env.conn.of('item.updated').find((e) => e.item.id === 'msg_A#0')?.item.text, 'Hello!');
    // A transcript load merges the live items.
    const page = await env.adapter.loadTranscript(s.nativeId, 50);
    assert.deepEqual(page.items.map((i) => i.kind), ['user', 'assistant']);
    assert.equal(session(env, s.id).model, 'claude-opus-4-5');
  });

  it('turns permission prompts into phone approvals and maps the answers', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Run the tests' });
    env.hub.subscribe(env.conn, s.id);
    const q = env.sdk.last();
    q.emit({ type: 'assistant', parent_tool_use_id: null, uuid: 'a1', session_id: s.nativeId, message: { id: 'msg_B', content: [{ type: 'tool_use', id: 'toolu_1', name: 'Bash', input: { command: 'npm test' } }] } });
    await waitFor(() => env.conn.of('item.added').some((e) => e.item.id === 'toolu_1'));
    const suggestion = { type: 'addRules', rules: [{ toolName: 'Bash', ruleContent: 'npm test:*' }], behavior: 'allow', destination: 'localSettings' };
    const r1 = askTool(env, 'Bash', { command: 'npm test' }, { requestId: 'req-1', toolUseID: 'toolu_1', suggestions: [suggestion] });
    const again = askTool(env, 'Bash', { command: 'npm test' }, { requestId: 'req-1', toolUseID: 'toolu_1', suggestions: [suggestion] });
    await waitFor(() => env.hub.pendingApprovals().length === 1, 2000, 'approval');
    await flush();
    assert.equal(env.hub.pendingApprovals().length, 1, 'a re-delivered request shares one prompt');
    const ap = env.hub.pendingApprovals()[0]!;
    assert.equal(ap.source, 'managed');
    assert.equal(ap.kind, 'command');
    assert.equal(ap.summary, 'npm test');
    assert.equal(session(env, s.id).status, 'waiting');
    assert.ok(env.conn.of('item.updated').some((e) => e.item.id === 'toolu_1' && e.item.tool?.status === 'pending'));
    env.hub.respondApproval(ap.id, 'allowAlways');
    const expected = { behavior: 'allow', updatedInput: { command: 'npm test' }, updatedPermissions: [suggestion], decisionClassification: 'user_permanent' };
    assert.deepEqual(await r1, expected);
    assert.deepEqual(await again, expected);
    q.emit({ type: 'user', parent_tool_use_id: null, session_id: s.nativeId, message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_1', content: 'Tests: 12 passed' }] }, tool_use_result: { stdout: 'Tests: 12 passed', stderr: '', interrupted: false } });
    await waitFor(() => env.conn.of('item.updated').some((e) => e.item.id === 'toolu_1' && e.item.tool?.status === 'ok'), 2000, 'tool result');
    const done = env.conn.of('item.updated').filter((e) => e.item.id === 'toolu_1').at(-1)!.item.tool!;
    assert.equal(done.exitCode, 0);
    assert.equal(done.output, 'Tests: 12 passed');
  });

  it('answers questions by question text and handles plan approval with a mode switch', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Plan the feature', mode: 'plan' });
    const questions = [{ question: 'Which framework?', header: 'Framework', multiSelect: false, options: [{ label: 'React' }, { label: 'Vue' }] }];
    const rq = askTool(env, 'AskUserQuestion', { questions }, { requestId: 'q-1' });
    await waitFor(() => env.hub.pendingApprovals().length === 1);
    const qa = env.hub.pendingApprovals()[0]!;
    assert.equal(qa.kind, 'question');
    env.hub.respondApproval(qa.id, 'allow', undefined, { q0: 'Vue' });
    assert.deepEqual(await rq, { behavior: 'allow', updatedInput: { questions, answers: { 'Which framework?': 'Vue' } }, decisionClassification: 'user_temporary' });

    const plan = { plan: '# Plan\n1. Scaffold\n2. Build' };
    const rp = askTool(env, 'ExitPlanMode', plan, { requestId: 'p-1' });
    await waitFor(() => env.hub.pendingApprovals().length === 1);
    const pa = env.hub.pendingApprovals()[0]!;
    assert.equal(pa.kind, 'plan');
    env.hub.respondApproval(pa.id, 'allowAlways');
    const res = await rp;
    assert.deepEqual(res, {
      behavior: 'allow',
      updatedInput: plan,
      updatedPermissions: [{ type: 'setMode', mode: 'acceptEdits', destination: 'session' }],
      decisionClassification: 'user_temporary',
    });
    await flush();
    assert.equal(session(env, s.id).mode, 'acceptEdits');
  });

  it('withdraws the phone prompt when Claude Code cancels the request', async () => {
    await env.adapter.start({ cwd: env.cwd, prompt: 'Edit things' });
    const ctrl = new AbortController();
    const r = askTool(env, 'Edit', { file_path: path.join(env.cwd, 'a.txt'), old_string: 'a', new_string: 'b' }, { requestId: 'e-1', signal: ctrl.signal });
    await waitFor(() => env.hub.pendingApprovals().length === 1);
    ctrl.abort();
    const res = await r;
    assert.equal(res.behavior, 'deny');
    assert.equal(env.hub.pendingApprovals().length, 0);
  });

  it('reports turn results with usage and notices; errors produce an error notice', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Summarize' });
    const q = env.sdk.last();
    q.emit({ type: 'assistant', parent_tool_use_id: null, uuid: 'a1', session_id: s.nativeId, message: { id: 'msg_C', content: [{ type: 'text', text: 'Summary ready.' }], usage: { input_tokens: 50_000, output_tokens: 100 } } });
    q.emit({
      type: 'result',
      subtype: 'success',
      is_error: false,
      result: 'Summary ready.',
      total_cost_usd: 0.42,
      session_id: s.nativeId,
      uuid: 'r1',
      modelUsage: { 'claude-opus-4-5': { inputTokens: 50_000, outputTokens: 100, cacheReadInputTokens: 0, cacheCreationInputTokens: 0, contextWindow: 200_000, costUSD: 0.42 } },
    });
    await waitFor(() => env.conn.of('notice').some((n) => n.kind === 'turn_complete'), 2000, 'turn notice');
    const notice = env.conn.of('notice').find((n) => n.kind === 'turn_complete')!;
    assert.equal(notice.title, 'Claude finished · project');
    assert.equal(notice.body, 'Summary ready.');
    assert.equal(notice.sessionId, s.id);
    await flush();
    const after1 = session(env, s.id);
    assert.equal(after1.status, 'idle');
    assert.equal(after1.usage?.costUsd, 0.42);
    assert.equal(after1.usage?.contextPercent, 25);

    q.emit({ type: 'result', subtype: 'error_during_execution', is_error: true, errors: ['Tool crashed'], session_id: s.nativeId, uuid: 'r2' });
    await waitFor(() => env.conn.of('notice').some((n) => n.kind === 'error'), 2000, 'error notice');
    await flush();
    assert.equal(session(env, s.id).status, 'error');
  });

  it('interrupts without an error notice', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Long task' });
    const q = env.sdk.last();
    await env.adapter.interrupt(s.nativeId);
    assert.equal(q.interrupts.length, 1);
    q.emit({ type: 'result', subtype: 'error_during_execution', is_error: true, errors: ['aborted'], terminal_reason: 'aborted_streaming', session_id: s.nativeId, uuid: 'r1' });
    await waitFor(() => session(env, s.id).status === 'idle', 2000, 'idle after interrupt');
    assert.equal(env.conn.of('notice').filter((n) => n.kind === 'error').length, 0);
  });

  it('changes mode and model, renames, queues messages and stops', async () => {
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Start' });
    const q = env.sdk.last();
    await env.adapter.setMode(s.nativeId, 'plan');
    assert.deepEqual(q.modes, ['plan']);
    await env.adapter.setModel(s.nativeId, 'sonnet');
    assert.deepEqual(q.models, ['sonnet']);
    await assert.rejects(env.adapter.setMode(s.nativeId, 'nope'), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await env.adapter.rename(s.nativeId, 'Release prep');
    assert.deepEqual(env.sdk.renames, [{ id: s.nativeId, title: 'Release prep', dir: env.cwd }]);
    await env.adapter.send(s.nativeId, 'also update the changelog');
    await waitFor(() => q.inputs.length === 2);
    await flush();
    const mid = session(env, s.id);
    assert.equal(mid.mode, 'plan');
    assert.equal(mid.model, 'sonnet');
    assert.equal(mid.title, 'Release prep');

    await env.adapter.stop(s.nativeId);
    assert.equal(q.inputClosed, true);
    await flush();
    const ended = session(env, s.id);
    assert.equal(ended.control, 'history');
    assert.equal(ended.status, 'ended');
    await assert.rejects(env.adapter.send(s.nativeId, 'hello?'), (e: unknown) => e instanceof BatonError && e.code === 'not_controllable');
  });

  it('enforces the concurrent session cap, sleeping an idle session when possible', async () => {
    await env.adapter.dispose();
    env = await makeEnv({ maxManaged: 1 });
    const a = await env.adapter.start({ cwd: env.cwd, prompt: 'First' });
    const qa = env.sdk.last();
    await assert.rejects(env.adapter.start({ cwd: env.cwd, prompt: 'Second' }), (e: unknown) => e instanceof BatonError && e.code === 'conflict');
    qa.emit({ type: 'result', subtype: 'success', is_error: false, result: 'ok', session_id: a.nativeId, uuid: 'r' });
    await waitFor(() => session(env, a.id).status === 'idle');
    const b = await env.adapter.start({ cwd: env.cwd, prompt: 'Second' });
    assert.equal(qa.inputClosed, true, 'the idle session was put to sleep');
    assert.equal(session(env, a.id).control, 'managed', 'a sleeping session stays controllable');
    assert.equal(b.status, 'running');
  });
});

describe('takeover', () => {
  let env: Env;
  beforeEach(async () => {
    env = await makeEnv();
  });
  afterEach(async () => {
    await env.adapter.dispose();
  });

  const SID = 'ffffffff-0000-4000-8000-000000000006';

  function writeTranscript(cwd: string): void {
    const dir = path.join(env.home, 'projects', cwd.replace(/[^a-zA-Z0-9]/g, '-'));
    writeLines(path.join(dir, `${SID}.jsonl`), simpleConversation({ sessionId: SID, cwd }));
  }

  it('resumes an ended session in place when it is next used', async () => {
    writeTranscript(env.cwd);
    await env.adapter.refresh();
    assert.equal(session(env, `claude:${SID}`).control, 'history');
    const s = await env.adapter.takeover(SID);
    assert.equal(s.id, `claude:${SID}`);
    assert.equal(s.control, 'managed');
    assert.equal(env.sdk.queries.length, 0, 'nothing runs until the first message');
    await env.adapter.send(SID, 'continue please');
    const q = env.sdk.last();
    assert.equal(q.options.resume, SID);
    assert.equal(q.options.forkSession, undefined);
    assert.equal(q.options.sessionId, undefined);
    assert.equal(q.options.permissionMode, 'default');
    await waitFor(() => q.inputs.length === 1);
  });

  it('continues a live session in a copy instead of writing to it', async () => {
    writeTranscript(env.cwd);
    fs.writeFileSync(
      path.join(env.home, 'sessions', '4321.json'),
      JSON.stringify({ pid: 4321, sessionId: SID, cwd: env.cwd, startedAt: Date.now() - 1000, version: '2.1.345', kind: 'interactive', entrypoint: 'cli', status: 'idle' }),
    );
    env.alive.add(4321);
    await env.adapter.refresh();
    assert.equal(session(env, `claude:${SID}`).control, 'observed');
    const copy = await env.adapter.takeover(SID);
    assert.notEqual(copy.nativeId, SID);
    assert.equal(copy.control, 'managed');
    assert.match(copy.title, /\(copy\)$/);
    const page = await env.adapter.loadTranscript(copy.nativeId, 10);
    assert.equal(page.items.length, 2, 'the copy shows the conversation it continues');
    await env.adapter.send(copy.nativeId, 'go on');
    const q = env.sdk.last();
    assert.equal(q.options.resume, SID);
    assert.equal(q.options.forkSession, true);
    assert.equal(q.options.sessionId, copy.nativeId);
    assert.equal(session(env, `claude:${SID}`).control, 'observed', 'the original is untouched');
  });

  it('refuses to resume when the session went live elsewhere meanwhile', async () => {
    writeTranscript(env.cwd);
    await env.adapter.refresh();
    await env.adapter.takeover(SID);
    fs.writeFileSync(
      path.join(env.home, 'sessions', '999.json'),
      JSON.stringify({ pid: 999, sessionId: SID, cwd: env.cwd, startedAt: Date.now(), version: '2.1.345', kind: 'interactive', entrypoint: 'cli', status: 'idle' }),
    );
    env.alive.add(999);
    await assert.rejects(env.adapter.send(SID, 'hi'), (e: unknown) => e instanceof BatonError && e.code === 'conflict');
    assert.equal(env.sdk.queries.length, 0);
  });
});
