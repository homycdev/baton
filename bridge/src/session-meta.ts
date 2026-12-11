/**
 * Fan-out bookkeeping (docs/PROTOCOL.md §6): the run group a session belongs to and the git worktree
 * it runs in, per Session.id. Adapters know nothing about it; the hub decorates every session it sends
 * with it. The bridge keeps it in `BATON_HOME/session-meta.json` (0600, atomic writes) so groups and
 * worktrees survive restarts; a store without a file (a hub on its own, tests) lives in memory.
 */
import fs from 'node:fs';
import path from 'node:path';
import { readFileIfExists, writeFileAtomicSync } from './fsutil.js';
import { log } from './log.js';
import type { SessionGroup, Worktree } from './protocol.js';

/** Where a worktree Baton discarded was: its checkout folder and the repository it was checked out from. */
export interface FormerWorktree {
  path: string;
  repoPath: string;
}

export interface SessionMeta {
  group?: SessionGroup;
  worktree?: Worktree;
  /** The worktree the session ran in, discarded since: it is still named after that repository. Never sent to phones. */
  formerWorktree?: FormerWorktree;
}

interface Entry extends SessionMeta {
  createdAt: number;
  /** Last time the session was listed by an adapter (refreshed by `prune`, hourly resolution). */
  lastSeen: number;
}

/** Group ids are phone-made UUIDs; their first 8 characters name worktree folders and branches. */
export const GROUP_ID_RE = /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/;
export const GROUP_LABEL_MAX = 60;
export const GROUP_SIZE_MAX = 100;
/** Branches Baton creates for isolated runs: `baton/<group8>-<index>`. Nothing else is ever deleted. */
export const RUN_BRANCH_RE = /^baton\/[A-Za-z0-9_][A-Za-z0-9_-]*$/;

/** Records of sessions no adapter listed for this long are forgotten, unless their worktree is still on disk. */
export const META_FORGET_AFTER_MS = 30 * 24 * 60 * 60 * 1000;
const SEEN_RESOLUTION_MS = 60 * 60 * 1000;
const MAX_ENTRIES = 5000;
const PATH_MAX = 4096;

// Control characters, line/paragraph separators and bidirectional overrides never belong in a label.
const UNPRINTABLE = /[\p{Cc}\u2028\u2029\u202a-\u202e\u2066-\u2069]/u;
const UNPRINTABLE_ALL = new RegExp(UNPRINTABLE.source, 'gu');

function isRecord(v: unknown): v is Record<string, unknown> {
  return !!v && typeof v === 'object' && !Array.isArray(v);
}

function isWhole(v: unknown, min: number, max: number): v is number {
  return typeof v === 'number' && Number.isInteger(v) && v >= min && v <= max;
}

/** A group label for display: one line, at most 60 characters. */
export function cleanLabel(raw: string): string | undefined {
  const s = raw.replace(UNPRINTABLE_ALL, ' ').replace(/\s+/g, ' ').trim();
  return s ? Array.from(s).slice(0, GROUP_LABEL_MAX).join('').trim() : undefined;
}

/** A valid SessionGroup, or the reason why `raw` is not one (for `bad_request`). */
export function checkGroup(raw: unknown): SessionGroup | string {
  if (!isRecord(raw)) return 'group must be an object';
  if (typeof raw.id !== 'string' || !GROUP_ID_RE.test(raw.id)) return 'group.id must be 1-64 letters, digits, "-" or "_"';
  if (!isWhole(raw.size, 1, GROUP_SIZE_MAX)) return `group.size must be a whole number from 1 to ${GROUP_SIZE_MAX}`;
  if (!isWhole(raw.index, 0, raw.size - 1)) return 'group.index must be a whole number from 0 to group.size - 1';
  const group: SessionGroup = { id: raw.id, index: raw.index, size: raw.size };
  if (raw.label != null) {
    if (typeof raw.label !== 'string') return 'group.label must be a string';
    const label = cleanLabel(raw.label);
    if (label) group.label = label;
  }
  return group;
}

function absPath(v: unknown): v is string {
  return typeof v === 'string' && v.length <= PATH_MAX && path.isAbsolute(v) && !v.includes('\0');
}

/** A Worktree record as the bridge writes it, or undefined. */
export function checkWorktree(raw: unknown): Worktree | undefined {
  if (!isRecord(raw)) return undefined;
  if (!absPath(raw.path) || !absPath(raw.repoPath)) return undefined;
  if (typeof raw.branch !== 'string' || !RUN_BRANCH_RE.test(raw.branch) || raw.branch.length > 200) return undefined;
  const wt: Worktree = { path: raw.path, branch: raw.branch, repoPath: raw.repoPath };
  if (typeof raw.baseBranch === 'string' && raw.baseBranch && raw.baseBranch.length <= 255 && !UNPRINTABLE.test(raw.baseBranch)) {
    wt.baseBranch = raw.baseBranch;
  }
  return wt;
}

/** A FormerWorktree record as the bridge writes it, or undefined. */
export function checkFormerWorktree(raw: unknown): FormerWorktree | undefined {
  if (!isRecord(raw) || !absPath(raw.path) || !absPath(raw.repoPath)) return undefined;
  return { path: raw.path, repoPath: raw.repoPath };
}

/** `child` is `parent` or a folder inside it (lexically, both resolved). */
export function isInside(child: string, parent: string): boolean {
  const rel = path.relative(path.resolve(parent), path.resolve(child));
  return rel === '' || (rel !== '..' && !rel.startsWith(`..${path.sep}`) && !path.isAbsolute(rel));
}

function isSessionId(id: string): boolean {
  return id.length <= 512 && /^(claude|codex):\S/.test(id) && !UNPRINTABLE.test(id);
}

function normalizeEntry(id: string, raw: unknown, now: number): Entry | undefined {
  if (!isSessionId(id) || !isRecord(raw)) return undefined;
  const group = raw.group === undefined ? undefined : checkGroup(raw.group);
  const worktree = raw.worktree === undefined ? undefined : checkWorktree(raw.worktree);
  const former = raw.formerWorktree === undefined ? undefined : checkFormerWorktree(raw.formerWorktree);
  if (typeof group === 'string') return undefined;
  if (!group && !worktree && !former) return undefined;
  const ts = (v: unknown): number => (typeof v === 'number' && Number.isFinite(v) && v > 0 ? Math.round(v) : now);
  const entry: Entry = { createdAt: ts(raw.createdAt), lastSeen: ts(raw.lastSeen) };
  if (group) entry.group = group;
  if (worktree) entry.worktree = worktree;
  if (former) entry.formerWorktree = former;
  return entry;
}

export class SessionMetaStore {
  private readonly entries = new Map<string, Entry>();
  /** Worktrees being set up for runs that have no session id yet (in memory only). */
  private readonly reserved = new Set<Worktree>();
  /** The records that have a worktree, while no record changed. */
  private holdersCache: [string, Worktree][] | undefined;
  private writeFailed = false;

  /** `file` undefined: in memory only. */
  constructor(readonly file?: string) {}

  /**
   * Read the store. Never throws: a file that is not valid JSON is moved aside (`.corrupt-<time>`)
   * and the bridge starts with no records, since losing them only costs the phone its groups.
   */
  static load(file: string): SessionMetaStore {
    const store = new SessionMetaStore(file);
    let text: string | undefined;
    try {
      text = readFileIfExists(file);
    } catch (e) {
      log.warn(`could not read ${file}`, e);
      return store;
    }
    if (text === undefined) return store;
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      const aside = `${file}.corrupt-${Date.now()}`;
      try {
        fs.renameSync(file, aside);
        log.warn(`${file} was not valid JSON; moved it to ${aside} and started without fan-out records`);
      } catch (e) {
        log.warn(`${file} is not valid JSON and could not be moved aside; it will be replaced`, e);
      }
      return store;
    }
    const now = Date.now();
    const sessions = isRecord(parsed) && isRecord(parsed.sessions) ? parsed.sessions : {};
    let dropped = 0;
    for (const [id, raw] of Object.entries(sessions)) {
      const entry = normalizeEntry(id, raw, now);
      if (entry) store.entries.set(id, entry);
      else dropped++;
    }
    if (dropped) log.warn(`${file}: ignored ${dropped} malformed record(s)`);
    try {
      if ((fs.statSync(file).mode & 0o777) !== 0o600) fs.chmodSync(file, 0o600);
    } catch (e) {
      log.debug(`could not check permissions of ${file}`, e);
    }
    return store;
  }

  get size(): number {
    return this.entries.size;
  }

  ids(): string[] {
    return [...this.entries.keys()];
  }

  has(id: string): boolean {
    return this.entries.has(id);
  }

  /** A copy of the session's record, or undefined. */
  get(id: string): SessionMeta | undefined {
    const e = this.entries.get(id);
    if (!e) return undefined;
    const meta: SessionMeta = {};
    if (e.group) meta.group = { ...e.group };
    if (e.worktree) meta.worktree = { ...e.worktree };
    if (e.formerWorktree) meta.formerWorktree = { ...e.formerWorktree };
    return meta;
  }

  /** Session ids and worktrees of the records that have a worktree (not copies: read them only). */
  worktreeHolders(): readonly (readonly [string, Worktree])[] {
    this.holdersCache ??= [...this.entries].filter((e): e is [string, Entry & { worktree: Worktree }] => !!e[1].worktree).map(([id, e]) => [id, e.worktree]);
    return this.holdersCache;
  }

  /**
   * A worktree being created and started for a run that has no session yet: `trustRootFor` and `checkoutRepo` know it
   * already (an agent decides about workspace trust while it starts). In memory only; call the result to forget it.
   */
  reserve(wt: Worktree): () => void {
    const own = { ...wt };
    this.reserved.add(own);
    return () => {
      this.reserved.delete(own);
    };
  }

  /**
   * The repository of the Baton checkout whose top folder `cwd` is: recorded for a session, being set up, or
   * discarded since. Undefined for any other folder.
   */
  checkoutRepo(cwd: string): string | undefined {
    const target = path.resolve(cwd);
    const same = (p: string): boolean => path.resolve(p) === target;
    for (const wt of this.reserved) if (same(wt.path)) return wt.repoPath;
    for (const e of this.entries.values()) {
      if (e.worktree && same(e.worktree.path)) return e.worktree.repoPath;
      if (e.formerWorktree && same(e.formerWorktree.path)) return e.formerWorktree.repoPath;
    }
    return undefined;
  }

  /**
   * The folder whose Claude Code workspace trust applies to `cwd`: inside a fan-out worktree (recorded, or being set up
   * for a run that is starting), the same subfolder of the repository it was checked out from (a worktree is a checkout
   * of that repository, which the user trusted or not); otherwise undefined. Without this every Claude run in a worktree
   * would count as untrusted.
   */
  trustRootFor(cwd: string): string | undefined {
    const target = path.resolve(cwd);
    const worktrees = [...this.reserved, ...this.worktreeHolders().map(([, wt]) => wt)];
    for (const wt of worktrees) {
      if (isInside(target, wt.path)) return path.join(path.resolve(wt.repoPath), path.relative(path.resolve(wt.path), target));
    }
    return undefined;
  }

  /** Record or replace a session's group/worktree; an empty record forgets the session. */
  set(id: string, meta: SessionMeta, now: number = Date.now()): void {
    if (!meta.group && !meta.worktree && !meta.formerWorktree) {
      this.delete(id);
      return;
    }
    const group = meta.group ? checkGroup(meta.group) : undefined;
    if (typeof group === 'string') throw new Error(`invalid group for ${id}: ${group}`);
    const worktree = meta.worktree ? checkWorktree(meta.worktree) : undefined;
    if (meta.worktree && !worktree) throw new Error(`invalid worktree record for ${id}`);
    const former = meta.formerWorktree ? checkFormerWorktree(meta.formerWorktree) : undefined;
    if (meta.formerWorktree && !former) throw new Error(`invalid former worktree record for ${id}`);
    if (!isSessionId(id)) throw new Error(`invalid session id ${id}`);
    const entry: Entry = { createdAt: this.entries.get(id)?.createdAt ?? now, lastSeen: now };
    if (group) entry.group = group;
    if (worktree) entry.worktree = worktree;
    if (former) entry.formerWorktree = former;
    this.entries.set(id, entry);
    this.holdersCache = undefined;
    this.save();
  }

  delete(id: string): boolean {
    if (!this.entries.delete(id)) return false;
    this.holdersCache = undefined;
    this.save();
    return true;
  }

  /** A takeover that forked: the new session continues the run, the old one leaves it. */
  move(from: string, to: string, now: number = Date.now()): boolean {
    const e = this.entries.get(from);
    if (!e || from === to || !isSessionId(to)) return false;
    this.entries.delete(from);
    this.entries.set(to, { ...e, lastSeen: now });
    this.holdersCache = undefined;
    this.save();
    return true;
  }

  /** A takeover that forked a run still open elsewhere: both sessions are part of the run, in the same checkout. */
  copy(from: string, to: string, now: number = Date.now()): boolean {
    const meta = this.get(from);
    if (!meta || from === to || !isSessionId(to)) return false;
    this.set(to, meta, now);
    return true;
  }

  /**
   * Refresh `lastSeen` of listed sessions and forget the ones no adapter listed for 30 days, except
   * those whose worktree is still on disk (it stays discardable). Also retries a failed write.
   * Returns how many records were dropped.
   */
  prune(opts: { isListed: (id: string) => boolean; exists: (p: string) => boolean; now?: number }): number {
    const now = opts.now ?? Date.now();
    const keep = (e: Entry): boolean => !!e.worktree && opts.exists(e.worktree.path);
    let changed = false;
    let dropped = 0;
    for (const [id, e] of this.entries) {
      if (opts.isListed(id)) {
        if (now - e.lastSeen >= SEEN_RESOLUTION_MS) {
          e.lastSeen = now;
          changed = true;
        }
        continue;
      }
      if (now - e.lastSeen < META_FORGET_AFTER_MS || keep(e)) continue;
      this.entries.delete(id);
      dropped++;
      changed = true;
    }
    if (dropped) this.holdersCache = undefined;
    if (this.entries.size > MAX_ENTRIES) {
      const victims = [...this.entries]
        .filter(([id, e]) => !opts.isListed(id) && !keep(e))
        .sort((a, b) => a[1].lastSeen - b[1].lastSeen)
        .slice(0, this.entries.size - MAX_ENTRIES);
      for (const [id] of victims) {
        this.entries.delete(id);
        dropped++;
        changed = true;
      }
      this.holdersCache = undefined;
    }
    if (changed || this.writeFailed) this.save();
    return dropped;
  }

  /**
   * Persist. A failed write (disk full, read-only volume) keeps the records in memory, where they
   * still count for this run, and is retried with the next change or prune.
   */
  private save(): void {
    if (!this.file) return;
    const sessions: Record<string, Entry> = {};
    for (const [id, e] of this.entries) sessions[id] = e;
    try {
      writeFileAtomicSync(this.file, JSON.stringify({ version: 1, sessions }, null, 2) + '\n', 0o600);
      if (this.writeFailed) log.info(`saved ${this.file} again`);
      this.writeFailed = false;
    } catch (e) {
      if (!this.writeFailed) log.warn(`could not save ${this.file}; fan-out records are kept in memory for now`, e);
      this.writeFailed = true;
    }
  }
}
