/**
 * Rollout files (`$CODEX_HOME/sessions/YYYY/MM/DD/rollout-<ts>-<threadId>.jsonl`, §5): the only
 * live view of threads another process owns. Used for
 *   - `readRolloutTail`: one-shot status of observed threads (running / idle, usage, model, plan);
 *   - `RolloutTailer`: live transcript of a *watched* observed thread (byte offsets, partial lines,
 *     truncation/replacement detection);
 *   - `readRolloutMeta`: `session_meta` (originator → Session.origin), also from `.jsonl.zst`.
 *
 * Rollout `TurnItem`s are PascalCase/snake_case (`{"type":"CommandExecution","exit_code":0,…}`);
 * {@link translateTurnItem} converts them to the v2 `ThreadItem` shape so `items.ts` maps both.
 * Content is never logged.
 */
import fs, { promises as fsp } from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { log } from '../../log.js';
import type { SessionProgress, TodoEntry, Usage } from '../../protocol.js';
import { planTodos, progressOf } from './items.js';
import { arr, displayCommand, isRecord, num, oneLine, str, strArr, text } from './util.js';

// ---------------------------------------------------------------------------------------------
// TurnItem (rollout) → ThreadItem (v2)
// ---------------------------------------------------------------------------------------------

function durationToMs(d: unknown): number | undefined {
  if (typeof d === 'number' && Number.isFinite(d)) return Math.round(d);
  if (isRecord(d)) {
    const secs = num(d.secs) ?? 0;
    const nanos = num(d.nanos) ?? 0;
    return Math.round(secs * 1000 + nanos / 1e6);
  }
  return undefined;
}

function camel(s: string): string {
  return s.replace(/_([a-z])/g, (_m, c: string) => c.toUpperCase());
}

function parseMaybeJson(v: unknown): unknown {
  if (typeof v !== 'string') return v;
  const t = v.trim();
  if (!(t.startsWith('{') || t.startsWith('['))) return v;
  try {
    return JSON.parse(t) as unknown;
  } catch {
    return v;
  }
}

function commandActions(parsed: unknown): Record<string, unknown>[] {
  const out: Record<string, unknown>[] = [];
  for (const p of arr(parsed)) {
    if (!isRecord(p)) continue;
    const command = str(p.cmd) ?? str(p.command) ?? '';
    switch (p.type) {
      case 'read':
        out.push({ type: 'read', command, name: str(p.name) ?? path.basename(str(p.path) ?? ''), path: str(p.path) ?? '' });
        break;
      case 'list_files':
      case 'listFiles':
        out.push({ type: 'listFiles', command, path: str(p.path) ?? null });
        break;
      case 'search':
        out.push({ type: 'search', command, query: str(p.query) ?? null, path: str(p.path) ?? null });
        break;
      default:
        out.push({ type: 'unknown', command });
    }
  }
  return out;
}

function mcpResultParts(result: unknown): { result: Record<string, unknown> | null; error: { message: string } | null } {
  let r = result;
  if (isRecord(r) && 'Err' in r) return { result: null, error: { message: str(r.Err) ?? 'MCP tool failed' } };
  if (isRecord(r) && 'Ok' in r) r = r.Ok;
  if (!isRecord(r)) return { result: null, error: null };
  const content = arr(r.content);
  const parsed = { content, structuredContent: r.structuredContent ?? r.structured_content ?? null, _meta: null };
  if (r.isError === true || r.is_error === true) {
    const msg = content
      .map((c) => (isRecord(c) && typeof c.text === 'string' ? c.text : ''))
      .filter(Boolean)
      .join('\n');
    return { result: parsed, error: { message: msg || 'MCP tool returned an error' } };
  }
  return { result: parsed, error: null };
}

/** Rollout `TurnItem` → v2 `ThreadItem`-shaped record (undefined when not a TurnItem). */
export function translateTurnItem(item: unknown): Record<string, unknown> | undefined {
  if (!isRecord(item) || typeof item.type !== 'string') return undefined;
  const id = str(item.id) ?? '';
  switch (item.type) {
    case 'UserMessage':
      return { type: 'userMessage', id, clientId: str(item.client_id) ?? null, content: arr(item.content) };
    case 'AgentMessage': {
      const parts = arr(item.content)
        .map((c) => (isRecord(c) && typeof c.text === 'string' ? c.text : typeof c === 'string' ? c : ''))
        .filter((s) => s.length > 0);
      return { type: 'agentMessage', id, text: parts.join(''), phase: str(item.phase) ?? null, memoryCitation: null };
    }
    case 'Reasoning':
      return { type: 'reasoning', id, summary: strArr(item.summary_text ?? item.summary), content: [] };
    case 'Plan':
      return { type: 'plan', id, text: str(item.text) ?? '' };
    case 'CommandExecution': {
      const argv = Array.isArray(item.command) ? strArr(item.command) : [];
      const command = argv.length ? displayCommand(argv) : (str(item.command) ?? '');
      return {
        type: 'commandExecution',
        id,
        command,
        cwd: str(item.cwd) ?? '',
        processId: str(item.process_id) ?? null,
        source: str(item.source) ?? 'agent',
        status: str(item.status) ?? 'completed',
        commandActions: commandActions(item.parsed_cmd ?? item.command_actions),
        aggregatedOutput: str(item.aggregated_output) ?? null,
        exitCode: num(item.exit_code) ?? null,
        durationMs: durationToMs(item.duration) ?? null,
      };
    }
    case 'FileChange': {
      const changes: Record<string, unknown>[] = [];
      const raw = item.changes;
      const entries: [string, unknown][] = isRecord(raw)
        ? Object.entries(raw)
        : arr(raw).filter(isRecord).map((c) => [str(c.path) ?? '', c] as [string, unknown]);
      for (const [p, c] of entries) {
        if (!isRecord(c)) continue;
        const kind = str(c.type) ?? (isRecord(c.kind) ? str(c.kind.type) : undefined) ?? 'update';
        if (kind === 'add') changes.push({ path: p, kind: { type: 'add' }, diff: str(c.content) ?? str(c.diff) ?? '' });
        else if (kind === 'delete') changes.push({ path: p, kind: { type: 'delete' }, diff: str(c.content) ?? str(c.diff) ?? '' });
        else
          changes.push({
            path: p,
            kind: { type: 'update', move_path: str(c.move_path) ?? null },
            diff: str(c.unified_diff) ?? str(c.diff) ?? '',
          });
      }
      return { type: 'fileChange', id, changes, status: str(item.status) ?? 'completed' };
    }
    case 'McpToolCall': {
      const { result, error } = mcpResultParts(item.result);
      const appName = str(item.appName) ?? str(item.app_name);
      return {
        type: 'mcpToolCall',
        id,
        server: str(item.server) ?? 'mcp',
        tool: str(item.tool) ?? 'tool',
        status: error ? 'failed' : (str(item.status) ?? 'completed'),
        arguments: parseMaybeJson(item.arguments) ?? null,
        appContext: appName
          ? {
              connectorId: str(item.connectorId) ?? str(item.connector_id) ?? '',
              linkId: null,
              resourceUri: null,
              appName,
              actionName: str(item.actionName) ?? str(item.action_name) ?? null,
            }
          : null,
        pluginId: null,
        result,
        error,
        durationMs: durationToMs(item.duration) ?? null,
      };
    }
    case 'DynamicToolCall':
      return {
        type: 'dynamicToolCall',
        id,
        namespace: str(item.namespace) ?? null,
        tool: str(item.tool) ?? 'tool',
        arguments: parseMaybeJson(item.arguments) ?? null,
        status: str(item.status) ?? 'completed',
        contentItems: arr(item.content_items ?? item.contentItems).map((c) =>
          isRecord(c) ? { ...c, type: camel(str(c.type) ?? 'inputText') } : c,
        ),
        success: typeof item.success === 'boolean' ? item.success : null,
        durationMs: durationToMs(item.duration) ?? null,
      };
    case 'CollabAgentToolCall':
      return {
        type: 'collabAgentToolCall',
        id,
        tool: camel(str(item.tool) ?? 'wait'),
        status: str(item.status) ?? 'completed',
        senderThreadId: str(item.sender_thread_id) ?? '',
        receiverThreadIds: strArr(item.receiver_thread_ids),
        prompt: str(item.prompt) ?? null,
        model: str(item.model) ?? null,
        reasoningEffort: str(item.reasoning_effort) ?? null,
        agentsStates: isRecord(item.agents_states) ? item.agents_states : {},
        // Rollout-only `CollabAgentRef`s (thread id, nickname, role): orchestration card labels.
        receiverAgents: arr(item.receiver_agents)
          .filter(isRecord)
          .map((r) => ({ threadId: str(r.thread_id) ?? '', agentNickname: str(r.agent_nickname) ?? null, agentRole: str(r.agent_role) ?? null }))
          .filter((r) => r.threadId),
      };
    case 'SubAgentActivity':
      return {
        type: 'subAgentActivity',
        id,
        kind: str(item.kind) ?? 'started',
        agentThreadId: str(item.agent_thread_id) ?? '',
        agentPath: str(item.agent_path) ?? '',
      };
    case 'WebSearch':
      return { type: 'webSearch', id, query: str(item.query) ?? '', action: isRecord(item.action) ? item.action : null, results: null };
    case 'Extension': {
      const kind = str(item.kind) ?? 'extension';
      if (kind === 'web.search') {
        return { type: 'webSearch', id, query: str(item.query) ?? '', action: isRecord(item.action) ? item.action : null, results: null };
      }
      if (kind === 'clock.sleep') {
        const ms = num(item.duration_ms) ?? num(item.durationMs) ?? durationToMs(item.duration) ?? (num(item.seconds) ?? 0) * 1000;
        return { type: 'sleep', id, durationMs: ms };
      }
      return { type: 'dynamicToolCall', id, namespace: null, tool: kind, arguments: null, status: 'completed', contentItems: null, success: null, durationMs: null };
    }
    case 'ImageView':
      return { type: 'imageView', id, path: str(item.path) ?? '' };
    case 'ImageGeneration':
      return {
        type: 'imageGeneration',
        id,
        status: str(item.status) ?? 'completed',
        revisedPrompt: str(item.revised_prompt) ?? null,
        result: '',
        savedPath: str(item.saved_path),
      };
    case 'HookPrompt':
      return {
        type: 'hookPrompt',
        id,
        fragments: arr(item.fragments)
          .filter(isRecord)
          .map((f) => ({ text: str(f.text) ?? '', hookRunId: str(f.hook_run_id) ?? '' })),
      };
    case 'EnteredReviewMode':
      return { type: 'enteredReviewMode', id, review: str(item.review) ?? '' };
    case 'ExitedReviewMode':
      return { type: 'exitedReviewMode', id, review: str(item.review) ?? '' };
    case 'ContextCompaction':
      return { type: 'contextCompaction', id };
    default:
      // A newer TurnItem variant: let items.ts render it as a generic system item.
      return { type: item.type, id };
  }
}

// ---------------------------------------------------------------------------------------------
// Line-level parsing and state
// ---------------------------------------------------------------------------------------------

export type RolloutEvent =
  | { kind: 'turnStarted'; turnId: string; ts: number }
  | { kind: 'turnEnded'; turnId: string; ts: number; status: 'completed' | 'interrupted'; lastAgentMessage?: string }
  | { kind: 'item'; turnId?: string; item: Record<string, unknown>; ts: number }
  | { kind: 'usage'; usage: Usage }
  | { kind: 'plan'; turnId?: string; todos: TodoEntry[]; ts: number }
  | { kind: 'context'; model?: string; mode?: string; effort?: string };

export interface RolloutState {
  activeTurnId?: string;
  turnStartedAt?: number;
  lastTurnId?: string;
  /** How the last finished turn ended. */
  lastTurnStatus?: 'completed' | 'interrupted';
  lastAgentMessage?: string;
  lastActivity?: string;
  lastEventAt?: number;
  usage?: Usage;
  model?: string;
  mode?: string;
  effort?: string;
  todos?: TodoEntry[];
  progress?: SessionProgress;
  /** `item_completed` events seen: modern rollout (legacy message events are duplicates). */
  modern: boolean;
}

export function emptyRolloutState(): RolloutState {
  return { modern: false };
}

/** Approval policy (or plan collaboration mode) → Baton mode id. */
export function modeFromPolicy(policy: unknown, collaborationMode?: unknown): string | undefined {
  const collab = isRecord(collaborationMode) ? str(collaborationMode.mode) : str(collaborationMode);
  if (collab === 'plan') return 'plan';
  switch (policy) {
    case 'untrusted':
    case 'unless-trusted':
      return 'untrusted';
    case 'on-request':
    case 'on-failure':
      return 'on-request';
    case 'never':
      return 'never';
    default:
      return isRecord(policy) ? 'on-request' : undefined;
  }
}

function usageFromTokenCount(info: unknown): Usage | undefined {
  if (!isRecord(info)) return undefined;
  const total = isRecord(info.total_token_usage) ? info.total_token_usage : undefined;
  const last = isRecord(info.last_token_usage) ? info.last_token_usage : undefined;
  const window = num(info.model_context_window);
  if (!total && !last) return undefined;
  const u: Usage = {};
  if (total) {
    const input = num(total.input_tokens);
    const output = num(total.output_tokens);
    if (input !== undefined) u.inputTokens = input;
    if (output !== undefined) u.outputTokens = output;
  }
  const inContext = last ? num(last.total_tokens) : undefined;
  if (window && window > 0 && inContext !== undefined) u.contextPercent = Math.min(100, Math.round((100 * inContext) / window));
  return u;
}

function lineTs(rec: Record<string, unknown>, fallback: number): number {
  const t = typeof rec.timestamp === 'string' ? Date.parse(rec.timestamp) : NaN;
  return Number.isFinite(t) ? t : fallback;
}

function secsOrMs(v: unknown): number | undefined {
  const n = num(v);
  if (n === undefined || n <= 0) return undefined;
  return n < 1e11 ? Math.round(n * 1000) : Math.round(n);
}

function legacyItem(type: string, payload: Record<string, unknown>, id: string): Record<string, unknown> | undefined {
  switch (type) {
    case 'user_message': {
      const msg = str(payload.message) ?? '';
      if (!msg.trim()) return undefined;
      return { type: 'userMessage', id, clientId: null, content: [{ type: 'text', text: msg, text_elements: [] }] };
    }
    case 'agent_message': {
      const msg = str(payload.message) ?? '';
      if (!msg.trim()) return undefined;
      return { type: 'agentMessage', id, text: msg, phase: str(payload.phase) ?? null, memoryCitation: null };
    }
    case 'agent_reasoning': {
      const t = str(payload.text) ?? '';
      if (!t.trim()) return undefined;
      return { type: 'reasoning', id, summary: [t], content: [] };
    }
    case 'context_compacted':
      return { type: 'contextCompaction', id };
    default:
      return undefined;
  }
}

/** Short activity line for an item (assistant text or tool-ish title), computed without items.ts mapping. */
function activityFromItem(item: Record<string, unknown>): string | undefined {
  switch (item.type) {
    case 'agentMessage':
      return text(item.text) ? oneLine(String(item.text), 200) : undefined;
    case 'commandExecution':
      return text(item.command) ? oneLine(String(item.command), 200) : undefined;
    case 'fileChange': {
      const changes = arr(item.changes).filter(isRecord);
      const p = changes.length === 1 ? str(changes[0].path) : undefined;
      return p ? `Edit ${path.basename(p)}` : changes.length ? `Edit ${changes.length} files` : undefined;
    }
    case 'mcpToolCall':
      return `${str(item.server) ?? 'mcp'}: ${str(item.tool) ?? 'tool'}`;
    case 'webSearch':
      return text(item.query) ? `Search the web: ${oneLine(String(item.query), 160)}` : 'Web search';
    default:
      return undefined;
  }
}

export interface ParsedLine {
  events: RolloutEvent[];
  /** Legacy message events, emitted only for rollouts without `item_completed`. */
  legacy?: RolloutEvent;
}

/**
 * Parse one rollout line, updating `state`. `ordinal` makes synthesized ids of legacy items stable.
 */
export function parseRolloutLine(line: string, state: RolloutState, ordinal: number): ParsedLine {
  const out: ParsedLine = { events: [] };
  let rec: unknown;
  try {
    rec = JSON.parse(line);
  } catch {
    return out;
  }
  if (!isRecord(rec) || !isRecord(rec.payload)) return out;
  const payload = rec.payload;
  const ts = lineTs(rec, Date.now());
  if (typeof rec.ordinal === 'number' && Number.isFinite(rec.ordinal)) ordinal = rec.ordinal;
  state.lastEventAt = ts;
  switch (rec.type) {
    case 'turn_context': {
      const model = text(payload.model);
      const mode = modeFromPolicy(payload.approval_policy, payload.collaboration_mode);
      const effort = text(payload.effort);
      if (model) state.model = model;
      if (mode) state.mode = mode;
      if (effort) state.effort = effort;
      out.events.push({ kind: 'context', model, mode, effort });
      break;
    }
    case 'event_msg': {
      const type = str(payload.type) ?? '';
      const turnId = str(payload.turn_id);
      switch (type) {
        case 'task_started': {
          const id = turnId ?? `turn-${ordinal}`;
          state.activeTurnId = id;
          state.turnStartedAt = secsOrMs(payload.started_at) ?? ts;
          state.lastTurnId = id;
          state.lastTurnStatus = undefined;
          state.todos = undefined;
          state.progress = undefined;
          out.events.push({ kind: 'turnStarted', turnId: id, ts: state.turnStartedAt });
          break;
        }
        case 'task_complete':
        case 'turn_aborted': {
          const id = turnId ?? state.activeTurnId ?? `turn-${ordinal}`;
          const last = type === 'task_complete' ? str(payload.last_agent_message) : undefined;
          if (last) {
            state.lastAgentMessage = last;
            state.lastActivity = oneLine(last, 200);
          }
          if (!turnId || state.activeTurnId === turnId) {
            state.activeTurnId = undefined;
            state.turnStartedAt = undefined;
          }
          state.lastTurnId = id;
          state.lastTurnStatus = type === 'task_complete' ? 'completed' : 'interrupted';
          out.events.push({
            kind: 'turnEnded',
            turnId: id,
            ts,
            status: type === 'task_complete' ? 'completed' : 'interrupted',
            lastAgentMessage: last,
          });
          break;
        }
        case 'item_completed': {
          const item = translateTurnItem(payload.item);
          if (!item) break;
          state.modern = true;
          const itemTurn = turnId ?? state.activeTurnId;
          const act = activityFromItem(item);
          if (act) state.lastActivity = act;
          if (item.type === 'agentMessage' && text(item.text)) state.lastAgentMessage = String(item.text);
          out.events.push({ kind: 'item', turnId: itemTurn, item, ts: secsOrMs(payload.started_at_ms) ?? ts });
          break;
        }
        case 'token_count': {
          const usage = usageFromTokenCount(payload.info);
          if (usage) {
            state.usage = { ...state.usage, ...usage };
            out.events.push({ kind: 'usage', usage: state.usage });
          }
          break;
        }
        case 'user_message':
        case 'agent_message':
        case 'agent_reasoning':
        case 'context_compacted': {
          const item = legacyItem(type, payload, `${state.activeTurnId ?? 'legacy'}:L${ordinal}`);
          if (!item) break;
          if (!state.modern) {
            const act = activityFromItem(item);
            if (act) state.lastActivity = act;
          }
          out.legacy = { kind: 'item', turnId: state.activeTurnId, item, ts };
          break;
        }
        default:
          break;
      }
      break;
    }
    case 'response_item': {
      // The todo list lives only in `update_plan` function calls.
      if (payload.type === 'function_call' && payload.name === 'update_plan') {
        const args = parseMaybeJson(payload.arguments);
        const todos = isRecord(args) ? planTodos(args.plan) : [];
        if (todos.length) {
          state.todos = todos;
          state.progress = progressOf(todos);
          out.events.push({ kind: 'plan', turnId: state.activeTurnId, todos, ts });
        }
      }
      break;
    }
    default:
      break;
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// File helpers
// ---------------------------------------------------------------------------------------------

const ROLLOUT_NAME = /^rollout-\d{4}-\d{2}-\d{2}T\d{2}-\d{2}-\d{2}-(.+)\.jsonl(\.zst)?$/;

/** Thread id from a rollout file name. */
export function threadIdFromRolloutName(name: string): string | undefined {
  const m = ROLLOUT_NAME.exec(name);
  return m ? m[1] : undefined;
}

/** `sessions/YYYY/MM/DD` for a date (local time, as Codex writes it). */
export function sessionsDayDir(codexHome: string, d: Date): string {
  const y = String(d.getFullYear());
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return path.join(codexHome, 'sessions', y, m, day);
}

/**
 * The live (plain .jsonl) rollout of a thread: the thread's `path` when it exists, else a search of
 * the last few day directories. Undefined when only a compressed archive (or nothing) exists.
 */
export async function findLiveRollout(codexHome: string, threadId: string, hint?: string | null): Promise<string | undefined> {
  if (hint && hint.endsWith('.jsonl')) {
    try {
      if ((await fsp.stat(hint)).isFile()) return hint;
    } catch {
      /* moved or compressed */
    }
  }
  const suffix = `-${threadId}.jsonl`;
  const now = Date.now();
  for (let back = 0; back < 4; back++) {
    const dir = sessionsDayDir(codexHome, new Date(now - back * 86_400_000));
    try {
      const hit = (await fsp.readdir(dir)).find((n) => n.endsWith(suffix));
      if (hit) return path.join(dir, hit);
    } catch {
      /* no such day */
    }
  }
  return undefined;
}

async function readRange(file: string, start: number, end: number): Promise<Buffer> {
  const fh = await fsp.open(file, 'r');
  try {
    const len = Math.max(0, end - start);
    const buf = Buffer.alloc(len);
    let off = 0;
    while (off < len) {
      const { bytesRead } = await fh.read(buf, off, len - off, start + off);
      if (bytesRead === 0) break;
      off += bytesRead;
    }
    return off === len ? buf : buf.subarray(0, off);
  } finally {
    await fh.close();
  }
}

interface Line {
  text: string;
  /** Byte position of the line within the buffer. */
  at: number;
}

/** Split complete lines out of `buf`; returns them and the trailing partial line. */
function splitLines(buf: Buffer): { lines: Line[]; rest: Buffer } {
  const lines: Line[] = [];
  let start = 0;
  for (;;) {
    const nl = buf.indexOf(0x0a, start);
    if (nl < 0) break;
    const line = buf.toString('utf8', start, nl).trim();
    if (line) lines.push({ text: line, at: start });
    start = nl + 1;
  }
  return { lines, rest: buf.subarray(start) };
}

/**
 * Status snapshot of a rollout from its last `maxBytes` (an observed thread that nobody watches).
 */
export async function readRolloutTail(file: string, maxBytes = 256 * 1024): Promise<RolloutState | undefined> {
  let size: number;
  try {
    size = (await fsp.stat(file)).size;
  } catch {
    return undefined;
  }
  const start = Math.max(0, size - maxBytes);
  let buf: Buffer;
  try {
    buf = await readRange(file, start, size);
  } catch {
    return undefined;
  }
  if (start > 0) {
    const nl = buf.indexOf(0x0a);
    buf = nl >= 0 ? buf.subarray(nl + 1) : Buffer.alloc(0);
  }
  const state = emptyRolloutState();
  const base = size - buf.length;
  for (const line of splitLines(buf).lines) parseRolloutLine(line.text, state, base + line.at);
  return state;
}

export interface RolloutMeta {
  originator?: string;
  source?: unknown;
  cliVersion?: string;
  cwd?: string;
}

function metaFromLine(line: string): RolloutMeta | undefined {
  try {
    const rec: unknown = JSON.parse(line);
    if (!isRecord(rec) || rec.type !== 'session_meta' || !isRecord(rec.payload)) return undefined;
    const p = isRecord(rec.payload.meta) ? rec.payload.meta : rec.payload;
    return { originator: str(p.originator), source: p.source, cliVersion: str(p.cli_version), cwd: str(p.cwd) };
  } catch {
    return undefined;
  }
}

const META_MAX_BYTES = 2 * 1024 * 1024;

/** First line (`session_meta`) of a rollout, plain or zstd-compressed, read incrementally. */
export function readRolloutMeta(file: string): Promise<RolloutMeta | undefined> {
  return new Promise((resolve) => {
    let input: fs.ReadStream;
    try {
      input = fs.createReadStream(file, { highWaterMark: 64 * 1024 });
    } catch {
      resolve(undefined);
      return;
    }
    let stream: NodeJS.ReadableStream = input;
    let decompressor: zlib.ZstdDecompress | undefined;
    if (file.endsWith('.zst')) {
      if (typeof zlib.createZstdDecompress !== 'function') {
        input.destroy();
        resolve(undefined);
        return;
      }
      decompressor = zlib.createZstdDecompress();
      stream = input.pipe(decompressor);
    }
    const chunks: Buffer[] = [];
    let total = 0;
    let done = false;
    const finish = (meta: RolloutMeta | undefined): void => {
      if (done) return;
      done = true;
      input.destroy();
      decompressor?.destroy();
      resolve(meta);
    };
    stream.on('data', (chunk: Buffer | string) => {
      if (done) return;
      const b = typeof chunk === 'string' ? Buffer.from(chunk) : chunk;
      const nl = b.indexOf(0x0a);
      if (nl >= 0) {
        chunks.push(b.subarray(0, nl));
        finish(metaFromLine(Buffer.concat(chunks).toString('utf8')));
        return;
      }
      chunks.push(b);
      total += b.length;
      if (total > META_MAX_BYTES) finish(undefined);
    });
    stream.on('end', () => finish(chunks.length ? metaFromLine(Buffer.concat(chunks).toString('utf8')) : undefined));
    stream.on('error', () => finish(undefined));
    input.on('error', () => finish(undefined));
  });
}

// ---------------------------------------------------------------------------------------------
// Live tailing
// ---------------------------------------------------------------------------------------------

export interface RolloutTailerOptions {
  /** Bytes scanned (without emitting) to establish the current state. */
  initialScanBytes?: number;
  pollMs?: number;
  /** Max bytes read per cycle. */
  chunkBytes?: number;
}

const MAX_PARTIAL = 32 * 1024 * 1024;

/**
 * Follows one rollout file. `onEvent` receives events for lines appended after `start()`;
 * `state` reflects everything read so far (including the initial scan).
 */
export class RolloutTailer {
  readonly state: RolloutState = emptyRolloutState();
  private offset = 0;
  private ino = -1;
  private partial: Buffer = Buffer.alloc(0);
  private watcher: fs.FSWatcher | undefined;
  private poll: NodeJS.Timeout | undefined;
  private debounce: NodeJS.Timeout | undefined;
  private reading = false;
  private again = false;
  private stopped = false;
  /** Legacy-format message events of the current turn, held until the format is known. */
  private legacyBuffer: RolloutEvent[] = [];
  private legacyMode = false;
  private readonly initialScanBytes: number;
  private readonly pollMs: number;
  private readonly chunkBytes: number;

  constructor(
    readonly file: string,
    private readonly onEvent: (e: RolloutEvent) => void,
    opts: RolloutTailerOptions = {},
  ) {
    this.initialScanBytes = opts.initialScanBytes ?? 512 * 1024;
    this.pollMs = opts.pollMs ?? 1000;
    this.chunkBytes = opts.chunkBytes ?? 4 * 1024 * 1024;
  }

  /** Scan the tail (no events) and start following. */
  async start(): Promise<void> {
    await this.scanFromTail();
    if (this.stopped) return;
    try {
      this.watcher = fs.watch(this.file, { persistent: false }, () => this.kick());
      this.watcher.on('error', () => {
        this.watcher?.close();
        this.watcher = undefined;
      });
    } catch {
      /* polling only */
    }
    this.poll = setInterval(() => this.kick(), this.pollMs);
    this.poll.unref?.();
  }

  stop(): void {
    this.stopped = true;
    this.watcher?.close();
    this.watcher = undefined;
    if (this.poll) clearInterval(this.poll);
    if (this.debounce) clearTimeout(this.debounce);
    this.poll = undefined;
    this.debounce = undefined;
  }

  /** Read new data now (also called by the adapter on sessions-dir change events). */
  kick(): void {
    if (this.stopped) return;
    if (this.debounce) return;
    this.debounce = setTimeout(() => {
      this.debounce = undefined;
      void this.readNew();
    }, 25);
    this.debounce.unref?.();
  }

  private async scanFromTail(): Promise<void> {
    let st: fs.Stats;
    try {
      st = await fsp.stat(this.file);
    } catch {
      return;
    }
    this.ino = st.ino;
    const start = Math.max(0, st.size - this.initialScanBytes);
    let buf: Buffer;
    try {
      buf = await readRange(this.file, start, st.size);
    } catch {
      return;
    }
    let consumedStart = start;
    if (start > 0) {
      const nl = buf.indexOf(0x0a);
      if (nl < 0) {
        this.offset = st.size;
        return;
      }
      buf = buf.subarray(nl + 1);
      consumedStart = start + nl + 1;
    }
    const { lines, rest } = splitLines(buf);
    let sawLegacy = false;
    let sawTurnEnd = false;
    for (const line of lines) {
      const parsed = parseRolloutLine(line.text, this.state, consumedStart + line.at);
      if (parsed.legacy) sawLegacy = true;
      if (parsed.events.some((e) => e.kind === 'turnEnded')) sawTurnEnd = true;
    }
    if (!this.state.modern && sawLegacy && sawTurnEnd) this.legacyMode = true;
    this.partial = Buffer.from(rest);
    this.offset = st.size;
  }

  private async readNew(): Promise<void> {
    if (this.stopped) return;
    if (this.reading) {
      this.again = true;
      return;
    }
    this.reading = true;
    try {
      do {
        this.again = false;
        await this.readOnce();
      } while (this.again && !this.stopped);
    } catch (e) {
      log.debug('codex: rollout read failed', (e as Error).message);
    } finally {
      this.reading = false;
    }
  }

  private async readOnce(): Promise<void> {
    let st: fs.Stats;
    try {
      st = await fsp.stat(this.file);
    } catch {
      return;
    }
    if (st.ino !== this.ino || st.size < this.offset) {
      // Replaced or truncated (e.g. rewritten after a rollback): start over from its tail.
      this.partial = Buffer.alloc(0);
      this.offset = 0;
      await this.scanFromTail();
      return;
    }
    while (!this.stopped && this.offset < st.size) {
      const end = Math.min(st.size, this.offset + this.chunkBytes);
      const chunk = await readRange(this.file, this.offset, end);
      if (chunk.length === 0) break;
      const bufStart = this.offset - this.partial.length;
      this.offset += chunk.length;
      const buf = this.partial.length ? Buffer.concat([this.partial, chunk]) : chunk;
      const { lines, rest } = splitLines(buf);
      this.partial = rest.length > MAX_PARTIAL ? Buffer.alloc(0) : Buffer.from(rest);
      for (const line of lines) this.handleLine(line.text, bufStart + line.at);
    }
  }

  private handleLine(line: string, ordinal: number): void {
    const parsed = parseRolloutLine(line, this.state, ordinal);
    for (const e of parsed.events) {
      if (e.kind === 'item' && this.legacyBuffer.length) this.legacyBuffer = []; // modern after all
      if (e.kind === 'turnEnded' && this.legacyBuffer.length && !this.state.modern) {
        this.legacyMode = true;
        for (const b of this.legacyBuffer) this.emit(b);
        this.legacyBuffer = [];
      }
      if (e.kind === 'turnStarted') this.legacyBuffer = [];
      this.emit(e);
    }
    if (parsed.legacy && !this.state.modern) {
      if (this.legacyMode) this.emit(parsed.legacy);
      else this.legacyBuffer.push(parsed.legacy);
    }
  }

  private emit(e: RolloutEvent): void {
    if (this.stopped) return;
    try {
      this.onEvent(e);
    } catch (err) {
      log.warn('codex: rollout event handler threw', err);
    }
  }
}
