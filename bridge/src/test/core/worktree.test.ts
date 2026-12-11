import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { BatonError } from '../../protocol.js';
import { createWorktree, ownedWorktree, removeWorktree, repoRoot, worktreeName } from '../../worktree.js';
import { tempDir } from './helpers.js';

// Real git, isolated from the user's configuration (each test file runs in its own process).
const scratch = tempDir('bt-wt-');
const gitConfig = path.join(scratch.dir, 'gitconfig');
fs.writeFileSync(gitConfig, '');
Object.assign(process.env, {
  GIT_CONFIG_GLOBAL: gitConfig,
  GIT_CONFIG_NOSYSTEM: '1',
  GIT_AUTHOR_NAME: 'Baton Test',
  GIT_AUTHOR_EMAIL: 'test@baton.invalid',
  GIT_COMMITTER_NAME: 'Baton Test',
  GIT_COMMITTER_EMAIL: 'test@baton.invalid',
});

const asRoot = typeof process.getuid === 'function' && process.getuid() === 0;

function git(cwd: string, ...args: string[]): string {
  return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

let n = 0;
/** A repository with a commit, a modified tracked file, an untracked file and an untracked folder. */
function makeRepo(name = `repo${n++}`): string {
  const repo = path.join(scratch.dir, name);
  fs.mkdirSync(path.join(repo, 'packages', 'api'), { recursive: true });
  git(repo, 'init', '-q', '-b', 'main');
  fs.writeFileSync(path.join(repo, 'README.md'), '# test\n');
  fs.writeFileSync(path.join(repo, 'packages', 'api', 'index.js'), 'export {};\n');
  fs.writeFileSync(path.join(repo, 'dirty.txt'), 'v1\n');
  git(repo, 'add', '-A');
  git(repo, 'commit', '-q', '-m', 'initial');
  fs.writeFileSync(path.join(repo, 'dirty.txt'), 'v2 uncommitted\n');
  fs.writeFileSync(path.join(repo, 'untracked.txt'), 'new\n');
  fs.mkdirSync(path.join(repo, 'build', 'out'), { recursive: true });
  return repo;
}

function worktreesOf(repo: string): string[] {
  return git(repo, 'worktree', 'list', '--porcelain')
    .split('\n')
    .filter((l) => l.startsWith('worktree '))
    .map((l) => l.slice('worktree '.length));
}

function branchExists(repo: string, branch: string): boolean {
  try {
    git(repo, 'show-ref', '--verify', '--quiet', `refs/heads/${branch}`);
    return true;
  } catch {
    return false;
  }
}

function isBaton(code: string): (e: unknown) => boolean {
  return (e: unknown) => e instanceof BatonError && e.code === code;
}

describe('git worktrees for fan-out runs', () => {
  let wtDir: string;

  before(() => {
    wtDir = path.join(scratch.dir, 'home', 'worktrees');
  });
  after(() => scratch.cleanup());

  it('checks out HEAD on a new baton/ branch; the dirty main checkout is left alone', async () => {
    const repo = makeRepo('app');
    const head = git(repo, 'rev-parse', 'HEAD');
    const { worktree, cwd } = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '3f2a9c1e-0' });
    const real = fs.realpathSync(wtDir);
    assert.equal(worktree.path, path.join(real, 'app-3f2a9c1e-0'));
    assert.equal(worktree.branch, 'baton/3f2a9c1e-0');
    assert.equal(worktree.baseBranch, 'main');
    assert.equal(worktree.repoPath, fs.realpathSync(repo));
    assert.equal(cwd, worktree.path);
    assert.equal(fs.statSync(wtDir).mode & 0o777, 0o700);
    // The checkout has the committed state only.
    assert.equal(fs.readFileSync(path.join(cwd, 'dirty.txt'), 'utf8'), 'v1\n');
    assert.equal(fs.existsSync(path.join(cwd, 'untracked.txt')), false);
    assert.equal(git(cwd, 'rev-parse', 'HEAD'), head);
    assert.equal(git(cwd, 'symbolic-ref', '--short', 'HEAD'), 'baton/3f2a9c1e-0');
    // The user's checkout keeps its uncommitted work and its branch.
    assert.equal(fs.readFileSync(path.join(repo, 'dirty.txt'), 'utf8'), 'v2 uncommitted\n');
    assert.ok(fs.existsSync(path.join(repo, 'untracked.txt')));
    assert.equal(git(repo, 'symbolic-ref', '--short', 'HEAD'), 'main');
    assert.ok(worktreesOf(repo).includes(worktree.path));
  });

  it('starts in the same subfolder, or the nearest one that exists in the checkout', async () => {
    const repo = makeRepo();
    const sub = await createWorktree({ cwd: path.join(repo, 'packages', 'api'), worktreesDir: wtDir, key: 'aaaa0001-0' });
    assert.equal(sub.cwd, path.join(sub.worktree.path, 'packages', 'api'));
    assert.equal(await repoRoot(path.join(repo, 'packages')), fs.realpathSync(repo));
    const untracked = await createWorktree({ cwd: path.join(repo, 'build', 'out'), worktreesDir: wtDir, key: 'aaaa0001-1' });
    assert.equal(untracked.cwd, untracked.worktree.path, 'build/ is not in the commit');
  });

  it('refuses folders outside a repository and repositories without commits', async () => {
    const plain = path.join(scratch.dir, 'plain');
    fs.mkdirSync(plain);
    await assert.rejects(createWorktree({ cwd: plain, worktreesDir: wtDir, key: 'bbbb0001-0' }), (e: unknown) => {
      assert.ok(isBaton('bad_request')(e));
      assert.match((e as Error).message, /Not a git repository/);
      return true;
    });
    const empty = path.join(scratch.dir, 'empty');
    fs.mkdirSync(empty);
    git(empty, 'init', '-q', '-b', 'main');
    await assert.rejects(createWorktree({ cwd: empty, worktreesDir: wtDir, key: 'bbbb0001-1' }), (e: unknown) => {
      assert.ok(isBaton('bad_request')(e));
      assert.match((e as Error).message, /no commits/);
      return true;
    });
    assert.equal(fs.existsSync(path.join(wtDir, 'empty-bbbb0001-1')), false);
    assert.equal(branchExists(empty, 'baton/bbbb0001-1'), false);
  });

  it('a run key that is taken is a conflict and changes nothing', async () => {
    const repo = makeRepo();
    const first = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: 'cccc0001-0' });
    fs.writeFileSync(path.join(first.worktree.path, 'work.txt'), 'agent output\n');
    await assert.rejects(createWorktree({ cwd: repo, worktreesDir: wtDir, key: 'cccc0001-0' }), isBaton('conflict'));
    assert.equal(fs.readFileSync(path.join(first.worktree.path, 'work.txt'), 'utf8'), 'agent output\n');
    git(repo, 'branch', 'baton/cccc0001-1');
    await assert.rejects(createWorktree({ cwd: repo, worktreesDir: wtDir, key: 'cccc0001-1' }), isBaton('conflict'));
    assert.equal(fs.existsSync(path.join(fs.realpathSync(wtDir), worktreeName(repo, 'cccc0001-1'))), false);
  });

  it("does not run the repository's hooks", async () => {
    const repo = makeRepo();
    const marker = path.join(scratch.dir, 'hook-ran');
    const hook = path.join(repo, '.git', 'hooks', 'post-checkout');
    fs.mkdirSync(path.dirname(hook), { recursive: true });
    fs.writeFileSync(hook, `#!/bin/sh\ntouch '${marker}'\n`, { mode: 0o755 });
    git(repo, 'checkout', '-q', '-b', 'probe');
    assert.ok(fs.existsSync(marker), 'the hook works for a normal checkout');
    fs.rmSync(marker);
    git(repo, 'checkout', '-q', 'main');
    fs.rmSync(marker, { force: true });
    await createWorktree({ cwd: repo, worktreesDir: wtDir, key: 'dddd0001-0' });
    assert.equal(fs.existsSync(marker), false);
  });

  it('records no base branch for a detached HEAD, and makes odd folder names path-safe', async () => {
    const repo = makeRepo('my odd.repo');
    git(repo, 'checkout', '-q', '--detach');
    const { worktree } = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: 'eeee0001-0' });
    assert.equal(worktree.baseBranch, undefined);
    assert.equal(path.basename(worktree.path), 'my-odd.repo-eeee0001-0');
    assert.equal(worktreeName('/x/.hidden', 'k-0'), 'hidden-k-0');
    assert.equal(worktreeName('/', 'k-0'), 'repo-k-0');
  });

  it('runs of one fan-out can be created at the same time in one repository', async () => {
    const repo = makeRepo();
    const made = await Promise.all([0, 1, 2, 3].map((i) => createWorktree({ cwd: repo, worktreesDir: wtDir, key: `ffff0001-${i}` })));
    assert.equal(new Set(made.map((m) => m.worktree.path)).size, 4);
    for (const m of made) {
      assert.ok(branchExists(repo, m.worktree.branch));
      assert.ok(fs.existsSync(path.join(m.worktree.path, 'README.md')));
    }
    assert.equal(worktreesOf(repo).length, 5);
  });

  it('removes a worktree with its changes; the branch only when asked', async () => {
    const repo = makeRepo();
    const a = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '11110001-0' });
    fs.writeFileSync(path.join(a.worktree.path, 'README.md'), 'changed by the agent\n');
    fs.writeFileSync(path.join(a.worktree.path, 'new-file.txt'), 'untracked\n');
    const kept = await removeWorktree(a.worktree, { worktreesDir: wtDir, deleteBranch: false });
    assert.deepEqual(kept, { removed: true, branchDeleted: false });
    assert.equal(fs.existsSync(a.worktree.path), false);
    assert.ok(!worktreesOf(repo).includes(a.worktree.path));
    assert.ok(branchExists(repo, a.worktree.branch), 'the branch stays');

    const b = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '11110001-1' });
    git(b.worktree.path, 'commit', '-q', '--allow-empty', '-m', 'agent work');
    const gone = await removeWorktree(b.worktree, { worktreesDir: wtDir, deleteBranch: true });
    assert.deepEqual(gone, { removed: true, branchDeleted: true });
    assert.equal(branchExists(repo, b.worktree.branch), false, 'deleted although not merged');
    assert.ok(branchExists(repo, 'main'));

    // Discarding again is harmless.
    assert.deepEqual(await removeWorktree(b.worktree, { worktreesDir: wtDir, deleteBranch: true }), { removed: false, branchDeleted: false });
  });

  it('removes the folder even when the repository is gone', async () => {
    const repo = makeRepo();
    const { worktree } = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '22220001-0' });
    fs.rmSync(repo, { recursive: true, force: true });
    const res = await removeWorktree(worktree, { worktreesDir: wtDir, deleteBranch: true });
    assert.equal(res.removed, true);
    assert.equal(res.branchDeleted, false);
    assert.match(res.branchError ?? '', /is gone/);
    assert.equal(fs.existsSync(worktree.path), false);
  });

  it('never touches anything but a folder directly inside the worktrees folder', async () => {
    const repo = makeRepo();
    const { worktree } = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '33330001-0' });
    const real = fs.realpathSync(wtDir);
    const refused = (e: unknown) => e instanceof BatonError && /not one of Baton's worktrees/.test(e.message);
    await assert.rejects(removeWorktree({ ...worktree, path: repo }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    await assert.rejects(removeWorktree({ ...worktree, path: wtDir }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    await assert.rejects(removeWorktree({ ...worktree, path: path.join(worktree.path, 'packages') }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    await assert.rejects(removeWorktree({ ...worktree, path: `${real}/../${path.basename(repo)}` }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    await assert.rejects(removeWorktree({ ...worktree, path: 'relative/x-1' }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    // A symlink planted in the worktrees folder is not followed.
    const link = path.join(real, 'planted-0');
    fs.symlinkSync(repo, link);
    await assert.rejects(removeWorktree({ ...worktree, path: link }, { worktreesDir: wtDir, deleteBranch: false }), refused);
    assert.ok(fs.existsSync(path.join(repo, 'README.md')), 'the repository is intact');
    assert.ok(fs.existsSync(worktree.path), 'and so is the real worktree');
    // Only baton/ branches are ever deleted.
    const res = await removeWorktree({ ...worktree, branch: 'main' }, { worktreesDir: wtDir, deleteBranch: true });
    assert.match(res.branchError ?? '', /not a branch Baton created/);
    assert.ok(branchExists(repo, 'main'));
    assert.ok(branchExists(repo, worktree.branch));
  });

  it("leaves the repository's other worktrees alone, also those whose folder is missing (a disk that is not mounted)", async () => {
    const repo = makeRepo();
    const disk = path.join(scratch.dir, `disk${n++}`);
    const mine = path.join(disk, 'feature');
    fs.mkdirSync(disk);
    git(repo, 'worktree', 'add', '-q', '-b', 'feature', mine);
    fs.writeFileSync(path.join(mine, 'staged.txt'), 'staged work\n');
    git(mine, 'add', 'staged.txt');
    const mineReal = fs.realpathSync(mine);
    const unmounted = `${disk}-unmounted`;
    fs.renameSync(disk, unmounted);

    // Meanwhile Baton discards runs of the repository: removed by git, by hand when git cannot, or gone already.
    const a = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '55550001-0' });
    assert.deepEqual(await removeWorktree(a.worktree, { worktreesDir: wtDir, deleteBranch: true }), { removed: true, branchDeleted: true });
    const b = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '55550001-1' });
    fs.writeFileSync(path.join(b.worktree.path, '.git'), 'gitdir: /nowhere\n'); // git refuses to remove a damaged checkout
    assert.deepEqual(await removeWorktree(b.worktree, { worktreesDir: wtDir, deleteBranch: true }), { removed: true, branchDeleted: true });
    const c = await createWorktree({ cwd: repo, worktreesDir: wtDir, key: '55550001-2' });
    fs.rmSync(c.worktree.path, { recursive: true, force: true });
    assert.deepEqual(await removeWorktree(c.worktree, { worktreesDir: wtDir, deleteBranch: true }), { removed: false, branchDeleted: true });
    // And a run whose checkout could not be created (root could write the folder anyway).
    if (!asRoot) {
      fs.chmodSync(fs.realpathSync(wtDir), 0o500);
      try {
        await assert.rejects(createWorktree({ cwd: repo, worktreesDir: wtDir, key: '55550001-3' }), isBaton('internal'));
      } finally {
        fs.chmodSync(fs.realpathSync(wtDir), 0o700);
      }
      assert.equal(branchExists(repo, 'baton/55550001-3'), false);
    }

    fs.renameSync(unmounted, disk);
    assert.deepEqual(worktreesOf(repo).slice(1), [mineReal], "only the user's own worktree is left, still registered");
    assert.equal(git(mine, 'status', '--porcelain'), 'A  staged.txt', 'with its index');
  });

  it('reports a recorded worktree that is already gone as not present', async () => {
    const res = await ownedWorktree(path.join(wtDir, 'gone-44440001-0'), wtDir);
    assert.equal(res.present, false);
    const missingRoot = await ownedWorktree(path.join(scratch.dir, 'no-such-home', 'worktrees', 'x-0'), path.join(scratch.dir, 'no-such-home', 'worktrees'));
    assert.equal(missingRoot.present, false);
  });
});
