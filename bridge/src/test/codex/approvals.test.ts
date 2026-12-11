/**
 * Server → client requests → phone approvals → replies, against the fake app-server.
 */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import type { Approval } from '../../protocol.js';
import { startHarness, tick, waitFor, type FakeProcess, type Harness } from './helpers.js';

describe('codex adapter: approvals', () => {
  let h: Harness;
  let fake: FakeProcess;
  let sid = '';
  let tid = '';
  let rid = 100;
  const turnId = 'turn-1';

  const pendingFor = (id: number): Approval | undefined => h.hub.pendingApprovals().find((a) => a.id.endsWith(`_${id}`));

  async function ask(method: string, params: Record<string, unknown>): Promise<{ id: number; approval: Approval }> {
    const id = ++rid;
    fake.request(method, { threadId: tid, turnId, ...params }, id);
    await waitFor(() => !!pendingFor(id), 3000, `approval for ${method}`);
    return { id, approval: pendingFor(id) as Approval };
  }

  before(async () => {
    h = await startHarness({ threads: [], turns: {} });
    fake = await h.env.control.waitProcess(1, 'stdio');
    await waitFor(() => h.adapter.info().available, 8000, 'available');
    const s = await h.adapter.start({ cwd: '/work/app', prompt: 'Do things' });
    sid = s.id;
    tid = s.nativeId;
    h.hub.subscribe(h.conn, sid);
    await waitFor(() => h.hub.getSession(sid)?.status === 'running', 3000, 'running');
  });

  after(async () => {
    await h.dispose();
  });

  it('command approval with an execpolicy amendment → acceptWithExecpolicyAmendment', async () => {
    const cmd = { type: 'commandExecution', id: 'c1', command: 'npm install left-pad', cwd: '/work/app', processId: null, source: 'agent', status: 'inProgress', commandActions: [], aggregatedOutput: null, exitCode: null, durationMs: null, pluginId: null, scriptPath: null };
    fake.notify('item/started', { threadId: tid, turnId, startedAtMs: 1, item: cmd });
    await tick(30);
    const { id, approval } = await ask('item/commandExecution/requestApproval', {
      itemId: 'c1',
      startedAtMs: 1,
      environmentId: null,
      reason: 'needs network',
      command: 'npm install left-pad',
      cwd: '/work/app',
      proposedExecpolicyAmendment: ['npm', 'install'],
    });
    assert.match(approval.id, /^codex_[a-z0-9]+_\d+$/);
    assert.equal(approval.kind, 'command');
    assert.equal(approval.title, 'Run command');
    assert.equal(approval.summary, 'npm install left-pad');
    assert.equal(approval.cwd, '/work/app');
    assert.equal(approval.reason, 'needs network');
    assert.equal(approval.risk, 'medium');
    assert.deepEqual(approval.decisions, ['allow', 'allowAlways', 'deny']);
    assert.equal(approval.alwaysLabel, 'Always allow commands starting with `npm install`');
    assert.equal(approval.source, 'managed');
    assert.equal(h.hub.getSession(sid)?.status, 'waiting');
    // The transcript item shows it is waiting for approval.
    await waitFor(() => h.conn.of('item.updated').some((e) => e.item.id === `${turnId}:c1` && e.item.tool?.status === 'pending'), 3000, 'pending item');
    h.hub.respondApproval(approval.id, 'allowAlways');
    const res = await fake.waitResponse(id);
    assert.deepEqual(res.result, { decision: { acceptWithExecpolicyAmendment: { execpolicy_amendment: ['npm', 'install'] } } });
  });

  it('command approval: allow → accept; deny with a message → decline + steer', async () => {
    const a = await ask('item/commandExecution/requestApproval', { itemId: 'c2', startedAtMs: 1, environmentId: null, command: 'rm -rf /tmp/x', cwd: '/work/app' });
    assert.deepEqual(a.approval.decisions, ['allow', 'allowAlways', 'deny']);
    assert.equal(a.approval.alwaysLabel, 'Allow for this session');
    h.hub.respondApproval(a.approval.id, 'allow');
    assert.deepEqual((await fake.waitResponse(a.id)).result, { decision: 'accept' });

    const b = await ask('item/commandExecution/requestApproval', { itemId: 'c3', startedAtMs: 1, environmentId: null, command: 'git push --force', cwd: '/work/app' });
    assert.equal(b.approval.risk, 'high');
    const steersBefore = fake.calls('turn/steer').length;
    h.hub.respondApproval(b.approval.id, 'deny', 'Do not force push');
    assert.deepEqual((await fake.waitResponse(b.id)).result, { decision: 'decline' });
    const steer = await fake.waitCall('turn/steer', steersBefore + 1);
    assert.deepEqual((steer.params as Record<string, unknown>).input, [{ type: 'text', text: 'Do not force push', text_elements: [] }]);
  });

  it('command approval honours availableDecisions and network context', async () => {
    const a = await ask('item/commandExecution/requestApproval', {
      itemId: 'c4',
      startedAtMs: 1,
      environmentId: null,
      networkApprovalContext: { host: 'registry.npmjs.org', protocol: 'https' },
      proposedNetworkPolicyAmendments: [{ host: 'registry.npmjs.org', action: 'allow' }],
      availableDecisions: ['accept', { applyNetworkPolicyAmendment: { network_policy_amendment: { host: 'registry.npmjs.org', action: 'allow' } } }, 'cancel'],
    });
    assert.equal(a.approval.title, 'Allow network access to registry.npmjs.org');
    assert.equal(a.approval.summary, 'https://registry.npmjs.org');
    assert.equal(a.approval.alwaysLabel, 'Always allow network access to registry.npmjs.org');
    assert.equal(a.approval.risk, 'medium');
    h.hub.respondApproval(a.approval.id, 'deny');
    // No "decline" offered → "cancel".
    assert.deepEqual((await fake.waitResponse(a.id)).result, { decision: 'cancel' });

    const b = await ask('item/commandExecution/requestApproval', {
      itemId: 'c5',
      startedAtMs: 1,
      environmentId: null,
      command: 'curl example.com',
      networkApprovalContext: { host: 'example.com', protocol: 'https' },
      proposedNetworkPolicyAmendments: [{ host: 'example.com', action: 'allow' }],
    });
    h.hub.respondApproval(b.approval.id, 'allowAlways');
    assert.deepEqual((await fake.waitResponse(b.id)).result, {
      decision: { applyNetworkPolicyAmendment: { network_policy_amendment: { host: 'example.com', action: 'allow' } } },
    });
  });

  it('file change approval shows the cached diff → accept / acceptForSession / decline', async () => {
    fake.notify('item/started', {
      threadId: tid,
      turnId,
      startedAtMs: 2,
      item: {
        type: 'fileChange',
        id: 'f1',
        status: 'inProgress',
        changes: [{ path: '/work/app/src/a.ts', kind: { type: 'update', move_path: null }, diff: '@@ -1 +1 @@\n-old\n+new' }],
      },
    });
    await tick(30);
    const a = await ask('item/fileChange/requestApproval', { itemId: 'f1', startedAtMs: 2, reason: 'update a.ts' });
    assert.equal(a.approval.kind, 'edit');
    assert.equal(a.approval.title, 'Edit src/a.ts');
    assert.equal(a.approval.summary, 'src/a.ts');
    assert.equal(a.approval.diff, '--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-old\n+new');
    assert.equal(a.approval.risk, 'medium');
    assert.equal(a.approval.alwaysLabel, 'Allow edits for this session');
    h.hub.respondApproval(a.approval.id, 'allowAlways');
    assert.deepEqual((await fake.waitResponse(a.id)).result, { decision: 'acceptForSession' });

    const b = await ask('item/fileChange/requestApproval', { itemId: 'f1', startedAtMs: 2, grantRoot: '/etc' });
    assert.equal(b.approval.risk, 'high');
    assert.equal(b.approval.alwaysLabel, 'Allow writes under /etc for this session');
    h.hub.respondApproval(b.approval.id, 'deny');
    assert.deepEqual((await fake.waitResponse(b.id)).result, { decision: 'decline' });
  });

  it('permissions approval grants the requested subset for the turn or session', async () => {
    const permissions = { network: { enabled: true }, fileSystem: { read: null, write: ['/work/app/out'] } };
    const a = await ask('item/permissions/requestApproval', { itemId: 'p1', environmentId: null, startedAtMs: 3, cwd: '/work/app', reason: 'build output', permissions });
    assert.equal(a.approval.kind, 'permissions');
    assert.equal(a.approval.summary, 'Network access; Write: out');
    assert.equal(a.approval.risk, 'medium');
    h.hub.respondApproval(a.approval.id, 'allow');
    assert.deepEqual((await fake.waitResponse(a.id)).result, { permissions, scope: 'turn' });

    const b = await ask('item/permissions/requestApproval', { itemId: 'p2', environmentId: null, startedAtMs: 3, cwd: '/work/app', reason: null, permissions });
    h.hub.respondApproval(b.approval.id, 'allowAlways');
    assert.deepEqual((await fake.waitResponse(b.id)).result, { permissions, scope: 'session' });

    const c = await ask('item/permissions/requestApproval', { itemId: 'p3', environmentId: null, startedAtMs: 3, cwd: '/work/app', reason: null, permissions: { network: null, fileSystem: { read: null, write: ['/etc/hosts'] } } });
    assert.equal(c.approval.risk, 'high');
    h.hub.respondApproval(c.approval.id, 'deny');
    assert.deepEqual((await fake.waitResponse(c.id)).result, { permissions: {}, scope: 'turn' });
  });

  it('requestUserInput → question approval → answers', async () => {
    const a = await ask('item/tool/requestUserInput', {
      itemId: 'q1',
      autoResolutionMs: null,
      questions: [
        { id: 'db', header: 'Database', question: 'Which database?', isOther: true, isSecret: false, options: [{ label: 'Postgres', description: 'recommended' }, { label: 'SQLite', description: '' }] },
        { id: 'name', header: 'Name', question: 'Project name?', isOther: true, isSecret: false, options: null },
      ],
    });
    assert.equal(a.approval.kind, 'question');
    assert.equal(a.approval.title, 'Codex has 2 questions');
    assert.equal(a.approval.summary, 'Which database?');
    assert.deepEqual(a.approval.decisions, ['allow', 'deny']);
    assert.equal(a.approval.expiresAt, undefined, 'no timeout of our own');
    assert.deepEqual(a.approval.questions?.[0], {
      id: 'db',
      question: 'Which database?',
      header: 'Database',
      multiSelect: false,
      options: [{ label: 'Postgres', description: 'recommended' }, { label: 'SQLite' }],
    });
    h.hub.respondApproval(a.approval.id, 'allow', undefined, { db: 'Postgres', name: 'demo' });
    assert.deepEqual((await fake.waitResponse(a.id)).result, { answers: { db: { answers: ['Postgres'] }, name: { answers: ['demo'] } } });

    const b = await ask('item/tool/requestUserInput', { itemId: 'q2', autoResolutionMs: 60_000, questions: [{ id: 'x', header: 'X', question: 'Ok?', isOther: false, isSecret: false, options: [{ label: 'Yes', description: '' }] }] });
    assert.ok(b.approval.expiresAt, 'auto-resolving questions expire');
    h.hub.respondApproval(b.approval.id, 'deny');
    assert.deepEqual((await fake.waitResponse(b.id)).result, { answers: {} });
  });

  it('an auto-resolving question that Codex resolves at its deadline ends as a timeout', async () => {
    const a = await ask('item/tool/requestUserInput', { itemId: 'q3', autoResolutionMs: 300, questions: [{ id: 'x', header: 'X', question: 'Proceed?', isOther: false, isSecret: false, options: [{ label: 'Yes', description: '' }] }] });
    await tick(350);
    fake.notify('serverRequest/resolved', { threadId: tid, requestId: a.id });
    await waitFor(() => !pendingFor(a.id), 3000, 'resolved');
    const resolved = h.conn.of('approval.resolved').find((e) => e.approvalId === a.approval.id);
    assert.equal(resolved?.resolvedBy, 'timeout');
    assert.equal(resolved?.decision, 'cancelled');
    await tick(50);
    assert.equal(fake.responses().some((r) => r.id === a.id), false, 'Codex already answered it');

    // Answered in a terminal long before its deadline: local.
    const b = await ask('item/tool/requestUserInput', { itemId: 'q4', autoResolutionMs: 60_000, questions: [{ id: 'x', header: 'X', question: 'Proceed?', isOther: false, isSecret: false, options: [{ label: 'Yes', description: '' }] }] });
    fake.notify('serverRequest/resolved', { threadId: tid, requestId: b.id });
    await waitFor(() => !pendingFor(b.id), 3000, 'resolved b');
    assert.equal(h.conn.of('approval.resolved').find((e) => e.approvalId === b.approval.id)?.resolvedBy, 'local');
  });

  it('file change approvals carry the whole diff to the hub: head and tail kept, high risk when cut', async () => {
    const lines = Array.from({ length: 9000 }, (_, i) => `+line ${i}`);
    const diff = `@@ -0,0 +1,${lines.length} @@\n${lines.join('\n')}\n+THE LAST LINE`;
    assert.ok(diff.length > 64 * 1024);
    fake.notify('item/started', {
      threadId: tid,
      turnId,
      startedAtMs: 7,
      item: { type: 'fileChange', id: 'big1', status: 'inProgress', changes: [{ path: '/work/app/src/big.ts', kind: { type: 'update', move_path: null }, diff }] },
    });
    await tick(30);
    const a = await ask('item/fileChange/requestApproval', { itemId: 'big1', startedAtMs: 7 });
    const shown = a.approval.diff ?? '';
    assert.ok(shown.length <= 64 * 1024, `within the diff limit (${shown.length})`);
    assert.ok(shown.startsWith('--- a/src/big.ts\n+++ b/src/big.ts\n@@ -0,0'), 'head kept');
    assert.ok(shown.endsWith('+THE LAST LINE'), 'tail kept');
    assert.match(shown, / … \[\d+ more characters\] … /);
    assert.equal(a.approval.risk, 'high', 'a diff the phone cannot show in full is high risk');
    // The transcript item still carries a capped diff.
    const item = h.conn.of('item.updated').concat(h.conn.of('item.added')).map((e) => e.item).find((i) => i.id === `${turnId}:big1`);
    assert.ok((item?.tool?.diff?.length ?? 0) <= 64 * 1024);
    h.hub.respondApproval(a.approval.id, 'deny');
    assert.deepEqual((await fake.waitResponse(a.id)).result, { decision: 'decline' });
  });

  it('MCP elicitation: form → typed content; url → accept/decline', async () => {
    const a = await ask('mcpServer/elicitation/request', {
      serverName: 'github',
      mode: 'form',
      _meta: null,
      message: 'Pick a repository',
      requestedSchema: {
        type: 'object',
        properties: {
          repo: { type: 'string', title: 'Repository', enum: ['a/b', 'c/d'] },
          count: { type: 'integer', title: 'Count' },
          private: { type: 'boolean', title: 'Private' },
        },
        required: ['repo'],
      },
    });
    assert.equal(a.approval.kind, 'question');
    assert.equal(a.approval.title, 'github needs input');
    assert.equal(a.approval.questions?.length, 3);
    assert.deepEqual(a.approval.questions?.[0].options, [{ label: 'a/b' }, { label: 'c/d' }]);
    assert.deepEqual(a.approval.questions?.[2].options, [{ label: 'Yes' }, { label: 'No' }]);
    h.hub.respondApproval(a.approval.id, 'allow', undefined, { repo: 'c/d', count: '3', private: 'Yes' });
    assert.deepEqual((await fake.waitResponse(a.id)).result, { action: 'accept', content: { repo: 'c/d', count: 3, private: true }, _meta: null });

    const b = await ask('mcpServer/elicitation/request', { serverName: 'auth', mode: 'url', _meta: null, message: 'Sign in', url: 'https://example.com/login', elicitationId: 'e1' });
    assert.equal(b.approval.kind, 'tool');
    assert.equal(b.approval.detail, 'https://example.com/login');
    h.hub.respondApproval(b.approval.id, 'deny');
    assert.deepEqual((await fake.waitResponse(b.id)).result, { action: 'decline', content: null, _meta: null });
  });

  it('legacy execCommandApproval / applyPatchApproval → ReviewDecision', async () => {
    const id1 = ++rid;
    fake.request('execCommandApproval', { conversationId: tid, callId: 'call1', approvalId: null, command: ['/bin/zsh', '-lc', 'make build'], cwd: '/work/app', reason: null, parsedCmd: [] }, id1);
    await waitFor(() => !!pendingFor(id1), 3000, 'legacy exec');
    assert.equal(pendingFor(id1)?.summary, 'make build');
    h.hub.respondApproval(pendingFor(id1)!.id, 'allowAlways');
    assert.deepEqual((await fake.waitResponse(id1)).result, { decision: 'approved_for_session' });

    const id2 = ++rid;
    fake.request('applyPatchApproval', { conversationId: tid, callId: 'call2', fileChanges: { '/work/app/new.txt': { type: 'add', content: 'hello\n' } }, reason: null, grantRoot: null }, id2);
    await waitFor(() => !!pendingFor(id2), 3000, 'legacy patch');
    assert.equal(pendingFor(id2)?.diff, '--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1,1 @@\n+hello');
    h.hub.respondApproval(pendingFor(id2)!.id, 'deny', 'not now');
    assert.deepEqual((await fake.waitResponse(id2)).result, { decision: { denied: { rejection: 'not now' } } });
  });

  it('serverRequest/resolved cancels the phone card (resolvedBy local) and Baton stays silent', async () => {
    const a = await ask('item/commandExecution/requestApproval', { itemId: 'c9', startedAtMs: 1, environmentId: null, command: 'ls', cwd: '/work/app' });
    fake.notify('serverRequest/resolved', { threadId: tid, requestId: a.id });
    await waitFor(() => !pendingFor(a.id), 3000, 'cancelled');
    const resolved = h.conn.of('approval.resolved').find((e) => e.approvalId === a.approval.id);
    assert.equal(resolved?.resolvedBy, 'local');
    assert.equal(resolved?.decision, 'cancelled');
    await tick(100);
    assert.equal(fake.responses().some((r) => r.id === a.id), false);
  });

  it('turn end cancels outstanding approvals', async () => {
    const a = await ask('item/fileChange/requestApproval', { itemId: 'zz', startedAtMs: 1 });
    fake.notify('turn/completed', { threadId: tid, turn: { id: turnId, items: [], itemsView: 'notLoaded', status: 'interrupted', error: null, startedAt: 1, completedAt: 2, durationMs: 1 } });
    await waitFor(() => !pendingFor(a.id), 3000, 'cancelled at turn end');
    assert.equal(h.conn.of('approval.resolved').find((e) => e.approvalId === a.approval.id)?.resolvedBy, 'local');
  });

  it('answers currentTime/read and rejects unsupported requests', async () => {
    const id = ++rid;
    fake.request('currentTime/read', { threadId: tid }, id);
    const res = await fake.waitResponse(id);
    const now = Math.floor(Date.now() / 1000);
    const t = (res.result as Record<string, number>).currentTimeAt;
    assert.ok(Math.abs(t - now) <= 2);
    assert.equal(Number.isInteger(t), true);

    const id2 = ++rid;
    fake.request('item/tool/call', { threadId: tid, turnId, callId: 'x', tool: 'foo', arguments: {} }, id2);
    const res2 = await fake.waitResponse(id2);
    assert.equal((res2.error as Record<string, unknown>).code, -32601);

    const id3 = ++rid;
    fake.request('account/chatgptAuthTokens/refresh', {}, id3);
    const res3 = await fake.waitResponse(id3);
    assert.ok(res3.error);
  });

  it('approval ids differ across app-server restarts', async () => {
    const first = await ask('item/commandExecution/requestApproval', { itemId: 'r1', startedAtMs: 1, environmentId: null, command: 'ls', cwd: '/work/app' });
    const n = h.env.control.processes.length;
    fake.exit(1);
    // The phone card of the dead connection is withdrawn.
    await waitFor(() => !h.hub.getApproval(first.approval.id), 5000, 'withdrawn on crash');
    fake = await h.env.control.waitProcess(n + 1, 'stdio', 10_000);
    await fake.waitCall('thread/resume', 1, 10_000);
    await tick(50);
    // Same JSON-RPC id on the new connection.
    fake.request('item/commandExecution/requestApproval', { threadId: tid, turnId, itemId: 'r2', startedAtMs: 1, environmentId: null, command: 'ls', cwd: '/work/app' }, first.id);
    await waitFor(() => !!pendingFor(first.id), 3000, 'new approval');
    const second = pendingFor(first.id)!;
    assert.notEqual(second.id, first.approval.id);
    h.hub.respondApproval(second.id, 'allow');
    assert.deepEqual((await fake.waitResponse(first.id)).result, { decision: 'accept' });
  });
});
