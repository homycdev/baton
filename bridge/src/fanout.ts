/**
 * Fan-out (docs/PROTOCOL.md §6), done entirely in the core so adapters stay simple: worktree isolation
 * for `session.start`, the group/worktree record of every run, and `session.discardWorktree`.
 */
import { randomUUID } from 'node:crypto';
import { promises as fs } from 'node:fs';
import path from 'node:path';
import type { AgentAdapter, StartOptions } from './adapters/types.js';
import { isLiveSession, type Hub } from './hub.js';
import { log } from './log.js';
import { BatonError, type Session, type SessionGroup } from './protocol.js';
import { isInside } from './session-meta.js';
import { createWorktree, removeWorktree, type CreatedWorktree } from './worktree.js';

export type Isolation = 'worktree' | 'none';

export interface FanOutContext {
  hub: Hub;
  /** Where isolated runs get their checkouts (`BATON_HOME/worktrees`); absent: isolation is unsupported. */
  worktreesDir?: string;
}

/**
 * `<group8>-<index>`: names a run's checkout folder and its `baton/` branch. A run without a group
 * (a single isolated session) gets a random id instead.
 */
export function runKey(group: SessionGroup | undefined): string {
  const id = group ? group.id.slice(0, 8) : randomUUID().slice(0, 8);
  return `${id}-${group?.index ?? 0}`;
}

/**
 * Start one run: with `isolate: 'worktree'` in a new git worktree of the folder's repository (removed
 * again when the agent fails to start), then record its group and worktree so every phone sees them.
 * Returns the session as phones see it.
 */
export async function startRun(
  ctx: FanOutContext,
  adapter: AgentAdapter,
  opts: StartOptions,
  fan: { group?: SessionGroup; isolate: Isolation },
): Promise<Session> {
  let created: CreatedWorktree | undefined;
  if (fan.isolate === 'worktree') {
    if (!ctx.worktreesDir) throw new BatonError('unsupported', 'This bridge cannot create worktrees');
    created = await createWorktree({ cwd: opts.cwd, worktreesDir: ctx.worktreesDir, key: runKey(fan.group) });
    log.info(`fan-out: created worktree ${created.worktree.path} on ${created.worktree.branch}`);
  }
  // The agent decides about workspace trust (the repository's) while it starts: before there is a record.
  const release = created ? ctx.hub.metaStore().reserve(created.worktree) : undefined;
  try {
    let session: Session;
    try {
      session = await adapter.start(created ? { ...opts, cwd: created.cwd } : opts);
    } catch (e) {
      if (created && ctx.worktreesDir) {
        const wt = created.worktree;
        await removeWorktree(wt, { worktreesDir: ctx.worktreesDir, deleteBranch: true }).then(
          () => log.info(`fan-out: removed the worktree of a run that did not start (${wt.path})`),
          (re: unknown) => log.warn(`could not remove the worktree of a run that did not start: ${wt.path}`, re),
        );
      }
      throw e;
    }
    if (fan.group || created) {
      try {
        ctx.hub.setSessionMeta(session.id, { group: fan.group, worktree: created?.worktree });
      } catch (e) {
        // The agent runs already: report the start, not a failure the phone would retry.
        log.error(`could not record the fan-out run ${session.id}`, e);
      }
    }
    return ctx.hub.present(session);
  } finally {
    release?.();
  }
}

/** Live sessions other than `except` working in the checkout `dir` (symlinks resolved on both sides). */
async function othersIn(hub: Hub, dir: string, except: string): Promise<Session[]> {
  const real = await fs.realpath(dir).catch(() => path.resolve(dir));
  const out: Session[] = [];
  for (const s of hub.listSessions()) {
    if (s.id === except || !isLiveSession(s) || !s.cwd) continue;
    const cwd = await fs.realpath(s.cwd).catch(() => path.resolve(s.cwd));
    if (isInside(cwd, real) || isInside(path.resolve(s.cwd), dir)) out.push(s);
  }
  return out;
}

/** Worktree paths being discarded right now. */
const discarding = new Set<string>();

/**
 * `session.discardWorktree`: stop the run if it is live (stop, or interrupt where only that is
 * possible), remove its worktree and, when asked, its branch. Only a worktree this bridge recorded for
 * the session is touched, and never while another session still works in it (the original of a run
 * taken over into a copy, a terminal opened in the folder, the conversation a /clear went on in). The
 * session keeps its group; its worktree record goes (so does every other record of that checkout).
 */
export async function discardWorktree(ctx: FanOutContext, sessionId: string, deleteBranch: boolean): Promise<void> {
  const hub = ctx.hub;
  const meta = hub.sessionMeta(sessionId);
  const session = hub.getSession(sessionId);
  const wt = meta?.worktree;
  if (!wt) {
    if (!session) throw new BatonError('not_found', `Unknown session ${sessionId}`);
    throw new BatonError('unsupported', 'This session has no worktree to discard');
  }
  if (!ctx.worktreesDir) throw new BatonError('unsupported', 'This bridge cannot remove worktrees');
  if (discarding.has(wt.path)) throw new BatonError('conflict', 'This worktree is already being discarded');
  discarding.add(wt.path);
  try {
    // Before anything is stopped: refused, nothing changes.
    const others = await othersIn(hub, wt.path, sessionId);
    if (others.length > 0) {
      const what = others.length === 1 ? 'Another session is' : `${others.length} other sessions are`;
      throw new BatonError('not_controllable', `${what} still working in this worktree. Stop or close ${others.length === 1 ? 'it' : 'them'} first, then discard it.`);
    }
    if (session && isLiveSession(session)) {
      const { adapter, nativeId } = hub.route(sessionId);
      if (session.capabilities.stop) await adapter.stop(nativeId);
      else if (session.capabilities.interrupt) {
        if (session.status === 'running' || session.status === 'waiting') await adapter.interrupt(nativeId);
      } else {
        throw new BatonError('not_controllable', 'This run is still open on the computer. Close it there, then discard its worktree.');
      }
    }
    const result = await removeWorktree(wt, { worktreesDir: ctx.worktreesDir, deleteBranch });
    hub.worktreeDiscarded(wt.path);
    log.info(
      `fan-out: discarded the worktree of ${sessionId} (${wt.path}${result.removed ? '' : ', already gone'})` +
        (result.branchDeleted ? ` and branch ${wt.branch}` : ''),
    );
    if (result.branchError) {
      throw new BatonError('conflict', `The worktree was removed, but branch ${wt.branch} was kept: ${result.branchError}`);
    }
  } finally {
    discarding.delete(wt.path);
  }
}
