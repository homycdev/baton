/**
 * Transcript pages from `thread/turns/list` (itemsView "full", newest turns first; §3.5, §9.4).
 *
 * Baton pages by *items* while Codex pages by *turns*, so the opaque cursor handed to the phone
 * records the Codex page cursor plus an anchor turn and how many of that turn's oldest items are
 * still undelivered. Item ids are `<turnId>:<itemId>`, stable across reloads.
 *
 * A page holds at most `limit` items and at most {@link PAGE_CHARS_MAX} of serialized items (one
 * reply is one WebSocket frame the phone decodes in one piece), but always at least one item; the
 * cursor continues exactly where a short page stopped.
 */
import { BatonError, type TranscriptItem } from '../../protocol.js';
import type { ThreadTurnsListParams } from './generated/app-server.js';
import { mapThreadItem, transcriptId } from './items.js';
import { Roster, type AgentHint, type TurnOutcome } from './orchestration.js';
import { arr, isRecord, num, secondsToMs, str, text } from './util.js';

export type TurnsLister = (params: ThreadTurnsListParams) => Promise<unknown>;
/** Fallback for servers without `thread/turns/list`: every turn, oldest first. */
export type AllTurnsReader = () => Promise<unknown[]>;

/** Serialized size budget of one page (as the Claude adapter's). */
export const PAGE_CHARS_MAX = 4 * 1024 * 1024;

const TURNS_PER_PAGE = 8;
const MAX_PAGE_FETCHES = 40;

export interface PageOptions {
  /** Thread cwd, for relative display paths. */
  cwd?: string;
  /** Nicknames / roles of known sub-agent threads (labels of orchestration cards). */
  agentHints?: (agentId: string) => AgentHint | undefined;
  /** Page size budget in serialized characters (tests). */
  maxChars?: number;
}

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

function outcomeOf(status: unknown): TurnOutcome | undefined {
  switch (status) {
    case 'completed':
      return 'completed';
    case 'failed':
      return 'failed';
    case 'interrupted':
      return 'interrupted';
    default:
      return undefined;
  }
}

/**
 * All transcript items of one turn, oldest first: its items, the synthetic interrupted/error
 * items, and — for multi-agent runs — the `workflow` card right after the item that introduced
 * the first sub-agent (spawn items carry their agent's state as of the end of the turn).
 */
export function mapTurn(turn: unknown, o: PageOptions = {}): TranscriptItem[] {
  if (!isRecord(turn)) return [];
  const turnId = text(turn.id);
  const base = secondsToMs(turn.startedAt) ?? secondsToMs(turn.completedAt) ?? 0;
  const raws = arr(turn.items);
  const records = raws.map((r) => (isRecord(r) ? r : {}));
  const roster = Roster.fromItems(turnId, records, (i) => base + i, o.agentHints);
  const end = secondsToMs(turn.completedAt) ?? base + raws.length;
  const outcome = outcomeOf(turn.status);
  if (outcome) roster.finish(outcome, Math.max(end, base + raws.length));
  const out: TranscriptItem[] = [];
  let placed = !roster.size;
  raws.forEach((raw, i) => {
    const item = mapThreadItem(raw, { turnId, ts: base + i, cwd: o.cwd, roster: roster.size ? roster : undefined });
    if (item) out.push(item);
    if (!placed && isRecord(raw) && roster.anchor && raw.id === roster.anchor) {
      const card = roster.workflowItem(base + i);
      if (card) out.push(card);
      placed = true;
    }
  });
  if (!placed) {
    const card = roster.workflowItem(base + raws.length);
    if (card) out.push(card);
  }
  if (turn.status === 'failed') {
    const err = isRecord(turn.error) ? text(turn.error.message) : undefined;
    out.push({ id: transcriptId(turnId, 'error'), kind: 'error', ts: Math.max(end, base + raws.length), text: err ?? 'The turn failed', ...(turnId ? { turnId } : {}) });
  } else if (turn.status === 'interrupted') {
    out.push({ id: transcriptId(turnId, 'interrupted'), kind: 'system', ts: Math.max(end, base + raws.length), text: 'Interrupted', ...(turnId ? { turnId } : {}) });
  }
  return out;
}

function pageData(res: unknown): { turns: unknown[]; next: string | null } {
  if (!isRecord(res)) return { turns: [], next: null };
  return { turns: arr(res.data), next: typeof res.nextCursor === 'string' && res.nextCursor ? res.nextCursor : null };
}

function sizeOf(item: TranscriptItem): number {
  return JSON.stringify(item).length + 1;
}

/**
 * Newest `limit` items older than `cursor` (or the newest overall without one), oldest first,
 * within the page budget.
 */
export async function loadTranscriptPage(
  list: TurnsLister,
  threadId: string,
  limit: number,
  cursor: string | undefined,
  o: PageOptions = {},
): Promise<{ items: TranscriptItem[]; cursor?: string }> {
  const want = Math.max(1, Math.min(limit, 2000));
  const budget = o.maxChars ?? PAGE_CHARS_MAX;
  const start: Cursor = cursor ? decodeCursor(cursor) : { c: null };
  let pageCursor: string | null = start.c;
  let anchor: { t: string; k: number } | undefined = start.t ? { t: start.t, k: start.k ?? -1 } : undefined;
  /** Delivered items, newest first. */
  const picked: TranscriptItem[] = [];
  let chars = 0;
  const done = (rest?: Cursor): { items: TranscriptItem[]; cursor?: string } => {
    const items = picked.reverse();
    return rest ? { items, cursor: encodeCursor(rest) } : { items };
  };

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
      let items = mapTurn(turn, o);
      if (firstTake !== undefined) {
        if (firstTake >= 0) items = items.slice(0, firstTake);
        firstTake = undefined;
      }
      const turnId = isRecord(turn) ? text(turn.id) : undefined;
      // Newest first within the turn, until the count or the size budget is reached.
      for (let j = items.length - 1; j >= 0; j--) {
        const size = sizeOf(items[j]);
        const full = picked.length >= want || (picked.length > 0 && chars + size > budget);
        if (full) {
          // items[0..j] of this turn are still undelivered.
          if (!turnId) return done();
          return done({ c: pageCursor, t: turnId, k: j + 1 });
        }
        picked.push(items[j]);
        chars += size;
      }
      if (picked.length >= want || chars >= budget) {
        const older = turns[i + 1];
        if (isRecord(older) && text(older.id)) return done({ c: pageCursor, t: String(older.id), k: -1 });
        if (next) return done({ c: next });
        return done();
      }
    }
    if (!next || turns.length === 0) return done();
    pageCursor = next;
  }
  // Pathological (thousands of empty turns): deliver what we have, continue next time.
  return pageCursor ? done({ c: pageCursor }) : done();
}

/** Same contract as {@link loadTranscriptPage} over a full turn list (servers without turns/list). */
export function pageFromAllTurns(
  turns: unknown[],
  limit: number,
  cursor: string | undefined,
  o: PageOptions = {},
): { items: TranscriptItem[]; cursor?: string } {
  const budget = o.maxChars ?? PAGE_CHARS_MAX;
  const all = turns.flatMap((t) => mapTurn(t, o));
  let end = all.length;
  if (cursor) {
    const c = decodeCursor(cursor);
    end = Math.max(0, Math.min(all.length, c.k ?? all.length));
  }
  let start = Math.max(0, end - Math.max(1, limit));
  let chars = 0;
  for (let i = end - 1; i >= start; i--) {
    chars += sizeOf(all[i]);
    if (chars > budget && i < end - 1) {
      start = i + 1;
      break;
    }
  }
  const items = all.slice(start, end);
  return start > 0 ? { items, cursor: encodeCursor({ c: null, t: 'all', k: start }) } : { items };
}
