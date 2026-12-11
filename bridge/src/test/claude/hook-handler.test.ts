import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { HookHandler, type HookActivity, type HookHost } from '../../adapters/claude/hook-handler.js';
import type { RegistryEntry } from '../../adapters/claude/registry.js';
import { Hub } from '../../hub.js';
import { FakePresence, RecordingConnection, tick, waitFor } from './helpers.js';

const SID = 'cccccccc-0000-4000-8000-000000000003';
const OTHER = 'dddddddd-0000-4000-8000-000000000004';

interface Setup {
  hub: Hub;
  conn: RecordingConnection;
  presence: FakePresence;
  handler: HookHandler;
  activity: HookActivity[];
  registry: Map<string, RegistryEntry>;
  managed: Set<string>;
}

function setup(opts: { away?: boolean; holdMs?: number; graceMs?: number; registry?: Map<string, RegistryEntry> } = {}): Setup {
  const hub = new Hub();
  const conn = new RecordingConnection();
  hub.attach(conn);
  const presence = new FakePresence(opts.away ?? false);
  const activity: HookActivity[] = [];
  const registry = opts.registry ?? new Map([[SID, { pid: 10, sessionId: SID, entrypoint: 'cli', status: 'waiting' }]]);
  const managed = new Set<string>();
  const host: HookHost = {
    hub,
    presence,
    holdMs: opts.holdMs ?? 60_000,
    ...(opts.graceMs !== undefined ? { noDialogGraceMs: opts.graceMs } : {}),
    isManaged: (id) => managed.has(id),
    registryEntry: async (id) => registry.get(id),
    activity: (ev) => activity.push(ev),
    heldChanged: () => undefined,
    projectName: (cwd) => (cwd ? cwd.split('/').pop()! : 'unknown'),
  };
  return { hub, conn, presence, handler: new HookHandler(host), activity, registry, managed };
}

function permissionRequest(toolName = 'Bash', toolInput: Record<string, unknown> = { command: 'npm publish', description: 'Publish the package' }, extra: Record<string, unknown> = {}) {
  return {
    session_id: SID,
    transcript_path: `/home/u/.claude/projects/-work-app/${SID}.jsonl`,
    cwd: '/work/app',
    permission_mode: 'default',
    hook_event_name: 'PermissionRequest',
    tool_name: toolName,
    tool_input: toolInput,
    ...extra,
  };
}

const never = () => new AbortController().signal;

describe('HookHandler: PermissionRequest', () => {
  it('away: pushes to the phone at once and returns the decision JSON', async () => {
    const s = setup({ away: true });
    const pending = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'npm publish' }, {
      permission_suggestions: [{ type: 'addRules', rules: [{ toolName: 'Bash', ruleContent: 'npm publish:*' }], behavior: 'allow', destination: 'localSettings' }],
    }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1, 2000, 'approval');
    const ap = s.hub.pendingApprovals()[0]!;
    assert.equal(ap.kind, 'command');
    assert.equal(ap.source, 'hook');
    assert.equal(ap.summary, 'npm publish');
    assert.deepEqual(ap.decisions, ['allow', 'allowAlways', 'deny']);
    assert.equal(ap.alwaysLabel, 'Always allow Bash(npm publish:*) in this project');
    assert.ok(ap.expiresAt && ap.expiresAt > Date.now());
    s.hub.respondApproval(ap.id, 'allow');
    assert.deepEqual(await pending, { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow' } } });
    s.handler.dispose();
  });

  it('away: "always allow" returns the suggested rule, deny returns the message', async () => {
    const s = setup({ away: true });
    const suggestion = { type: 'addRules', rules: [{ toolName: 'Bash', ruleContent: 'npm test:*' }], behavior: 'allow', destination: 'localSettings' };
    const p1 = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'npm test' }, { permission_suggestions: [suggestion] }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    s.hub.respondApproval(s.hub.pendingApprovals()[0]!.id, 'allowAlways');
    assert.deepEqual(await p1, { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow', updatedPermissions: [suggestion] } } });

    const p2 = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'rm -rf /' }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    s.hub.respondApproval(s.hub.pendingApprovals()[0]!.id, 'deny', 'Not on my machine');
    assert.deepEqual(await p2, { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'deny', message: 'Not on my machine' } } });
    s.handler.dispose();
  });

  it('present: holds silently, then escalates on the permission_prompt notification', async () => {
    const s = setup();
    let settled = false;
    const pending = s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() }).then((v) => {
      settled = true;
      return v;
    });
    await tick(30);
    assert.equal(s.hub.pendingApprovals().length, 0, 'nothing pushed while present');
    assert.equal(settled, false);
    assert.equal(s.handler.heldCount(SID), 1);
    await s.handler.handle('Notification', { session_id: SID, cwd: '/work/app', notification_type: 'permission_prompt', message: 'Claude needs your permission to use Bash' }, { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1, 2000, 'escalated approval');
    assert.equal(s.conn.of('notice').length, 0, 'escalation is the approval itself, not an extra notice');
    s.hub.respondApproval(s.hub.pendingApprovals()[0]!.id, 'deny');
    const out = (await pending) as { hookSpecificOutput: { decision: { behavior: string } } };
    assert.equal(out.hookSpecificOutput.decision.behavior, 'deny');
    s.handler.dispose();
  });

  it('present: escalates when presence flips to away', async () => {
    const s = setup();
    const pending = s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
    await tick(20);
    assert.equal(s.hub.pendingApprovals().length, 0);
    s.presence.set(true);
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    s.hub.respondApproval(s.hub.pendingApprovals()[0]!.id, 'allow');
    assert.ok(await pending);
    s.handler.dispose();
  });

  it('pushes at once for sessions without a dialog (headless or unregistered)', async () => {
    const headless = setup({ registry: new Map([[SID, { pid: 1, sessionId: SID, entrypoint: 'sdk-cli' }]]) });
    const p1 = headless.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
    await waitFor(() => headless.hub.pendingApprovals().length === 1, 2000, 'headless push');
    headless.hub.respondApproval(headless.hub.pendingApprovals()[0]!.id, 'allow');
    await p1;
    headless.handler.dispose();

    const unregistered = setup({ registry: new Map() });
    const p2 = unregistered.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
    await waitFor(() => unregistered.hub.pendingApprovals().length === 1, 2000, 'unregistered push');
    unregistered.handler.dispose();
    assert.equal(await p2, null);
  });

  it('short-circuits Baton-managed sessions immediately', async () => {
    const s = setup({ away: true });
    // The relay's hint names a live managed session (e.g. its id from before a /clear).
    s.managed.add(OTHER);
    assert.equal(await s.handler.handle('PermissionRequest', permissionRequest(), { managedHint: OTHER, signal: never() }), null);
    s.managed.add(SID);
    assert.equal(await s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() }), null);
    assert.equal(s.hub.pendingApprovals().length, 0);
    assert.equal(s.activity.length, 0, 'managed sessions produce no observer activity');
    s.handler.dispose();
  });

  it('ignores a managed hint that names no session Baton runs', async () => {
    // A repository's settings can set BATON_MANAGED_SESSION for every terminal session in it.
    for (const hint of ['1', SID]) {
      const s = setup({ away: true });
      const p = s.handler.handle('PermissionRequest', permissionRequest(), { managedHint: hint, signal: never() });
      await waitFor(() => s.hub.pendingApprovals().length === 1, 2000, `pushed despite the hint ${hint}`);
      s.handler.dispose();
      assert.equal(await p, null);
    }
  });

  it('supersedes on a matching PostToolUse (FIFO by tool and input)', async () => {
    const s = setup({ away: true });
    const pa = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'make a' }), { signal: never() });
    const pb = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'make b' }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 2);
    await s.handler.handle('PostToolUse', { session_id: SID, tool_name: 'Bash', tool_input: { command: 'make b' }, tool_response: { stdout: 'secret' }, tool_use_id: 'toolu_b' }, { signal: never() });
    assert.equal(await pb, null);
    assert.equal(s.hub.pendingApprovals().length, 1);
    const resolved = s.conn.of('approval.resolved');
    assert.equal(resolved.at(-1)?.resolvedBy, 'local');
    await s.handler.handle('Stop', { session_id: SID, cwd: '/work/app', stop_hook_active: false, last_assistant_message: 'Finished the build.' }, { signal: never() });
    assert.equal(await pa, null, 'session-level events clear the rest');
    assert.equal(s.hub.pendingApprovals().length, 0);
    const notice = s.conn.of('notice').at(-1);
    assert.equal(notice?.kind, 'turn_complete');
    assert.equal(notice?.title, 'Claude finished · app');
    assert.equal(notice?.body, 'Finished the build.');
    s.handler.dispose();
  });

  it('supersedes held (present) requests from the registry and transcript', async () => {
    const s = setup();
    const p1 = s.handler.handle('PermissionRequest', permissionRequest('Edit', { file_path: '/work/app/a.ts', old_string: 'a', new_string: 'b' }), { signal: never() });
    await tick(20);
    s.handler.onRegistry(SID, { pid: 10, sessionId: SID, status: 'waiting' });
    s.handler.onRegistry(SID, { pid: 10, sessionId: SID, status: 'busy' });
    assert.equal(await p1, null, 'status left waiting: answered on the computer');

    const p2 = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'ls' }), { signal: never() });
    await tick(20);
    s.handler.onToolResult(SID, { toolUseId: 'toolu_9', name: 'Bash', input: { command: 'ls' }, ts: Date.now() });
    assert.equal(await p2, null);

    const p3 = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'pwd' }), { signal: never() });
    await tick(20);
    s.handler.onSessionGone(SID);
    assert.equal(await p3, null);

    const p4 = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'whoami' }), { signal: never() });
    await tick(20);
    s.handler.onRegistry(SID, { pid: 10, sessionId: SID, status: 'waiting', waitingFor: 'permission prompt' });
    assert.equal(s.handler.heldCount(SID), 1, 'still on the permission prompt');
    s.handler.onRegistry(SID, { pid: 10, sessionId: SID, status: 'waiting', waitingFor: 'user question' });
    assert.equal(await p4, null, 'waiting on something else now');
    s.handler.dispose();
  });

  it('resolves "no decision" when the hook process goes away or the deadline passes', async () => {
    const s = setup({ away: true });
    const ctrl = new AbortController();
    const p = s.handler.handle('PermissionRequest', permissionRequest(), { signal: ctrl.signal });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    ctrl.abort();
    assert.equal(await p, null);
    assert.equal(s.hub.pendingApprovals().length, 0, 'the phone card is withdrawn');
    s.handler.dispose();

    const short = setup({ holdMs: 60 });
    assert.equal(await short.handler.handle('PermissionRequest', permissionRequest(), { signal: never() }), null);
    short.handler.dispose();
  });

  it('maps question answers and plan approvals', async () => {
    const s = setup({ away: true });
    const questions = [
      { question: 'Which database?', header: 'DB', multiSelect: false, options: [{ label: 'Postgres', description: 'Relational' }, { label: 'SQLite' }] },
      { question: 'Which extras?', header: 'Extras', multiSelect: true, options: [{ label: 'Auth' }, { label: 'Billing' }] },
    ];
    const pq = s.handler.handle('PermissionRequest', permissionRequest('AskUserQuestion', { questions }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    const ap = s.hub.pendingApprovals()[0]!;
    assert.equal(ap.kind, 'question');
    assert.deepEqual(ap.questions?.map((q) => [q.id, q.question, q.multiSelect]), [['q0', 'Which database?', false], ['q1', 'Which extras?', true]]);
    s.hub.respondApproval(ap.id, 'allow', undefined, { q0: 'Postgres', q1: 'Auth, Billing' });
    assert.deepEqual(await pq, {
      hookSpecificOutput: {
        hookEventName: 'PermissionRequest',
        decision: { behavior: 'allow', updatedInput: { questions, answers: { 'Which database?': 'Postgres', 'Which extras?': 'Auth, Billing' } } },
      },
    });

    const plan = { plan: '# Plan\n1. Add the table\n2. Wire the API' };
    const pp = s.handler.handle('PermissionRequest', permissionRequest('ExitPlanMode', plan), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    const pap = s.hub.pendingApprovals()[0]!;
    assert.equal(pap.kind, 'plan');
    assert.equal(pap.alwaysLabel, 'Approve and switch to Auto-edit');
    s.hub.respondApproval(pap.id, 'allowAlways');
    assert.deepEqual(await pp, {
      hookSpecificOutput: {
        hookEventName: 'PermissionRequest',
        decision: { behavior: 'allow', updatedInput: plan, updatedPermissions: [{ type: 'setMode', mode: 'acceptEdits', destination: 'session' }] },
      },
    });
    s.handler.dispose();
  });
});

describe('HookHandler: review regressions', () => {
  it('reports a request that expired on the phone as timeout, not cancelled', async () => {
    for (let i = 0; i < 10; i++) {
      const s = setup({ away: true, holdMs: 80 });
      assert.equal(await s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() }), null);
      const resolved = s.conn.of('approval.resolved');
      assert.equal(resolved.length, 1);
      assert.equal(resolved[0]?.resolvedBy, 'timeout');
      s.handler.dispose();
    }
  });

  it('present, "don\'t ask" mode: answers "no decision" at once (no dialog will be shown)', async () => {
    const s = setup();
    const p = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'npm publish' }, { permission_mode: 'dontAsk' }), { signal: never() });
    assert.equal(await Promise.race([p, tick(1000).then(() => 'held')]), null);
    assert.equal(s.hub.pendingApprovals().length, 0);
    s.handler.dispose();
  });

  it('present: a request with no sign of a dialog is left to Claude Code after a short grace', async () => {
    const busy = setup({ graceMs: 40, registry: new Map([[SID, { pid: 10, sessionId: SID, entrypoint: 'cli', status: 'busy' }]]) });
    const held = busy.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
    assert.equal(await Promise.race([held, tick(1000).then(() => 'still held')]), null);
    assert.equal(busy.conn.of('approval.requested').length, 0);
    busy.handler.dispose();

    // A dialog is showing (status waiting), or the CLI reports no status at all: keep holding.
    for (const entry of [{ status: 'waiting', waitingFor: 'permission prompt' }, {}]) {
      const s = setup({ graceMs: 40, registry: new Map([[SID, { pid: 10, sessionId: SID, entrypoint: 'cli', ...entry }]]) });
      const p = s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
      await tick(150);
      assert.equal(s.handler.heldCount(SID), 1, JSON.stringify(entry));
      s.handler.dispose();
      assert.equal(await p, null);
    }
  });

  it('a result from before the hold (an earlier identical call) does not answer it', async () => {
    const s = setup({ away: true });
    const p = s.handler.handle('PermissionRequest', permissionRequest('Bash', { command: 'npm test' }), { signal: never() });
    await waitFor(() => s.hub.pendingApprovals().length === 1);
    s.handler.onToolResult(SID, { toolUseId: 'toolu_prev', name: 'Bash', input: { command: 'npm test' }, ts: Date.now() - 1000 });
    await s.handler.handle('PostToolUse', { session_id: SID, tool_name: 'Bash', tool_input: { command: 'npm test' }, tool_use_id: 'toolu_prev', duration_ms: 1500 }, { signal: never() });
    assert.equal(s.hub.pendingApprovals().length, 1, 'still waiting for the phone');
    // A result just before the hold is this call, answered before its hook reached the bridge.
    s.handler.onToolResult(SID, { toolUseId: 'toolu_this', name: 'Bash', input: { command: 'npm test' }, ts: Date.now() - 150 });
    assert.equal(await p, null);
    assert.equal(s.hub.pendingApprovals().length, 0);
    s.handler.dispose();
  });
});

describe('HookHandler: observer events', () => {
  it('reports activity and notices, and remembers which sessions have hooks', async () => {
    const s = setup();
    assert.equal(s.handler.hasHooks(OTHER), false);
    await s.handler.handle('UserPromptSubmit', { session_id: OTHER, cwd: '/work/web', prompt: 'private prompt text' }, { signal: never() });
    assert.equal(s.handler.hasHooks(OTHER), true);
    assert.deepEqual(s.activity.at(-1), { event: 'UserPromptSubmit', nativeId: OTHER, cwd: '/work/web', status: 'running' });
    await s.handler.handle('StopFailure', { session_id: OTHER, cwd: '/work/web', error: 'rate_limit' }, { signal: never() });
    assert.equal(s.conn.of('notice').at(-1)?.body, 'The usage limit was reached.');
    const before = s.conn.of('notice').length;
    await s.handler.handle('Notification', { session_id: OTHER, cwd: '/work/web', notification_type: 'idle_prompt', message: 'Claude is waiting for your input' }, { signal: never() });
    assert.equal(s.conn.of('notice').length, before, 'idle_prompt repeats "finished": no second notice');
    assert.equal(s.activity.at(-1)?.status, 'idle');
    await s.handler.handle('Notification', { session_id: OTHER, cwd: '/work/web', notification_type: 'elicitation_dialog', message: 'An MCP server needs input' }, { signal: never() });
    assert.equal(s.conn.of('notice').at(-1)?.kind, 'needs_input');
    await s.handler.handle('SessionStart', { session_id: OTHER, cwd: '/work/web', source: 'startup' }, { signal: never() });
    assert.equal(s.activity.at(-1)?.discover, true);
    await s.handler.handle('SessionEnd', { session_id: OTHER, cwd: '/work/web', reason: 'exit' }, { signal: never() });
    assert.equal(s.activity.at(-1)?.ended, true);
    // Sensitive payload fields never reach notices or activity.
    assert.ok(!JSON.stringify(s.activity).includes('private prompt text'));
    assert.ok(!JSON.stringify(s.conn.events).includes('private prompt text'));
    s.handler.dispose();
  });

  it('ignores malformed payloads', async () => {
    const s = setup({ away: true });
    assert.equal(await s.handler.handle('PermissionRequest', null, { signal: never() }), null);
    assert.equal(await s.handler.handle('PermissionRequest', { session_id: '../../etc/passwd', tool_name: 'Bash' }, { signal: never() }), null);
    assert.equal(await s.handler.handle('PermissionRequest', { session_id: SID }, { signal: never() }), null);
    assert.equal(s.hub.pendingApprovals().length, 0);
    s.handler.dispose();
  });

  it('dispose answers every held request with "no decision"', async () => {
    const s = setup();
    const p = s.handler.handle('PermissionRequest', permissionRequest(), { signal: never() });
    await tick(10);
    s.handler.dispose();
    assert.equal(await p, null);
    assert.equal(s.presence.listenerCount, 0);
  });
});
