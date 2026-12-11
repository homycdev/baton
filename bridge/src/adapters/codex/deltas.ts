/**
 * Coalesces streaming deltas (agent text, command output, reasoning) into ~60 ms batches per
 * item and field, and caps how much output is streamed per item (the final item carries the
 * truncated tail anyway). Only sessions a phone is watching receive deltas.
 */
import type { Hub } from '../../hub.js';

type Field = 'text' | 'output';

interface Entry {
  sid: string;
  itemId: string;
  field: Field;
  text: string;
}

export class DeltaBuffer {
  private readonly pending = new Map<string, Entry>();
  private readonly streamed = new Map<string, number>();
  private timer: NodeJS.Timeout | undefined;
  private disposed = false;

  constructor(
    private readonly hub: Hub,
    private readonly intervalMs = 60,
    private readonly maxStreamPerItem = 256 * 1024,
  ) {}

  push(sid: string, itemId: string, field: Field, text: string): void {
    if (this.disposed || !text || !this.hub.isWatched(sid)) return;
    const sKey = `${sid}\u0000${itemId}\u0000${field}`;
    const sent = this.streamed.get(sKey) ?? 0;
    if (sent >= this.maxStreamPerItem) return;
    const chunk = sent + text.length > this.maxStreamPerItem ? text.slice(0, this.maxStreamPerItem - sent) : text;
    this.streamed.set(sKey, sent + chunk.length);
    const e = this.pending.get(sKey);
    if (e) e.text += chunk;
    else this.pending.set(sKey, { sid, itemId, field, text: chunk });
    if (!this.timer) {
      this.timer = setTimeout(() => {
        this.timer = undefined;
        this.flushAll();
      }, this.intervalMs);
      this.timer.unref?.();
    }
  }

  /** Send pending deltas of one item now (before an item.updated replaces it). */
  flushItem(sid: string, itemId: string): void {
    for (const field of ['text', 'output'] as const) {
      const key = `${sid}\u0000${itemId}\u0000${field}`;
      const e = this.pending.get(key);
      if (!e) continue;
      this.pending.delete(key);
      this.hub.appendDelta(e.sid, e.itemId, e.field, e.text);
    }
  }

  /** Item finished: flush and forget its stream budget. */
  finishItem(sid: string, itemId: string): void {
    this.flushItem(sid, itemId);
    this.streamed.delete(`${sid}\u0000${itemId}\u0000text`);
    this.streamed.delete(`${sid}\u0000${itemId}\u0000output`);
  }

  flushSession(sid: string): void {
    for (const [key, e] of [...this.pending]) {
      if (e.sid !== sid) continue;
      this.pending.delete(key);
      this.hub.appendDelta(e.sid, e.itemId, e.field, e.text);
    }
    for (const key of [...this.streamed.keys()]) if (key.startsWith(`${sid}\u0000`)) this.streamed.delete(key);
  }

  flushAll(): void {
    const entries = [...this.pending.values()];
    this.pending.clear();
    for (const e of entries) this.hub.appendDelta(e.sid, e.itemId, e.field, e.text);
  }

  dispose(): void {
    this.disposed = true;
    if (this.timer) clearTimeout(this.timer);
    this.timer = undefined;
    this.pending.clear();
    this.streamed.clear();
  }
}
