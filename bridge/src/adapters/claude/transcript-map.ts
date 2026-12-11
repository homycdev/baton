/**
 * Tolerant transcript JSONL → TranscriptItem mapping (research C.3). The format is internal to
 * Claude Code and changes between versions: unknown line types and fields are ignored.
 *
 * Item ids are stable across reloads and match the ids the managed-session stream produces:
 *   assistant text / thinking  `${message.id}#${apiBlockIndex}`
 *   tool calls                 the tool_use id (`toolu_…`)
 *   user / system lines        the line `uuid`
 *   queued messages            the attachment line's `uuid`
 *
 * Messages that reach a busy session (typed while Claude works, or a cross-session note such as a
 * Baton nudge) are recorded as `attachment` lines of type `queued_command` when Claude takes them in
 * mid-turn; a cross-session note that starts a turn is a `user` line with `isMeta` and a `peer`
 * origin. Both become user items marked `via` 'queued' / 'nudge'.
 */
import { LIMITS, truncateHead, type TranscriptItem } from '../../protocol.js';
import {
  finishOrchestration,
  initialOrchestration,
  newRef,
  orchKindOf,
  withNotification,
  withToolResult,
  type OrchRef,
} from './orchestration.js';
import { inputDiff, todosFrom, toolInputText, toolKind, toolPath, toolResultInfo, toolTitle } from './tools.js';
import { classifyUserText, crossSessionMessage, nudgeClass, senderName, type TaskNotice, type UserTextClass } from './user-text.js';
import { isRecord, num, parseTime, str, stripAnsi, text } from './util.js';

export type ItemChange = { op: 'add' | 'update'; item: TranscriptItem };

interface ToolMeta {
  name: string;
  input: unknown;
  ts: number;
  cwd?: string;
}

export interface MapperOptions {
  /** Oldest items are dropped beyond this many. */
  maxItems?: number;
}

const DEFAULT_MAX_ITEMS = 20_000;
const MAX_ORDINALS = 256;

/** Text of a compact_boundary line / SDK message. */
export function compactText(meta: unknown): string {
  const m = isRecord(meta) ? meta : {};
  const trigger = m.trigger === 'auto' ? 'automatically' : m.trigger === 'manual' ? 'on request' : '';
  return `Conversation compacted${trigger ? ' ' + trigger : ''} — earlier messages were summarized`;
}

/** Text of a queued command's prompt (a string, or content blocks). */
function promptText(p: unknown): string | undefined {
  if (typeof p === 'string') return p;
  if (!Array.isArray(p)) return undefined;
  const parts: string[] = [];
  for (const b of p) {
    if (!isRecord(b)) continue;
    if (b.type === 'text' && typeof b.text === 'string') parts.push(b.text);
    else if (b.type === 'image') parts.push('[image]');
    else if (b.type === 'document') parts.push('[document]');
  }
  return parts.length ? parts.join('\n') : undefined;
}

/** The sender and body of a cross-session note from its `peer` origin, else from its envelope. */
function peerNote(origin: Record<string, unknown> | undefined, raw: string | undefined): UserTextClass | undefined {
  const originBody = text(origin?.body)?.trim();
  const originName = text(origin?.name);
  // The envelope is read only for what the origin does not say.
  const env = raw && (!originBody || !originName) ? crossSessionMessage(raw, false) : undefined;
  const body = originBody ?? env?.body;
  if (!body) return undefined;
  return nudgeClass(originName ? senderName(originName) : (env?.from ?? senderName(undefined)), body);
}

/** Duplicate check key: the visible text with whitespace collapsed. */
function sameKey(s: string): string {
  return s.replace(/\s+/g, ' ').trim();
}

export class TranscriptMapper {
  private readonly byId = new Map<string, TranscriptItem>();
  private order: string[] = [];
  private readonly toolMeta = new Map<string, ToolMeta>();
  private readonly openTools = new Set<string>();
  private readonly ordinals = new Map<string, number>();
  private readonly refs = new Map<string, OrchRef>();
  private readonly maxItems: number;
  private turnId: string | undefined;
  private lastTs = 0;
  private cwd: string | undefined;
  /**
   * Since Claude last wrote anything: the last message shown from a queued line, and the last prompt
   * shown from a user line. The same text in the other form then is the same message, recorded twice.
   */
  private lastQueued: { key: string; id: string } | undefined;
  private lastPrompt: { key: string; id: string } | undefined;

  constructor(opts: MapperOptions = {}) {
    this.maxItems = Math.max(100, opts.maxItems ?? DEFAULT_MAX_ITEMS);
  }

  get size(): number {
    return this.order.length;
  }

  /** All items, oldest → newest. */
  list(): TranscriptItem[] {
    const out: TranscriptItem[] = [];
    for (const id of this.order) {
      const it = this.byId.get(id);
      if (it) out.push(it);
    }
    return out;
  }

  get(id: string): TranscriptItem | undefined {
    return this.byId.get(id);
  }

  /** Workflow / Agent calls of the loaded items and where their live detail is (orchestration.ts). */
  orchestrationRefs(): OrchRef[] {
    return [...this.refs.values()];
  }

  orchestrationRef(id: string): OrchRef | undefined {
    return this.refs.get(id);
  }

  /** Feed one parsed transcript line; returns the resulting item additions/updates. */
  consume(rec: Record<string, unknown>): ItemChange[] {
    const ts = parseTime(rec.timestamp);
    if (ts !== undefined) this.lastTs = ts;
    const when = ts ?? this.lastTs;
    const cwd = text(rec.cwd);
    if (cwd) this.cwd = cwd;
    if (rec.isSidechain === true) return [];
    try {
      switch (rec.type) {
        case 'user':
          return this.user(rec, when);
        case 'assistant':
          return this.assistant(rec, when);
        case 'system':
          return this.system(rec, when);
        case 'attachment':
          return this.attachment(rec, when);
        default:
          return [];
      }
    } catch {
      return []; // never let one odd line break the whole transcript
    }
  }

  // ------------------------------------------------------------------ line kinds

  private user(rec: Record<string, unknown>, ts: number): ItemChange[] {
    const msg = isRecord(rec.message) ? rec.message : undefined;
    if (!msg) return [];
    const uuid = text(rec.uuid);
    const changes: ItemChange[] = [];
    if (rec.isCompactSummary === true) {
      changes.push(this.upsert({ id: uuid ?? `compact-summary:${ts}`, kind: 'system', ts, text: compactText(undefined) }));
      return changes;
    }
    const content = msg.content;
    const origin = isRecord(rec.origin) ? rec.origin : undefined;
    if (origin?.kind === 'peer') {
      // A cross-session note (e.g. a Baton nudge) that started a turn: Claude Code stores it as a
      // meta line wrapped in an explanation; the origin carries the sender and the bare text.
      const cls = peerNote(origin, promptText(content));
      return cls ? this.prompt(cls, uuid ?? `peer:${ts}`, ts) : [];
    }
    if (rec.isMeta === true) return [];

    const parts: string[] = [];
    if (typeof content === 'string') {
      parts.push(content);
    } else if (Array.isArray(content)) {
      const results = content.filter((b) => isRecord(b) && b.type === 'tool_result');
      const structured = results.length === 1 ? rec.toolUseResult : undefined;
      for (const b of content) {
        if (!isRecord(b)) continue;
        if (b.type === 'tool_result') changes.push(...this.toolResult(b, structured, ts));
        else if (b.type === 'text' && typeof b.text === 'string') parts.push(b.text);
        else if (b.type === 'image') parts.push('[image]');
        else if (b.type === 'document') parts.push('[document]');
      }
    }
    if (parts.length === 0) return changes;
    const cls = classifyUserText(parts.join('\n'));
    if (!cls) return changes;
    const id = uuid ?? `user:${ts}:${this.order.length}`;
    if (cls.task) changes.push(...this.taskNotice(cls.task, ts));
    if (cls.prompt && cls.kind === 'user') {
      changes.push(...this.prompt(cls, id, ts));
      return changes;
    }
    changes.push(this.upsert(this.classItem(cls, id, ts)));
    return changes;
  }

  /**
   * A user line that starts a turn. When Claude already took the same message in as a queued line
   * (and has not spoken since), it is the same message recorded twice: the turn starts, but under the
   * item already shown.
   */
  private prompt(cls: UserTextClass, id: string, ts: number): ItemChange[] {
    const changes = this.closeOpenTools(ts);
    const key = sameKey(cls.text);
    const dup = this.lastQueued?.key === key && this.lastQueued.id !== id ? this.lastQueued : undefined;
    this.lastQueued = undefined;
    if (dup) {
      this.turnId = dup.id;
      this.lastPrompt = { key, id: dup.id };
      return changes;
    }
    this.turnId = id;
    this.lastPrompt = { key, id };
    changes.push(this.upsert(this.classItem(cls, id, ts)));
    return changes;
  }

  private classItem(cls: UserTextClass, id: string, ts: number): TranscriptItem {
    return {
      id,
      kind: cls.kind,
      ts,
      text: truncateHead(cls.text, LIMITS.textMax),
      ...(this.turnId ? { turnId: this.turnId } : {}),
      ...(cls.via ? { via: cls.via } : {}),
      ...(cls.from ? { from: cls.from } : {}),
    };
  }

  private assistant(rec: Record<string, unknown>, ts: number): ItemChange[] {
    const msg = isRecord(rec.message) ? rec.message : undefined;
    if (!msg) return [];
    const blocks: unknown[] = Array.isArray(msg.content)
      ? msg.content
      : typeof msg.content === 'string'
        ? [{ type: 'text', text: msg.content }]
        : [];
    const msgId = text(msg.id);
    const uuid = text(rec.uuid);
    const isError = rec.isApiErrorMessage === true || (msg.model === '<synthetic>' && rec.error !== undefined);
    const changes: ItemChange[] = [];
    if (blocks.length) {
      // Claude spoke: a later line with the same text as a queued message is a new message.
      this.lastQueued = undefined;
      this.lastPrompt = undefined;
    }
    blocks.forEach((b, i) => {
      if (!isRecord(b)) return;
      const idx = this.blockIndex(rec, msgId, blocks.length, i);
      const baseId = msgId ? `${msgId}#${idx}` : `${uuid ?? `assistant:${ts}`}#${i}`;
      const turn = this.turnId ? { turnId: this.turnId } : {};
      switch (b.type) {
        case 'text': {
          const t = text(b.text);
          if (!t) return;
          changes.push(this.upsert({ id: baseId, kind: isError ? 'error' : 'assistant', ts, text: truncateHead(t, LIMITS.textMax), ...turn }));
          return;
        }
        case 'thinking': {
          const t = text(b.thinking);
          if (!t) return;
          changes.push(this.upsert({ id: baseId, kind: 'reasoning', ts, text: truncateHead(t, LIMITS.textMax), ...turn }));
          return;
        }
        case 'tool_use':
        case 'server_tool_use':
        case 'mcp_tool_use': {
          const id = text(b.id) ?? baseId;
          const name = text(b.name) ?? 'tool';
          const input = b.input ?? {};
          changes.push(this.toolUse(id, name, input, ts));
          return;
        }
        default:
          return;
      }
    });
    return changes;
  }

  private system(rec: Record<string, unknown>, ts: number): ItemChange[] {
    const uuid = text(rec.uuid);
    const subtype = str(rec.subtype);
    if (subtype === 'compact_boundary') {
      return [this.upsert({ id: uuid ?? `compact:${ts}`, kind: 'system', ts, text: compactText(rec.compactMetadata ?? rec.compact_metadata) })];
    }
    const content = text(rec.content);
    if (!content) return [];
    if (subtype === 'local_command') {
      const cls = classifyUserText(content);
      return cls ? [this.upsert({ id: uuid ?? `system:${ts}`, kind: 'system', ts, text: truncateHead(cls.text, LIMITS.textMax) })] : [];
    }
    if (subtype === 'informational' || rec.level === 'error' || rec.level === 'warning') {
      return [
        this.upsert({
          id: uuid ?? `system:${ts}`,
          kind: rec.level === 'error' ? 'error' : 'system',
          ts,
          text: truncateHead(stripAnsi(content), LIMITS.textMax),
        }),
      ];
    }
    return [];
  }

  /**
   * `attachment` lines: only `queued_command` (a message Claude took in while it was busy) is shown.
   * It joins the running turn: open tool calls stay open.
   */
  private attachment(rec: Record<string, unknown>, ts: number): ItemChange[] {
    const a = isRecord(rec.attachment) ? rec.attachment : undefined;
    if (a?.type !== 'queued_command') return [];
    const raw = promptText(a.prompt);
    if (!raw?.trim()) return [];
    const id = text(rec.uuid) ?? `queued:${text(a.source_uuid) ?? ts}`;
    const origin = isRecord(a.origin) ? a.origin : undefined;
    const found = origin?.kind === 'peer' ? peerNote(origin, raw) : classifyUserText(raw);
    if (!found) return [];
    const cls: UserTextClass = found.kind === 'user' && !found.via ? { ...found, via: 'queued' } : found;
    const changes: ItemChange[] = [];
    if (cls.task) changes.push(...this.taskNotice(cls.task, ts));
    if (cls.kind === 'user') {
      const key = sameKey(cls.text);
      if (this.lastPrompt?.key === key && this.lastPrompt.id !== id) return changes; // already shown as the prompt
      this.lastQueued = { key, id };
    }
    changes.push(this.upsert(this.classItem(cls, id, ts)));
    return changes;
  }

  // ------------------------------------------------------------------ tools

  private toolUse(id: string, name: string, input: unknown, ts: number): ItemChange {
    const cwd = this.cwd;
    this.toolMeta.set(id, { name, input, ts, cwd });
    const existing = this.byId.get(id);
    if (existing?.tool && existing.tool.status !== 'running' && existing.tool.status !== 'pending') {
      return { op: 'update', item: existing }; // already finished (line seen twice)
    }
    this.openTools.add(id);
    const todos = name === 'TodoWrite' ? todosFrom(input) : undefined;
    const diff = name === 'Edit' || name === 'MultiEdit' || name === 'Write' ? inputDiff(name, input, cwd) : undefined;
    const p = toolPath(name, input);
    const inputText = toolInputText(name, input);
    const orchKind = orchKindOf(name);
    if (orchKind && !this.refs.has(id)) this.refs.set(id, newRef(orchKind, id, input, ts));
    const orchestration = orchKind ? (existing?.tool?.orchestration ?? initialOrchestration(orchKind, id, input, ts)) : undefined;
    const item: TranscriptItem = {
      id,
      kind: 'tool',
      ts,
      ...(this.turnId ? { turnId: this.turnId } : {}),
      tool: {
        name,
        kind: toolKind(name),
        title: toolTitle(name, input, cwd),
        status: 'running',
        ...(inputText !== undefined ? { input: inputText } : {}),
        ...(p ? { path: p } : {}),
        ...(todos ? { todos } : {}),
        ...(diff ? { diff } : {}),
        ...(orchestration ? { orchestration } : {}),
      },
    };
    return this.upsert(item);
  }

  private toolResult(block: Record<string, unknown>, structured: unknown, ts: number): ItemChange[] {
    const id = text(block.tool_use_id);
    if (!id) return [];
    const item = this.byId.get(id);
    if (!item?.tool) return [];
    const meta = this.toolMeta.get(id);
    const info = toolResultInfo(item.tool.name, meta?.input, block, structured, meta?.cwd ?? this.cwd);
    const tool = { ...item.tool, status: info.status };
    if (info.output !== undefined) tool.output = info.output;
    else delete tool.output;
    if (info.exitCode !== undefined) tool.exitCode = info.exitCode;
    if (info.diff) tool.diff = info.diff;
    if (info.todos) tool.todos = info.todos;
    const dur = info.durationMs ?? (meta && ts > meta.ts ? ts - meta.ts : undefined);
    if (dur !== undefined) tool.durationMs = dur;
    const ref = this.refs.get(id);
    if (ref && tool.orchestration) tool.orchestration = withToolResult(tool.orchestration, ref, info.status, structured, ts);
    this.openTools.delete(id);
    const updated: TranscriptItem = { ...item, tool };
    this.byId.set(id, updated);
    return [{ op: 'update', item: updated }];
  }

  /** A background task's notification: the Workflow / Agent call that launched it is done. */
  private taskNotice(task: TaskNotice, ts: number): ItemChange[] {
    const id = task.toolUseId;
    const item = id ? this.byId.get(id) : undefined;
    const o = item?.tool?.orchestration;
    if (!item?.tool || !o) return [];
    const next = withNotification(o, task.status, ts);
    if (next === o) return [];
    const updated: TranscriptItem = { ...item, tool: { ...item.tool, orchestration: next } };
    this.byId.set(item.id, updated);
    return [{ op: 'update', item: updated }];
  }

  /** A new prompt started: tool calls that never got a result were interrupted. */
  private closeOpenTools(ts: number): ItemChange[] {
    const out: ItemChange[] = [];
    for (const id of this.openTools) {
      const item = this.byId.get(id);
      if (!item?.tool) continue;
      const tool = { ...item.tool, status: 'error' as const, output: item.tool.output ?? 'Interrupted' };
      if (tool.orchestration) tool.orchestration = finishOrchestration(tool.orchestration, 'cancelled', ts);
      const updated: TranscriptItem = { ...item, tool };
      this.byId.set(id, updated);
      out.push({ op: 'update', item: updated });
    }
    this.openTools.clear();
    return out;
  }

  // ------------------------------------------------------------------ internals

  private blockIndex(rec: Record<string, unknown>, msgId: string | undefined, count: number, i: number): number {
    if (count > 1) return i;
    const api = num(rec.apiBlockIndex);
    if (api !== undefined) return api;
    if (!msgId) return i;
    const n = this.ordinals.get(msgId) ?? 0;
    this.ordinals.set(msgId, n + 1);
    if (this.ordinals.size > MAX_ORDINALS) {
      const first = this.ordinals.keys().next().value;
      if (first !== undefined) this.ordinals.delete(first);
    }
    return n;
  }

  private upsert(item: TranscriptItem): ItemChange {
    if (this.byId.has(item.id)) {
      this.byId.set(item.id, item);
      return { op: 'update', item };
    }
    this.byId.set(item.id, item);
    this.order.push(item.id);
    if (this.order.length > this.maxItems) this.evict();
    return { op: 'add', item };
  }

  private evict(): void {
    const drop = this.order.splice(0, Math.ceil(this.maxItems / 10));
    for (const id of drop) {
      this.byId.delete(id);
      this.toolMeta.delete(id);
      this.openTools.delete(id);
      this.refs.delete(id);
    }
  }
}
