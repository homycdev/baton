/**
 * Codex `ThreadItem` (app-server v2, §4.3) → Baton `TranscriptItem`.
 *
 * Input is untrusted: one CODEX_HOME holds threads written by many Codex versions, so every field
 * is checked and unknown item types become a generic system item instead of an error.
 */
import path from 'node:path';
import {
  LIMITS,
  truncateHead,
  truncateTail,
  type ItemKind,
  type TodoEntry,
  type ToolCall,
  type ToolKind,
  type ToolStatus,
  type TranscriptItem,
} from '../../protocol.js';
import { Roster } from './orchestration.js';
import { arr, basenameOr, displayPath, isRecord, num, oneLine, str, strArr, text, transcriptId } from './util.js';

export { transcriptId };

export interface ItemContext {
  /** Codex turn id (used to namespace item ids and as TranscriptItem.turnId). */
  turnId?: string;
  ts: number;
  /** Item still in progress (`item/started`, deltas pending). */
  streaming?: boolean;
  /** Thread cwd, for relative display paths. */
  cwd?: string;
  /** The turn's sub-agents (multi-agent runs): spawn items become cards with the agent's live state. */
  roster?: Roster;
}

const TITLE_MAX = 120;

export function mapToolStatus(status: unknown, exitCode?: number | null): ToolStatus {
  switch (status) {
    case 'inProgress':
    case 'in_progress':
    case 'running':
    case 'pending':
      return 'running';
    case 'completed':
    case 'success':
    case 'succeeded':
      return exitCode != null && exitCode !== 0 ? 'error' : 'ok';
    case 'failed':
    case 'error':
      return 'error';
    case 'declined':
    case 'rejected':
    case 'denied':
      return 'denied';
    default:
      return 'running';
  }
}

/** Text of a `userMessage.content` array (images and attachments as short markers). */
export function userInputText(content: unknown): string {
  const parts: string[] = [];
  for (const c of arr(content)) {
    if (!isRecord(c)) continue;
    switch (c.type) {
      case 'text':
        if (typeof c.text === 'string') parts.push(c.text);
        break;
      case 'image':
        parts.push('[image]');
        break;
      case 'localImage':
      case 'local_image':
        parts.push(`[image: ${basenameOr(str(c.path), 'attachment')}]`);
        break;
      case 'audio':
      case 'localAudio':
        parts.push('[audio]');
        break;
      case 'skill':
        parts.push(`[skill: ${str(c.name) ?? 'skill'}]`);
        break;
      case 'mention':
        parts.push(`@${str(c.name) ?? basenameOr(str(c.path), 'file')}`);
        break;
      default:
        break;
    }
  }
  return parts.join('\n');
}

function prettyJson(v: unknown): string | undefined {
  if (v === undefined || v === null) return undefined;
  if (typeof v === 'string') return v;
  try {
    return JSON.stringify(v, null, 2);
  } catch {
    return undefined;
  }
}

/** Text parts of an MCP `CallToolResult.content` array. */
function mcpContentText(content: unknown): string | undefined {
  const parts: string[] = [];
  for (const c of arr(content)) {
    if (typeof c === 'string') parts.push(c);
    else if (isRecord(c) && c.type === 'text' && typeof c.text === 'string') parts.push(c.text);
    else if (isRecord(c) && typeof c.type === 'string') parts.push(`[${c.type}]`);
  }
  return parts.length ? parts.join('\n') : undefined;
}

function looksLikeUnifiedDiff(s: string): boolean {
  return /^(diff --git |--- |\+\+\+ |@@ )/m.test(s);
}

function contentAsDiff(content: string, sign: '+' | '-'): string {
  const lines = content.endsWith('\n') ? content.slice(0, -1).split('\n') : content.split('\n');
  const n = content.length === 0 ? 0 : lines.length;
  const header = sign === '+' ? `@@ -0,0 +1,${n} @@` : `@@ -1,${n} +0,0 @@`;
  return [header, ...(n ? lines.map((l) => sign + l) : [])].join('\n');
}

/** Diff header path: `a/<relative>` inside the project, the absolute path elsewhere. */
function headerPath(p: string, side: 'a' | 'b', cwd?: string): string {
  if (path.isAbsolute(p)) {
    if (cwd) {
      const root = path.resolve(cwd);
      const abs = path.resolve(p);
      if (abs.startsWith(root + path.sep)) return `${side}/${abs.slice(root.length + 1)}`;
    }
    return p;
  }
  return `${side}/${p}`;
}

/** One file change as a unified diff with `---`/`+++` headers. */
export function changeDiff(change: unknown, cwd?: string): string {
  if (!isRecord(change)) return '';
  const p = str(change.path) ?? 'file';
  const kind = isRecord(change.kind) ? str(change.kind.type) : str(change.kind);
  const raw = str(change.diff) ?? '';
  if (kind === 'add') {
    const body = looksLikeUnifiedDiff(raw) ? raw : contentAsDiff(raw, '+');
    return /^--- /m.test(body) ? body : `--- /dev/null\n+++ ${headerPath(p, 'b', cwd)}\n${body}`;
  }
  if (kind === 'delete') {
    const body = looksLikeUnifiedDiff(raw) ? raw : contentAsDiff(raw, '-');
    return /^--- /m.test(body) ? body : `--- ${headerPath(p, 'a', cwd)}\n+++ /dev/null\n${body}`;
  }
  const movePath = isRecord(change.kind) ? str(change.kind.move_path) : undefined;
  if (/^(diff --git |--- )/m.test(raw)) return raw;
  return `--- ${headerPath(p, 'a', cwd)}\n+++ ${headerPath(movePath ?? p, 'b', cwd)}\n${raw}`;
}

/**
 * All changes as one unified diff, uncut: approvals hand it to the hub, which keeps its head and
 * tail and raises the risk when it has to shorten it; transcript items cap it in {@link tool}.
 */
export function changesDiff(changes: unknown, cwd?: string): string | undefined {
  const parts = arr(changes)
    .map((c) => changeDiff(c, cwd))
    .filter((d) => d.length > 0);
  if (!parts.length) return undefined;
  return parts.join('\n');
}

function changeVerb(kind: unknown): string {
  const k = isRecord(kind) ? kind.type : kind;
  if (k === 'add') return 'Create';
  if (k === 'delete') return 'Delete';
  return 'Edit';
}

function webTitle(item: Record<string, unknown>): string {
  const action = isRecord(item.action) ? item.action : undefined;
  const query = text(item.query);
  switch (action?.type) {
    case 'openPage':
    case 'open_page':
      return `Open ${text(action.url) ?? 'page'}`;
    case 'findInPage':
    case 'find_in_page':
      return `Find "${text(action.pattern) ?? ''}" in ${text(action.url) ?? 'page'}`;
    case 'search': {
      const q = text(action.query) ?? strArr(action.queries)[0] ?? query;
      return q ? `Search the web: ${q}` : 'Search the web';
    }
    default:
      return query ? `Search the web: ${query}` : 'Web search';
  }
}

function collabTitle(item: Record<string, unknown>): string {
  const verbs: Record<string, string> = {
    spawnAgent: 'Start sub-agent',
    sendInput: 'Message sub-agent',
    resumeAgent: 'Resume sub-agent',
    wait: 'Wait for sub-agents',
    closeAgent: 'Close sub-agent',
  };
  const verb = verbs[String(item.tool)] ?? 'Sub-agent';
  const prompt = text(item.prompt);
  return prompt ? `${verb}: ${oneLine(prompt, 80)}` : verb;
}

function tool(
  name: string,
  kind: ToolKind,
  title: string,
  status: ToolStatus,
  extra: Partial<ToolCall> = {},
): ToolCall {
  const t: ToolCall = { name, kind, title: oneLine(title || name, TITLE_MAX), status };
  if (extra.input !== undefined) t.input = truncateHead(extra.input, LIMITS.toolInputMax);
  if (extra.output !== undefined) t.output = truncateTail(extra.output, LIMITS.toolOutputMax);
  if (extra.exitCode !== undefined) t.exitCode = extra.exitCode;
  if (extra.diff !== undefined) t.diff = truncateHead(extra.diff, LIMITS.diffMax);
  if (extra.path !== undefined) t.path = extra.path;
  if (extra.todos !== undefined) t.todos = extra.todos;
  if (extra.durationMs !== undefined) t.durationMs = extra.durationMs;
  if (extra.orchestration !== undefined) t.orchestration = extra.orchestration;
  return t;
}

function commandTool(item: Record<string, unknown>, ctx: ItemContext): ToolCall {
  const command = str(item.command) ?? '';
  const exitCode = num(item.exitCode) ?? undefined;
  const status = mapToolStatus(item.status, exitCode);
  const actions = arr(item.commandActions).filter(isRecord);
  let kind: ToolKind = 'shell';
  let title = command;
  let filePath: string | undefined;
  if (actions.length > 0 && actions.every((a) => a.type === 'read')) {
    kind = 'read';
    const names = actions.map((a) => str(a.name) ?? basenameOr(str(a.path), 'file'));
    title = names.length === 1 ? `Read ${names[0]}` : `Read ${names.length} files`;
    if (actions.length === 1) filePath = str(actions[0].path);
  } else if (actions.length > 0 && actions.every((a) => a.type === 'search' || a.type === 'listFiles')) {
    kind = 'search';
    const a = actions[0];
    if (actions.length === 1 && a.type === 'search') {
      const q = text(a.query);
      const where = text(a.path);
      title = q ? `Search ${q}${where ? ` in ${displayPath(where, ctx.cwd)}` : ''}` : command;
    } else if (actions.length === 1 && a.type === 'listFiles') {
      const where = text(a.path);
      title = `List ${where ? displayPath(where, ctx.cwd) : 'files'}`;
    }
  }
  return tool('commandExecution', kind, title || 'Run command', status, {
    input: command || undefined,
    output: str(item.aggregatedOutput) ?? undefined,
    exitCode,
    durationMs: num(item.durationMs) ?? undefined,
    path: filePath,
  });
}

function fileChangeTool(item: Record<string, unknown>, ctx: ItemContext): ToolCall {
  const changes = arr(item.changes).filter(isRecord);
  const paths = changes.map((c) => str(c.path)).filter((p): p is string => !!p);
  const allAdds = changes.length > 0 && changes.every((c) => (isRecord(c.kind) ? c.kind.type : c.kind) === 'add');
  let title: string;
  if (changes.length === 1 && paths[0]) title = `${changeVerb(changes[0].kind)} ${displayPath(paths[0], ctx.cwd)}`;
  else if (changes.length > 1) title = `Edit ${changes.length} files`;
  else title = 'Edit files';
  return tool('fileChange', allAdds ? 'write' : 'edit', title, mapToolStatus(item.status), {
    diff: changesDiff(changes, ctx.cwd),
    path: paths[0],
  });
}

function mcpTool(item: Record<string, unknown>): ToolCall {
  const server = str(item.server) ?? 'mcp';
  const toolName = str(item.tool) ?? 'tool';
  const app = isRecord(item.appContext) ? item.appContext : undefined;
  const title = app && text(app.appName) ? `${app.appName}: ${text(app.actionName) ?? toolName}` : `${server}: ${toolName}`;
  const error = isRecord(item.error) ? str(item.error.message) : undefined;
  const result = isRecord(item.result) ? item.result : undefined;
  let status = mapToolStatus(item.status);
  if (error && status !== 'running') status = 'error';
  const output = error ?? (result ? (mcpContentText(result.content) ?? prettyJson(result.structuredContent)) : undefined);
  return tool(`mcp__${server}__${toolName}`, 'mcp', title, status, {
    input: prettyJson(item.arguments),
    output,
    durationMs: num(item.durationMs) ?? undefined,
  });
}

function dynamicTool(item: Record<string, unknown>): ToolCall {
  const ns = text(item.namespace);
  const toolName = str(item.tool) ?? 'tool';
  const name = ns ? `${ns}.${toolName}` : toolName;
  const out = arr(item.contentItems)
    .filter(isRecord)
    .map((c) => (c.type === 'inputText' ? str(c.text) : `[${String(c.type)}]`))
    .filter((s): s is string => !!s)
    .join('\n');
  let status = mapToolStatus(item.status);
  if (item.success === false && status === 'ok') status = 'error';
  return tool(name, 'other', name, status, {
    input: prettyJson(item.arguments),
    output: out || undefined,
    durationMs: num(item.durationMs) ?? undefined,
  });
}

/**
 * Map one ThreadItem. Returns undefined for items that carry nothing to show (an empty reasoning
 * item that is not streaming).
 */
export function mapThreadItem(raw: unknown, ctx: ItemContext): TranscriptItem | undefined {
  if (!isRecord(raw)) return undefined;
  const itemId = str(raw.id) ?? `item-${ctx.ts}`;
  const id = transcriptId(ctx.turnId, itemId);
  const base = (kind: ItemKind): TranscriptItem => {
    const t: TranscriptItem = { id, kind, ts: ctx.ts };
    if (ctx.turnId) t.turnId = ctx.turnId;
    if (ctx.streaming) t.streaming = true;
    return t;
  };
  const withText = (t: TranscriptItem, s: string | undefined): TranscriptItem => {
    if (s !== undefined) t.text = truncateHead(s, LIMITS.textMax);
    return t;
  };
  switch (raw.type) {
    case 'userMessage':
      return withText(base('user'), userInputText(raw.content));
    case 'hookPrompt': {
      const frags = arr(raw.fragments)
        .filter(isRecord)
        .map((f) => str(f.text) ?? '')
        .filter(Boolean)
        .join('\n');
      return withText(base('system'), frags ? `Hook: ${frags}` : 'Hook prompt');
    }
    case 'agentMessage':
      return withText(base('assistant'), str(raw.text) ?? '');
    case 'plan': {
      const t = base('tool');
      t.tool = tool('plan', 'plan', 'Plan', ctx.streaming ? 'running' : 'ok');
      return withText(t, str(raw.text) ?? '');
    }
    case 'reasoning': {
      const summary = strArr(raw.summary).filter((s) => s.trim()).join('\n\n');
      if (!summary && !ctx.streaming) return undefined;
      return withText(base('reasoning'), summary);
    }
    case 'commandExecution': {
      const t = base('tool');
      t.tool = commandTool(raw, ctx);
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'fileChange': {
      const t = base('tool');
      t.tool = fileChangeTool(raw, ctx);
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'mcpToolCall': {
      const t = base('tool');
      t.tool = mcpTool(raw);
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'dynamicToolCall': {
      const t = base('tool');
      t.tool = dynamicTool(raw);
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'collabAgentToolCall': {
      const t = base('tool');
      const states = isRecord(raw.agentsStates) ? Object.values(raw.agentsStates).filter(isRecord) : [];
      const output = states
        .map((s) => [str(s.status), text(s.message) ? oneLine(String(s.message), 200) : undefined].filter(Boolean).join(': '))
        .filter(Boolean)
        .join('\n');
      let status = mapToolStatus(raw.status);
      let orchestration: ToolCall['orchestration'];
      if (raw.tool === 'spawnAgent') {
        // The spawned agent's own run: the call returns at once, the card follows the agent.
        const roster = ctx.roster?.agents.size ? ctx.roster : Roster.fromItems(ctx.turnId, [raw], () => ctx.ts);
        const spawn = roster.spawnOrchestration(raw);
        if (spawn) {
          orchestration = spawn.orchestration;
          status = spawn.status;
        }
      }
      t.tool = tool(`collab.${String(raw.tool ?? 'agent')}`, 'task', collabTitle(raw), status, {
        input: text(raw.prompt),
        output: output || undefined,
        orchestration,
      });
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'subAgentActivity': {
      const t = base('tool');
      const kinds: Record<string, string> = { started: 'Sub-agent started', interacted: 'Sub-agent replied', interrupted: 'Sub-agent interrupted' };
      const label = kinds[String(raw.kind)] ?? 'Sub-agent activity';
      const who = text(raw.agentPath);
      t.tool = tool('subAgentActivity', 'task', who ? `${label}: ${who}` : label, 'ok');
      delete t.streaming;
      return t;
    }
    case 'webSearch': {
      const t = base('tool');
      t.tool = tool('webSearch', 'web', webTitle(raw), ctx.streaming ? 'running' : 'ok', {
        input: text(raw.query),
      });
      return t;
    }
    case 'imageView': {
      const t = base('tool');
      const p = str(raw.path);
      t.tool = tool('imageView', 'other', `View image ${basenameOr(p, '')}`.trim(), 'ok', { path: p });
      delete t.streaming;
      return t;
    }
    case 'imageGeneration': {
      const t = base('tool');
      const saved = str(raw.savedPath);
      t.tool = tool('imageGeneration', 'other', 'Generate image', mapToolStatus(raw.status), {
        input: text(raw.revisedPrompt),
        path: saved,
      });
      if (t.tool.status !== 'running') delete t.streaming;
      return t;
    }
    case 'sleep': {
      const ms = num(raw.durationMs) ?? 0;
      const t = withText(base('system'), `Waited ${ms >= 1000 ? `${Math.round(ms / 1000)} s` : `${ms} ms`}`);
      delete t.streaming;
      return t;
    }
    case 'enteredReviewMode': {
      const t = withText(base('system'), `Review started${text(raw.review) ? `: ${oneLine(String(raw.review), 200)}` : ''}`);
      delete t.streaming;
      return t;
    }
    case 'exitedReviewMode': {
      const review = text(raw.review);
      const t = review ? withText(base('assistant'), review) : withText(base('system'), 'Review finished');
      delete t.streaming;
      return t;
    }
    case 'contextCompaction': {
      const t = withText(base('system'), 'Context compacted');
      delete t.streaming;
      return t;
    }
    default: {
      const t = withText(base('system'), `Unsupported Codex item${typeof raw.type === 'string' ? ` (${raw.type})` : ''}`);
      delete t.streaming;
      return t;
    }
  }
}

/** A one-line description of an item for `Session.lastActivity` (assistant text or tool title). */
export function activityOf(item: TranscriptItem): string | undefined {
  if (item.kind === 'assistant' && item.text) return oneLine(item.text, LIMITS.lastActivityMax);
  if (item.kind === 'tool' && item.tool) return oneLine(item.tool.title, LIMITS.lastActivityMax);
  return undefined;
}

/** Plan steps (turn/plan/updated or the update_plan tool) → todos + progress. */
export function planTodos(steps: unknown): TodoEntry[] {
  const out: TodoEntry[] = [];
  for (const s of arr(steps)) {
    if (!isRecord(s)) continue;
    const label = text(s.step) ?? text(s.text);
    if (!label) continue;
    const st = String(s.status);
    const status = st === 'completed' ? 'completed' : st === 'inProgress' || st === 'in_progress' ? 'in_progress' : 'pending';
    out.push({ text: oneLine(label, 300), status });
  }
  return out;
}

export function progressOf(todos: TodoEntry[]): { done: number; total: number; current?: string } | undefined {
  if (!todos.length) return undefined;
  const done = todos.filter((t) => t.status === 'completed').length;
  const current = todos.find((t) => t.status === 'in_progress')?.text;
  return current ? { done, total: todos.length, current: oneLine(current, LIMITS.lastActivityMax) } : { done, total: todos.length };
}

/** Display name of a file for titles. */
export function fileLabel(p: string | undefined, cwd?: string): string {
  if (!p) return 'file';
  return displayPath(p, cwd) || path.basename(p);
}
