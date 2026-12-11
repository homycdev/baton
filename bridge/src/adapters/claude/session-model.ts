/** Session field helpers: capabilities per control level, resume command, titles. */
import path from 'node:path';
import type { Control, Origin, Session, SessionCapabilities, SessionProgress, SessionStatus, Usage } from '../../protocol.js';
import type { TranscriptMeta } from './meta.js';
import { originFromEntrypoint, registryStatus, type RegistryEntry } from './registry.js';
import { oneLine, shellQuote, text } from './util.js';
import { versionAtLeast } from './version.js';

/** Cross-session inbox messages need Claude Code ≥ 2.1.224 (research C.7 / E.7). */
export const NUDGE_MIN_VERSION = '2.1.224';

/**
 * `ultracode`: the Claude Code that runs Baton's sessions supports the ultracode setting. Effort and
 * ultracode change only on sessions Baton runs (a session setting of its own process).
 */
export function capabilitiesFor(control: Control, opts: { nudge?: boolean; ultracode?: boolean } = {}): SessionCapabilities {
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
        setEffort: true,
        ultracode: !!opts.ultracode,
      };
    case 'observed':
      return { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: !!opts.nudge, setEffort: false, ultracode: false };
    case 'history':
      return { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false, setEffort: false, ultracode: false };
  }
}

/** Whether an observed session can receive a Baton nudge through its inbox socket. */
export function canNudge(messagingSocketPath: string | undefined, version: string | undefined): boolean {
  return process.platform !== 'win32' && !!messagingSocketPath && versionAtLeast(version, NUDGE_MIN_VERSION);
}

export function resumeCommand(cwd: string | undefined, nativeId: string): string {
  const resume = `claude --resume ${nativeId}`;
  return cwd ? `cd ${shellQuote(cwd)} && ${resume}` : resume;
}

export function projectName(cwd: string | undefined): string {
  if (!cwd) return 'unknown';
  return path.basename(cwd) || cwd;
}

/** Title from a prompt: first line, single-spaced, ≤ 80 chars. */
export function promptTitle(prompt: string): string {
  const line = prompt.split(/\r?\n/).find((l) => l.trim()) ?? '';
  return oneLine(line, 80) || 'New session';
}

/** What a managed session contributes to its Session (a snapshot of ManagedSession fields). */
export interface ManagedSnapshot {
  cwd: string;
  status: SessionStatus;
  mode: string;
  model?: string;
  title?: string;
  turnStartedAt?: number;
  lastActivity?: string;
  lastEventAt: number;
  createdAt: number;
  usage?: Usage;
  progress?: SessionProgress;
  /** Effort the next turn runs at, when known (set by Baton or reported by the CLI). */
  effort?: string;
  ultracode: boolean;
  /** When Baton last switched ultracode. */
  ultracodeSetAt?: number;
}

export interface HookSnapshot {
  at: number;
  status?: SessionStatus;
  cwd?: string;
}

export interface SessionInput {
  nativeId: string;
  control: Control;
  /** Started or taken over by Baton during this bridge run. */
  baton: boolean;
  managed?: ManagedSnapshot;
  live?: RegistryEntry;
  hook?: HookSnapshot;
  meta: TranscriptMeta;
  progress?: SessionProgress;
  renamed?: string;
  provisionalTitle?: string;
  fileMtime?: number;
  /** The Claude Code that runs managed sessions supports ultracode (AgentInfo.ultracode). */
  ultracodeSupported?: boolean;
  now: number;
}

/** Effort and ultracode as the session shows them (none for history: nothing runs). */
export function effortAndUltracode(input: Pick<SessionInput, 'control' | 'managed' | 'meta'>): { effort?: string; ultracode?: boolean } {
  const { managed, meta, control } = input;
  if (control === 'history') return {};
  if (control === 'managed' && managed) {
    // The transcript only speaks for this process when it wrote it (after the session started here).
    const fresh = (at: number | undefined) => at !== undefined && at >= managed.createdAt;
    const effort = managed.effort ?? (fresh(meta.effortAt) ? meta.effort : undefined);
    const marker = fresh(meta.ultracodeAt) && meta.ultracodeAt! > (managed.ultracodeSetAt ?? 0) ? meta.ultracode : undefined;
    return { ...(effort ? { effort } : {}), ultracode: marker ?? managed.ultracode };
  }
  return { ...(meta.effort ? { effort: meta.effort } : {}), ...(meta.ultracode !== undefined ? { ultracode: meta.ultracode } : {}) };
}

/** A transcript-derived "running" older than this is treated as idle (crashed or stale turn). */
export const STALE_RUNNING_MS = 30 * 60_000;

/** Status of a session Baton does not drive: registry first, then the newest hook/transcript signal. */
export function observedStatus(live: RegistryEntry | undefined, hook: HookSnapshot | undefined, meta: TranscriptMeta, now: number): SessionStatus {
  const reg = registryStatus(live?.status);
  if (reg) return reg;
  let best: { status: SessionStatus; at: number } | undefined;
  if (hook?.status) best = { status: hook.status, at: hook.at };
  if (meta.turnState) {
    let status: SessionStatus = meta.turnState;
    if (status === 'running' && meta.updatedAt !== undefined && now - meta.updatedAt > STALE_RUNNING_MS) status = 'idle';
    const at = meta.turnStateAt ?? 0;
    if (!best || at > best.at) best = { status, at };
  }
  return best?.status ?? 'idle';
}

export function sessionTitle(input: Pick<SessionInput, 'renamed' | 'live' | 'meta' | 'managed' | 'provisionalTitle'>, cwd: string): string {
  const m = input.meta;
  const t =
    input.renamed ??
    text(input.live?.name) ??
    input.managed?.title ??
    m.customTitle ??
    m.summary ??
    m.agentName ??
    (m.firstPrompt ? promptTitle(m.firstPrompt) : undefined) ??
    input.provisionalTitle ??
    (cwd ? projectName(cwd) : undefined);
  return t ? oneLine(t, 200) : 'Untitled session';
}

export function buildSession(input: SessionInput): Session {
  const { meta, managed, live, hook } = input;
  const cwd = managed?.cwd ?? live?.cwd ?? meta.cwd ?? hook?.cwd ?? '';
  const control = input.control;
  const status: SessionStatus =
    control === 'managed' ? (managed?.status ?? 'idle') : control === 'observed' ? observedStatus(live, hook, meta, input.now) : 'ended';
  const origin: Origin = input.baton || control === 'managed' ? 'baton' : originFromEntrypoint(live?.entrypoint ?? meta.entrypoint);
  // The conversation's own start comes first: taking a session over (same id) must not make it new.
  const createdAt = meta.createdAt ?? managed?.createdAt ?? live?.startedAt ?? input.fileMtime ?? input.now;
  const updatedAt = Math.max(
    createdAt,
    meta.updatedAt ?? 0,
    managed?.lastEventAt ?? 0,
    live?.statusUpdatedAt ?? live?.updatedAt ?? 0,
    hook?.at ?? 0,
    control === 'history' ? (input.fileMtime ?? 0) : 0,
  );
  const lastActivity = managed?.lastActivity ?? meta.lastActivity;
  const turnStartedAt = status === 'running' ? (managed ? managed.turnStartedAt : meta.turnStartedAt) : undefined;
  const mode = managed?.mode ?? (control !== 'history' ? meta.permissionMode : undefined);
  const model = managed?.model ?? meta.model;
  const progress = control === 'history' ? undefined : (managed?.progress ?? input.progress);
  const waitingFor = status === 'waiting' ? text(live?.waitingFor) : undefined;
  const session: Session = {
    id: `claude:${input.nativeId}`,
    agent: 'claude',
    nativeId: input.nativeId,
    title: sessionTitle(input, cwd),
    cwd,
    projectName: projectName(cwd || undefined),
    status,
    control,
    origin,
    createdAt,
    updatedAt,
    pendingApprovals: 0,
    capabilities: capabilitiesFor(control, {
      nudge: control === 'observed' && canNudge(live?.messagingSocketPath, live?.version),
      ultracode: !!input.ultracodeSupported,
    }),
  };
  if (meta.gitBranch) session.gitBranch = meta.gitBranch;
  if (model) session.model = model;
  if (mode) session.mode = mode;
  if (turnStartedAt) session.turnStartedAt = turnStartedAt;
  if (lastActivity) session.lastActivity = lastActivity;
  if (managed?.usage) session.usage = managed.usage;
  if (control === 'history') session.resumeCommand = resumeCommand(cwd || undefined, input.nativeId);
  if (waitingFor) session.waitingFor = waitingFor;
  if (progress) session.progress = progress;
  const eu = effortAndUltracode(input);
  if (eu.effort) session.effort = eu.effort;
  if (eu.ultracode !== undefined) session.ultracode = eu.ultracode;
  return session;
}

/** Whether a transcript holds a real conversation (Claude Code's picker hides empty ones too). */
export function hasConversation(meta: TranscriptMeta): boolean {
  return !!(meta.firstPrompt || meta.customTitle || meta.summary || meta.lastActivity || meta.model);
}
