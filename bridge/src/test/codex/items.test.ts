/** ThreadItem (v2) → TranscriptItem mapping, one case per item type. */
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { activityOf, changeDiff, changesDiff, mapThreadItem, mapToolStatus, planTodos, progressOf, userInputText } from '../../adapters/codex/items.js';
import { LIMITS } from '../../protocol.js';

const ctx = { turnId: 't1', ts: 1000, cwd: '/work/app' };

function map(item: Record<string, unknown>, extra: Partial<typeof ctx & { streaming: boolean }> = {}) {
  const out = mapThreadItem(item, { ...ctx, ...extra });
  assert.ok(out, `mapped ${String(item.type)}`);
  return out;
}

describe('codex items mapping', () => {
  it('userMessage → user text with attachment markers', () => {
    const out = map({
      type: 'userMessage',
      id: 'u1',
      clientId: null,
      content: [
        { type: 'text', text: 'Look at this', text_elements: [] },
        { type: 'localImage', path: '/tmp/shot.png' },
        { type: 'mention', name: 'app.ts', path: '/work/app/app.ts' },
        { type: 'skill', name: 'deploy', path: '/x' },
      ],
    });
    assert.equal(out.id, 't1:u1');
    assert.equal(out.kind, 'user');
    assert.equal(out.turnId, 't1');
    assert.equal(out.ts, 1000);
    assert.equal(out.text, 'Look at this\n[image: shot.png]\n@app.ts\n[skill: deploy]');
  });

  it('agentMessage → assistant markdown (streaming flag while in progress)', () => {
    const out = map({ type: 'agentMessage', id: 'a1', text: '**Done**', phase: 'final_answer', memoryCitation: null }, { streaming: true });
    assert.equal(out.kind, 'assistant');
    assert.equal(out.text, '**Done**');
    assert.equal(out.streaming, true);
    assert.equal(activityOf(out), '**Done**');
  });

  it('reasoning → summary text; empty finished reasoning is dropped', () => {
    const out = map({ type: 'reasoning', id: 'r1', summary: ['First', 'Second'], content: ['raw'] });
    assert.equal(out.kind, 'reasoning');
    assert.equal(out.text, 'First\n\nSecond');
    assert.equal(mapThreadItem({ type: 'reasoning', id: 'r2', summary: [], content: [] }, ctx), undefined);
  });

  it('commandExecution → shell tool with output tail, exit code and duration', () => {
    const long = 'x'.repeat(LIMITS.toolOutputMax + 100) + 'END';
    const out = map({
      type: 'commandExecution',
      id: 'c1',
      command: 'npm test',
      cwd: '/work/app',
      processId: null,
      source: 'agent',
      status: 'completed',
      commandActions: [],
      aggregatedOutput: long,
      exitCode: 1,
      durationMs: 1234,
    });
    assert.equal(out.kind, 'tool');
    assert.equal(out.tool?.kind, 'shell');
    assert.equal(out.tool?.name, 'commandExecution');
    assert.equal(out.tool?.title, 'npm test');
    assert.equal(out.tool?.input, 'npm test');
    assert.equal(out.tool?.status, 'error');
    assert.equal(out.tool?.exitCode, 1);
    assert.equal(out.tool?.durationMs, 1234);
    assert.equal(out.tool?.output?.length, LIMITS.toolOutputMax);
    assert.ok(out.tool?.output?.startsWith('…'));
    assert.ok(out.tool?.output?.endsWith('END'));
  });

  it('commandExecution with read/search actions → read / search tools', () => {
    const read = map({ type: 'commandExecution', id: 'c2', command: 'cat a.ts', cwd: '/work/app', status: 'completed', exitCode: 0, commandActions: [{ type: 'read', command: 'cat a.ts', name: 'a.ts', path: '/work/app/a.ts' }] });
    assert.equal(read.tool?.kind, 'read');
    assert.equal(read.tool?.title, 'Read a.ts');
    assert.equal(read.tool?.path, '/work/app/a.ts');
    assert.equal(read.tool?.status, 'ok');
    const search = map({ type: 'commandExecution', id: 'c3', command: 'rg foo src', cwd: '/work/app', status: 'inProgress', commandActions: [{ type: 'search', command: 'rg foo src', query: 'foo', path: '/work/app/src' }] });
    assert.equal(search.tool?.kind, 'search');
    assert.equal(search.tool?.title, 'Search foo in src');
    assert.equal(search.tool?.status, 'running');
    const declined = map({ type: 'commandExecution', id: 'c4', command: 'rm -rf x', cwd: '/work/app', status: 'declined', commandActions: [] });
    assert.equal(declined.tool?.status, 'denied');
  });

  it('fileChange → edit tool with a unified diff and path', () => {
    const out = map({
      type: 'fileChange',
      id: 'f1',
      status: 'completed',
      changes: [{ path: '/work/app/src/a.ts', kind: { type: 'update', move_path: null }, diff: '@@ -1 +1 @@\n-a\n+b\n' }],
    });
    assert.equal(out.tool?.kind, 'edit');
    assert.equal(out.tool?.title, 'Edit src/a.ts');
    assert.equal(out.tool?.path, '/work/app/src/a.ts');
    assert.equal(out.tool?.diff, '--- a/src/a.ts\n+++ b/src/a.ts\n@@ -1 +1 @@\n-a\n+b\n');
    const add = map({ type: 'fileChange', id: 'f2', status: 'inProgress', changes: [{ path: '/work/app/new.md', kind: { type: 'add' }, diff: 'line1\nline2\n' }] });
    assert.equal(add.tool?.kind, 'write');
    assert.equal(add.tool?.title, 'Create new.md');
    assert.equal(add.tool?.diff, '--- /dev/null\n+++ b/new.md\n@@ -0,0 +1,2 @@\n+line1\n+line2');
    const many = map({
      type: 'fileChange',
      id: 'f3',
      status: 'failed',
      changes: [
        { path: '/work/app/a', kind: { type: 'delete' }, diff: 'gone\n' },
        { path: '/elsewhere/b', kind: { type: 'update', move_path: '/elsewhere/c' }, diff: '@@ -1 +1 @@\n-x\n+y' },
      ],
    });
    assert.equal(many.tool?.title, 'Edit 2 files');
    assert.equal(many.tool?.status, 'error');
    assert.match(many.tool?.diff ?? '', /--- a\/a\n\+\+\+ \/dev\/null\n@@ -1,1 \+0,0 @@\n-gone/);
    assert.match(many.tool?.diff ?? '', /--- \/elsewhere\/b\n\+\+\+ \/elsewhere\/c/);
  });

  it('fileChange diffs are capped at 64 KB in the transcript, but changesDiff keeps all of it (approvals)', () => {
    const big = '@@ -1 +1 @@\n' + '+'.repeat(LIMITS.diffMax * 2) + '\n+END';
    const change = { path: 'x', kind: { type: 'update', move_path: null }, diff: big };
    const out = map({ type: 'fileChange', id: 'f4', status: 'completed', changes: [change] });
    assert.equal(out.tool?.diff?.length, LIMITS.diffMax);
    const whole = changesDiff([change, { path: 'y', kind: { type: 'add' }, diff: 'new\n' }]);
    assert.ok(whole && whole.length > LIMITS.diffMax * 2, 'uncut');
    assert.ok(whole.includes('+END\n--- /dev/null\n+++ b/y'), 'every change, in order');
  });

  it('mcpToolCall → mcp tool with arguments and result text', () => {
    const out = map({
      type: 'mcpToolCall',
      id: 'm1',
      server: 'github',
      tool: 'create_issue',
      status: 'completed',
      arguments: { title: 'Bug' },
      appContext: null,
      pluginId: null,
      result: { content: [{ type: 'text', text: 'Created #1' }], structuredContent: null, _meta: null },
      error: null,
      durationMs: 50,
    });
    assert.equal(out.tool?.kind, 'mcp');
    assert.equal(out.tool?.name, 'mcp__github__create_issue');
    assert.equal(out.tool?.title, 'github: create_issue');
    assert.equal(out.tool?.input, '{\n  "title": "Bug"\n}');
    assert.equal(out.tool?.output, 'Created #1');
    assert.equal(out.tool?.status, 'ok');
    const failed = map({ type: 'mcpToolCall', id: 'm2', server: 's', tool: 't', status: 'failed', arguments: null, result: null, error: { message: 'boom' } });
    assert.equal(failed.tool?.status, 'error');
    assert.equal(failed.tool?.output, 'boom');
  });

  it('webSearch → web tool titled by the action', () => {
    assert.equal(map({ type: 'webSearch', id: 'w1', query: 'node zstd', action: { type: 'search', query: 'node zstd', queries: null }, results: null }).tool?.title, 'Search the web: node zstd');
    assert.equal(map({ type: 'webSearch', id: 'w2', query: '', action: { type: 'openPage', url: 'https://nodejs.org' } }).tool?.title, 'Open https://nodejs.org');
    const find = map({ type: 'webSearch', id: 'w3', query: '', action: { type: 'findInPage', url: 'https://x.dev', pattern: 'zstd' } });
    assert.equal(find.tool?.kind, 'web');
    assert.equal(find.tool?.title, 'Find "zstd" in https://x.dev');
  });

  it('plan → plan tool with the plan text; plan steps → todos and progress', () => {
    const out = map({ type: 'plan', id: 'p1', text: '1. Do it' });
    assert.equal(out.tool?.kind, 'plan');
    assert.equal(out.text, '1. Do it');
    const todos = planTodos([
      { step: 'A', status: 'completed' },
      { step: 'B', status: 'inProgress' },
      { step: 'C', status: 'pending' },
      { status: 'pending' },
    ]);
    assert.deepEqual(todos, [
      { text: 'A', status: 'completed' },
      { text: 'B', status: 'in_progress' },
      { text: 'C', status: 'pending' },
    ]);
    assert.deepEqual(progressOf(todos), { done: 1, total: 3, current: 'B' });
    assert.equal(progressOf([]), undefined);
  });

  it('dynamicToolCall / collabAgentToolCall / subAgentActivity → other / task tools', () => {
    const dyn = map({ type: 'dynamicToolCall', id: 'd1', namespace: 'ns', tool: 'run', arguments: { a: 1 }, status: 'completed', contentItems: [{ type: 'inputText', text: 'out' }], success: false, durationMs: 3 });
    assert.equal(dyn.tool?.name, 'ns.run');
    assert.equal(dyn.tool?.status, 'error');
    assert.equal(dyn.tool?.output, 'out');
    const collab = map({ type: 'collabAgentToolCall', id: 'k1', tool: 'spawnAgent', status: 'inProgress', senderThreadId: 'a', receiverThreadIds: ['b'], prompt: 'Review the diff', model: null, reasoningEffort: null, agentsStates: { b: { status: 'running', message: null } } });
    assert.equal(collab.tool?.kind, 'task');
    assert.equal(collab.tool?.title, 'Start sub-agent: Review the diff');
    assert.equal(collab.tool?.output, 'running');
    assert.equal(collab.tool?.orchestration?.agents[0].id, 'b');
    assert.equal(collab.tool?.orchestration?.agents[0].status, 'running');
    const act = map({ type: 'subAgentActivity', id: 's1', kind: 'interacted', agentThreadId: 'b', agentPath: 'reviewer' });
    assert.equal(act.tool?.title, 'Sub-agent replied: reviewer');
  });

  it('imageView / imageGeneration / sleep / review / compaction / hookPrompt', () => {
    assert.equal(map({ type: 'imageView', id: 'i1', path: '/tmp/a.png' }).tool?.title, 'View image a.png');
    const gen = map({ type: 'imageGeneration', id: 'g1', status: 'completed', revisedPrompt: 'a cat', result: '', savedPath: '/tmp/cat.png' });
    assert.equal(gen.tool?.path, '/tmp/cat.png');
    assert.equal(map({ type: 'sleep', id: 'z1', durationMs: 3000 }).text, 'Waited 3 s');
    assert.equal(map({ type: 'enteredReviewMode', id: 'e1', review: 'current changes' }).text, 'Review started: current changes');
    const exited = map({ type: 'exitedReviewMode', id: 'e2', review: 'Looks good' });
    assert.equal(exited.kind, 'assistant');
    assert.equal(map({ type: 'contextCompaction', id: 'cc' }).text, 'Context compacted');
    assert.equal(map({ type: 'hookPrompt', id: 'h1', fragments: [{ text: 'Remember tests', hookRunId: 'r' }] }).text, 'Hook: Remember tests');
  });

  it('unknown item types → a generic system item; junk is ignored', () => {
    const out = map({ type: 'teleport', id: 'x1' });
    assert.equal(out.kind, 'system');
    assert.equal(out.text, 'Unsupported Codex item (teleport)');
    assert.equal(mapThreadItem(null, ctx), undefined);
    assert.equal(mapThreadItem('nope', ctx), undefined);
  });

  it('helpers: status mapping, user input text, diffs without headers', () => {
    assert.equal(mapToolStatus('inProgress'), 'running');
    assert.equal(mapToolStatus('completed', 0), 'ok');
    assert.equal(mapToolStatus('completed', 2), 'error');
    assert.equal(mapToolStatus('declined'), 'denied');
    assert.equal(userInputText([{ type: 'image', url: 'data:' }]), '[image]');
    assert.equal(changeDiff({ path: 'a', kind: { type: 'update', move_path: null }, diff: 'diff --git a/a b/a\n' }), 'diff --git a/a b/a\n');
  });
});
