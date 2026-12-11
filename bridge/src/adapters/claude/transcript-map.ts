/**
 * Tolerant transcript JSONL → TranscriptItem mapping (research C.3). The format is internal to
 * Claude Code and changes between versions: unknown line types and fields are ignored.
 *
 * Item ids are stable across reloads and match the ids the managed-session stream produces:
 *   assistant text / thinking  `${message.id}#${apiBlockIndex}`
 *   tool calls                 the tool_use id (`toolu_…`)
 *   user / system lines        the line `uuid`
 */
import { LIMITS, truncateHead, type TranscriptItem } from '../../protocol.js';
import { inputDiff, todosFrom, toolInputText, toolKind, toolPath, toolResultInfo, toolTitle } from './tools.js';
import { classifyUserText } from './user-text.js';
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

export class TranscriptMapper {
  private readonly byId = new Map<string, TranscriptItem>();
  private order: string[] = [];
  private readonly toolMeta = new Map<string, ToolMeta>();
  private readonly openTools = new Set<string>();
  private readonly ordinals = new Map<string, number>();
  private readonly maxItems: number;
  private turnId: string | undefined;
  private lastTs = 0;
  private cwd: string | undefined;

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
    if (rec.isMeta === true) return [];

    const content = msg.content;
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
    if (cls.prompt && cls.kind === 'user') {
      changes.push(...this.closeOpenTools());
      this.turnId = id;
    }
    changes.push(
      this.upsert({
        id,
        kind: cls.kind,
        ts,
        text: truncateHead(cls.text, LIMITS.textMax),
        ...(this.turnId ? { turnId: this.turnId } : {}),
      }),
    );
    return changes;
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
    this.openTools.delete(id);
    const updated: TranscriptItem = { ...item, tool };
    this.byId.set(id, updated);
    return [{ op: 'update', item: updated }];
  }

  /** A new prompt started: tool calls that never got a result were interrupted. */
  private closeOpenTools(): ItemChange[] {
    const out: ItemChange[] = [];
    for (const id of this.openTools) {
      const item = this.byId.get(id);
      if (!item?.tool) continue;
      const updated: TranscriptItem = { ...item, tool: { ...item.tool, status: 'error', output: item.tool.output ?? 'Interrupted' } };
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
    }
  }
}
