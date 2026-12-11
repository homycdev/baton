/**
 * Transcript pages from `thread/turns/list` (itemsView "full", newest turns first; §3.5, §9.4).
 *
 * Baton pages by *items* while Codex pages by *turns*, so the opaque cursor handed to the phone
 * records the Codex page cursor plus an anchor turn and how many of that turn's oldest items are
 * still undelivered. Item ids are `<turnId>:<itemId>`, stable across reloads.
 */
import { BatonError, type TranscriptItem } from '../../protocol.js';
import type { ThreadTurnsListParams } from './generated/app-server.js';
import { mapThreadItem, transcriptId } from './items.js';
import { arr, isRecord, num, secondsToMs, str, text } from './util.js';

export type TurnsLister = (params: ThreadTurnsListParams) => Promise<unknown>;
/** Fallback for servers without `thread/turns/list`: every turn, oldest first. */
export type AllTurnsReader = () => Promise<unknown[]>;

const TURNS_PER_PAGE = 8;
const MAX_PAGE_FETCHES = 40;

interface Cursor {
  /** Codex turns cursor of the page holding the anchor (null = newest page). */
  c: string | null;
  /** Anchor turn id. Undefined: start at the top of page `c`. */
  t?: string;
  /** Oldest items of the anchor turn still to deliver (-1 = all of them). */
  k?: number;
}

export function encodeCursor(c: Cursor): string {
  return Buffer.from(JSON.stringify({ v: 1, ...c }), 'utf8').toString('base64url');
}

export function decodeCursor(s: string): Cursor {
  try {
    const v: unknown = JSON.parse(Buffer.from(s, 'base64url').toString('utf8'));
    if (isRecord(v) && v.v === 1 && (v.c === null || typeof v.c === 'string')) {
      return { c: v.c, t: str(v.t), k: num(v.k) };
    }
  } catch {
    /* fall through */
  }
  throw new BatonError('bad_request', 'Invalid history cursor');
}

/** All transcript items of one turn, oldest first (plus synthetic interrupted/error items). */
export function mapTurn(turn: unknown, cwd?: string): TranscriptItem[] {
  if (!isRecord(turn)) return [];
  const turnId = text(turn.id);
  const base = secondsToMs(turn.startedAt) ?? secondsToMs(turn.completedAt) ?? 0;
  const out: TranscriptItem[] = [];
  let i = 0;
  for (const raw of arr(turn.items)) {
    const item = mapThreadItem(raw, { turnId, ts: base + i, cwd });
    i++;
    if (item) out.push(item);
  }
  const end = secondsToMs(turn.completedAt) ?? base + i;
  if (turn.status === 'failed') {
    const err = isRecord(turn.error) ? text(turn.error.message) : undefined;
    out.push({ id: transcriptId(turnId, 'error'), kind: 'error', ts: Math.max(end, base + i), text: err ?? 'The turn failed', ...(turnId ? { turnId } : {}) });
  } else if (turn.status === 'interrupted') {
    out.push({ id: transcriptId(turnId, 'interrupted'), kind: 'system', ts: Math.max(end, base + i), text: 'Interrupted', ...(turnId ? { turnId } : {}) });
  }
  return out;
}

function pageData(res: unknown): { turns: unknown[]; next: string | null } {
  if (!isRecord(res)) return { turns: [], next: null };
  return { turns: arr(res.data), next: typeof res.nextCursor === 'string' && res.nextCursor ? res.nextCursor : null };
}

/**
 * Newest `limit` items older than `cursor` (or the newest overall without one), oldest first.
 */
export async function loadTranscriptPage(
  list: TurnsLister,
  threadId: string,
  limit: number,
  cursor: string | undefined,
  cwd?: string,
): Promise<{ items: TranscriptItem[]; cursor?: string }> {
  const want = Math.max(1, Math.min(limit, 2000));
  const start: Cursor = cursor ? decodeCursor(cursor) : { c: null };
  let pageCursor: string | null = start.c;
  let anchor: { t: string; k: number } | undefined = start.t ? { t: start.t, k: start.k ?? -1 } : undefined;
  const chunks: TranscriptItem[][] = [];
  let count = 0;

  for (let fetches = 0; fetches < MAX_PAGE_FETCHES; fetches++) {
    const res = await list({
      threadId,
      cursor: pageCursor,
      limit: TURNS_PER_PAGE,
      sortDirection: 'desc',
      itemsView: 'full',
    });
    const { turns, next } = pageData(res);
    let i = 0;
    let firstTake: number | undefined;
    if (anchor) {
      const idx = turns.findIndex((t) => isRecord(t) && t.id === anchor?.t);
      if (idx >= 0) {
        i = idx;
        firstTake = anchor.k;
      }
      anchor = undefined;
    }
    for (; i < turns.length; i++) {
      const turn = turns[i];
      let items = mapTurn(turn, cwd);
      if (firstTake !== undefined) {
        if (firstTake >= 0) items = items.slice(0, firstTake);
        firstTake = undefined;
      }
      const need = want - count;
      if (items.length > need) {
        chunks.unshift(items.slice(items.length - need));
        count += need;
        const turnId = isRecord(turn) ? text(turn.id) : undefined;
        const out = chunks.flat();
        if (!turnId) return { items: out };
        return { items: out, cursor: encodeCursor({ c: pageCursor, t: turnId, k: items.length - need }) };
      }
      chunks.unshift(items);
      count += items.length;
      if (count >= want) {
        const out = chunks.flat();
        const older = turns[i + 1];
        if (isRecord(older) && text(older.id)) return { items: out, cursor: encodeCursor({ c: pageCursor, t: String(older.id), k: -1 }) };
        if (next) return { items: out, cursor: encodeCursor({ c: next }) };
        return { items: out };
      }
    }
    if (!next || turns.length === 0) return { items: chunks.flat() };
    pageCursor = next;
  }
  // Pathological (thousands of empty turns): deliver what we have, continue next time.
  const out = chunks.flat();
  return pageCursor ? { items: out, cursor: encodeCursor({ c: pageCursor }) } : { items: out };
}

/** Same contract as {@link loadTranscriptPage} over a full turn list (servers without turns/list). */
export function pageFromAllTurns(turns: unknown[], limit: number, cursor: string | undefined, cwd?: string): { items: TranscriptItem[]; cursor?: string } {
  const all = turns.flatMap((t) => mapTurn(t, cwd));
  let end = all.length;
  if (cursor) {
    const c = decodeCursor(cursor);
    end = Math.max(0, Math.min(all.length, c.k ?? all.length));
  }
  const start = Math.max(0, end - Math.max(1, limit));
  const items = all.slice(start, end);
  return start > 0 ? { items, cursor: encodeCursor({ c: null, t: 'all', k: start }) } : { items };
}
