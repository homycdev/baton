/**
 * Claude Code tool calls → protocol ToolCall pieces: kind, human title, compact input, file path,
 * todos, diffs and the result (status, output tail, exit code). Shared by the transcript mapper,
 * the managed-session stream mapper and the approval builder.
 */
import {
  LIMITS,
  truncateHead,
  truncateTail,
  type TodoEntry,
  type ToolKind,
  type ToolStatus,
} from '../../protocol.js';
import path from 'node:path';
import { renderStructuredPatch, unifiedDiff, type StructuredHunk } from './diff.js';
import { isSecretPath } from './secrets.js';
import { displayPath, firstLine, isRecord, num, oneLine, str, stripAnsi, text } from './util.js';
import { workflowMeta } from './workflow-meta.js';

const TITLE_MAX = 120;

export function toolKind(name: string): ToolKind {
  switch (name) {
    case 'Bash':
    case 'BashOutput':
    case 'KillShell':
    case 'KillBash':
    case 'PowerShell':
    case 'Monitor':
      return 'shell';
    case 'Edit':
    case 'MultiEdit':
    case 'NotebookEdit':
      return 'edit';
    case 'Write':
      return 'write';
    case 'Read':
    case 'NotebookRead':
      return 'read';
    case 'Grep':
    case 'Glob':
    case 'LS':
    case 'ToolSearch':
      return 'search';
    case 'WebFetch':
    case 'WebSearch':
      return 'web';
    case 'Task':
    case 'Agent':
      return 'task';
    case 'Workflow':
      return 'workflow';
    case 'TodoWrite':
    case 'TodoRead':
    case 'TaskCreate':
    case 'TaskUpdate':
    case 'TaskList':
    case 'TaskGet':
      return 'todo';
    case 'ExitPlanMode':
    case 'EnterPlanMode':
      return 'plan';
    default:
      return name.startsWith('mcp__') ? 'mcp' : 'other';
  }
}

function inputOf(input: unknown): Record<string, unknown> {
  return isRecord(input) ? input : {};
}

/** The file a tool works on, if any. */
export function toolPath(name: string, input: unknown): string | undefined {
  const i = inputOf(input);
  switch (name) {
    case 'Edit':
    case 'MultiEdit':
    case 'Write':
    case 'Read':
      return text(i.file_path);
    case 'NotebookEdit':
    case 'NotebookRead':
      return text(i.notebook_path) ?? text(i.file_path);
    default:
      return undefined;
  }
}

function hostAndPath(url: string): string {
  try {
    const u = new URL(url);
    return (u.host + (u.pathname === '/' ? '' : u.pathname)).slice(0, 100);
  } catch {
    return url.slice(0, 100);
  }
}

/** Human title: "npm test", "Edit src/app.ts", "Read README.md", "github: create_issue". */
export function toolTitle(name: string, input: unknown, cwd?: string): string {
  const i = inputOf(input);
  const p = toolPath(name, input);
  const shown = p ? displayPath(p, cwd) : undefined;
  let title: string | undefined;
  switch (name) {
    case 'Bash':
    case 'PowerShell':
      title = text(i.command) ? firstLine(String(i.command), TITLE_MAX) : text(i.description);
      break;
    case 'BashOutput':
      title = 'Read shell output';
      break;
    case 'KillShell':
    case 'KillBash':
      title = 'Stop background shell';
      break;
    case 'Monitor':
      title = text(i.description) ? `Monitor: ${oneLine(String(i.description), 100)}` : 'Monitor';
      break;
    case 'Edit':
    case 'MultiEdit':
    case 'NotebookEdit':
      title = shown ? `Edit ${shown}` : 'Edit file';
      break;
    case 'Write':
      title = shown ? `Write ${shown}` : 'Write file';
      break;
    case 'Read':
    case 'NotebookRead':
      title = shown ? `Read ${shown}` : 'Read file';
      break;
    case 'Grep': {
      const where = text(i.path) ? ` in ${displayPath(String(i.path), cwd)}` : '';
      title = text(i.pattern) ? `Search "${oneLine(String(i.pattern), 60)}"${where}` : 'Search';
      break;
    }
    case 'Glob':
      title = text(i.pattern) ? `Find ${oneLine(String(i.pattern), 80)}` : 'Find files';
      break;
    case 'LS':
      title = text(i.path) ? `List ${displayPath(String(i.path), cwd)}` : 'List files';
      break;
    case 'ToolSearch':
      title = text(i.query) ? `Find tools: ${oneLine(String(i.query), 80)}` : 'Find tools';
      break;
    case 'WebFetch':
      title = text(i.url) ? `Fetch ${hostAndPath(String(i.url))}` : 'Fetch web page';
      break;
    case 'WebSearch':
      title = text(i.query) ? `Search web: ${oneLine(String(i.query), 80)}` : 'Search the web';
      break;
    case 'Task':
    case 'Agent': {
      const d = text(i.description) ?? text(i.subagent_type);
      title = d ? `Agent: ${oneLine(d, 100)}` : 'Run agent';
      break;
    }
    case 'Workflow': {
      const n = workflowName(input);
      title = n ? `Workflow: ${oneLine(n, 100)}` : 'Run workflow';
      break;
    }
    case 'TodoWrite': {
      const todos = todosFrom(input);
      title = todos ? `Update todos (${todos.filter((t) => t.status === 'completed').length}/${todos.length} done)` : 'Update todos';
      break;
    }
    case 'TaskCreate':
      title = text(i.subject) ? `Add task: ${oneLine(String(i.subject), 100)}` : 'Add task';
      break;
    case 'TaskUpdate': {
      const st = text(i.status);
      const what = text(i.subject) ?? (text(i.taskId) ? `#${String(i.taskId)}` : 'task');
      title = st === 'completed' ? `Complete ${what}` : st === 'in_progress' ? `Start ${what}` : st === 'deleted' ? `Remove ${what}` : `Update ${what}`;
      break;
    }
    case 'TaskList':
      title = 'List tasks';
      break;
    case 'TaskGet':
      title = text(i.taskId) ? `Get task #${String(i.taskId)}` : 'Get task';
      break;
    case 'ExitPlanMode':
      title = 'Present plan';
      break;
    case 'EnterPlanMode':
      title = 'Enter plan mode';
      break;
    case 'AskUserQuestion': {
      const qs = Array.isArray(i.questions) ? i.questions : [];
      const q = isRecord(qs[0]) ? text(qs[0].question) : undefined;
      title = q ? `Ask: ${oneLine(q, 100)}` : 'Ask a question';
      break;
    }
    case 'Skill': {
      const skill = text(i.skill) ?? text(i.command);
      title = skill ? `Skill: ${oneLine(skill, 80)}` : 'Use skill';
      break;
    }
    default:
      if (name.startsWith('mcp__')) {
        const [, server = 'mcp', ...rest] = name.split('__');
        title = `${server}: ${rest.join('__') || 'tool'}`;
      }
  }
  return oneLine(title ?? primaryArg(name, i), TITLE_MAX);
}

function primaryArg(name: string, i: Record<string, unknown>): string {
  for (const k of ['description', 'command', 'query', 'url', 'path', 'pattern', 'prompt', 'name']) {
    const v = text(i[k]);
    if (v) return `${name}: ${oneLine(v, 80)}`;
  }
  return name;
}

/** Compact input for the transcript card (≤ 4 KB): the command, the path, or pretty JSON. */
export function toolInputText(name: string, input: unknown): string | undefined {
  const i = inputOf(input);
  let out: string | undefined;
  switch (name) {
    case 'Bash':
    case 'PowerShell':
      out = text(i.command);
      break;
    case 'Edit':
    case 'MultiEdit':
    case 'Write':
    case 'NotebookEdit':
      out = toolPath(name, input);
      break;
    case 'Read': {
      const p = text(i.file_path);
      const range = num(i.offset) !== undefined || num(i.limit) !== undefined ? ` (lines ${num(i.offset) ?? 1}+${num(i.limit) ?? ''})` : '';
      out = p ? p + range : undefined;
      break;
    }
    case 'TodoWrite':
      out = undefined; // shown as todos
      break;
    case 'Workflow': {
      // The script itself reads better than its JSON-escaped form; other fields as JSON.
      const { script, ...rest } = i;
      out = text(script) ?? (Object.keys(rest).length ? prettyJson(rest) : undefined);
      break;
    }
    default:
      out = Object.keys(i).length ? prettyJson(i) : undefined;
  }
  return truncateHead(out, LIMITS.toolInputMax);
}

/** A Workflow call's name: the script's `meta.name`, else the predefined workflow it names. */
export function workflowName(input: unknown): string | undefined {
  const i = inputOf(input);
  return workflowMeta(i.script)?.name ?? text(i.name);
}

export function prettyJson(v: unknown, max = LIMITS.approvalDetailMax): string {
  let s: string;
  try {
    s = JSON.stringify(v, null, 2) ?? '';
  } catch {
    s = String(v);
  }
  return truncateHead(s, max) ?? '';
}

export function todosFrom(input: unknown): TodoEntry[] | undefined {
  const i = inputOf(input);
  if (!Array.isArray(i.todos)) return undefined;
  const out: TodoEntry[] = [];
  for (const t of i.todos.slice(0, 200)) {
    if (!isRecord(t)) continue;
    const content = text(t.content) ?? text(t.activeForm);
    if (!content) continue;
    const status = t.status === 'completed' || t.status === 'in_progress' ? t.status : 'pending';
    out.push({ text: oneLine(content, 300), status });
  }
  return out;
}

/** Diff an Edit / MultiEdit call from its input (before it runs), cut to `max` characters. */
export function inputDiff(name: string, input: unknown, cwd?: string, max: number = LIMITS.diffMax): string | undefined {
  const i = inputOf(input);
  const p = toolPath(name, input);
  const shown = p ? displayPath(p, cwd) : undefined;
  let diff = '';
  if (name === 'Edit' && typeof i.old_string === 'string' && typeof i.new_string === 'string') {
    diff = unifiedDiff(i.old_string, i.new_string, { path: shown, newFile: i.old_string === '' });
  } else if (name === 'MultiEdit' && Array.isArray(i.edits)) {
    const parts: string[] = [];
    for (const e of i.edits.slice(0, 100)) {
      if (!isRecord(e) || typeof e.old_string !== 'string' || typeof e.new_string !== 'string') continue;
      const d = unifiedDiff(e.old_string, e.new_string, { path: shown, noHeader: parts.length > 0 });
      if (d) parts.push(d);
    }
    diff = parts.join('');
  } else if (name === 'Write' && typeof i.content === 'string') {
    diff = unifiedDiff('', i.content, { path: shown, newFile: true });
  }
  return diff ? truncateHead(diff, max) : undefined;
}

function structuredHunks(v: unknown): StructuredHunk[] | undefined {
  if (!Array.isArray(v) || v.length === 0) return undefined;
  const out: StructuredHunk[] = [];
  for (const h of v) {
    if (!isRecord(h) || !Array.isArray(h.lines)) return undefined;
    const oldStart = num(h.oldStart);
    const oldLines = num(h.oldLines);
    const newStart = num(h.newStart);
    const newLines = num(h.newLines);
    if (oldStart === undefined || oldLines === undefined || newStart === undefined || newLines === undefined) return undefined;
    out.push({ oldStart, oldLines, newStart, newLines, lines: h.lines.filter((l): l is string => typeof l === 'string') });
  }
  return out;
}

/**
 * Diff after an Edit / MultiEdit / Write ran, preferring the real line numbers of the result. For
 * secret-looking files only the call's own input is diffed: the stored original and the patch's
 * context lines are the file's previous content.
 */
export function resultDiff(name: string, input: unknown, structured: unknown, cwd?: string): string | undefined {
  if (name !== 'Edit' && name !== 'MultiEdit' && name !== 'Write') return undefined;
  const p = toolPath(name, input);
  const shown = p ? displayPath(p, cwd) : undefined;
  if (p && isSecretPath(path.resolve(cwd ?? '/', p))) return inputDiff(name, input, cwd);
  if (isRecord(structured)) {
    const isNew = structured.type === 'create' || structured.originalFile === null;
    if (name === 'Write' && typeof structured.originalFile === 'string' && typeof structured.content === 'string') {
      const d = unifiedDiff(structured.originalFile, structured.content, { path: shown });
      if (d) return truncateHead(d, LIMITS.diffMax);
    }
    const hunks = structuredHunks(structured.structuredPatch);
    if (hunks) return truncateHead(renderStructuredPatch(hunks, shown, name === 'Write' && isNew), LIMITS.diffMax);
  }
  return inputDiff(name, input, cwd);
}

/** Text of a tool_result `content` (string or content blocks). */
export function resultText(content: unknown): string {
  if (typeof content === 'string') return content;
  if (!Array.isArray(content)) return '';
  const parts: string[] = [];
  for (const b of content) {
    if (!isRecord(b)) continue;
    if (b.type === 'text' && typeof b.text === 'string') parts.push(b.text);
    else if (b.type === 'image') parts.push('[image]');
    else if (b.type === 'document') parts.push('[document]');
  }
  return parts.join('\n');
}

const DENIED_RE =
  /doesn't want to (proceed|take this action)|tool use was rejected|permission to use .{1,80} (has been|was) denied|haven't granted it yet|denied (from|by|in) baton|user (denied|rejected|declined)|blocked by (a )?(hook|policy)|request was denied/i;

export interface ToolResultInfo {
  status: ToolStatus;
  output?: string;
  exitCode?: number;
  diff?: string;
  todos?: TodoEntry[];
  durationMs?: number;
}

/**
 * Interpret a tool_result block (+ the structured `toolUseResult` Claude Code stores alongside it)
 * for the tool call `name(input)`.
 */
export function toolResultInfo(
  name: string,
  input: unknown,
  block: { content?: unknown; is_error?: unknown },
  structured: unknown,
  cwd?: string,
): ToolResultInfo {
  const isError = block.is_error === true;
  let output = stripAnsi(resultText(block.content)).replace(/<\/?tool_use_error>/g, '');
  let exitCode: number | undefined;
  if (name === 'Bash' || name === 'PowerShell') {
    if (isRecord(structured) && (typeof structured.stdout === 'string' || typeof structured.stderr === 'string')) {
      const so = stripAnsi(str(structured.stdout) ?? '');
      const se = stripAnsi(str(structured.stderr) ?? '');
      const joined = [so, se].filter((x) => x.length > 0).join('\n');
      if (joined || !output) output = joined;
    }
    const m = /^Exit code (\d+)/m.exec(resultText(block.content));
    if (m) exitCode = Number(m[1]);
    else if (!isError && !(isRecord(structured) && structured.interrupted === true)) exitCode = 0;
  }
  let status: ToolStatus = 'ok';
  if (isError) status = DENIED_RE.test(output) ? 'denied' : 'error';
  const info: ToolResultInfo = { status, output: truncateTail(output.trimEnd(), LIMITS.toolOutputMax) || undefined };
  if (exitCode !== undefined) info.exitCode = exitCode;
  if (status === 'ok') {
    const d = resultDiff(name, input, structured, cwd);
    if (d) info.diff = d;
  }
  if (name === 'TodoWrite') {
    const fromResult = isRecord(structured) ? todosFrom({ todos: structured.newTodos }) : undefined;
    info.todos = fromResult ?? todosFrom(input);
  }
  if (isRecord(structured)) {
    const d = num(structured.durationMs) ?? (num(structured.durationSeconds) !== undefined ? Math.round(num(structured.durationSeconds)! * 1000) : undefined);
    if (d !== undefined) info.durationMs = d;
  }
  return info;
}
