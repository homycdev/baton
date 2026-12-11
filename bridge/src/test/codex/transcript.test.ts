/** Transcript paging over thread/turns/list (pure and against the fake app-server). */
import assert from 'node:assert/strict';
import { after, before, describe, it } from 'node:test';
import { decodeCursor, encodeCursor, loadTranscriptPage, mapTurn, pageFromAllTurns } from '../../adapters/codex/transcript.js';
import type { ThreadTurnsListParams } from '../../adapters/codex/generated/app-server.js';
import { T1, startHarness, threadFixture, waitFor, type Harness } from './helpers.js';

type Json = Record<string, unknown>;

function msg(id: string, text: string): Json {
  return { type: 'agentMessage', id, text, phase: null, memoryCitation: null };
}

function turn(n: number, items: Json[], status = 'completed', error: Json | null = null): Json {
  return { id: `turn-${n}`, items, itemsView: 'full', status, error, startedAt: 1_765_400_000 + n * 10, completedAt: 1_765_400_005 + n * 10, durationMs: 5000 };
}

/** turns oldest → newest; serves pages newest first like the server. */
function lister(turns: Json[]): { list: (p: ThreadTurnsListParams) => Promise<unknown>; calls: ThreadTurnsListParams[] } {
  const calls: ThreadTurnsListParams[] = [];
  return {
    calls,
    list: async (p) => {
      calls.push(p);
      const desc = [...turns].reverse();
      const start = p.cursor ? Number(p.cursor) : 0;
      const limit = p.limit ?? desc.length;
      const data = desc.slice(start, start + limit);
      return { data, nextCursor: start + limit < desc.length ? String(start + limit) : null, backwardsCursor: null };
    },
  };
}

describe('codex transcript paging', () => {
  // 30 turns × 3 items = 90 items.
  const turns = Array.from({ length: 30 }, (_, i) =>
    turn(i + 1, [
      { type: 'userMessage', id: `u${i + 1}`, clientId: null, content: [{ type: 'text', text: `q${i + 1}`, text_elements: [] }] },
      { type: 'reasoning', id: `r${i + 1}`, summary: [`think ${i + 1}`], content: [] },
      msg(`a${i + 1}`, `answer ${i + 1}`),
    ]),
  );

  it('newest page, then older pages with item-level cursors, without gaps or overlaps', async () => {
    const { list, calls } = lister(turns);
    const seen: string[] = [];
    let page = await loadTranscriptPage(list, 'th', 10, undefined);
    assert.equal(page.items.length, 10);
    assert.equal(page.items.at(-1)?.id, 'turn-30:a30');
    assert.equal(page.items[0].id, 'turn-27:a27');
    assert.equal(calls[0].sortDirection, 'desc');
    assert.equal(calls[0].itemsView, 'full');
    seen.unshift(...page.items.map((i) => i.id));
    let guard = 0;
    while (page.cursor && guard++ < 50) {
      page = await loadTranscriptPage(list, 'th', 10, page.cursor);
      seen.unshift(...page.items.map((i) => i.id));
    }
    assert.equal(page.cursor, undefined);
    assert.equal(seen.length, 90);
    assert.equal(new Set(seen).size, 90);
    assert.equal(seen[0], 'turn-1:u1');
    assert.equal(seen[89], 'turn-30:a30');
    // Strictly chronological.
    const order = turns.flatMap((t) => (t.items as Json[]).map((i) => `${String(t.id)}:${String(i.id)}`));
    assert.deepEqual(seen, order);
  });

  it('a limit larger than the transcript returns everything without a cursor', async () => {
    const { list } = lister(turns.slice(0, 2));
    const page = await loadTranscriptPage(list, 'th', 200, undefined);
    assert.equal(page.items.length, 6);
    assert.equal(page.cursor, undefined);
  });

  it('failed and interrupted turns get stable synthetic items', () => {
    const failed = mapTurn(turn(1, [msg('a', 'x')], 'failed', { message: 'Quota exceeded', codexErrorInfo: null, additionalDetails: null }));
    assert.deepEqual(
      failed.map((i) => [i.id, i.kind, i.text]),
      [
        ['turn-1:a', 'assistant', 'x'],
        ['turn-1:error', 'error', 'Quota exceeded'],
      ],
    );
    const interrupted = mapTurn(turn(2, [], 'interrupted'));
    assert.deepEqual(interrupted.map((i) => [i.id, i.text]), [['turn-2:interrupted', 'Interrupted']]);
    // Timestamps from the turn start (seconds → ms), ordered within the turn.
    assert.equal(failed[0].ts, (1_765_400_000 + 10) * 1000);
  });

  it('cursors are opaque and validated', () => {
    const c = encodeCursor({ c: '8', t: 'turn-3', k: 2 });
    assert.deepEqual(decodeCursor(c), { c: '8', t: 'turn-3', k: 2 });
    assert.throws(() => decodeCursor('garbage'), /Invalid history cursor/);
  });

  it('fallback paging over a full turn list', () => {
    const first = pageFromAllTurns(turns.slice(0, 4), 5, undefined);
    assert.equal(first.items.length, 5);
    assert.equal(first.items.at(-1)?.id, 'turn-4:a4');
    const second = pageFromAllTurns(turns.slice(0, 4), 5, first.cursor);
    assert.equal(second.items.length, 5);
    const third = pageFromAllTurns(turns.slice(0, 4), 5, second.cursor);
    assert.equal(third.items.length, 2);
    assert.equal(third.cursor, undefined);
  });
});

describe('codex transcript paging: size budget', () => {
  // 12 turns × (user + command with ~1 KB of output + answer); every item has its own size.
  const big = Array.from({ length: 12 }, (_, i) =>
    turn(i + 1, [
      { type: 'userMessage', id: `u${i + 1}`, clientId: null, content: [{ type: 'text', text: `q${i + 1}`, text_elements: [] }] },
      { type: 'commandExecution', id: `c${i + 1}`, command: 'cat log', cwd: '/w', processId: null, source: 'agent', status: 'completed', commandActions: [], aggregatedOutput: 'x'.repeat(1000 + i), exitCode: 0, durationMs: 1, pluginId: null, scriptPath: null },
      msg(`a${i + 1}`, `answer ${i + 1}`),
    ]),
  );
  const order = big.flatMap((t) => (t.items as Json[]).map((i) => `${String(t.id)}:${String(i.id)}`));

  it('a page stops at the budget (fewer than limit items); the cursor continues without gaps', async () => {
    const { list } = lister(big);
    const maxChars = 3500; // about two commands' worth
    const seen: string[] = [];
    let page = await loadTranscriptPage(list, 'th', 200, undefined, { maxChars });
    let pages = 1;
    for (;;) {
      const size = page.items.reduce((n, i) => n + JSON.stringify(i).length + 1, 0);
      assert.ok(page.items.length >= 1, 'never empty');
      assert.ok(page.items.length < 200, 'short page');
      assert.ok(size <= maxChars || page.items.length === 1, `page within budget (${size})`);
      seen.unshift(...page.items.map((i) => i.id));
      if (!page.cursor) break;
      page = await loadTranscriptPage(list, 'th', 200, page.cursor, { maxChars });
      pages++;
      assert.ok(pages < 100, 'terminates');
    }
    assert.ok(pages >= 4, `several pages (${pages})`);
    assert.deepEqual(seen, order, 'every item exactly once, in order');
  });

  it('a single item larger than the budget still comes alone', async () => {
    const { list } = lister(big.slice(0, 2));
    const page = await loadTranscriptPage(list, 'th', 50, undefined, { maxChars: 10 });
    assert.equal(page.items.length, 1);
    assert.equal(page.items[0].id, 'turn-2:a2');
    const next = await loadTranscriptPage(list, 'th', 50, page.cursor, { maxChars: 10 });
    assert.deepEqual(next.items.map((i) => i.id), ['turn-2:c2']);
  });

  it('the default budget is about 4 MB', async () => {
    // 80 assistant messages at the 64 KB text cap ≈ 5 MB unbudgeted.
    const huge = Array.from({ length: 80 }, (_, i) => turn(i + 1, [msg(`h${i + 1}`, 'y'.repeat(70_000))]));
    const { list } = lister(huge);
    const page = await loadTranscriptPage(list, 'th', 200, undefined);
    const size = page.items.reduce((n, i) => n + JSON.stringify(i).length + 1, 0);
    assert.ok(size <= 4 * 1024 * 1024, `≤ 4 MB (${size})`);
    assert.ok(page.items.length < 80 && page.items.length >= 60, `cut by size (${page.items.length})`);
    assert.ok(page.cursor);
  });

  it('fallback paging honours the budget too', () => {
    const first = pageFromAllTurns(big, 200, undefined, { maxChars: 3500 });
    assert.ok(first.items.length < 36 && first.items.length >= 1);
    assert.equal(first.items.at(-1)?.id, 'turn-12:a12');
    const seen = [...first.items.map((i) => i.id)];
    let cursor = first.cursor;
    let guard = 0;
    while (cursor && guard++ < 100) {
      const p = pageFromAllTurns(big, 200, cursor, { maxChars: 3500 });
      seen.unshift(...p.items.map((i) => i.id));
      cursor = p.cursor;
    }
    assert.deepEqual(seen, order);
  });
});

describe('codex transcript via the app-server', () => {
  let h: Harness;
  const everyItem: Json[] = [
    { type: 'userMessage', id: 'i1', clientId: null, content: [{ type: 'text', text: 'Hi', text_elements: [] }] },
    { type: 'hookPrompt', id: 'i2', fragments: [{ text: 'hook', hookRunId: 'h' }] },
    msg('i3', 'Hello'),
    { type: 'plan', id: 'i4', text: 'plan' },
    { type: 'reasoning', id: 'i5', summary: ['why'], content: [] },
    { type: 'commandExecution', id: 'i6', command: 'ls', cwd: '/work/project-a', processId: null, source: 'agent', status: 'completed', commandActions: [], aggregatedOutput: 'a\n', exitCode: 0, durationMs: 1, pluginId: null, scriptPath: null },
    { type: 'fileChange', id: 'i7', status: 'completed', changes: [{ path: '/work/project-a/x', kind: { type: 'add' }, diff: 'x\n' }] },
    { type: 'mcpToolCall', id: 'i8', server: 's', tool: 't', status: 'completed', arguments: {}, appContext: null, pluginId: null, result: { content: [], structuredContent: null, _meta: null }, error: null, durationMs: 1 },
    { type: 'dynamicToolCall', id: 'i9', namespace: null, tool: 'd', arguments: {}, status: 'completed', contentItems: null, success: true, durationMs: 1 },
    { type: 'collabAgentToolCall', id: 'i10', tool: 'wait', status: 'completed', senderThreadId: 'a', receiverThreadIds: [], prompt: null, model: null, reasoningEffort: null, agentsStates: {} },
    { type: 'subAgentActivity', id: 'i11', kind: 'started', agentThreadId: 'b', agentPath: 'x' },
    { type: 'webSearch', id: 'i12', query: 'q', action: null, results: null },
    { type: 'imageView', id: 'i13', path: '/a.png' },
    { type: 'sleep', id: 'i14', durationMs: 10 },
    { type: 'imageGeneration', id: 'i15', status: 'completed', revisedPrompt: null, result: '' },
    { type: 'enteredReviewMode', id: 'i16', review: 'r' },
    { type: 'exitedReviewMode', id: 'i17', review: 'done' },
    { type: 'contextCompaction', id: 'i18' },
    { type: 'somethingNew', id: 'i19' },
  ];

  before(async () => {
    h = await startHarness({ threads: [threadFixture(T1)], turns: { [T1]: [turn(1, everyItem)] } });
    await waitFor(() => !!h.hub.getSession(`codex:${T1}`), 8000, 'session');
  });

  after(async () => {
    await h.dispose();
  });

  it('maps every item type of a stored thread', async () => {
    const page = await h.adapter.loadTranscript(T1, 200);
    assert.equal(page.cursor, undefined);
    assert.deepEqual(
      page.items.map((i) => [i.id.split(':')[1], i.kind, i.tool?.kind ?? null]),
      [
        ['i1', 'user', null],
        ['i2', 'system', null],
        ['i3', 'assistant', null],
        ['i4', 'tool', 'plan'],
        ['i5', 'reasoning', null],
        ['i6', 'tool', 'shell'],
        ['i7', 'tool', 'write'],
        ['i8', 'tool', 'mcp'],
        ['i9', 'tool', 'other'],
        ['i10', 'tool', 'task'],
        ['i11', 'tool', 'task'],
        // The sub-agent activity brought an agent: the turn's agents card follows it.
        ['agents', 'tool', 'workflow'],
        ['i12', 'tool', 'web'],
        ['i13', 'tool', 'other'],
        ['i14', 'system', null],
        ['i15', 'tool', 'other'],
        ['i16', 'system', null],
        ['i17', 'assistant', null],
        ['i18', 'system', null],
        ['i19', 'system', null],
      ],
    );
    const fake = await h.env.control.waitProcess(1, 'stdio');
    const call = await fake.waitCall('thread/turns/list');
    assert.equal((call.params as Json).threadId, T1);
    assert.equal((call.params as Json).itemsView, 'full');
  });

  it('pages history through the adapter', async () => {
    const first = await h.adapter.loadTranscript(T1, 5);
    assert.equal(first.items.length, 5);
    assert.ok(first.cursor);
    const older = await h.adapter.loadHistory(T1, first.cursor as string, 100);
    assert.equal(older.items.length, 15);
    assert.equal(older.cursor, undefined);
    assert.equal(older.items[0].id, 'turn-1:i1');
  });

  it('unknown threads → not_found', async () => {
    await assert.rejects(h.adapter.loadTranscript('019b9999-0000-7000-8000-000000000999', 10), (e: unknown) => (e as { code?: string }).code === 'not_found');
  });
});
