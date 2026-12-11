/**
 * Git worktrees for isolated fan-out runs (docs/PROTOCOL.md §6). Every git call is an `execFile` with
 * an argument array (never a shell), without prompts and with the repository's hooks switched off.
 * Removal only ever touches a directory directly inside the bridge's worktrees folder, and only `baton/`
 * branches are deleted.
 */
import { execFile } from 'node:child_process';
import { promises as fs } from 'node:fs';
import path from 'node:path';
import { log } from './log.js';
import { BatonError, type Worktree } from './protocol.js';
import { RUN_BRANCH_RE } from './session-meta.js';

export interface GitOutput {
  stdout: string;
  stderr: string;
}

export class GitError extends Error {
  constructor(
    message: string,
    readonly exitCode: number | undefined,
    readonly stderr: string,
    /** The `git` binary was not found. */
    readonly missing = false,
  ) {
    super(message);
    this.name = 'GitError';
  }
}

const QUERY_TIMEOUT_MS = 30_000;
/** Checking out a large repository can take a while. */
const CHECKOUT_TIMEOUT_MS = 5 * 60_000;
/** Folder names Baton creates: `<repo>-<group8>-<index>`. */
const WORKTREE_NAME_RE = /^[A-Za-z0-9_][A-Za-z0-9._-]*$/;
const KEY_RE = /^[A-Za-z0-9_][A-Za-z0-9_-]*$/;
/** Git variables that would point every command at another repository than the one asked for. */
const REPO_ENV = [
  'GIT_DIR',
  'GIT_WORK_TREE',
  'GIT_INDEX_FILE',
  'GIT_COMMON_DIR',
  'GIT_OBJECT_DIRECTORY',
  'GIT_ALTERNATE_OBJECT_DIRECTORIES',
  'GIT_NAMESPACE',
  'GIT_PREFIX',
  'GIT_QUARANTINE_PATH',
];
/** A hooks folder that holds no hooks: `post-checkout` and friends of the repository do not run. */
const NO_HOOKS = ['-c', `core.hooksPath=${process.platform === 'win32' ? 'NUL' : '/dev/null'}`];

function gitEnv(): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = { ...process.env, GIT_TERMINAL_PROMPT: '0' };
  for (const k of REPO_ENV) delete env[k];
  return env;
}

function firstLine(s: string): string {
  return (
    s
      .split('\n')
      .map((l) => l.replace(/^(fatal|error):\s*/, '').trim())
      .find((l) => l.length > 0) ?? ''
  ).slice(0, 300);
}

/** Run git in `cwd`. Rejects with GitError (exit code, first line of stderr). */
export function git(args: string[], cwd: string, timeoutMs = QUERY_TIMEOUT_MS): Promise<GitOutput> {
  const sub = args.find((a, i) => !a.startsWith('-') && args[i - 1] !== '-c') ?? 'git';
  return new Promise((resolve, reject) => {
    execFile(
      'git',
      args,
      { cwd, env: gitEnv(), timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024, windowsHide: true, encoding: 'utf8' },
      (err, stdout, stderr) => {
        if (!err) {
          resolve({ stdout, stderr });
          return;
        }
        const e = err as NodeJS.ErrnoException & { code?: number | string; killed?: boolean };
        if (e.code === 'ENOENT') {
          reject(new GitError('git is not installed on this computer', undefined, '', true));
          return;
        }
        const detail = firstLine(stderr) || (e.killed ? 'timed out' : e.message);
        reject(new GitError(`git ${sub}: ${detail}`, typeof e.code === 'number' ? e.code : undefined, stderr));
      },
    );
  });
}

function missingGit(e: unknown): boolean {
  return e instanceof GitError && e.missing;
}

function noGit(): BatonError {
  return new BatonError('unsupported', 'git is not installed on this computer');
}

async function isDir(p: string): Promise<boolean> {
  try {
    return (await fs.stat(p)).isDirectory();
  } catch {
    return false;
  }
}

async function exists(p: string): Promise<boolean> {
  try {
    await fs.lstat(p);
    return true;
  } catch {
    return false;
  }
}

/** Top folder of the git work tree that contains `cwd` (symlinks resolved), or why there is none. */
async function findRepo(cwd: string): Promise<{ root?: string; detail?: string }> {
  let top: string;
  try {
    top = (await git(['rev-parse', '--show-toplevel'], cwd)).stdout.replace(/\r?\n$/, '');
  } catch (e) {
    if (missingGit(e)) throw noGit();
    return { detail: e instanceof GitError ? firstLine(e.stderr) : undefined };
  }
  if (!top || !path.isAbsolute(top)) return {};
  return { root: await fs.realpath(top).catch(() => top) };
}

/** Top folder of the git work tree that contains `cwd` (symlinks resolved), or undefined. */
export async function repoRoot(cwd: string): Promise<string | undefined> {
  return (await findRepo(cwd)).root;
}

async function branchExists(repo: string, branch: string): Promise<boolean> {
  try {
    await git(['show-ref', '--verify', '--quiet', `refs/heads/${branch}`], repo);
    return true;
  } catch (e) {
    if (missingGit(e)) throw noGit();
    return false;
  }
}

const repoLocks = new Map<string, Promise<void>>();

/** Run `fn` with no other worktree change of this bridge running in the same repository. */
export async function withRepoLock<T>(repo: string, fn: () => Promise<T>): Promise<T> {
  const prev = repoLocks.get(repo) ?? Promise.resolve();
  let release!: () => void;
  const mine = new Promise<void>((resolve) => (release = resolve));
  const tail = prev.then(() => mine);
  repoLocks.set(repo, tail);
  try {
    await prev;
    return await fn();
  } finally {
    release();
    if (repoLocks.get(repo) === tail) repoLocks.delete(repo);
  }
}

/** `<repo>-<key>`: the repository's folder name (made path-safe) and the run key. */
export function worktreeName(repo: string, key: string): string {
  const base =
    path
      .basename(repo)
      .replace(/[^A-Za-z0-9._-]+/g, '-')
      .replace(/^[.-]+/, '')
      .slice(0, 40) || 'repo';
  return `${base}-${key}`;
}

/** The requested folder's counterpart inside the new checkout (its nearest existing ancestor there). */
async function mapIntoWorktree(repo: string, requested: string, wtPath: string): Promise<string> {
  const real = await fs.realpath(requested).catch(() => path.resolve(requested));
  const rel = path.relative(repo, real);
  if (!rel || rel === '..' || rel.startsWith(`..${path.sep}`) || path.isAbsolute(rel)) return wtPath;
  for (let dir = path.join(wtPath, rel); dir.startsWith(wtPath + path.sep); dir = path.dirname(dir)) {
    if (await isDir(dir)) return dir;
  }
  return wtPath;
}

export interface CreatedWorktree {
  worktree: Worktree;
  /** Where the run starts: the requested folder's counterpart inside the checkout. */
  cwd: string;
}

/**
 * Create `<worktreesDir>/<repo>-<key>` on a new branch `baton/<key>` from the current HEAD of the
 * repository that contains `cwd`. Uncommitted changes of that checkout stay where they are. Fails with
 * `bad_request` outside a repository or in one without commits, and with `conflict` when the folder or
 * the branch already exists. Nothing is left behind when it fails.
 */
export async function createWorktree(opts: { cwd: string; worktreesDir: string; key: string }): Promise<CreatedWorktree> {
  if (!KEY_RE.test(opts.key)) throw new Error(`invalid worktree key ${JSON.stringify(opts.key)}`);
  const { root: repo, detail } = await findRepo(opts.cwd);
  if (!repo) {
    // git's own words when it is something else than "not a git repository" (e.g. dubious ownership).
    const why = detail && !/not a git repository/i.test(detail) ? ` (${detail})` : '';
    throw new BatonError('bad_request', `Not a git repository: ${opts.cwd}${why}`);
  }
  const branch = `baton/${opts.key}`;
  return withRepoLock(repo, async () => {
    let head: string;
    try {
      head = (await git(['rev-parse', '--verify', '--quiet', 'HEAD^{commit}'], repo)).stdout.trim();
    } catch (e) {
      if (missingGit(e)) throw noGit();
      head = '';
    }
    if (!/^[0-9a-f]{7,64}$/.test(head)) throw new BatonError('bad_request', `The git repository has no commits yet: ${repo}`);
    const baseBranch = await git(['symbolic-ref', '--quiet', '--short', 'HEAD'], repo).then(
      (o) => o.stdout.trim() || undefined,
      () => undefined, // detached HEAD
    );
    await fs.mkdir(opts.worktreesDir, { recursive: true, mode: 0o700 });
    const root = await fs.realpath(opts.worktreesDir);
    const wtPath = path.join(root, worktreeName(repo, opts.key));
    if (await exists(wtPath)) throw new BatonError('conflict', `A worktree for this run already exists: ${wtPath}`);
    if (await branchExists(repo, branch)) throw new BatonError('conflict', `Branch ${branch} already exists in ${repo}`);
    try {
      await git([...NO_HOOKS, 'worktree', 'add', '-b', branch, wtPath, head], repo, CHECKOUT_TIMEOUT_MS);
    } catch (e) {
      // git removes a half-made checkout itself but keeps the branch that `-b` made first; neither existed before.
      if (await exists(wtPath)) await fs.rm(wtPath, { recursive: true, force: true }).catch(() => undefined);
      await forgetCheckout(repo, wtPath);
      if (await branchExists(repo, branch).catch(() => false)) await git(['branch', '-D', branch], repo).catch(() => undefined);
      if (missingGit(e)) throw noGit();
      throw new BatonError('internal', `Could not create a worktree: ${e instanceof Error ? e.message : String(e)}`);
    }
    const worktree: Worktree = { path: wtPath, branch, repoPath: repo };
    if (baseBranch) worktree.baseBranch = baseBranch;
    return { worktree, cwd: await mapIntoWorktree(repo, opts.cwd, wtPath) };
  });
}

function notOurs(p: string): BatonError {
  return new BatonError('internal', `Refusing to remove ${p}: it is not one of Baton's worktrees`);
}

/**
 * Where a recorded worktree is on disk, after checking that it is a folder directly inside the
 * worktrees folder (compared with symlinks resolved, so neither `..` nor a symlinked parent can point
 * anywhere else). `present: false` when it is gone already.
 */
export async function ownedWorktree(p: string, worktreesDir: string): Promise<{ target: string; present: boolean }> {
  if (typeof p !== 'string' || !path.isAbsolute(p)) throw notOurs(String(p));
  const resolved = path.resolve(p);
  const name = path.basename(resolved);
  if (!WORKTREE_NAME_RE.test(name)) throw notOurs(p);
  const root = path.resolve(worktreesDir);
  const realRoot = await fs.realpath(root).catch(() => undefined);
  const parent = path.dirname(resolved);
  const realParent = await fs.realpath(parent).catch(() => undefined);
  const inside = parent === root || (realRoot !== undefined && (parent === realRoot || realParent === realRoot));
  if (!inside) throw notOurs(p);
  if (realRoot === undefined) return { target: resolved, present: false };
  const target = path.join(realRoot, name);
  let st;
  try {
    st = await fs.lstat(target);
  } catch {
    return { target, present: false };
  }
  if (st.isSymbolicLink() || !st.isDirectory()) throw notOurs(p);
  return { target, present: true };
}

export interface RemoveResult {
  /** The checkout was on disk and is gone now. */
  removed: boolean;
  branchDeleted: boolean;
  /** Why the branch was kept although its deletion was asked for. */
  branchError?: string;
}

/**
 * Make the repository forget the checkout that was at `target` (its folder is gone): git's own record of it,
 * `<git dir>/worktrees/<id>`, found by the path that record points back at. Never `git worktree prune`, which
 * would also drop the records of the user's own worktrees whose folders are missing right now (on a disk that
 * is not mounted, say), and with them those checkouts' index and HEAD. Never throws.
 */
async function forgetCheckout(repo: string, target: string): Promise<void> {
  try {
    // git 2.21 and later do it themselves once the folder is gone (and say "not a working tree" when it never was one).
    await git(['worktree', 'remove', '--force', target], repo);
    return;
  } catch (e) {
    log.debug(`git worktree remove of the gone ${target} failed; looking for its record`, e instanceof Error ? e.message : e);
  }
  try {
    const common = path.resolve(repo, (await git(['rev-parse', '--git-common-dir'], repo)).stdout.replace(/\r?\n$/, ''));
    const records = path.join(common, 'worktrees');
    const want = path.join(target, '.git');
    for (const id of await fs.readdir(records)) {
      const dir = path.join(records, id);
      const pointsAt = await fs.readFile(path.join(dir, 'gitdir'), 'utf8').then(
        (t) => t.trim(),
        () => '',
      );
      if (!pointsAt || path.resolve(dir, pointsAt) !== want) continue;
      const st = await fs.lstat(dir);
      if (st.isDirectory() && !st.isSymbolicLink()) await fs.rm(dir, { recursive: true, force: true });
    }
  } catch (e) {
    log.debug(`could not clear git's record of ${target}`, e instanceof Error ? e.message : e);
  }
}

/**
 * Remove a run's worktree (`git worktree remove --force`, or deleting the folder when git cannot,
 * e.g. because the repository is gone) and, when asked, its `baton/` branch. Only folders directly
 * inside `worktreesDir` are ever touched; anything else throws. In the repository only this
 * checkout's own record and branch change: other worktrees are left alone, missing or not.
 */
export async function removeWorktree(wt: Worktree, opts: { worktreesDir: string; deleteBranch: boolean }): Promise<RemoveResult> {
  const { target, present } = await ownedWorktree(wt.path, opts.worktreesDir);
  const repo = (await isDir(wt.repoPath)) ? wt.repoPath : undefined;
  const run = async (): Promise<RemoveResult> => {
    let removedByGit = false;
    if (repo && present) {
      try {
        await git(['worktree', 'remove', '--force', target], repo, CHECKOUT_TIMEOUT_MS);
        removedByGit = true;
      } catch (e) {
        log.debug(`git worktree remove failed for ${target}; deleting the folder`, e instanceof Error ? e.message : e);
      }
    }
    if (!removedByGit) {
      // A run that was just stopped may still be finishing a write: retry briefly.
      if (present && (await exists(target))) await fs.rm(target, { recursive: true, force: true, maxRetries: 3, retryDelay: 100 });
      if (repo) await forgetCheckout(repo, target);
    }
    const result: RemoveResult = { removed: present, branchDeleted: false };
    if (!opts.deleteBranch) return result;
    if (!RUN_BRANCH_RE.test(wt.branch)) {
      result.branchError = `${wt.branch} is not a branch Baton created`;
    } else if (!repo) {
      result.branchError = `the repository ${wt.repoPath} is gone`;
    } else if (await branchExists(repo, wt.branch).catch(() => false)) {
      try {
        await git(['branch', '-D', wt.branch], repo);
        result.branchDeleted = true;
      } catch (e) {
        result.branchError = e instanceof GitError ? firstLine(e.stderr) || e.message : String(e);
      }
    }
    return result;
  };
  return repo ? withRepoLock(repo, run) : run();
}
