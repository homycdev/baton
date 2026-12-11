/** Transcript paging: opaque cursors and merging file items with a managed session's live items. */
import { BatonError, type TranscriptItem } from '../../protocol.js';
import type { TranscriptPage } from '../types.js';

const PREFIX = 'c1.';
const USER_ECHO_WINDOW_MS = 120_000;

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

/** The newest `limit` items (oldest → newest) with a cursor when older ones exist. */
export function tailPage(items: TranscriptItem[], limit: number): TranscriptPage {
  const n = Math.max(1, Math.floor(limit));
  const start = Math.max(0, items.length - n);
  const page = items.slice(start);
  return start > 0 && page[0] ? { items: page, cursor: encodeCursor(page[0].id) } : { items: page };
}

/** Items older than the cursor's item. An unknown cursor (item evicted, file rewritten) yields nothing. */
export function olderPage(items: TranscriptItem[], cursor: string, limit: number): TranscriptPage {
  const id = decodeCursor(cursor);
  const idx = items.findIndex((i) => i.id === id);
  if (idx <= 0) return { items: [] };
  const n = Math.max(1, Math.floor(limit));
  const start = Math.max(0, idx - n);
  const page = items.slice(start, idx);
  return start > 0 && page[0] ? { items: page, cursor: encodeCursor(page[0].id) } : { items: page };
}

/**
 * File items with live items laid over them: a live item replaces the file item with the same id
 * (it is fresher: streaming text, a result not yet flushed), and live items the file does not have
 * yet are appended in their order.
 */
export function mergeLive(fileItems: TranscriptItem[], live: TranscriptItem[]): TranscriptItem[] {
  if (!live.length) return fileItems;
  const liveById = new Map(live.map((i) => [i.id, i]));
  const out = fileItems.map((i) => liveById.get(i.id) ?? i);
  const present = new Set(fileItems.map((i) => i.id));
  const fileUsers = fileItems.filter((i) => i.kind === 'user');
  // Text blocks by API message: the file numbers blocks by line order, the stream by API index.
  const fileBlocks = new Map<string, TranscriptItem[]>();
  for (const f of fileItems) {
    const msg = messageOf(f.id);
    if (msg) fileBlocks.set(msg, [...(fileBlocks.get(msg) ?? []), f]);
  }
  for (const i of live) {
    if (present.has(i.id)) continue;
    // A prompt the CLI recorded under its own id: same text, close in time.
    if (i.kind === 'user' && fileUsers.some((f) => f.text === i.text && Math.abs(f.ts - i.ts) < USER_ECHO_WINDOW_MS)) continue;
    // The same block of the same API message recorded at another position.
    const msg = messageOf(i.id);
    if (msg && i.text && !i.streaming && fileBlocks.get(msg)?.some((f) => f.kind === i.kind && f.text === i.text)) continue;
    out.push(i);
  }
  return out;
}

/** `msg_…` of an assistant block id `msg_…#<index>`. */
function messageOf(id: string): string | undefined {
  const hash = id.lastIndexOf('#');
  return hash > 0 && /^\d+$/.test(id.slice(hash + 1)) ? id.slice(0, hash) : undefined;
}
