/** Codex thread (`thread/list` entry) → Baton Session fields (docs/research/codex-protocol.md §9.3). */
import path from 'node:path';
import type { Control, Origin, SessionCapabilities, SessionStatus } from '../../protocol.js';
import { hintFromSource, type AgentHint } from './orchestration.js';
import { firstLine, isRecord, secondsToMs, shellQuote, str, text } from './util.js';

/** The fields of a Codex `Thread` Baton keeps (validated). */
export interface ThreadInfo {
  id: string;
  name?: string;
  preview: string;
  cwd: string;
  gitBranch?: string;
  createdAt: number;
  updatedAt: number;
  source: unknown;
  /** Rollout path as reported (may name a `.jsonl` that has since been compressed). */
  path?: string;
  cliVersion?: string;
  modelProvider?: string;
  /** Per-server status; `notLoaded` for threads the answering server does not hold. */
  status: unknown;
  ephemeral: boolean;
  parentThreadId?: string;
  /** Spawned sub-agents: nickname / role / task path (orchestration card labels). */
  agent?: AgentHint;
}

export function parseThread(raw: unknown): ThreadInfo | undefined {
  if (!isRecord(raw)) return undefined;
  const id = text(raw.id);
  if (!id) return undefined;
  const createdAt = secondsToMs(raw.createdAt) ?? Date.now();
  const updatedAt = secondsToMs(raw.updatedAt) ?? createdAt;
  const git = isRecord(raw.gitInfo) ? raw.gitInfo : undefined;
  const info: ThreadInfo = {
    id,
    name: text(raw.name),
    preview: str(raw.preview) ?? '',
    cwd: str(raw.cwd) ?? '',
    gitBranch: git ? text(git.branch) : undefined,
    createdAt,
    updatedAt,
    source: raw.source,
    path: text(raw.path),
    cliVersion: text(raw.cliVersion),
    modelProvider: text(raw.modelProvider),
    status: raw.status,
    ephemeral: raw.ephemeral === true,
    parentThreadId: text(raw.parentThreadId),
  };
  const hint: AgentHint = { ...hintFromSource(raw.source) };
  hint.nickname ??= text(raw.agentNickname);
  hint.role ??= text(raw.agentRole);
  if (hint.nickname || hint.role || hint.path) {
    info.agent = {};
    if (hint.nickname) info.agent.nickname = hint.nickname;
    if (hint.role) info.agent.role = hint.role;
    if (hint.path) info.agent.path = hint.path;
  }
  return info;
}

/** Sub-agent threads (spawned agents, reviews, compactions) are folded away from the session list. */
export function isSubAgentThread(t: Pick<ThreadInfo, 'source' | 'parentThreadId'>): boolean {
  if (isRecord(t.source) && 'subAgent' in t.source) return true;
  return false;
}

export function threadTitle(name: string | undefined, preview: string): string {
  if (name) return firstLine(name, 120) || 'Codex session';
  return firstLine(preview, 120) || 'Codex session';
}

export function projectName(cwd: string): string {
  if (!cwd) return 'unknown';
  return path.basename(cwd) || cwd;
}

export function resumeCommand(cwd: string, threadId: string): string {
  const resume = `codex resume ${threadId}`;
  return cwd ? `cd ${shellQuote(cwd)} && ${resume}` : resume;
}

/**
 * Session capabilities. `setEffort` / `ultracode` need a managed thread and what the model catalog
 * offers (`opts`); `discardWorktree` is the core's to set.
 */
export function capabilitiesFor(control: Control, opts: { setEffort?: boolean; ultracode?: boolean } = {}): SessionCapabilities {
  switch (control) {
    case 'managed':
      return {
        send: true,
        interrupt: true,
        setMode: true,
        setModel: true,
        takeover: false,
        rename: true,
        stop: true,
        nudge: false,
        setEffort: opts.setEffort === true,
        ultracode: opts.ultracode === true,
      };
    case 'observed':
    case 'history':
      return {
        send: false,
        interrupt: false,
        setMode: false,
        setModel: false,
        takeover: true,
        rename: false,
        stop: false,
        nudge: false,
        setEffort: false,
        ultracode: false,
      };
  }
}

/** Origin from the rollout's `session_meta.originator` (the creating client's name), if telling. */
export function originFromOriginator(originator: string | undefined): Origin | undefined {
  if (!originator) return undefined;
  const o = originator.toLowerCase();
  if (o === 'baton_bridge') return 'baton';
  if (o.includes('desktop') || o === 'codex_app' || o.includes('codex_mac')) return 'desktop';
  if (o.includes('vscode') || o.includes('cursor') || o.includes('windsurf') || o.includes('jetbrains') || o.includes('ide')) return 'ide';
  if (o.includes('exec')) return 'exec';
  if (o.includes('cli') || o.includes('tui')) return 'cli';
  return undefined;
}

export function originFor(source: unknown, opts: { batonOwned: boolean; originator?: string }): Origin {
  if (opts.batonOwned) return 'baton';
  const byOriginator = originFromOriginator(opts.originator);
  switch (source) {
    case 'cli':
      return 'cli';
    case 'exec':
      return 'exec';
    case 'vscode':
      // App-server clients: the Codex desktop app, IDE extensions, and Baton itself.
      return byOriginator ?? 'desktop';
    default:
      return byOriginator ?? 'unknown';
  }
}

/** Thread status of a loaded thread → Session status (+ waitingFor). */
export function statusFromThreadStatus(status: unknown): { status: SessionStatus; waitingFor?: string } | undefined {
  if (!isRecord(status)) return undefined;
  switch (status.type) {
    case 'idle':
      return { status: 'idle' };
    case 'systemError':
      return { status: 'error' };
    case 'active': {
      const flags = Array.isArray(status.activeFlags) ? status.activeFlags : [];
      if (flags.includes('waitingOnApproval')) return { status: 'waiting', waitingFor: 'approval' };
      if (flags.includes('waitingOnUserInput')) return { status: 'waiting', waitingFor: 'your answer' };
      return { status: 'running' };
    }
    default:
      return undefined;
  }
}
