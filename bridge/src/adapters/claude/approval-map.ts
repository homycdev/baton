/**
 * Claude permission requests ⇄ Baton approvals (PROTOCOL §5.2, research A.8–A.10, B.6, E.4).
 * Used by managed sessions (SDK `canUseTool`) and by the PermissionRequest hook.
 */
import { promises as fs } from 'node:fs';
import path from 'node:path';
import type { PermissionResult, PermissionUpdate } from '@anthropic-ai/claude-agent-sdk';
import type { ApprovalOutcome, ApprovalRequest } from '../../hub.js';
import { LIMITS, truncateMiddle, type ApprovalKind, type ApprovalQuestion, type Decision, type Risk } from '../../protocol.js';
import { commandRisk, editRisk, toolRisk } from '../../risk.js';
import { unifiedDiff } from './diff.js';
import { isInside } from './paths.js';
import { isSecretPath } from './secrets.js';
import { inputDiff, prettyJson, toolPath, toolTitle } from './tools.js';
import { displayPath, firstLine, homeAbbrev, isRecord, oneLine, str, text } from './util.js';

export { isSecretPath };

export const MODE_LABELS: Record<string, string> = {
  default: 'Ask',
  acceptEdits: 'Auto-edit',
  plan: 'Plan',
  bypassPermissions: 'Full auto',
  dontAsk: "Don't ask",
  auto: 'Auto',
};

const PLAN_ALWAYS_LABEL = 'Approve and switch to Auto-edit';
const MAX_ORIGINAL_BYTES = 512 * 1024;

export interface PermissionContext {
  /** Hub session id (`claude:<uuid>`). */
  sessionId: string;
  toolName: string;
  input: Record<string, unknown>;
  cwd?: string;
  suggestions: PermissionUpdate[];
  suppressAlways?: boolean;
  /** Ready-made SDK strings (managed sessions only). */
  title?: string;
  displayName?: string;
  description?: string;
  decisionReason?: string;
  blockedPath?: string;
  source: 'managed' | 'hook';
}

export function approvalKindFor(toolName: string): ApprovalKind {
  switch (toolName) {
    case 'AskUserQuestion':
      return 'question';
    case 'ExitPlanMode':
      return 'plan';
    case 'Bash':
    case 'PowerShell':
      return 'command';
    case 'Edit':
    case 'MultiEdit':
    case 'Write':
    case 'NotebookEdit':
      return 'edit';
    default:
      return 'tool';
  }
}

/** Keep only well-formed permission updates (hook payloads are plain JSON). */
export function sanitizeSuggestions(v: unknown): PermissionUpdate[] {
  if (!Array.isArray(v)) return [];
  const out: PermissionUpdate[] = [];
  for (const s of v.slice(0, 64)) {
    if (!isRecord(s) || typeof s.type !== 'string' || typeof s.destination !== 'string') continue;
    if (['addRules', 'replaceRules', 'removeRules'].includes(s.type) && Array.isArray(s.rules)) out.push(s as PermissionUpdate);
    else if (s.type === 'setMode' && typeof s.mode === 'string') out.push(s as PermissionUpdate);
    else if ((s.type === 'addDirectories' || s.type === 'removeDirectories') && Array.isArray(s.directories)) out.push(s as PermissionUpdate);
  }
  return out;
}

function destinationPhrase(d: string): string {
  switch (d) {
    case 'localSettings':
      return 'in this project';
    case 'projectSettings':
      return 'in this project (shared settings)';
    case 'userSettings':
      return 'everywhere';
    default:
      return 'for this session';
  }
}

function ruleText(r: unknown): string | undefined {
  if (!isRecord(r)) return undefined;
  const tool = text(r.toolName);
  if (!tool) return undefined;
  const content = text(r.ruleContent);
  return content ? `${tool}(${content})` : tool;
}

/** What "Always allow" will do, e.g. "Always allow Bash(npm test:*) in this project". */
export function describeSuggestions(suggestions: PermissionUpdate[]): string | undefined {
  const parts: string[] = [];
  for (const s of suggestions) {
    const dest = destinationPhrase(s.destination);
    switch (s.type) {
      case 'addRules': {
        const rules = s.rules.map(ruleText).filter((x): x is string => !!x);
        if (!rules.length) break;
        const verb = s.behavior === 'deny' ? 'Always deny' : s.behavior === 'ask' ? 'Always ask for' : 'Always allow';
        parts.push(`${verb} ${rules.join(', ')} ${dest}`);
        break;
      }
      case 'replaceRules':
      case 'removeRules':
        parts.push(`Update permission rules ${dest}`);
        break;
      case 'setMode':
        parts.push(`Switch to ${MODE_LABELS[s.mode] ?? s.mode} ${dest}`);
        break;
      case 'addDirectories':
        parts.push(`Allow access to ${s.directories.map(homeAbbrev).join(', ')} ${dest}`);
        break;
      case 'removeDirectories':
        parts.push(`Remove access to ${s.directories.map(homeAbbrev).join(', ')} ${dest}`);
        break;
    }
  }
  return parts.length ? oneLine(parts.join('; '), 240) : undefined;
}

/** AskUserQuestion input → approval questions with stable ids `q0`, `q1`, … */
export function questionsFrom(input: Record<string, unknown>): ApprovalQuestion[] {
  const qs = Array.isArray(input.questions) ? input.questions : [];
  const out: ApprovalQuestion[] = [];
  qs.slice(0, 8).forEach((q, i) => {
    if (!isRecord(q)) return;
    const question = text(q.question);
    if (!question) return;
    const options = (Array.isArray(q.options) ? q.options : [])
      .filter(isRecord)
      .map((o) => ({ label: str(o.label) ?? '', ...(text(o.description) ? { description: String(o.description) } : {}) }))
      .filter((o) => o.label.length > 0);
    out.push({
      id: `q${i}`,
      question,
      ...(text(q.header) ? { header: String(q.header) } : {}),
      multiSelect: q.multiSelect === true,
      options,
    });
  });
  return out;
}

/** Phone answers (`{q0: "Label"}`) → Claude's `answers` keyed by question text. */
export function answersFor(input: Record<string, unknown>, answers: Record<string, string> | undefined): Record<string, string> {
  const out: Record<string, string> = {};
  if (!answers) return out;
  for (const q of questionsFrom(input)) {
    const a = answers[q.id] ?? answers[q.question];
    if (typeof a === 'string' && a.trim()) out[q.question] = a.trim();
  }
  return out;
}

/**
 * A Write's diff against the file's current content. That content goes to every paired phone, so it
 * is read only for a regular file (not a symlink) inside the session's folder (by real path) whose
 * name and real path do not look like secrets.
 */
async function writeDiffWithOriginal(input: Record<string, unknown>, cwd: string | undefined): Promise<string | undefined> {
  const p = text(input.file_path);
  if (!p || typeof input.content !== 'string' || !cwd) return undefined;
  const abs = path.resolve(cwd, p);
  if (isSecretPath(abs)) return undefined; // show only what Claude wants to write
  try {
    const st = await fs.lstat(abs);
    if (!st.isFile() || st.size > MAX_ORIGINAL_BYTES) return undefined;
    const real = await fs.realpath(abs);
    if (isSecretPath(real) || !isInside(real, await fs.realpath(cwd))) return undefined;
    const original = await fs.readFile(real, 'utf8');
    return unifiedDiff(original, input.content, { path: displayPath(p, cwd) }) || undefined;
  } catch {
    return undefined; // new file (or unreadable): fall back to the all-added diff
  }
}

/** A command on one line for the approval card, keeping its end when it is long (the end can be what matters). */
function commandSummary(command: string): string {
  return truncateMiddle(command.replace(/\s+/g, ' ').trim(), LIMITS.approvalSummaryMax) ?? '';
}

function planSummary(plan: string | undefined): string {
  if (!plan) return 'Claude is ready to start working';
  return firstLine(plan.replace(/^#+\s*/gm, ''), 300) || 'Claude is ready to start working';
}

/** Build the hub approval request for one permission prompt. */
export async function buildApprovalRequest(ctx: PermissionContext): Promise<ApprovalRequest> {
  const { toolName, input, cwd } = ctx;
  const kind = approvalKindFor(toolName);
  const base = { sessionId: ctx.sessionId, source: ctx.source, ...(cwd ? { cwd } : {}) };
  const reasons = (extra?: string) => {
    const r = [extra, ctx.description, ctx.decisionReason].filter((x): x is string => !!x && x.trim().length > 0);
    return r.length ? oneLine([...new Set(r)].join(' — '), 500) : undefined;
  };

  switch (kind) {
    case 'question': {
      const questions = questionsFrom(input);
      return {
        ...base,
        kind,
        title: 'Claude has a question',
        summary: questions[0]?.question ?? 'Claude needs your input',
        questions,
        risk: 'low',
        decisions: ['allow', 'deny'],
      };
    }
    case 'plan': {
      const plan = text(input.plan);
      return {
        ...base,
        kind,
        title: 'Approve plan',
        summary: planSummary(plan),
        detail: plan ?? prettyJson(input, Infinity),
        risk: 'medium',
        decisions: ['allow', 'allowAlways', 'deny'],
        alwaysLabel: PLAN_ALWAYS_LABEL,
      };
    }
    default:
      break;
  }

  const always = ctx.suggestions.length > 0 && !ctx.suppressAlways ? describeSuggestions(ctx.suggestions) : undefined;
  const decisions: Decision[] = always ? ['allow', 'allowAlways', 'deny'] : ['allow', 'deny'];
  const reason = reasons(kind === 'command' ? text(input.description) : undefined);
  const common = { ...base, decisions, ...(always ? { alwaysLabel: always } : {}), ...(reason ? { reason } : {}) };

  // Texts go to the hub in full: it shortens them for the phone, keeping head and tail, and marks a
  // request whose text could not be shown whole as high risk.
  if (kind === 'command') {
    const command = str(input.command) ?? '';
    return {
      ...common,
      kind,
      title: 'Run command',
      summary: commandSummary(command) || toolTitle(toolName, input, cwd),
      detail: command || undefined,
      risk: command ? commandRisk(command, cwd) : 'medium',
    };
  }
  if (kind === 'edit') {
    const p = toolPath(toolName, input);
    const diff = (toolName === 'Write' ? await writeDiffWithOriginal(input, cwd) : undefined) ?? inputDiff(toolName, input, cwd, Infinity);
    const risk: Risk = editRisk(p, cwd);
    return {
      ...common,
      kind,
      title: toolName === 'Write' ? 'Write file' : toolName === 'NotebookEdit' ? 'Edit notebook' : 'Edit file',
      summary: p ? displayPath(p, cwd) : toolTitle(toolName, input, cwd),
      ...(diff ? { diff } : {}),
      risk,
    };
  }
  const shownName = toolName.startsWith('mcp__') ? toolTitle(toolName, input, cwd) : ctx.displayName ?? toolName;
  return {
    ...common,
    kind,
    title: `Use ${shownName}`,
    summary: ctx.title ? oneLine(ctx.title, 500) : ctx.blockedPath ? `Access ${homeAbbrev(ctx.blockedPath)}` : toolTitle(toolName, input, cwd),
    detail: Object.keys(input).length ? prettyJson(input, Infinity) : undefined,
    risk: toolRisk(toolName),
  };
}

const SET_ACCEPT_EDITS: PermissionUpdate = { type: 'setMode', mode: 'acceptEdits', destination: 'session' };

function cleanMessage(m: string | undefined): string | undefined {
  const t = m?.trim();
  return t ? t.slice(0, 4000) : undefined;
}

/** Phone outcome → SDK `canUseTool` result (managed sessions). */
export function managedResult(
  kind: ApprovalKind,
  outcome: ApprovalOutcome,
  input: Record<string, unknown>,
  suggestions: PermissionUpdate[],
): PermissionResult {
  const message = cleanMessage(outcome.message);
  switch (outcome.decision) {
    case 'allow':
    case 'allowAlways': {
      if (kind === 'question') {
        const answers = answersFor(input, outcome.answers);
        if (!Object.keys(answers).length) {
          return { behavior: 'deny', message: 'The user dismissed the question without answering.', decisionClassification: 'user_reject' };
        }
        return { behavior: 'allow', updatedInput: { ...input, answers }, decisionClassification: 'user_temporary' };
      }
      if (kind === 'plan') {
        return outcome.decision === 'allowAlways'
          ? { behavior: 'allow', updatedInput: input, updatedPermissions: [SET_ACCEPT_EDITS], decisionClassification: 'user_temporary' }
          : { behavior: 'allow', updatedInput: input, decisionClassification: 'user_temporary' };
      }
      if (outcome.decision === 'allowAlways' && suggestions.length) {
        return { behavior: 'allow', updatedInput: input, updatedPermissions: suggestions, decisionClassification: 'user_permanent' };
      }
      return { behavior: 'allow', updatedInput: input, decisionClassification: 'user_temporary' };
    }
    case 'deny':
      return { behavior: 'deny', message: denyMessage(kind, message), decisionClassification: 'user_reject' };
    default:
      return { behavior: 'deny', message: 'The permission request was cancelled.' };
  }
}

function denyMessage(kind: ApprovalKind, message: string | undefined): string {
  if (kind === 'question') return message ?? 'The user dismissed the question.';
  if (kind === 'plan') {
    return message
      ? `The user wants changes to the plan: ${message}`
      : 'The user did not approve the plan. Keep planning and ask what to change.';
  }
  return message ?? 'The user denied this from Baton.';
}

/**
 * Phone outcome → PermissionRequest hook output (research B.6 / E.4), or null for "no decision"
 * (Claude Code keeps its own dialog). Ordinary tools get no `updatedInput`.
 */
export function hookDecision(
  kind: ApprovalKind,
  outcome: ApprovalOutcome,
  input: Record<string, unknown>,
  suggestions: PermissionUpdate[],
): Record<string, unknown> | null {
  const wrap = (decision: Record<string, unknown>) => ({ hookSpecificOutput: { hookEventName: 'PermissionRequest', decision } });
  const message = cleanMessage(outcome.message);
  switch (outcome.decision) {
    case 'allow':
    case 'allowAlways': {
      if (kind === 'question') {
        const answers = answersFor(input, outcome.answers);
        if (!Object.keys(answers).length) return wrap({ behavior: 'deny', message: 'The user dismissed the question without answering.' });
        return wrap({ behavior: 'allow', updatedInput: { ...input, answers } });
      }
      if (kind === 'plan') {
        return outcome.decision === 'allowAlways'
          ? wrap({ behavior: 'allow', updatedInput: input, updatedPermissions: [SET_ACCEPT_EDITS] })
          : wrap({ behavior: 'allow', updatedInput: input });
      }
      if (outcome.decision === 'allowAlways' && suggestions.length) return wrap({ behavior: 'allow', updatedPermissions: suggestions });
      return wrap({ behavior: 'allow' });
    }
    case 'deny':
      return wrap({ behavior: 'deny', message: denyMessage(kind, message) });
    default:
      return null;
  }
}
