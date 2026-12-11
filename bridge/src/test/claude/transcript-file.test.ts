import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import { LineSplitter, readHeadTail } from '../../adapters/claude/jsonl.js';
import { TranscriptFile } from '../../adapters/claude/transcript-file.js';
import { appendLines, assistantLine, tempDir, toolResultLine, userLine, writeLines, type Ctx } from './helpers.js';

const ctx: Ctx = { sessionId: 'bbbbbbbb-0000-4000-8000-000000000002', cwd: '/work/svc' };

describe('LineSplitter', () => {
  it('keeps partial lines (and split multi-byte characters) until their newline arrives', () => {
    const s = new LineSplitter();
    const bytes = Buffer.from('{"a":"héllo"}\n{"b":2}\n{"c":', 'utf8');
    const cut = bytes.indexOf(0xc3) + 1; // split inside "é"
    assert.deepEqual(s.push(bytes.subarray(0, cut)), []);
    assert.deepEqual(s.push(bytes.subarray(cut)), ['{"a":"héllo"}', '{"b":2}']);
    assert.equal(s.pendingBytes, 5);
    assert.deepEqual(s.push(Buffer.from('3}\n')), ['{"c":3}']);
  });

  it('drops a line longer than the cap instead of buffering it', () => {
    const s = new LineSplitter(16);
    assert.deepEqual(s.push(Buffer.from('x'.repeat(40))), []);
    assert.deepEqual(s.push(Buffer.from('yyy\n{"ok":1}\n')), ['{"ok":1}']);
  });
});

describe('readHeadTail', () => {
  const t = tempDir();
  after(t.cleanup);

  it('reads only the head and tail of a large file and reports the tail offset', async () => {
    const file = path.join(t.dir, 'big.jsonl');
    const lines = Array.from({ length: 2000 }, (_, i) => JSON.stringify({ i, pad: 'p'.repeat(50) }));
    writeLines(file, lines);
    fs.appendFileSync(file, '{"partial":');
    const ht = await readHeadTail(file, 1024, 2048);
    assert.equal(JSON.parse(ht.head[0]!).i, 0);
    assert.equal(JSON.parse(ht.tail.at(-1)!).i, 1999);
    assert.ok(ht.tail.length < 100);
    assert.equal(ht.endOffset, fs.statSync(file).size - '{"partial":'.length);
  });
});

describe('TranscriptFile', () => {
  const t = tempDir();
  after(t.cleanup);

  it('tails appended lines, including a line written in two parts', async () => {
    const file = path.join(t.dir, 'tail.jsonl');
    writeLines(file, [userLine(ctx, 'u-1', 'Start the migration', 0)]);
    const tf = new TranscriptFile(file);
    const mapper = await tf.load();
    assert.deepEqual(mapper.list().map((i) => i.id), ['u-1']);

    const line = assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_1', name: 'Bash', input: { command: 'make migrate' } }, 0, 1, { stop: 'tool_use' });
    fs.appendFileSync(file, line.slice(0, 30));
    let r = await tf.catchUp();
    assert.equal(r.changes.length, 0);
    fs.appendFileSync(file, `${line.slice(30)}\n`);
    r = await tf.catchUp();
    assert.deepEqual(r.changes.map((c) => [c.op, c.item.id, c.item.tool?.status]), [['add', 'toolu_1', 'running']]);

    appendLines(file, [toolResultLine(ctx, 'u-2', 'toolu_1', 'migrated', 2, { toolUseResult: { stdout: 'migrated', stderr: '', interrupted: false } })]);
    r = await tf.catchUp();
    assert.deepEqual(r.changes.map((c) => [c.op, c.item.id, c.item.tool?.status]), [['update', 'toolu_1', 'ok']]);
    assert.deepEqual(r.toolResults.map((x) => [x.toolUseId, x.name]), [['toolu_1', 'Bash']]);
    assert.equal(tf.meta.meta.turnState, 'running');
  });

  it('tracks metadata without keeping items until loaded', async () => {
    const file = path.join(t.dir, 'meta.jsonl');
    writeLines(file, [userLine(ctx, 'u-1', 'Explain the cache layer', 0)]);
    const tf = new TranscriptFile(file);
    await tf.catchUp();
    assert.equal(tf.loaded, false);
    assert.equal(tf.meta.meta.firstPrompt, 'Explain the cache layer');
    appendLines(file, [assistantLine(ctx, 'a-1', 'msg_1', { type: 'text', text: 'It is an LRU.' }, 0, 1, { stop: 'end_turn' })]);
    const r = await tf.catchUp();
    assert.equal(r.advanced, true);
    assert.equal(r.changes.length, 0);
    assert.equal(tf.meta.meta.turnState, 'idle');
  });

  it('starts over when the file is truncated or replaced', async () => {
    const file = path.join(t.dir, 'trunc.jsonl');
    writeLines(file, [userLine(ctx, 'u-1', 'First version of a long prompt', 0), userLine(ctx, 'u-2', 'second', 1)]);
    const tf = new TranscriptFile(file);
    await tf.load();
    writeLines(file, [userLine(ctx, 'u-9', 'new', 5)]);
    await tf.catchUp();
    assert.deepEqual((await tf.load()).list().map((i) => i.id), ['u-9']);
  });

  it('loads only the trailing window of a very large transcript', async () => {
    const file = path.join(t.dir, 'window.jsonl');
    const lines = Array.from({ length: 400 }, (_, i) => userLine(ctx, `u-${i}`, `prompt number ${i}`, i));
    writeLines(file, lines);
    const tf = new TranscriptFile(file, { windowBytes: 20_000 });
    const items = (await tf.load()).list();
    assert.ok(items.length > 10 && items.length < 400);
    assert.equal(items.at(-1)?.id, 'u-399');
    assert.equal(tf.meta.meta.firstPrompt, 'prompt number 0', 'metadata still comes from the head');
  });

  it('applies metadata exactly once when items are loaded after tailing', async () => {
    const file = path.join(t.dir, 'once.jsonl');
    const use = (id: string, name: string, input: Record<string, unknown>) => ({ type: 'tool_use', id, name, input });
    writeLines(file, [
      userLine(ctx, 'u-1', 'Plan the release', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('t1', 'TaskCreate', { subject: 'Tag the build', description: 'd', activeForm: 'Tagging' }), 0, 1, { stop: 'tool_use' }),
      toolResultLine(ctx, 'u-2', 't1', 'Task #1 created successfully: Tag the build', 2, { toolUseResult: { task: { id: '1', subject: 'Tag the build' } } }),
    ]);
    const tf = new TranscriptFile(file);
    await tf.catchUp();
    assert.equal(tf.meta.progress.progress()?.total, 1);
    // A line arrives after the last catch-up but before the load: the load must account for it once.
    appendLines(file, [
      assistantLine(ctx, 'a-2', 'msg_2', use('t2', 'TaskCreate', { subject: 'Publish notes', description: 'd', activeForm: 'Publishing' }), 0, 3, { stop: 'tool_use' }),
      toolResultLine(ctx, 'u-3', 't2', 'Task #2 created successfully: Publish notes', 4, { toolUseResult: { task: { id: '2', subject: 'Publish notes' } } }),
      JSON.stringify({ type: 'custom-title', customTitle: 'Release 2.0', sessionId: ctx.sessionId }),
    ]);
    const items = (await tf.load()).list();
    assert.deepEqual(items.map((i) => i.id), ['u-1', 't1', 't2']);
    assert.equal(tf.meta.progress.progress()?.total, 2, 'each task counted once');
    assert.equal(tf.meta.meta.customTitle, 'Release 2.0');
    assert.equal((await tf.catchUp()).advanced, false, 'nothing left to read');
  });

  it('a load reports the lines it consumed (they are not read again by the next catch-up)', async () => {
    const file = path.join(t.dir, 'consumed.jsonl');
    writeLines(file, [userLine(ctx, 'u-1', 'Run the build', 0)]);
    const tf = new TranscriptFile(file);
    await tf.load();
    appendLines(file, [
      assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_1', name: 'Bash', input: { command: 'make' } }, 0, 1, { stop: 'tool_use' }),
      toolResultLine(ctx, 'u-2', 'toolu_1', 'built', 2, { toolUseResult: { stdout: 'built', stderr: '', interrupted: false } }),
    ]);
    const { mapper, result } = await tf.loadWithChanges();
    assert.deepEqual(mapper.list().map((i) => i.id), ['u-1', 'toolu_1']);
    assert.deepEqual(result.changes.map((c) => [c.op, c.item.id]), [['add', 'toolu_1'], ['update', 'toolu_1']]);
    assert.deepEqual(result.toolResults.map((r) => r.toolUseId), ['toolu_1']);
    assert.equal((await tf.catchUp()).advanced, false);

    // A first load reports the tool results of lines past what was read before.
    const file2 = path.join(t.dir, 'consumed2.jsonl');
    writeLines(file2, [userLine(ctx, 'u-1', 'Run the build', 0)]);
    const tf2 = new TranscriptFile(file2);
    await tf2.catchUp();
    appendLines(file2, [
      assistantLine(ctx, 'a-1', 'msg_1', { type: 'tool_use', id: 'toolu_2', name: 'Bash', input: { command: 'make' } }, 0, 1, { stop: 'tool_use' }),
      toolResultLine(ctx, 'u-2', 'toolu_2', 'built', 2),
    ]);
    const first = await tf2.loadWithChanges();
    assert.deepEqual(first.result.toolResults.map((r) => r.toolUseId), ['toolu_2']);
  });

  it('a file that appears after its (empty) items were loaded yields every line as a change', async () => {
    const file = path.join(t.dir, 'appears.jsonl');
    const tf = new TranscriptFile(file);
    assert.equal((await tf.load()).size, 0);
    writeLines(file, [userLine(ctx, 'u-1', 'first prompt', 0), assistantLine(ctx, 'a-1', 'msg_1', { type: 'text', text: 'Hi.' }, 0, 1, { stop: 'end_turn' })]);
    const r = await tf.catchUp();
    assert.deepEqual(r.changes.map((c) => [c.op, c.item.id]), [['add', 'u-1'], ['add', 'msg_1#0']]);
  });

  it('a window that starts inside a line longer than 1 MB still loads the lines after it', async () => {
    const file = path.join(t.dir, 'longline.jsonl');
    const before = Array.from({ length: 5 }, (_, i) => userLine(ctx, `u-a${i}`, `early ${i}`, i));
    const huge = userLine(ctx, 'u-img', [{ type: 'text', text: 'see image' }, { type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'A'.repeat(3 * 1024 * 1024) } }], 10);
    const late = Array.from({ length: 5 }, (_, i) => userLine(ctx, `u-b${i}`, `late ${i}`, 20 + i));
    writeLines(file, [...before, huge, ...late]);
    const tf = new TranscriptFile(file, { windowBytes: 2 * 1024 * 1024 });
    const ids = (await tf.load()).list().map((i) => i.id);
    assert.deepEqual(ids, ['u-b0', 'u-b1', 'u-b2', 'u-b3', 'u-b4']);
  });

  it('copes with a missing file and picks it up once it appears', async () => {
    const file = path.join(t.dir, 'later.jsonl');
    const tf = new TranscriptFile(file);
    assert.equal((await tf.catchUp()).advanced, false);
    writeLines(file, [userLine(ctx, 'u-1', 'hello there', 0)]);
    assert.equal((await tf.catchUp()).advanced, true);
    assert.equal(tf.meta.meta.firstPrompt, 'hello there');
  });
});
