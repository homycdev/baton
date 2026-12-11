/**
 * Messages that reach a busy session (queued_command attachments), cross-session notes (Baton
 * nudges) and the effort / ultracode facts the transcript carries. Synthetic fixtures only.
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import { parseLine } from '../../adapters/claude/jsonl.js';
import { MetaTracker } from '../../adapters/claude/meta.js';
import { TranscriptFile } from '../../adapters/claude/transcript-file.js';
import { TranscriptMapper } from '../../adapters/claude/transcript-map.js';
import { classifyUserText, crossSessionMessage, taskNotification } from '../../adapters/claude/user-text.js';
import type { TranscriptItem } from '../../protocol.js';
import {
  appendLines,
  assistantLine,
  attachmentLine,
  envelope,
  peerOrigin,
  peerUserLine,
  queuedLine,
  taskNotificationText,
  tempDir,
  toolResultLine,
  userLine,
  workflowScript,
  writeLines,
  type Ctx,
} from './helpers.js';

const ctx: Ctx = { sessionId: 'aaaaaaaa-0000-4000-8000-0000000000a1', cwd: '/work/app' };
const t = tempDir('btq-');
after(t.cleanup);

function mapAll(lines: string[]): TranscriptMapper {
  const m = new TranscriptMapper();
  for (const l of lines) {
    const rec = parseLine(l);
    if (rec) m.consume(rec);
  }
  return m;
}

function brief(items: TranscriptItem[]): unknown[] {
  return items.map((i) => [i.id, i.kind, i.text, i.via ?? null, i.from ?? null]);
}

const use = (id: string, name: string, input: Record<string, unknown>) => ({ type: 'tool_use', id, name, input });

describe('user text classification', () => {
  it('turns cross-session envelopes into nudges with their sender, wrapper stripped', () => {
    const baton = classifyUserText(envelope('Baton', 'also run the linter'));
    assert.deepEqual(baton, { kind: 'user', text: 'also run the linter', prompt: true, titleWorthy: true, via: 'nudge', from: 'Baton' });
    const peer = classifyUserText(envelope('reviewer', 'found a bug'));
    assert.equal(peer?.kind, 'user');
    assert.equal(peer?.via, 'nudge');
    assert.equal(peer?.from, 'reviewer');
    assert.equal(peer?.titleWorthy, false);
    // A typed prompt that merely mentions the tag is a prompt.
    const typed = classifyUserText(`please explain ${envelope('Baton', 'x')}`);
    assert.equal(typed?.via, undefined);
    assert.equal(crossSessionMessage(`intro ${envelope('Baton', 'hi')} outro`), undefined);
    assert.deepEqual(crossSessionMessage(`intro ${envelope('Baton', 'hi')} outro`, false), { from: 'Baton', body: 'hi' });
    assert.equal(crossSessionMessage('<cross-session-message>no name</cross-session-message>')?.from, 'another session');
  });

  it("reads the sender of an envelope whatever attributes come first, as Claude Code writes them", () => {
    const raw = '<cross-session-message from="uds:/tmp/peer.sock" from-session="s1" from-name="reviewer" from-mode="prompting">\nfound a bug\n</cross-session-message>';
    assert.deepEqual(crossSessionMessage(raw), { from: 'reviewer', body: 'found a bug' });
    assert.deepEqual(crossSessionMessage(`Note:\n${raw}\nend`, false), { from: 'reviewer', body: 'found a bug' });
    assert.equal(crossSessionMessage('<cross-session-messages>x</cross-session-message>'), undefined, 'another tag');
    assert.equal(crossSessionMessage(`${raw} trailing`), undefined, 'not the whole text');
  });

  it('takes time linear in the text: tags without an end cannot stall the bridge', () => {
    // About 270-450 KB each: a pasted file or `!cat` output; the backtracking regexes took seconds per line here.
    const n = 20_000;
    const t0 = performance.now();
    for (const raw of [
      '<command-name '.repeat(n),
      `${'<command-name '.repeat(n)}</command-name>`,
      `<x>${'<bash-stdout '.repeat(n)}`,
      '<task-notification '.repeat(n),
      `<cross-session-message from-name="x">${'<cross-session-message '.repeat(n)}`,
    ]) {
      assert.equal(classifyUserText(raw)?.kind, 'user');
    }
    assert.equal(crossSessionMessage('<cross-session-message '.repeat(n), false), undefined);
    assert.equal(crossSessionMessage(`${'<cross-session-message '.repeat(n)}</cross-session-message>`, false), undefined);
    assert.equal(taskNotification('<task-notification '.repeat(n)), undefined);
    // A queued cross-session note whose origin does not carry the text: its envelope is searched for.
    const m = mapAll([queuedLine(ctx, 'q-big', '<cross-session-message '.repeat(n), 1, { origin: { kind: 'peer', from: 'session' } })]);
    assert.equal(m.size, 0);
    const ms = performance.now() - t0;
    assert.ok(ms < 1000, `took ${Math.round(ms)} ms`);
  });

  it('reads task notifications', () => {
    const n = taskNotification(taskNotificationText('w123', 'toolu_wf', 'completed', 'All three agents finished'));
    assert.deepEqual(n, { taskId: 'w123', toolUseId: 'toolu_wf', status: 'completed', summary: 'All three agents finished' });
    const cls = classifyUserText(taskNotificationText('b1', 'toolu_b', 'failed', 'Build broke'));
    assert.equal(cls?.kind, 'system');
    assert.equal(cls?.text, 'Background task: Build broke');
    assert.equal(cls?.task?.toolUseId, 'toolu_b');
  });
});

describe('queued messages and nudges in transcripts', () => {
  it('shows a message taken in mid-turn as a queued user item in the running turn', () => {
    const m = mapAll([
      userLine(ctx, 'u-1', 'Refactor the parser', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Bash', { command: 'npm test' }), 0, 1, { stop: 'tool_use' }),
      queuedLine(ctx, 'q-1', 'also keep the old API', 2),
      toolResultLine(ctx, 'u-2', 'toolu_1', 'ok', 3),
      assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Kept the old API.' }, 0, 4, { stop: 'end_turn' }),
    ]);
    const items = m.list();
    assert.deepEqual(brief(items), [
      ['u-1', 'user', 'Refactor the parser', null, null],
      ['toolu_1', 'tool', undefined, null, null],
      ['q-1', 'user', 'also keep the old API', 'queued', null],
      ['msg_2#0', 'assistant', 'Kept the old API.', null, null],
    ]);
    const queued = m.get('q-1')!;
    assert.equal(queued.turnId, 'u-1', 'it joins the running turn');
    assert.equal(m.get('toolu_1')?.tool?.status, 'ok', 'the open tool call was not interrupted');
  });

  it('shows Baton nudges whether they arrive mid-turn or start a turn', () => {
    const m = mapAll([
      userLine(ctx, 'u-1', 'Write the docs', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Read', { file_path: '/work/app/README.md' }), 0, 1, { stop: 'tool_use' }),
      queuedLine(ctx, 'q-n', envelope('Baton', 'mention the CLI flags'), 2, { origin: peerOrigin('Baton', 'mention the CLI flags') }),
      toolResultLine(ctx, 'u-2', 'toolu_1', 'readme', 3),
      assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Done.' }, 0, 4, { stop: 'end_turn' }),
      peerUserLine(ctx, 'u-peer', 'Baton', 'now run the tests', 10),
      assistantLine(ctx, 'a-3', 'msg_3', { type: 'text', text: 'Running them.' }, 0, 11, { stop: 'end_turn' }),
    ]);
    const nudges = m.list().filter((i) => i.via === 'nudge');
    assert.deepEqual(brief(nudges), [
      ['q-n', 'user', 'mention the CLI flags', 'nudge', 'Baton'],
      ['u-peer', 'user', 'now run the tests', 'nudge', 'Baton'],
    ]);
    assert.equal(m.get('msg_3#0')?.turnId, 'u-peer', 'a nudge that arrives while idle starts a turn');
    assert.ok(!nudges.some((i) => i.text?.includes('cross-session-message')), 'the envelope is never shown');
  });

  it('shows a note from another session with its sender; older CLIs store the bare envelope', () => {
    const m = mapAll([
      userLine(ctx, 'u-1', envelope('Baton', 'continue please'), 0),
      peerUserLine(ctx, 'u-2', 'planner', 'step 2 is ready', 5),
      // A peer origin without a body falls back to the envelope inside the line.
      userLine(ctx, 'u-3', `Note:\n${envelope('helper', 'from the envelope')}\nend`, 6, { isMeta: true, origin: { kind: 'peer', name: 'helper' } }),
      // Other meta lines stay hidden.
      userLine(ctx, 'u-4', 'internal reminder', 7, { isMeta: true }),
    ]);
    assert.deepEqual(brief(m.list()), [
      ['u-1', 'user', 'continue please', 'nudge', 'Baton'],
      ['u-2', 'user', 'step 2 is ready', 'nudge', 'planner'],
      ['u-3', 'user', 'from the envelope', 'nudge', 'helper'],
    ]);
  });

  it('shows one item when the same message is recorded queued and as a prompt', () => {
    // Queued first, then the same text as the next prompt with nothing from Claude in between.
    const a = mapAll([
      userLine(ctx, 'u-1', 'Start', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Bash', { command: 'make' }), 0, 1, { stop: 'tool_use' }),
      queuedLine(ctx, 'q-1', 'use the fast path', 2),
      userLine(ctx, 'u-2', 'use the fast path', 3),
      assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Using it.' }, 0, 4, { stop: 'end_turn' }),
    ]);
    assert.deepEqual(a.list().filter((i) => i.kind === 'user').map((i) => [i.id, i.via ?? null]), [['u-1', null], ['q-1', 'queued']]);
    assert.equal(a.get('msg_2#0')?.turnId, 'q-1', 'the reply belongs to the message shown');
    assert.equal(a.get('toolu_1')?.tool?.status, 'error', 'the new turn still closes the unfinished call');

    // Prompt first, then a queued line with the same text.
    const b = mapAll([userLine(ctx, 'u-1', 'deploy it', 0), queuedLine(ctx, 'q-1', 'deploy   it', 1)]);
    assert.deepEqual(b.list().map((i) => i.id), ['u-1']);

    // The same words again after Claude answered are a new message.
    const c = mapAll([
      userLine(ctx, 'u-1', 'Start', 0),
      assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Bash', { command: 'make' }), 0, 1, { stop: 'tool_use' }),
      queuedLine(ctx, 'q-1', 'yes', 2),
      toolResultLine(ctx, 'u-2', 'toolu_1', 'ok', 3),
      assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Shall I continue?' }, 0, 4, { stop: 'end_turn' }),
      userLine(ctx, 'u-3', 'yes', 5),
    ]);
    assert.deepEqual(c.list().filter((i) => i.kind === 'user').map((i) => i.id), ['u-1', 'q-1', 'u-3']);
  });

  it('maps queued background-task notifications like the ones that start a turn, and ignores other attachments', () => {
    const m = mapAll([
      userLine(ctx, 'u-1', 'Go', 0),
      queuedLine(ctx, 'q-t', taskNotificationText('b9', 'toolu_x', 'completed', 'Build finished'), 1, { mode: 'task-notification', origin: { kind: 'task-notification', producer: 'session-task' } }),
      attachmentLine(ctx, 'att-1', { type: 'date', date: '2026-12-01' }, 2),
      attachmentLine(ctx, 'att-2', { type: 'ultra_effort_enter', reminderType: 'full' }, 2),
    ]);
    assert.deepEqual(brief(m.list()), [
      ['u-1', 'user', 'Go', null, null],
      ['q-t', 'system', 'Background task: Build finished', null, null],
    ]);
  });

  it('keeps ids stable across reloads and handles content blocks', () => {
    const lines = [
      userLine(ctx, 'u-1', 'Start', 0),
      queuedLine(ctx, 'q-1', [{ type: 'text', text: 'look at this' }, { type: 'image', source: { type: 'base64', data: 'AAAA' } }], 1),
      JSON.stringify({ type: 'attachment', timestamp: '2026-12-01T10:00:02.000Z', attachment: { type: 'queued_command', prompt: 'no uuid', source_uuid: 'src-7', origin: { kind: 'human' } } }),
    ];
    const first = mapAll(lines).list();
    assert.deepEqual(brief(first), [
      ['u-1', 'user', 'Start', null, null],
      ['q-1', 'user', 'look at this\n[image]', 'queued', null],
      ['queued:src-7', 'user', 'no uuid', 'queued', null],
    ]);
    assert.deepEqual(mapAll(lines).list(), first);
  });
});

describe('live tailing of queued messages and nudges', () => {
  it('streams them as they are written, including a line written in two pieces', async () => {
    const file = path.join(t.dir, 'live.jsonl');
    writeLines(file, [userLine(ctx, 'u-1', 'Start the migration', 0), assistantLine(ctx, 'a-1', 'msg_1', use('toolu_1', 'Bash', { command: 'migrate' }), 0, 1, { stop: 'tool_use' })]);
    const tf = new TranscriptFile(file);
    const loaded = await tf.loadWithChanges();
    assert.equal(loaded.mapper.size, 2);

    const nudge = queuedLine(ctx, 'q-n', envelope('Baton', 'stop after step 3'), 2, { origin: peerOrigin('Baton', 'stop after step 3') });
    fs.appendFileSync(file, nudge.slice(0, 40)); // half a line: nothing yet
    assert.deepEqual((await tf.catchUp()).changes, []);
    fs.appendFileSync(file, `${nudge.slice(40)}\n`);
    const r1 = await tf.catchUp();
    assert.deepEqual(r1.changes.map((c) => [c.op, c.item.id, c.item.via, c.item.from]), [['add', 'q-n', 'nudge', 'Baton']]);

    appendLines(file, [queuedLine(ctx, 'q-2', 'and log the timings', 3), toolResultLine(ctx, 'u-2', 'toolu_1', 'migrated', 4), peerUserLine(ctx, 'u-p', 'Baton', 'thanks, now commit', 9)]);
    const r2 = await tf.catchUp();
    assert.deepEqual(
      r2.changes.map((c) => [c.op, c.item.id, c.item.via ?? null]),
      [
        ['add', 'q-2', 'queued'],
        ['update', 'toolu_1', null],
        ['add', 'u-p', 'nudge'],
      ],
    );
    // A fresh load of the same file has the same items under the same ids.
    const again = await new TranscriptFile(file).load();
    assert.deepEqual(again.list(), tf.peekMapper()!.list());
  });
});

describe('effort, ultracode and nudges in transcript metadata', () => {
  it('tracks the latest effort, ultracode markers and nudges that start turns', () => {
    const meta = new MetaTracker();
    const lines = [
      peerUserLine(ctx, 'u-1', 'Baton', 'Summarize the open issues', 0),
      assistantLine(ctx, 'a-1', 'msg_1', { type: 'text', text: 'Working.' }, 0, 1, { extra: { effort: 'high' } }),
      attachmentLine(ctx, 'att-1', { type: 'ultra_effort_enter', reminderType: 'full' }, 2),
      assistantLine(ctx, 'a-2', 'msg_2', { type: 'text', text: 'Done.' }, 0, 3, { stop: 'end_turn', extra: { effort: 'max' } }),
    ];
    for (const l of lines) meta.apply(parseLine(l)!);
    assert.equal(meta.meta.firstPrompt, 'Summarize the open issues', 'a Baton nudge can title a session');
    assert.equal(meta.meta.effort, 'max');
    assert.equal(meta.meta.ultracode, true);
    assert.equal(meta.meta.turnState, 'idle');
    meta.apply(parseLine(attachmentLine(ctx, 'att-2', { type: 'ultra_effort_exit' }, 5))!);
    assert.equal(meta.meta.ultracode, false);
    meta.apply(parseLine(assistantLine(ctx, 'a-3', 'msg_3', { type: 'text', text: 'x' }, 0, 6, { extra: { effort: 'turbo' } }))!);
    assert.equal(meta.meta.effort, 'max', 'unknown levels are ignored');
    const turn = new MetaTracker();
    turn.apply(parseLine(peerUserLine(ctx, 'u-9', 'Baton', 'go on', 0))!);
    assert.equal(turn.meta.turnState, 'running');
  });

  it('names a Workflow call after its script', () => {
    const m = mapAll([assistantLine(ctx, 'a-1', 'msg_1', use('toolu_wf', 'Workflow', { script: workflowScript('release-check', ['Scan', 'Report']) }), 0, 1, { stop: 'tool_use' })]);
    const tool = m.get('toolu_wf')?.tool;
    assert.equal(tool?.kind, 'workflow');
    assert.equal(tool?.title, 'Workflow: release-check');
    assert.match(tool?.input ?? '', /^export const meta = \{/);
  });
});
