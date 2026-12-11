/**
 * Cheap per-session facts derived from transcript lines without keeping items: title candidates,
 * cwd, branch, model, the last activity and a transcript-derived turn state (the last-resort status
 * source for CLIs whose registry does not report status, research C.5).
 */
import { ProgressTracker } from './progress.js';
import { isEffort } from './sdk.js';
import { resultText, toolTitle } from './tools.js';
import { classifyUserText } from './user-text.js';
import { isRecord, oneLine, parseTime, str, text } from './util.js';

export interface TranscriptMeta {
  sessionId?: string;
  cwd?: string;
  gitBranch?: string;
  model?: string;
  version?: string;
  entrypoint?: string;
  permissionMode?: string;
  customTitle?: string;
  summary?: string;
  agentName?: string;
  firstPrompt?: string;
  createdAt?: number;
  updatedAt?: number;
  lastActivity?: string;
  lastActivityAt?: number;
  /** Excerpt of the latest assistant text (for turn-complete notices). */
  lastAssistantText?: string;
  turnState?: 'running' | 'idle' | 'error';
  turnStateAt?: number;
  turnStartedAt?: number;
  /** Reasoning effort of the latest assistant message (`effort` on assistant lines), and when. */
  effort?: string;
  effortAt?: number;
  /** Ultracode on/off from Claude Code's `ultra_effort_enter` / `ultra_effort_exit` reminders, and when. */
  ultracode?: boolean;
  ultracodeAt?: number;
}

/** A tool_result seen in a line, with the call it answers (for superseding held hook prompts). */
export interface ToolResultSeen {
  toolUseId: string;
  name: string;
  input: unknown;
  ts?: number;
}

const END_REASONS = new Set(['end_turn', 'stop_sequence', 'max_tokens', 'refusal', 'pause_turn']);
const MAX_RECENT_TOOLS = 128;

export class MetaTracker {
  meta: TranscriptMeta = {};
  readonly progress = new ProgressTracker();
  private readonly recentTools = new Map<string, { name: string; input: unknown }>();

  /** Apply one parsed line. Returns the tool results it contains. */
  apply(rec: Record<string, unknown>): ToolResultSeen[] {
    const m = this.meta;
    const ts = parseTime(rec.timestamp);
    if (ts !== undefined) {
      if (m.createdAt === undefined || ts < m.createdAt) m.createdAt = ts;
      if (m.updatedAt === undefined || ts > m.updatedAt) m.updatedAt = ts;
    }
    switch (rec.type) {
      case 'custom-title':
        m.customTitle = text(rec.customTitle) ?? m.customTitle;
        return [];
      case 'summary':
        m.summary = text(rec.summary) ?? m.summary;
        return [];
      case 'agent-name':
        m.agentName = text(rec.agentName) ?? m.agentName;
        return [];
      case 'relocated':
        m.cwd = text(rec.relocatedCwd) ?? m.cwd;
        return [];
      case 'user':
      case 'assistant':
      case 'system':
      case 'attachment':
        break;
      default:
        return [];
    }
    m.sessionId = text(rec.sessionId) ?? m.sessionId;
    m.cwd = text(rec.cwd) ?? m.cwd;
    if (typeof rec.gitBranch === 'string') m.gitBranch = rec.gitBranch.trim() || undefined;
    m.version = text(rec.version) ?? m.version;
    m.entrypoint = text(rec.entrypoint) ?? m.entrypoint;
    if (rec.isSidechain === true) return [];
    if (rec.type === 'user') return this.user(rec, ts);
    if (rec.type === 'assistant') this.assistant(rec, ts);
    if (rec.type === 'attachment') this.attachment(rec, ts);
    return [];
  }

  private attachment(rec: Record<string, unknown>, ts: number | undefined): void {
    const a = isRecord(rec.attachment) ? rec.attachment : undefined;
    if (!a) return;
    const m = this.meta;
    if (a.type === 'ultra_effort_enter' || a.type === 'ultra_effort_exit') {
      m.ultracode = a.type === 'ultra_effort_enter';
      m.ultracodeAt = ts ?? m.ultracodeAt;
    }
  }

  private setTurn(state: 'running' | 'idle' | 'error', ts: number | undefined): void {
    const m = this.meta;
    if (state === 'running' && m.turnState !== 'running') m.turnStartedAt = ts ?? m.turnStartedAt;
    if (state !== 'running') m.turnStartedAt = undefined;
    m.turnState = state;
    m.turnStateAt = ts ?? m.turnStateAt;
  }

  private user(rec: Record<string, unknown>, ts: number | undefined): ToolResultSeen[] {
    const m = this.meta;
    m.permissionMode = text(rec.permissionMode) ?? m.permissionMode;
    if (isRecord(rec.origin) && rec.origin.kind === 'peer' && rec.isCompactSummary !== true) {
      // A cross-session note (a Baton nudge) that starts a turn.
      const body = text(rec.origin.body);
      if (body && rec.origin.name === 'Baton' && m.firstPrompt === undefined) m.firstPrompt = oneLine(body, 200);
      this.setTurn('running', ts);
      return [];
    }
    if (rec.isMeta === true || rec.isCompactSummary === true) return [];
    const msg = isRecord(rec.message) ? rec.message : undefined;
    if (!msg) return [];
    const results: ToolResultSeen[] = [];
    const parts: string[] = [];
    if (typeof msg.content === 'string') parts.push(msg.content);
    else if (Array.isArray(msg.content)) {
      const resultCount = msg.content.filter((b) => isRecord(b) && b.type === 'tool_result').length;
      for (const b of msg.content) {
        if (!isRecord(b)) continue;
        if (b.type === 'tool_result') {
          const id = text(b.tool_use_id);
          const call = id ? this.recentTools.get(id) : undefined;
          if (id && call) {
            results.push({ toolUseId: id, name: call.name, input: call.input, ts });
            const structured = resultCount === 1 ? rec.toolUseResult : undefined;
            this.progress.onToolResult(call.name, id, structured, resultText(b.content), b.is_error === true);
          }
          this.setTurn('running', ts);
        } else if (b.type === 'text' && typeof b.text === 'string') parts.push(b.text);
      }
    }
    if (parts.length) {
      const cls = classifyUserText(parts.join('\n'));
      if (cls?.prompt) {
        if (cls.titleWorthy && m.firstPrompt === undefined) m.firstPrompt = oneLine(cls.text, 200);
        this.setTurn('running', ts);
      } else if (cls?.endsTurn) {
        this.setTurn('idle', ts);
      }
    }
    return results;
  }

  private assistant(rec: Record<string, unknown>, ts: number | undefined): void {
    const m = this.meta;
    const msg = isRecord(rec.message) ? rec.message : undefined;
    if (!msg) return;
    if (isEffort(rec.effort)) {
      m.effort = rec.effort;
      m.effortAt = ts ?? m.effortAt;
    }
    const model = text(msg.model);
    if (model && model !== '<synthetic>') m.model = model;
    const blocks: unknown[] = Array.isArray(msg.content) ? msg.content : [];
    let usedTool = false;
    for (const b of blocks) {
      if (!isRecord(b)) continue;
      if (b.type === 'text' && text(b.text)) {
        m.lastAssistantText = oneLine(String(b.text), 300);
        m.lastActivity = oneLine(String(b.text), 200);
        m.lastActivityAt = ts ?? m.lastActivityAt;
      } else if (b.type === 'tool_use') {
        usedTool = true;
        const id = text(b.id);
        const name = text(b.name) ?? 'tool';
        this.progress.onToolUse(name, id, b.input);
        if (id) {
          this.recentTools.set(id, { name, input: b.input });
          if (this.recentTools.size > MAX_RECENT_TOOLS) {
            const first = this.recentTools.keys().next().value;
            if (first !== undefined) this.recentTools.delete(first);
          }
        }
        m.lastActivity = toolTitle(name, b.input, m.cwd);
        m.lastActivityAt = ts ?? m.lastActivityAt;
      }
    }
    if (rec.isApiErrorMessage === true) {
      this.setTurn('error', ts);
      return;
    }
    const stop = str(msg.stop_reason);
    if (!usedTool && stop && END_REASONS.has(stop)) this.setTurn('idle', ts);
    else this.setTurn('running', ts);
  }
}
