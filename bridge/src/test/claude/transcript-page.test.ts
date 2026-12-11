import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import { decodeCursor, encodeCursor, mergeLive, olderPage, tailPage } from '../../adapters/claude/transcript-page.js';
import { BatonError, type TranscriptItem } from '../../protocol.js';

const item = (id: string, kind: TranscriptItem['kind'], text: string, ts = 1000, extra: Partial<TranscriptItem> = {}): TranscriptItem => ({ id, kind, ts, text, ...extra });

describe('transcript paging', () => {
  const items = Array.from({ length: 7 }, (_, i) => item(`i${i}`, 'assistant', `t${i}`));

  it('round-trips opaque cursors and rejects foreign ones', () => {
    assert.equal(decodeCursor(encodeCursor('msg_01#2')), 'msg_01#2');
    assert.throws(() => decodeCursor('older'), BatonError);
    assert.throws(() => decodeCursor('c1.'), BatonError);
  });

  it('pages from the newest items backwards', () => {
    const p1 = tailPage(items, 3);
    assert.deepEqual(p1.items.map((i) => i.id), ['i4', 'i5', 'i6']);
    const p2 = olderPage(items, p1.cursor!, 3);
    assert.deepEqual(p2.items.map((i) => i.id), ['i1', 'i2', 'i3']);
    const p3 = olderPage(items, p2.cursor!, 3);
    assert.deepEqual(p3.items.map((i) => i.id), ['i0']);
    assert.equal(p3.cursor, undefined);
    assert.equal(tailPage(items, 50).cursor, undefined);
    assert.deepEqual(olderPage(items, encodeCursor('gone'), 3).items, []);
  });
});

describe('transcript paging size budget', () => {
  const big = Array.from({ length: 60 }, (_, i) => item(`b${i}`, 'assistant', 'x'.repeat(100_000)));

  it('stops at the size budget and returns a cursor to the rest', () => {
    const p1 = tailPage(big, 200, 1_000_000);
    assert.ok(p1.items.length >= 1 && p1.items.length < 11, String(p1.items.length));
    assert.equal(p1.items.at(-1)?.id, 'b59');
    assert.ok(p1.cursor);
    const p2 = olderPage(big, p1.cursor, 100, 1_000_000);
    assert.equal(p2.items.at(-1)?.id, big[big.length - p1.items.length - 1]!.id);
    assert.ok(p2.cursor);
    assert.ok(JSON.stringify(p2.items).length <= 1_000_000 + 200);
  });

  it('always returns at least the newest item', () => {
    const p = tailPage([item('only', 'assistant', 'y'.repeat(50_000))], 10, 1000);
    assert.deepEqual(p.items.map((i) => i.id), ['only']);
    assert.equal(p.cursor, undefined);
  });
});

describe('mergeLive', () => {
  it('lays live items over file items and appends the ones the file lacks', () => {
    const file = [item('u1', 'user', 'go', 1000), item('msg_A#0', 'assistant', 'partial')];
    const live = [item('msg_A#0', 'assistant', 'partial and more', 1100, { streaming: true }), item('toolu_1', 'tool', '', 1200)];
    assert.deepEqual(mergeLive(file, live).map((i) => [i.id, i.text]), [['u1', 'go'], ['msg_A#0', 'partial and more'], ['toolu_1', '']]);
  });

  it('skips prompts and blocks the file already holds under other ids', () => {
    const file = [item('file-uuid', 'user', 'run it', 10_000), item('msg_B#0', 'reasoning', 'thinking'), item('msg_B#1', 'assistant', 'Done.')];
    const live = [item('live-uuid', 'user', 'run it', 10_500), item('msg_B#2', 'assistant', 'Done.'), item('msg_B#3', 'assistant', 'Another block')];
    assert.deepEqual(mergeLive(file, live).map((i) => i.id), ['file-uuid', 'msg_B#0', 'msg_B#1', 'msg_B#3']);
  });

  it('keeps a repeated prompt sent much later', () => {
    const file = [item('a', 'user', 'continue', 0)];
    const live = [item('b', 'user', 'continue', 10 * 60_000)];
    assert.deepEqual(mergeLive(file, live).map((i) => i.id), ['a', 'b']);
  });

  it('shows a message sent while Claude worked once, where Claude took it in minutes later', () => {
    const sent = 100_000;
    const file = [
      item('prompt', 'user', 'run the tests', 0),
      item('toolu_t', 'tool', '', 1_000),
      item('q-cli', 'user', 'and update the changelog', sent + 180_000, { via: 'queued' }),
      item('msg_C#0', 'assistant', 'Tests pass; changelog updated.', sent + 200_000),
    ];
    const live = [item('prompt', 'user', 'run the tests', 0), item('baton-uuid', 'user', 'and update the changelog', sent, { via: 'queued' })];
    assert.deepEqual(mergeLive(file, live).map((i) => i.id), ['prompt', 'toolu_t', 'q-cli', 'msg_C#0']);
  });

  it('matches each recorded message to one sent message; one not taken in yet keeps its place in time', () => {
    const file = [
      item('p', 'user', 'go', 0),
      item('toolu_a', 'tool', '', 10_000),
      item('q1', 'user', 'continue', 400_000, { via: 'queued' }),
      item('msg_D#0', 'assistant', 'Continuing.', 410_000),
    ];
    const live = [
      item('l1', 'user', 'continue', 20_000, { via: 'queued' }),
      // Sent a second time while Claude still worked: not in the file yet.
      item('l2', 'user', 'continue ', 30_000, { via: 'queued' }),
    ];
    // The first copy is the one Claude took in; the second was sent before the file's later items, so it is not the newest.
    assert.deepEqual(mergeLive(file, live).map((i) => i.id), ['p', 'toolu_a', 'l2', 'q1', 'msg_D#0']);
    // A message newer than everything in the file is still appended.
    assert.deepEqual(mergeLive(file, [item('l3', 'user', 'thanks', 500_000)]).map((i) => i.id), ['p', 'toolu_a', 'q1', 'msg_D#0', 'l3']);
  });
});
