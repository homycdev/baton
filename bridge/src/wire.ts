/**
 * Outgoing payload hygiene for numbers. The app decodes timestamps, counts and durations as Kotlin
 * `Long`/`Int` (Protocol.kt): a fractional value such as a file's `mtimeMs` (1796996948306.5505) makes
 * the whole frame fail to decode, and a failed `hello` keeps the phone offline. Everything an
 * adapter reports passes through these before it reaches a phone.
 */
import type { Project, Session, TranscriptItem } from './protocol.js';

/** An integer for an integer wire field; undefined for anything that is not a finite number. */
export function wireInt(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? Math.round(v) : undefined;
}

function isInt(v: unknown): boolean {
  return v === undefined || (typeof v === 'number' && Number.isSafeInteger(v));
}

/** Set `key` to its integer form, or drop it when it is not a number at all (optional fields). */
function fixOptional<T extends object>(o: T, key: keyof T): void {
  const v = o[key];
  if (v === undefined) return;
  const n = wireInt(v);
  if (n === undefined) delete o[key];
  else (o as Record<keyof T, unknown>)[key] = n;
}

/** A session with integer createdAt/updatedAt/turnStartedAt, usage token counts and progress counts. */
export function wireSession(s: Session): Session {
  const usage = s.usage;
  const progress = s.progress;
  if (
    isInt(s.createdAt) &&
    isInt(s.updatedAt) &&
    isInt(s.turnStartedAt) &&
    isInt(s.pendingApprovals) &&
    (!usage || (isInt(usage.inputTokens) && isInt(usage.outputTokens))) &&
    (!progress || (isInt(progress.done) && isInt(progress.total)))
  ) {
    return s;
  }
  const out: Session = { ...s };
  const now = Date.now();
  out.createdAt = wireInt(s.createdAt) ?? now;
  out.updatedAt = wireInt(s.updatedAt) ?? out.createdAt;
  out.pendingApprovals = wireInt(s.pendingApprovals) ?? 0;
  fixOptional(out, 'turnStartedAt');
  if (usage) {
    out.usage = { ...usage };
    fixOptional(out.usage, 'inputTokens');
    fixOptional(out.usage, 'outputTokens');
  }
  if (progress) out.progress = { ...progress, done: wireInt(progress.done) ?? 0, total: wireInt(progress.total) ?? 0 };
  return out;
}

/** A transcript item with an integer ts and integer tool exitCode/durationMs. */
export function wireItem(item: TranscriptItem): TranscriptItem {
  const tool = item.tool;
  if (isInt(item.ts) && (!tool || (isInt(tool.exitCode) && isInt(tool.durationMs)))) return item;
  const out: TranscriptItem = { ...item, ts: wireInt(item.ts) ?? Date.now() };
  if (tool) {
    out.tool = { ...tool };
    fixOptional(out.tool, 'exitCode');
    fixOptional(out.tool, 'durationMs');
  }
  return out;
}

export function wireItems(items: TranscriptItem[]): TranscriptItem[] {
  return items.map(wireItem);
}

/** A project with an integer lastUsed and sessionCount. */
export function wireProject(p: Project): Project {
  if (isInt(p.lastUsed) && isInt(p.sessionCount)) return p;
  return { ...p, lastUsed: wireInt(p.lastUsed) ?? 0, sessionCount: wireInt(p.sessionCount) ?? 0 };
}
