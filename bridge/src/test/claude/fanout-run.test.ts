/**
 * Fan-out runs in their own worktree with the Claude adapter (fake Agent SDK, real git in a temp folder):
 * the repository's workspace trust from the first open, the names in a run's notices, and a /clear
 * inside a run. Nothing here touches the real home.
 */
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { after, afterEach, describe, it } from 'node:test';
import { ClaudeAdapter } from '../../adapters/claude/index.js';
import { discardWorktree, startRun, type FanOutContext } from '../../fanout.js';
import { Hub } from '../../hub.js';
import { BatonError } from '../../protocol.js';
import { FakePresence, FakeSdk, RecordingConnection, fakeProbe, tempDir, waitFor } from './helpers.js';

const HOUR = 3_600_000;
const t = tempDir('btf-');
after(t.cleanup);

// Real git, isolated from the user's configuration (each test file runs in its own process).
const gitConfig = path.join(t.dir, 'gitconfig');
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

const GROUP = { id: '3f2a9c1e-4b5d-4c6e-8f70-1a2b3c4d5e6f', label: 'Add a health endpoint', index: 0, size: 2 };

interface Env {
  repo: string;
  ctx: FanOutContext;
  sdk: FakeSdk;
  hub: Hub;
  conn: RecordingConnection;
  adapter: ClaudeAdapter;
}

let n = 0;

/** A repository `shop` (trusted in Claude Code or not) and an adapter wired to the hub's records like the bridge's. */
async function makeEnv(trusted: boolean): Promise<Env> {
  const root = path.join(t.dir, `env${++n}`);
  const home = path.join(root, 'claude-home');
  const repo = path.join(root, 'shop');
  fs.mkdirSync(path.join(home, 'projects'), { recursive: true });
  fs.mkdirSync(path.join(home, 'sessions'), { recursive: true });
  fs.mkdirSync(path.join(repo, 'web'), { recursive: true });
  git(repo, 'init', '-q', '-b', 'main');
  fs.writeFileSync(path.join(repo, 'web', 'index.js'), 'export {};\n');
  git(repo, 'add', '-A');
  git(repo, 'commit', '-q', '-m', 'initial');
  fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ projects: trusted ? { [repo]: { hasTrustDialogAccepted: true } } : {} }));
  const sdk = new FakeSdk();
  const hub = new Hub();
  const adapter = new ClaudeAdapter({
    presence: new FakePresence(true),
    hookHoldMs: 60_000,
    claudeHome: home,
    sdk,
    processProbe: fakeProbe(new Set()),
    cliVersionProbe: async () => '2.1.341',
    sessionEnv: async () => ({ PATH: '/usr/bin:/bin', HOME: root }),
    pollMs: HOUR,
    tailPollMs: HOUR,
    historyRescanMs: HOUR,
    watchFiles: false,
    trustRoot: (cwd) => hub.metaStore().trustRootFor(cwd),
  });
  const conn = new RecordingConnection();
  hub.attach(conn);
  hub.registerAdapter(adapter);
  await adapter.init(hub);
  return { repo, ctx: { hub, worktreesDir: path.join(root, 'baton-home', 'worktrees') }, sdk, hub, conn, adapter };
}

function noticeTitles(env: Env): string[] {
  return env.conn.of('notice').map((x) => x.title);
}

describe('fan-out runs of Claude in their own worktree', () => {
  let env: Env;
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it("start with the repository's workspace trust from the first open", async () => {
    env = await makeEnv(true);
    const s = await startRun(env.ctx, env.adapter, { cwd: path.join(env.repo, 'web'), prompt: 'Add a health endpoint' }, { group: GROUP, isolate: 'worktree' });
    const wt = s.worktree!;
    assert.equal(s.cwd, path.join(wt.path, 'web'));
    const q = env.sdk.last();
    assert.equal(q.options.cwd, s.cwd);
    assert.deepEqual(q.options.settingSources, ['user', 'project', 'local'], "the repository's own settings load");
    assert.deepEqual(env.sdk.defaultModeCalls.at(-1), { cwd: s.cwd, trusted: true }, "and its default permission mode");
    assert.deepEqual(noticeTitles(env).filter((x) => x.startsWith('Folder settings not loaded')), []);
    // From then on the run's record answers (it inherits the trust whenever the process starts again).
    assert.equal(env.hub.metaStore().trustRootFor(s.cwd), path.join(env.repo, 'web'));
    assert.equal(env.hub.metaStore().size, 1);
  });

  it('name the repository in their notices, not the checkout folder', async () => {
    env = await makeEnv(false);
    const s = await startRun(env.ctx, env.adapter, { cwd: env.repo, prompt: 'Try it' }, { group: GROUP, isolate: 'worktree' });
    const q = env.sdk.last();
    assert.deepEqual(q.options.settingSources, ['user'], 'an untrusted repository is untrusted in its worktrees too');
    assert.deepEqual(noticeTitles(env), ['Folder settings not loaded · shop']);
    assert.equal(env.hub.getSession(s.id)?.projectName, 'shop');
    q.emit({ type: 'result', subtype: 'success', is_error: false, result: 'Done.', session_id: s.nativeId, uuid: 'r1' });
    await waitFor(() => env.conn.of('notice').some((x) => x.kind === 'turn_complete'), 2000, 'turn notice');
    assert.equal(env.conn.of('notice').find((x) => x.kind === 'turn_complete')?.title, 'Claude finished · shop');
  });

  it('a /clear inside a run takes the run along: its worktree cannot be discarded through the old conversation', async () => {
    env = await makeEnv(true);
    const s = await startRun(env.ctx, env.adapter, { cwd: env.repo, prompt: 'Work on it' }, { group: GROUP, isolate: 'worktree' });
    const wt = s.worktree!;
    fs.writeFileSync(path.join(wt.path, 'wip.txt'), 'uncommitted\n');
    const q = env.sdk.last();
    const next = '11111111-2222-4333-8444-555555555555';
    q.emit({ type: 'conversation_reset', new_conversation_id: next, session_id: s.nativeId, uuid: 'cr1' });
    const newId = `claude:${next}`;
    await waitFor(() => env.hub.getSession(newId) !== undefined, 2000, 'the new conversation');
    assert.equal(env.hub.sessionMeta(s.id), undefined, 'the old conversation left the run');
    const now = env.hub.getSession(newId)!;
    assert.equal(now.control, 'managed');
    assert.deepEqual(now.group, GROUP);
    assert.equal(now.worktree?.path, wt.path);
    assert.equal(now.capabilities.discardWorktree, true);
    assert.equal(now.projectName, 'shop');
    const code = await discardWorktree(env.ctx, s.id, true).then(
      () => 'ok',
      (e: unknown) => (e instanceof BatonError ? e.code : String(e)),
    );
    assert.ok(code === 'unsupported' || code === 'not_found', code);
    assert.ok(fs.existsSync(path.join(wt.path, 'wip.txt')), 'the live conversation keeps its checkout');
    // Discarding the run means the conversation Baton runs now: it is stopped first.
    await discardWorktree(env.ctx, newId, true);
    assert.equal(env.hub.getSession(newId)?.status, 'ended');
    assert.equal(fs.existsSync(wt.path), false);
    assert.equal(git(env.repo, 'branch', '--list', wt.branch), '');
  });
});
