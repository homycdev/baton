import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { parseLine } from '../../adapters/claude/jsonl.js';
import { MetaTracker } from '../../adapters/claude/meta.js';
import { TranscriptMapper } from '../../adapters/claude/transcript-map.js';
import type { TranscriptItem } from '../../protocol.js';
import { assistantLine, toolResultLine, userLine, type Ctx } from './helpers.js';

const ctx: Ctx = { sessionId: 'aaaaaaaa-0000-4000-8000-000000000001', cwd: '/work/app' };

function mapAll(lines: string[]): TranscriptMapper {
  const m = new TranscriptMapper();
  for (const l of lines) {
    const rec = parseLine(l);
    if (rec) m.consume(rec);
  }
  return m;
}

function tool(m: TranscriptMapper, id: string): NonNullable<TranscriptItem['tool']> {
  const item = m.get(id);
  assert.ok(item?.tool, `tool item ${id}`);
  return item.tool;
}

const use = (id: string, name: string, input: Record<string, unknown>) => ({ type: 'tool_use', id, name, input });

/** One assistant tool call plus its result. */
function call(n: number, name: string, input: Record<string, unknown>, result: unknown, opts: { isError?: boolean; toolUseResult?: unknown } = {}): string[] {
  const id = `toolu_${n}`;
  return [
    assistantLine(ctx, `a-t${n}`, `msg_t${n}`, use(id, name, input), 0, 10 + n, { stop: 'tool_use' }),
    toolResultLine(ctx, `u-t${n}`, id, result, 11 + n, opts),
  ];
}

describe('TranscriptMapper', () => {
  it('maps prompts, thinking and replies with stable ids', () => {
    const lines = [
      userLine(ctx, 'u-1', 'Please add input validation', 0),
      assistantLine(ctx, 'a-1', 'msg_1', { type: 'thinking', thinking: 'Look at the handler first.', signature: 'sig' }, 0, 1),
      assistantLine(ctx, 'a-2', 'msg_1', { type: 'text', text: 'I will validate the body.' }, 1, 2, { stop: 'end_turn' }),
    ];
    const items = mapAll(lines).list();
    assert.deepEqual(
      items.map((i) => [i.id, i.kind, i.text]),
      [
        ['u-1', 'user', 'Please add input validation'],
        ['msg_1#0', 'reasoning', 'Look at the handler first.'],
        ['msg_1#1', 'assistant', 'I will validate the body.'],
      ],
    );
    assert.ok(items.every((i) => i.turnId === 'u-1'));
    // Re-mapping the same lines yields the same ids.
    assert.deepEqual(mapAll(lines).list().map((i) => i.id), items.map((i) => i.id));
  });

  it('maps every tool kind and applies results to the same item', () => {
    const lines = [
      userLine(ctx, 'u-0', 'Go', 0),
      ...call(1, 'Bash', { command: 'npm test\n# second line', description: 'Run tests' }, 'all passed', {
        toolUseResult: { stdout: 'all passed', stderr: '', interrupted: false },
      }),
      ...call(2, 'Bash', { command: 'false' }, 'Exit code 1\nfailure', { isError: true }),
      ...call(3, 'Edit', { file_path: '/work/app/src/a.ts', old_string: 'const a = 1;', new_string: 'const a = 2;' }, 'ok', {
        toolUseResult: {
          filePath: '/work/app/src/a.ts',
          structuredPatch: [{ oldStart: 3, oldLines: 1, newStart: 3, newLines: 1, lines: ['-const a = 1;', '+const a = 2;'] }],
        },
      }),
      ...call(4, 'Write', { file_path: '/work/app/NEW.md', content: 'hello\n' }, 'File created', {
        toolUseResult: { type: 'create', filePath: '/work/app/NEW.md', content: 'hello\n', originalFile: null, structuredPatch: [] },
      }),
      ...call(5, 'Read', { file_path: '/work/app/src/a.ts' }, '1\tconst a = 2;'),
      ...call(6, 'Grep', { pattern: 'TODO', path: 'src' }, 'src/a.ts'),
      ...call(7, 'Glob', { pattern: '**/*.ts' }, 'src/a.ts'),
      ...call(8, 'WebFetch', { url: 'https://example.com/docs/page', prompt: 'summarize' }, 'summary'),
      ...call(9, 'Task', { description: 'Explore the repo', prompt: 'look around', subagent_type: 'Explore' }, 'report'),
      ...call(10, 'TodoWrite', { todos: [{ content: 'Write tests', status: 'completed', activeForm: 'Writing tests' }, { content: 'Ship', status: 'in_progress', activeForm: 'Shipping' }] }, 'Todos updated'),
      ...call(11, 'ExitPlanMode', { plan: '# Plan\n1. Do it' }, 'approved'),
      ...call(12, 'mcp__github__create_issue', { title: 'Bug' }, 'created'),
      ...call(13, 'MultiEdit', { file_path: 'src/b.ts', edits: [{ old_string: 'x', new_string: 'y' }] }, 'ok'),
      ...call(14, 'SomethingNew', { name: 'thing' }, 'fine'),
      ...call(15, 'Bash', { command: 'rm -rf build' }, "The user doesn't want to proceed with this tool use. The tool use was rejected.", { isError: true }),
    ];
    const m = mapAll(lines);

    const bash = tool(m, 'toolu_1');
    assert.equal(bash.kind, 'shell');
    assert.equal(bash.title, 'npm test');
    assert.equal(bash.input, 'npm test\n# second line');
    assert.equal(bash.status, 'ok');
    assert.equal(bash.exitCode, 0);
    assert.equal(bash.output, 'all passed');

    const failed = tool(m, 'toolu_2');
    assert.equal(failed.status, 'error');
    assert.equal(failed.exitCode, 1);

    const edit = tool(m, 'toolu_3');
    assert.equal(edit.kind, 'edit');
    assert.equal(edit.path, '/work/app/src/a.ts');
    assert.match(edit.diff ?? '', /@@ -3 \+3 @@\n-const a = 1;\n\+const a = 2;/);
    assert.match(edit.diff ?? '', /^--- a\/src\/a\.ts\n\+\+\+ b\/src\/a\.ts/);

    const write = tool(m, 'toolu_4');
    assert.equal(write.kind, 'write');
    assert.match(write.diff ?? '', /^--- \/dev\/null\n\+\+\+ b\/NEW\.md\n@@ -0,0 \+1 @@\n\+hello/);

    assert.equal(tool(m, 'toolu_5').kind, 'read');
    assert.equal(tool(m, 'toolu_6').kind, 'search');
    assert.equal(tool(m, 'toolu_7').kind, 'search');
    assert.equal(tool(m, 'toolu_8').kind, 'web');
    assert.equal(tool(m, 'toolu_8').title, 'Fetch example.com/docs/page');
    assert.equal(tool(m, 'toolu_9').kind, 'task');
    const todo = tool(m, 'toolu_10');
    assert.equal(todo.kind, 'todo');
    assert.deepEqual(todo.todos, [
      { text: 'Write tests', status: 'completed' },
      { text: 'Ship', status: 'in_progress' },
    ]);
    assert.equal(tool(m, 'toolu_11').kind, 'plan');
    const mcp = tool(m, 'toolu_12');
    assert.equal(mcp.kind, 'mcp');
    assert.equal(mcp.title, 'github: create_issue');
    assert.equal(tool(m, 'toolu_13').kind, 'edit');
    assert.equal(tool(m, 'toolu_14').kind, 'other');
    assert.equal(tool(m, 'toolu_15').status, 'denied');
    // One item per tool call: results update in place.
    assert.equal(m.list().filter((i) => i.kind === 'tool').length, 15);
  });

  it('truncates large tool input and output to the protocol limits', () => {
    const big = 'x'.repeat(50_000);
    const m = mapAll(call(1, 'Bash', { command: `echo ${big}` }, big));
    const t = tool(m, 'toolu_1');
    assert.ok((t.input ?? '').length <= 4096 + 1);
    assert.ok((t.output ?? '').length <= 16 * 1024 + 1);
  });

  it('closes unfinished tools on the next prompt and records interruptions', () => {
    const lines = [
      userLine(ctx, 'u-1', 'Run it', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_x', 'Bash', { command: 'sleep 100' }), 0, 1, { stop: 'tool_use' }),
      userLine(ctx, 'u-2', [{ type: 'text', text: '[Request interrupted by user for tool use]' }], 5),
      userLine(ctx, 'u-3', 'Never mind', 6),
    ];
    const m = mapAll(lines);
    assert.equal(tool(m, 'toolu_x').status, 'error');
    assert.equal(m.get('u-2')?.kind, 'system');
    assert.equal(m.get('u-2')?.text, 'Interrupted by the user');
  });

  it('skips meta, sidechain and noise lines; shows commands, compaction and API errors', () => {
    const lines = [
      userLine(ctx, 'u-meta', 'Caveat: hidden', 0, { isMeta: true }),
      userLine(ctx, 'u-side', 'subagent prompt', 0, { isSidechain: true }),
      JSON.stringify({ type: 'file-history-snapshot', messageId: 'x', snapshot: { trackedFileBackups: {} } }),
      JSON.stringify({ type: 'api-request-blob', blob: 'y'.repeat(1000) }),
      userLine(ctx, 'u-cmd', '<command-name>/compact</command-name>\n<command-message>compact</command-message>\n<command-args></command-args>', 1),
      JSON.stringify({ type: 'system', subtype: 'compact_boundary', uuid: 's-1', timestamp: '2026-12-01T10:00:02.000Z', compactMetadata: { trigger: 'manual' } }),
      userLine(ctx, 'u-sum', 'This session is being continued from a previous conversation...', 3, { isCompactSummary: true, isVisibleInTranscriptOnly: true }),
      assistantLine(ctx, 'a-err', 'msg_err', { type: 'text', text: 'API Error: 529 overloaded' }, 0, 4, { model: '<synthetic>', extra: { isApiErrorMessage: true } }),
      '{"type":"user", "broken json',
    ];
    const items = mapAll(lines).list();
    assert.deepEqual(
      items.map((i) => [i.kind, i.text]),
      [
        ['user', '/compact'],
        ['system', 'Conversation compacted on request — earlier messages were summarized'],
        ['system', items[2]?.text],
        ['error', 'API Error: 529 overloaded'],
      ],
    );
  });
});

describe('MetaTracker', () => {
  it('derives title candidates, model, branch and turn state', () => {
    const meta = new MetaTracker();
    const lines = [
      userLine(ctx, 'u-1', 'Refactor the payment module\nwith care', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Bash', { command: 'npm test' }), 0, 1, { stop: 'tool_use' }),
    ];
    for (const l of lines) meta.apply(parseLine(l)!);
    assert.equal(meta.meta.firstPrompt, 'Refactor the payment module with care');
    assert.equal(meta.meta.model, 'claude-opus-4-5');
    assert.equal(meta.meta.gitBranch, 'main');
    assert.equal(meta.meta.turnState, 'running');
    assert.equal(meta.meta.lastActivity, 'npm test');
    const results = meta.apply(parseLine(toolResultLine(ctx, 'u-2', 'toolu_1', 'ok', 2))!);
    assert.deepEqual(results.map((r) => [r.toolUseId, r.name]), [['toolu_1', 'Bash']]);
    meta.apply(parseLine(assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'All green.' }, 0, 3, { stop: 'end_turn' }))!);
    assert.equal(meta.meta.turnState, 'idle');
    assert.equal(meta.meta.lastAssistantText, 'All green.');
    meta.apply({ type: 'custom-title', customTitle: 'Payments refactor', sessionId: ctx.sessionId });
    assert.equal(meta.meta.customTitle, 'Payments refactor');
  });

  it('tracks plan progress from TodoWrite and the task tools', () => {
    const meta = new MetaTracker();
    meta.apply(parseLine(assistantLine(ctx, 'a-1', 'msg_1', use('t1', 'TodoWrite', { todos: [
      { content: 'A', status: 'completed', activeForm: 'Doing A' },
      { content: 'B', status: 'in_progress', activeForm: 'Doing B' },
      { content: 'C', status: 'pending', activeForm: 'Doing C' },
    ] }), 0, 1))!);
    assert.deepEqual(meta.progress.progress(), { done: 1, total: 3, current: 'Doing B' });

    const tasks = new MetaTracker();
    tasks.apply(parseLine(assistantLine(ctx, 'a-2', 'msg_2', use('t2', 'TaskCreate', { subject: 'Write docs', description: 'd', activeForm: 'Writing docs' }), 0, 1))!);
    tasks.apply(parseLine(toolResultLine(ctx, 'u-2', 't2', 'Task #1 created successfully: Write docs', 2, { toolUseResult: { task: { id: '1', subject: 'Write docs' } } }))!);
    tasks.apply(parseLine(assistantLine(ctx, 'a-3', 'msg_3', use('t3', 'TaskUpdate', { taskId: '1', status: 'in_progress' }), 0, 3))!);
    assert.deepEqual(tasks.progress.progress(), { done: 0, total: 1, current: 'Writing docs' });
    tasks.apply(parseLine(assistantLine(ctx, 'a-4', 'msg_4', use('t4', 'TaskUpdate', { taskId: '1', status: 'completed' }), 0, 4))!);
    assert.deepEqual(tasks.progress.progress(), { done: 1, total: 1 });
  });
});
