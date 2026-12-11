import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { BatonError, type HelloResult, type Session, type TranscriptItem } from '../../protocol.js';
import { SessionMetaStore } from '../../session-meta.js';
import { createWorktree } from '../../worktree.js';
import { FakeAdapter, TestClient, makeSession, pairDevice, startTestBridge, tempDir, type TestBridge } from './helpers.js';

const HELLO = { protocol: 1, client: { name: 'Baton', version: '1.0.0', platform: 'android', device: 'Pixel 10 Pro' } };

// Real git, isolated from the user's configuration (each test file runs in its own process).
const scratch = tempDir('bt-fo-');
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

function git(cwd: string, ...args: string[]): string {
  return execFileSync('git', args, { cwd, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();
}

let repos = 0;
function makeRepo(): string {
  const repo = path.join(scratch.dir, `repo${repos++}`);
  fs.mkdirSync(path.join(repo, 'packages', 'api'), { recursive: true });
  git(repo, 'init', '-q', '-b', 'main');
  fs.writeFileSync(path.join(repo, 'packages', 'api', 'index.js'), 'export {};\n');
  git(repo, 'add', '-A');
  git(repo, 'commit', '-q', '-m', 'initial');
  return repo;
}

function branchExists(repo: string, branch: string): boolean {
  try {
    git(repo, 'show-ref', '--verify', '--quiet', `refs/heads/${branch}`);
    return true;
  } catch {
    return false;
  }
}

const sessionOf = (e: { data: unknown }) => (e.data as { session: Session }).session;

after(() => scratch.cleanup());

describe('fan-out over the protocol', () => {
  let t: TestBridge;
  let c: TestClient;
  let token: string;
  let url: string;

  before(async () => {
    t = await startTestBridge({ codex: new FakeAdapter('codex', []) });
    url = `ws://127.0.0.1:${t.bridge.port}/ws`;
    ({ token } = await pairDevice(t.bridge));
    c = await TestClient.connect(url, token);
    await c.call('hello', HELLO);
  });
  after(async () => {
    c.close();
    await t.stop();
  });

  it('runs one task on two agents: an isolated worktree run and a plain run, both tagged with the group', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), label: 'Add a health endpoint', size: 2 };
    const g8 = group.id.slice(0, 8);
    const cwd = path.join(repo, 'packages', 'api');

    const a = await c.call<{ session: Session }>('session.start', {
      agent: 'claude',
      cwd,
      prompt: 'Add a health endpoint',
      group: { ...group, index: 0 },
      isolate: 'worktree',
    });
    const wtRoot = fs.realpathSync(path.join(t.home, 'worktrees'));
    const wtPath = path.join(wtRoot, `${path.basename(repo)}-${g8}-0`);
    assert.deepEqual(a.session.group, { ...group, index: 0 });
    assert.deepEqual(a.session.worktree, { path: wtPath, branch: `baton/${g8}-0`, baseBranch: 'main', repoPath: fs.realpathSync(repo) });
    assert.equal(a.session.capabilities.discardWorktree, true);
    assert.equal(a.session.cwd, path.join(wtPath, 'packages', 'api'), 'same subfolder, inside the checkout');
    assert.equal(t.claude.startCalls.at(-1)?.cwd, path.join(wtPath, 'packages', 'api'));
    assert.equal(t.claude.startCalls.at(-1)?.prompt, 'Add a health endpoint');
    assert.ok(fs.existsSync(path.join(wtPath, 'packages', 'api', 'index.js')));
    assert.ok(branchExists(repo, `baton/${g8}-0`));

    const b = await c.call<{ session: Session }>('session.start', {
      agent: 'codex',
      cwd,
      prompt: 'Add a health endpoint',
      group: { ...group, index: 1 },
      isolate: 'none',
    });
    assert.deepEqual(b.session.group, { ...group, index: 1 });
    assert.equal(b.session.worktree, undefined);
    assert.equal(b.session.cwd, cwd);
    assert.equal('discardWorktree' in b.session.capabilities, false);

    // Every way a phone learns about sessions carries the group.
    await c.waitForEvent('session.updated', (e) => sessionOf(e).id === a.session.id && !!sessionOf(e).worktree);
    await c.waitForEvent('session.updated', (e) => sessionOf(e).id === b.session.id && !!sessionOf(e).group);
    const list = await c.call<{ sessions: Session[] }>('sessions.list');
    assert.equal(list.sessions.find((s) => s.id === a.session.id)?.worktree?.path, wtPath);
    assert.equal(list.sessions.find((s) => s.id === b.session.id)?.group?.index, 1);
    const hello = await c.call<HelloResult>('hello', HELLO);
    assert.equal(hello.sessions.find((s) => s.id === a.session.id)?.group?.id, group.id);
    const sub = await c.call<{ session: Session; items: TranscriptItem[] }>('session.subscribe', { sessionId: a.session.id });
    assert.equal(sub.session.worktree?.branch, `baton/${g8}-0`);

    // Persisted per session, private to the user.
    const file = path.join(t.home, 'session-meta.json');
    assert.equal(fs.statSync(file).mode & 0o777, 0o600);
    const stored = SessionMetaStore.load(file);
    assert.equal(stored.get(a.session.id)?.worktree?.path, wtPath);
    assert.equal(stored.get(b.session.id)?.group?.index, 1);
  });

  it('a single isolated run without a group gets a worktree of its own', async () => {
    const repo = makeRepo();
    const res = await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'Try it', isolate: 'worktree' });
    assert.equal(res.session.group, undefined);
    assert.match(res.session.worktree?.branch ?? '', /^baton\/[0-9a-f]{8}-0$/);
    assert.equal(res.session.projectName, path.basename(repo), 'named after the repository, not the checkout folder');
  });

  it('refuses bad fan-out requests before anything is created', async () => {
    const repo = makeRepo();
    const plain = path.join(scratch.dir, 'not-a-repo');
    fs.mkdirSync(plain, { recursive: true });
    const starts = t.claude.startCalls.length;
    const group = { id: randomUUID(), index: 0, size: 2 };
    const notRepo = await c.request('session.start', { agent: 'claude', cwd: plain, prompt: 'x', group, isolate: 'worktree' });
    assert.equal(!notRepo.ok && notRepo.error.code, 'bad_request');
    assert.match(!notRepo.ok ? notRepo.error.message : '', /not a git repository/i);
    for (const params of [
      { group: { ...group, index: 2 } },
      { group: { ...group, id: '../../../etc' } },
      { group: { ...group, size: 1.5 } },
      { group: 'g1' },
      { isolate: 'container' },
      { ultracode: 'yes' },
    ]) {
      const res = await c.request('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree', ...params });
      assert.equal(!res.ok && res.error.code, 'bad_request', JSON.stringify(params));
    }
    assert.equal(t.claude.startCalls.length, starts, 'no agent was started');
    assert.deepEqual(fs.readdirSync(path.join(t.home, 'worktrees')).filter((n) => n.startsWith(path.basename(repo))), []);
  });

  it('a run that fails to start leaves no worktree, branch or record behind', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), index: 0, size: 3 };
    t.claude.startImpl = async () => {
      throw new BatonError('agent_unavailable', 'Claude Code could not start');
    };
    try {
      const res = await c.request('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' });
      assert.equal(!res.ok && res.error.code, 'agent_unavailable');
    } finally {
      t.claude.startImpl = undefined;
    }
    const g8 = group.id.slice(0, 8);
    assert.equal(fs.existsSync(path.join(t.home, 'worktrees', `${path.basename(repo)}-${g8}-0`)), false);
    assert.equal(branchExists(repo, `baton/${g8}-0`), false);
    assert.equal(git(repo, 'worktree', 'list', '--porcelain').split('\n').filter((l) => l.startsWith('worktree ')).length, 1);
    // A retry with the same group and index works.
    const ok = await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' });
    assert.equal(ok.session.worktree?.branch, `baton/${g8}-0`);
    // A second start of the same run is a conflict (the phone retried after a timeout, say).
    const again = await c.request('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' });
    assert.equal(!again.ok && again.error.code, 'conflict');
  });

  it('discardWorktree stops a live run, removes its checkout, keeps its group, and deletes the branch only when asked', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), index: 0, size: 2 };
    const g8 = group.id.slice(0, 8);
    const a = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' })).session;
    const b = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group: { ...group, index: 1 }, isolate: 'worktree' })).session;
    fs.writeFileSync(path.join(a.worktree!.path, 'scratch.txt'), 'uncommitted agent work\n');

    await c.call('session.discardWorktree', { sessionId: a.id, deleteBranch: false });
    assert.ok(t.claude.stopped.includes(a.nativeId), 'the live run was stopped first');
    assert.equal(fs.existsSync(a.worktree!.path), false);
    assert.ok(branchExists(repo, `baton/${g8}-0`), 'branch kept');
    const updated = await c.waitForEvent('session.updated', (e) => sessionOf(e).id === a.id && !sessionOf(e).worktree);
    assert.deepEqual(sessionOf(updated).group, group, 'still part of the fan-out');
    assert.equal('discardWorktree' in sessionOf(updated).capabilities, false);
    const twice = await c.request('session.discardWorktree', { sessionId: a.id, deleteBranch: true });
    assert.equal(!twice.ok && twice.error.code, 'unsupported');

    await c.call('session.discardWorktree', { sessionId: b.id, deleteBranch: true });
    assert.equal(fs.existsSync(b.worktree!.path), false);
    assert.equal(branchExists(repo, `baton/${g8}-1`), false, 'branch deleted');
    assert.equal(SessionMetaStore.load(path.join(t.home, 'session-meta.json')).get(b.id)?.worktree, undefined);

    const unknown = await c.request('session.discardWorktree', { sessionId: 'claude:nope', deleteBranch: false });
    assert.equal(!unknown.ok && unknown.error.code, 'not_found');
    const noWorktree = await c.request('session.discardWorktree', { sessionId: 'claude:s1', deleteBranch: false });
    assert.equal(!noWorktree.ok && noWorktree.error.code, 'unsupported');
    const badParam = await c.request('session.discardWorktree', { sessionId: b.id, deleteBranch: 'yes' });
    assert.equal(!badParam.ok && badParam.error.code, 'bad_request');
  });

  it('refuses to discard the worktree of a run that is open elsewhere', async () => {
    const repo = makeRepo();
    const { worktree, cwd } = await createWorktree({ cwd: repo, worktreesDir: t.bridge.worktreesDir, key: 'abcd1234-0' });
    const hub = t.claude.hub!;
    const observed = makeSession('claude', 'terminal-run', {
      cwd,
      control: 'observed',
      origin: 'cli',
      status: 'idle',
      capabilities: { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false },
    });
    hub.upsertSession(observed);
    hub.setSessionMeta(observed.id, { worktree });
    const s = await c.waitForEvent('session.updated', (e) => sessionOf(e).id === observed.id && !!sessionOf(e).worktree);
    assert.equal(sessionOf(s).capabilities.discardWorktree, false);
    const res = await c.request('session.discardWorktree', { sessionId: observed.id, deleteBranch: true });
    assert.equal(!res.ok && res.error.code, 'not_controllable');
    assert.ok(fs.existsSync(worktree.path), 'nothing was removed');
    assert.ok(branchExists(repo, worktree.branch));
  });

  it('refuses to discard a run while another session works in its checkout, and stops nothing', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), index: 0, size: 2 };
    const run = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' })).session;
    const wt = run.worktree!;
    assert.equal(run.capabilities.discardWorktree, true);
    const hub = t.claude.hub!;
    const observedCaps = { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false };
    // `codex` opened by hand in a subfolder of the run's checkout.
    const term = makeSession('codex', `term-${randomUUID().slice(0, 8)}`, { cwd: path.join(wt.path, 'packages'), control: 'observed', origin: 'cli', status: 'running', capabilities: observedCaps });
    hub.upsertSession(term);
    await c.waitForEvent('session.updated', (e) => sessionOf(e).id === run.id && sessionOf(e).capabilities.discardWorktree === false);
    const stops = t.claude.stopped.length;
    const res = await c.request('session.discardWorktree', { sessionId: run.id, deleteBranch: true });
    assert.equal(!res.ok && res.error.code, 'not_controllable');
    assert.match(!res.ok ? res.error.message : '', /Another session is still working in this worktree/);
    assert.equal(t.claude.stopped.length, stops, 'the run was not stopped');
    assert.ok(fs.existsSync(path.join(wt.path, 'packages', 'api', 'index.js')));
    assert.ok(branchExists(repo, wt.branch));

    // The same folder reached through a symlink counts too.
    hub.upsertSession({ ...term, control: 'history', status: 'ended' });
    const link = path.join(scratch.dir, `link-${randomUUID().slice(0, 8)}`);
    fs.symlinkSync(wt.path, link);
    const viaLink = makeSession('codex', `term-${randomUUID().slice(0, 8)}`, { cwd: link, control: 'observed', origin: 'cli', status: 'idle', capabilities: observedCaps });
    hub.upsertSession(viaLink);
    const again = await c.request('session.discardWorktree', { sessionId: run.id, deleteBranch: true });
    assert.equal(!again.ok && again.error.code, 'not_controllable');
    assert.equal(t.claude.stopped.length, stops);
    assert.ok(fs.existsSync(wt.path));

    // Once nothing else works there, the run's worktree can go (the run is stopped first).
    hub.upsertSession({ ...viaLink, control: 'history', status: 'ended' });
    assert.equal(hub.getSession(run.id)?.capabilities.discardWorktree, true);
    await c.call('session.discardWorktree', { sessionId: run.id, deleteBranch: true });
    assert.ok(t.claude.stopped.includes(run.nativeId));
    assert.equal(fs.existsSync(wt.path), false);
    assert.equal(branchExists(repo, wt.branch), false);
    const after = hub.getSession(run.id)!;
    assert.deepEqual(after.group, group);
    assert.equal(after.projectName, path.basename(repo), 'still named after the repository, not the checkout folder');
  });

  it('a takeover that forks a run still open in a terminal keeps its checkout from being discarded under it', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), index: 1, size: 2 };
    const run = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' })).session;
    const wt = run.worktree!;
    const hub = t.claude.hub!;
    // The run was resumed in a terminal (`claude --resume …` in its checkout), where the user edits files.
    const observed: Session = {
      ...hub.getBaseSession(run.id)!,
      control: 'observed',
      origin: 'cli',
      status: 'running',
      capabilities: { ...run.capabilities, send: false, interrupt: false, stop: false, takeover: true },
    };
    hub.upsertSession(observed);
    fs.writeFileSync(path.join(wt.path, 'terminal-edit.txt'), 'uncommitted\n');
    const original = t.claude.takeover;
    const fork = makeSession('claude', `${run.nativeId}-copy`, { cwd: run.cwd, projectName: path.basename(run.cwd) });
    t.claude.takeover = async () => {
      hub.upsertSession(fork);
      return fork;
    };
    try {
      const res = await c.call<{ session: Session }>('session.takeover', { sessionId: run.id });
      assert.equal(res.session.id, fork.id);
      assert.deepEqual(res.session.group, group);
      assert.equal(res.session.worktree?.path, wt.path);
      assert.equal(res.session.capabilities.discardWorktree, false, 'the original still works in the checkout');
      assert.equal(res.session.projectName, path.basename(repo));
    } finally {
      t.claude.takeover = original;
    }
    // The original keeps its record while it is open (the phone shows one session per run index).
    assert.deepEqual(hub.getSession(run.id)?.group, group);
    assert.equal(hub.getSession(run.id)?.worktree?.path, wt.path);
    assert.equal(hub.getSession(run.id)?.capabilities.discardWorktree, false);
    for (const id of [fork.id, run.id]) {
      const res = await c.request('session.discardWorktree', { sessionId: id, deleteBranch: true });
      assert.equal(!res.ok && res.error.code, 'not_controllable', id);
    }
    assert.ok(!t.claude.stopped.includes(fork.nativeId), 'the copy was not stopped');
    assert.ok(fs.existsSync(path.join(wt.path, 'terminal-edit.txt')), "the terminal session's work is still there");
    assert.ok(branchExists(repo, wt.branch));

    // The terminal session ends: the copy, which Baton can stop, may now take the checkout with it.
    hub.upsertSession({ ...observed, control: 'history', status: 'ended' });
    await c.waitForEvent('session.updated', (e) => sessionOf(e).id === fork.id && sessionOf(e).capabilities.discardWorktree === true);
    await c.call('session.discardWorktree', { sessionId: fork.id, deleteBranch: false });
    assert.ok(t.claude.stopped.includes(fork.nativeId));
    assert.equal(fs.existsSync(wt.path), false);
    for (const id of [fork.id, run.id]) {
      const s = hub.getSession(id)!;
      assert.equal(s.worktree, undefined, `${id}: no worktree any more`);
      assert.deepEqual(s.group, group, `${id}: still part of the fan-out`);
      assert.equal(s.projectName, path.basename(repo), `${id}: still named after the repository`);
    }
    const gone = await c.request('session.discardWorktree', { sessionId: run.id, deleteBranch: true });
    assert.equal(!gone.ok && gone.error.code, 'unsupported');
  });

  it('a takeover that forks carries the run over to the new session', async () => {
    const repo = makeRepo();
    const group = { id: randomUUID(), index: 0, size: 2 };
    const run = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' })).session;
    const hub = t.claude.hub!;
    // The bridge restarted meanwhile: the run is history now and can be resumed (as a fork).
    hub.upsertSession({ ...hub.getBaseSession(run.id)!, control: 'history', status: 'ended', capabilities: { ...run.capabilities, takeover: true, stop: false } });
    const original = t.claude.takeover;
    t.claude.takeover = async () => {
      const fork = makeSession('claude', `${run.nativeId}-fork`, { cwd: run.cwd });
      hub.upsertSession(fork);
      return fork;
    };
    try {
      const res = await c.call<{ session: Session }>('session.takeover', { sessionId: run.id });
      assert.equal(res.session.id, `${run.id}-fork`);
      assert.deepEqual(res.session.group, group);
      assert.equal(res.session.worktree?.path, run.worktree?.path);
      assert.equal(hub.getSession(run.id)?.group, undefined, 'the old session left the run');
    } finally {
      t.claude.takeover = original;
    }
  });
});

describe('fan-out records across restarts', () => {
  it('a restarted bridge still knows the groups and worktrees of its sessions', async () => {
    const { dir, cleanup } = tempDir();
    const home = path.join(dir, 'home');
    try {
      const repo = makeRepo();
      const group = { id: randomUUID(), label: 'Persist me', index: 0, size: 1 };
      const first = await startTestBridge({ home });
      let started: Session;
      try {
        const { token } = await pairDevice(first.bridge);
        const c = await TestClient.connect(`ws://127.0.0.1:${first.bridge.port}/ws`, token);
        await c.call('hello', HELLO);
        started = (await c.call<{ session: Session }>('session.start', { agent: 'claude', cwd: repo, prompt: 'x', group, isolate: 'worktree' })).session;
        c.close();
      } finally {
        await first.stop();
      }
      // The new bridge's adapter lists the same session again (as history, say).
      const second = await startTestBridge({ home, claude: new FakeAdapter('claude', [started.nativeId]) });
      try {
        const { token } = await pairDevice(second.bridge);
        const c = await TestClient.connect(`ws://127.0.0.1:${second.bridge.port}/ws`, token);
        const hello = await c.call<HelloResult>('hello', HELLO);
        const again = hello.sessions.find((s) => s.id === started.id);
        assert.deepEqual(again?.group, group);
        assert.deepEqual(again?.worktree, started.worktree);
        assert.equal(again?.capabilities.discardWorktree, true);
        c.close();
      } finally {
        await second.stop();
      }
    } finally {
      cleanup();
    }
  });
});
