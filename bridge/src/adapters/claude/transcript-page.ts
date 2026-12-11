/** Transcript paging: opaque cursors and merging file items with a managed session's live items. */
import { BatonError, type TranscriptItem } from '../../protocol.js';
import type { TranscriptPage } from '../types.js';

const PREFIX = 'c1.';
const USER_ECHO_WINDOW_MS = 120_000;
/**
 * Serialized size budget of one page. A reply is one WebSocket frame the phone decodes in one piece;
 * 200 items of near-limit diffs and outputs would be 17 MB. Older items stay reachable by cursor.
 */
export const PAGE_CHARS_MAX = 4 * 1024 * 1024;

/** Start index ≥ `from` such that items[start, end) fits `maxChars` serialized (always keeps the newest one). */
function fitStart(items: TranscriptItem[], from: number, end: number, maxChars: number): number {
  let size = 0;
  for (let i = end - 1; i >= from; i--) {
    size += JSON.stringify(items[i]).length + 1;
    if (size > maxChars && i < end - 1) return i + 1;
  }
  return from;
}

export function encodeCursor(itemId: string): string {
  return PREFIX + Buffer.from(itemId, 'utf8').toString('base64url');
}

export function decodeCursor(cursor: string): string {
  if (typeof cursor !== 'string' || !cursor.startsWith(PREFIX) || cursor.length > 2048) {
    throw new BatonError('bad_request', 'Invalid transcript cursor');
  }
  const id = Buffer.from(cursor.slice(PREFIX.length), 'base64url').toString('utf8');
  if (!id) throw new BatonError('bad_request', 'Invalid transcript cursor');
  return id;
}

/** The newest `limit` items (oldest → newest, within the size budget) with a cursor when older ones exist. */
export function tailPage(items: TranscriptItem[], limit: number, maxChars = PAGE_CHARS_MAX): TranscriptPage {
  const n = Math.max(1, Math.floor(limit));
  const start = fitStart(items, Math.max(0, items.length - n), items.length, maxChars);
  const page = items.slice(start);
  return start > 0 && page[0] ? { items: page, cursor: encodeCursor(page[0].id) } : { items: page };
}

/** Items older than the cursor's item (within the size budget). An unknown cursor (item evicted, file rewritten) yields nothing. */
export function olderPage(items: TranscriptItem[], cursor: string, limit: number, maxChars = PAGE_CHARS_MAX): TranscriptPage {
  const id = decodeCursor(cursor);
  const idx = items.findIndex((i) => i.id === id);
  if (idx <= 0) return { items: [] };
  const n = Math.max(1, Math.floor(limit));
  const start = fitStart(items, Math.max(0, idx - n), idx, maxChars);
  const page = items.slice(start, idx);
  return start > 0 && page[0] ? { items: page, cursor: encodeCursor(page[0].id) } : { items: page };
}

/** User text compared for echoes: whitespace runs as one space, no outer whitespace. */
function userKey(text: string | undefined): string {
  return (text ?? '').replace(/\s+/g, ' ').trim();
}

/**
 * File items with live items laid over them: a live item replaces the file item with the same id
 * (it is fresher: streaming text, a result not yet flushed), and live items the file does not have
 * yet are added in their order: at the end, except a user message older than file items, which goes
 * before the first of those.
 *
 * The CLI may record a message the phone sent under its own id: as the prompt that starts a turn,
 * or, sent while Claude was busy (`via: 'queued'`), as a queued line written when Claude takes it
 * in, which can be many minutes later. So a file message with the same text, not older than the
 * send (give or take a little), is that message; each file message stands for one live message.
 */
export function mergeLive(fileItems: TranscriptItem[], live: TranscriptItem[]): TranscriptItem[] {
  if (!live.length) return fileItems;
  const liveById = new Map(live.map((i) => [i.id, i]));
  const out = fileItems.map((i) => liveById.get(i.id) ?? i);
  const present = new Set(fileItems.map((i) => i.id));
  const fileUsers = fileItems.filter((i) => i.kind === 'user' && !liveById.has(i.id)).map((f) => ({ f, key: userKey(f.text) }));
  const claimed = new Set<TranscriptItem>();
  // Text blocks by API message: the file numbers blocks by line order, the stream by API index.
  const fileBlocks = new Map<string, TranscriptItem[]>();
  for (const f of fileItems) {
    const msg = messageOf(f.id);
    if (msg) fileBlocks.set(msg, [...(fileBlocks.get(msg) ?? []), f]);
  }
  const before = new Map<number, TranscriptItem[]>();
  const after: TranscriptItem[] = [];
  for (const i of live) {
    if (present.has(i.id)) continue;
    if (i.kind === 'user') {
      const key = userKey(i.text);
      const echo = fileUsers.find(({ f, key: k }) => !claimed.has(f) && k === key && f.ts > i.ts - USER_ECHO_WINDOW_MS);
      if (echo) {
        claimed.add(echo.f);
        continue;
      }
      // Not in the file (yet): in its place in time, never after what came later.
      const at = fileItems.findIndex((f) => f.ts > i.ts);
      if (at >= 0) {
        before.set(at, [...(before.get(at) ?? []), i]);
        continue;
      }
      after.push(i);
      continue;
    }
    // The same block of the same API message recorded at another position.
    const msg = messageOf(i.id);
    if (msg && i.text && !i.streaming && fileBlocks.get(msg)?.some((f) => f.kind === i.kind && f.text === i.text)) continue;
    after.push(i);
  }
  if (before.size === 0) return after.length ? [...out, ...after] : out;
  const merged: TranscriptItem[] = [];
  out.forEach((item, idx) => {
    const early = before.get(idx);
    if (early) merged.push(...early);
    merged.push(item);
  });
  merged.push(...after);
  return merged;
}

/** `msg_…` of an assistant block id `msg_…#<index>`. */
function messageOf(id: string): string | undefined {
  const hash = id.lastIndexOf('#');
  return hash > 0 && /^\d+$/.test(id.slice(hash + 1)) ? id.slice(0, hash) : undefined;
}
