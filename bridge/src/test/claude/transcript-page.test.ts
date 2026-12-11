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
});
