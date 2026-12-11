/**
 * Outgoing payload hygiene for numbers. The app decodes timestamps, counts and durations as Kotlin
 * `Long`/`Int` (Protocol.kt): a fractional value such as a file's `mtimeMs` (1796996948306.5505) makes
 * the whole frame fail to decode, and a failed `hello` keeps the phone offline. Everything an
 * adapter reports passes through these before it reaches a phone.
 */
import type { Orchestration, OrchestrationAgent, OrchestrationPhase, Project, Session, ToolCall, TranscriptItem } from './protocol.js';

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

/** Set `key` to its integer form, or `fallback` when it is not a number (required fields). */
function fixRequired<T extends object>(o: T, key: keyof T, fallback: number): void {
  (o as Record<keyof T, unknown>)[key] = wireInt(o[key]) ?? fallback;
}

function groupIsInt(g: Session['group']): boolean {
  return !g || (isInt(g.index) && isInt(g.size));
}

/**
 * A session with integer createdAt/updatedAt/turnStartedAt, usage token counts, progress counts and
 * fan-out group index/size.
 */
export function wireSession(s: Session): Session {
  const usage = s.usage;
  const progress = s.progress;
  const group = s.group;
  if (
    isInt(s.createdAt) &&
    isInt(s.updatedAt) &&
    isInt(s.turnStartedAt) &&
    isInt(s.pendingApprovals) &&
    (!usage || (isInt(usage.inputTokens) && isInt(usage.outputTokens))) &&
    (!progress || (isInt(progress.done) && isInt(progress.total))) &&
    groupIsInt(group)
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
  if (group) out.group = { ...group, index: wireInt(group.index) ?? 0, size: wireInt(group.size) ?? 1 };
  return out;
}

function phasesAreInt(phases: unknown): boolean {
  return !Array.isArray(phases) || phases.every((p: OrchestrationPhase) => !p || (isInt(p.done) && isInt(p.total)));
}

function agentsAreInt(agents: unknown): boolean {
  return !Array.isArray(agents) || agents.every((a: OrchestrationAgent) => !a || (isInt(a.startedAt) && isInt(a.endedAt) && isInt(a.tokens)));
}

function orchestrationIsInt(o: Orchestration): boolean {
  return (
    isInt(o.agentsDone) &&
    isInt(o.agentsTotal) &&
    isInt(o.startedAt) &&
    isInt(o.endedAt) &&
    phasesAreInt(o.phases) &&
    agentsAreInt(o.agents)
  );
}

/** Orchestration progress with integer counts, phase counts, timestamps and token counts. */
export function wireOrchestration(o: Orchestration): Orchestration {
  if (orchestrationIsInt(o)) return o;
  const out: Orchestration = { ...o };
  fixRequired(out, 'agentsDone', 0);
  fixRequired(out, 'agentsTotal', 0);
  fixOptional(out, 'startedAt');
  fixOptional(out, 'endedAt');
  if (Array.isArray(o.phases)) {
    out.phases = o.phases.map((p) => {
      if (!p || (isInt(p.done) && isInt(p.total))) return p;
      const q = { ...p };
      fixRequired(q, 'done', 0);
      fixRequired(q, 'total', 0);
      return q;
    });
  }
  if (Array.isArray(o.agents)) {
    out.agents = o.agents.map((a) => {
      if (!a || (isInt(a.startedAt) && isInt(a.endedAt) && isInt(a.tokens))) return a;
      const b = { ...a };
      fixOptional(b, 'startedAt');
      fixOptional(b, 'endedAt');
      fixOptional(b, 'tokens');
      return b;
    });
  }
  return out;
}

function toolIsInt(tool: ToolCall): boolean {
  return isInt(tool.exitCode) && isInt(tool.durationMs) && (!tool.orchestration || orchestrationIsInt(tool.orchestration));
}

/** A transcript item with an integer ts and integer tool exitCode/durationMs and orchestration numbers. */
export function wireItem(item: TranscriptItem): TranscriptItem {
  const tool = item.tool;
  if (isInt(item.ts) && (!tool || toolIsInt(tool))) return item;
  const out: TranscriptItem = { ...item, ts: wireInt(item.ts) ?? Date.now() };
  if (tool) {
    out.tool = { ...tool };
    fixOptional(out.tool, 'exitCode');
    fixOptional(out.tool, 'durationMs');
    if (tool.orchestration) out.tool.orchestration = wireOrchestration(tool.orchestration);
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
