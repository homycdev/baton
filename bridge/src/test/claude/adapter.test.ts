import assert from 'node:assert/strict';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { after, afterEach, beforeEach, describe, it } from 'node:test';
import { ClaudeAdapter } from '../../adapters/claude/index.js';
import { Hub } from '../../hub.js';
import { BatonError, type Session } from '../../protocol.js';
import {
  FakePresence,
  FakeSdk,
  RecordingConnection,
  appendLines,
  assistantLine,
  fakeProbe,
  simpleConversation,
  tempDir,
  userLine,
  waitFor,
  writeLines,
} from './helpers.js';

const HOUR = 3_600_000;
const LIVE = '10000000-0000-4000-8000-00000000000a';
const PAST = '20000000-0000-4000-8000-00000000000b';
const EMPTY = '30000000-0000-4000-8000-00000000000c';
const START = 'Tue Dec  1 10:00:00 2026';

const t = tempDir('bta-');
after(t.cleanup);
let n = 0;

interface Env {
  home: string;
  hub: Hub;
  conn: RecordingConnection;
  adapter: ClaudeAdapter;
  alive: Set<number>;
  presence: FakePresence;
}

function projectFile(home: string, cwd: string, id: string): string {
  return path.join(home, 'projects', cwd.replace(/[^a-zA-Z0-9]/g, '-'), `${id}.jsonl`);
}

function registry(home: string, pid: number, body: Record<string, unknown>): void {
  fs.mkdirSync(path.join(home, 'sessions'), { recursive: true });
  fs.writeFileSync(path.join(home, 'sessions', `${pid}.json`), JSON.stringify({ pid, procStart: START, kind: 'interactive', version: '2.1.345', ...body }));
}

async function makeEnv(setup: (home: string) => void): Promise<Env> {
  const home = path.join(t.dir, `home${++n}`);
  fs.mkdirSync(path.join(home, 'projects'), { recursive: true });
  setup(home);
  const alive = new Set<number>([111]);
  const presence = new FakePresence(false);
  const adapter = new ClaudeAdapter({
    presence,
    hookHoldMs: 60_000,
    claudeHome: home,
    sdk: new FakeSdk(),
    processProbe: fakeProbe(alive, new Map([[111, START]])),
    cliVersionProbe: async () => '2.1.132',
    pollMs: HOUR,
    tailPollMs: HOUR,
    historyRescanMs: HOUR,
    watchFiles: false,
  });
  const hub = new Hub();
  const conn = new RecordingConnection();
  hub.attach(conn);
  hub.registerAdapter(adapter);
  await adapter.init(hub);
  return { home, hub, conn, adapter, alive, presence };
}

function get(env: Env, nativeId: string): Session | undefined {
  return env.hub.getSession(`claude:${nativeId}`);
}

describe('discovery', () => {
  let env: Env;
  beforeEach(async () => {
    env = await makeEnv((home) => {
      registry(home, 111, {
        sessionId: LIVE,
        cwd: '/work/app',
        startedAt: Date.now() - 60_000,
        entrypoint: 'claude-desktop',
        name: 'Fix the login flow',
        status: 'waiting',
        waitingFor: 'permission prompt',
        messagingSocketPath: '/tmp/cc-socks/111.sock',
        updatedAt: Date.now(),
      });
      registry(home, 222, { sessionId: 'dead0000-0000-4000-8000-000000000000', cwd: '/work/old', status: 'busy' });
      writeLines(projectFile(home, '/work/app', LIVE), simpleConversation({ sessionId: LIVE, cwd: '/work/app', entrypoint: 'claude-desktop' }));
      writeLines(projectFile(home, '/work/lib', PAST), [
        ...simpleConversation({ sessionId: PAST, cwd: '/work/lib', gitBranch: 'feature/x' }, 'Write the parser', 'Parser written.'),
        JSON.stringify({ type: 'custom-title', customTitle: 'Parser work', sessionId: PAST }),
        userLine({ sessionId: PAST, cwd: '/work/lib', gitBranch: 'feature/x' }, 'u-2', 'Now add tests', 10),
        assistantLine({ sessionId: PAST, cwd: '/work/lib', gitBranch: 'feature/x' }, 'a-2', 'msg_2', { type: 'text', text: 'Tests added.' }, 0, 12, { stop: 'end_turn' }),
      ]);
      writeLines(projectFile(home, '/work/lib', EMPTY), [JSON.stringify({ type: 'file-history-snapshot', messageId: 'x', snapshot: {} })]);
    });
  });
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('publishes live sessions as observed with registry facts', () => {
    const s = get(env, LIVE);
    assert.ok(s);
    assert.equal(s.control, 'observed');
    assert.equal(s.origin, 'desktop');
    assert.equal(s.title, 'Fix the login flow');
    assert.equal(s.cwd, '/work/app');
    assert.equal(s.projectName, 'app');
    assert.equal(s.status, 'waiting');
    assert.equal(s.waitingFor, 'permission prompt');
    assert.equal(s.model, 'claude-opus-4-5');
    assert.deepEqual(s.capabilities, { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: process.platform !== 'win32', setEffort: false, ultracode: false });
    assert.equal(s.resumeCommand, undefined);
    assert.equal(get(env, 'dead0000-0000-4000-8000-000000000000'), undefined, 'dead processes are skipped');
  });

  it('publishes past sessions as history and hides empty ones', () => {
    const s = get(env, PAST);
    assert.ok(s);
    assert.equal(s.control, 'history');
    assert.equal(s.status, 'ended');
    assert.equal(s.title, 'Parser work');
    assert.equal(s.gitBranch, 'feature/x');
    assert.equal(s.lastActivity, 'Tests added.');
    assert.equal(s.resumeCommand, `cd '/work/lib' && claude --resume ${PAST}`);
    assert.deepEqual(s.capabilities, { send: false, interrupt: false, setMode: false, setModel: false, takeover: true, rename: false, stop: false, nudge: false, setEffort: false, ultracode: false });
    assert.equal(get(env, EMPTY), undefined);
  });

  it('pages transcripts newest first with an opaque cursor', async () => {
    const page = await env.adapter.loadTranscript(PAST, 2);
    assert.deepEqual(page.items.map((i) => i.text), ['Now add tests', 'Tests added.']);
    assert.ok(page.cursor);
    const older = await env.adapter.loadHistory(PAST, page.cursor, 10);
    assert.deepEqual(older.items.map((i) => i.text), ['Write the parser', 'Parser written.']);
    assert.equal(older.cursor, undefined);
    await assert.rejects(env.adapter.loadHistory(PAST, 'garbage', 10), BatonError);
    await assert.rejects(env.adapter.loadTranscript('../../etc/passwd', 10), (e: unknown) => e instanceof BatonError && e.code === 'bad_request');
    await assert.rejects(env.adapter.loadTranscript('40000000-0000-4000-8000-00000000000d', 10), (e: unknown) => e instanceof BatonError && e.code === 'not_found');
  });

  it('streams appended transcript lines to watching phones', async () => {
    const sid = `claude:${LIVE}`;
    env.hub.subscribe(env.conn, sid);
    await env.adapter.loadTranscript(LIVE, 50);
    const ctx = { sessionId: LIVE, cwd: '/work/app', entrypoint: 'claude-desktop' };
    appendLines(projectFile(env.home, '/work/app', LIVE), [
      userLine(ctx, 'u-9', 'And the logout flow?', 20),
      assistantLine(ctx, 'a-9', 'msg_9', { type: 'tool_use', id: 'toolu_9', name: 'Read', input: { file_path: '/work/app/src/logout.ts' } }, 0, 21, { stop: 'tool_use' }),
    ]);
    await env.adapter.refresh();
    const added = env.conn.of('item.added').filter((e) => e.sessionId === sid).map((e) => e.item.id);
    assert.deepEqual(added, ['u-9', 'toolu_9']);
    assert.equal(get(env, LIVE)?.lastActivity, 'Read src/logout.ts');
    env.hub.unsubscribe(env.conn, sid);
    env.conn.clear();
    appendLines(projectFile(env.home, '/work/app', LIVE), [userLine(ctx, 'u-10', 'one more', 30)]);
    await env.adapter.refresh();
    assert.equal(env.conn.of('item.added').length, 0, 'nothing is streamed once unwatched');
  });

  it('turns a session that exits into history', async () => {
    env.alive.delete(111);
    await env.adapter.refresh();
    const s = get(env, LIVE);
    assert.equal(s?.control, 'history');
    assert.equal(s?.status, 'ended');
    assert.equal(s?.title, 'Add a health check endpoint');
  });

  it('nudges an observed session through its inbox socket', async () => {
    if (process.platform === 'win32') return;
    const sock = path.join(t.dir, `n${n}.sock`);
    const lines: string[] = [];
    const server = net.createServer((c) => {
      let buf = '';
      c.on('data', (d: Buffer) => (buf += d.toString('utf8')));
      c.on('end', () => lines.push(buf));
    });
    await new Promise<void>((r) => server.listen(sock, r));
    try {
      registry(env.home, 111, { sessionId: LIVE, cwd: '/work/app', entrypoint: 'cli', status: 'idle', messagingSocketPath: sock, startedAt: Date.now() - 60_000 });
      await env.adapter.refresh();
      assert.equal(get(env, LIVE)?.capabilities.nudge, true);
      await env.adapter.send(LIVE, 'please also run the linter');
      await waitFor(() => lines.length === 1, 2000, 'inbox line');
      const msg = JSON.parse(lines[0]!.trim());
      assert.equal(msg.type, 'user');
      assert.equal(msg.priority, 'next');
      assert.equal(msg.message.content, '<cross-session-message from-name="Baton">\nplease also run the linter\n</cross-session-message>');
    } finally {
      await new Promise<void>((r) => server.close(() => r()));
    }
  });

  it('refuses control actions on sessions Baton does not manage', async () => {
    await assert.rejects(env.adapter.interrupt(PAST), (e: unknown) => e instanceof BatonError && e.code === 'not_controllable');
    await assert.rejects(env.adapter.stop(LIVE), (e: unknown) => e instanceof BatonError && e.code === 'not_controllable');
    await assert.rejects(env.adapter.send(PAST, 'hello'), (e: unknown) => e instanceof BatonError && e.code === 'not_controllable');
  });

  it('lists recent projects that still exist on disk', async () => {
    const real = path.join(t.dir, `proj${n}`);
    fs.mkdirSync(real);
    writeLines(projectFile(env.home, real, '50000000-0000-4000-8000-00000000000e'), simpleConversation({ sessionId: '50000000-0000-4000-8000-00000000000e', cwd: real }));
    await env.adapter.refresh();
    const projects = await env.adapter.projects();
    assert.deepEqual(projects.map((p) => [p.path, p.name, p.agents, p.sessionCount]), [[real, path.basename(real), ['claude'], 1]]);
  });

  it('reports agent info with modes, efforts and default models', () => {
    const info = env.adapter.info();
    assert.equal(info.available, true);
    assert.match(info.version ?? '', /^\d+\.\d+\.\d+$/);
    // Every mode a session can report is listed (Session.mode is an id from AgentInfo.modes).
    assert.deepEqual(info.modes.map((m) => [m.id, m.label]), [
      ['default', 'Ask'],
      ['acceptEdits', 'Auto-edit'],
      ['plan', 'Plan'],
      ['auto', 'Auto'],
      ['dontAsk', "Don't ask"],
      ['bypassPermissions', 'Full auto'],
    ]);
    assert.deepEqual(info.models.map((m) => m.id), ['default', 'opus', 'sonnet', 'haiku']);
    assert.deepEqual(info.efforts, ['low', 'medium', 'high', 'xhigh', 'max']);
  });
});

describe('hooks through the adapter', () => {
  let env: Env;
  beforeEach(async () => {
    env = await makeEnv((home) => {
      registry(home, 111, { sessionId: LIVE, cwd: '/work/app', startedAt: Date.now() - 60_000, entrypoint: 'cli', status: 'busy' });
      writeLines(projectFile(home, '/work/app', LIVE), simpleConversation({ sessionId: LIVE, cwd: '/work/app' }));
    });
  });
  afterEach(async () => {
    await env.adapter.dispose();
  });

  it('holds a permission request while present and supersedes it from the transcript', async () => {
    const ctx = { sessionId: LIVE, cwd: '/work/app' };
    const pending = env.adapter.handleHook('PermissionRequest', { session_id: LIVE, cwd: '/work/app', tool_name: 'Bash', tool_input: { command: 'make deploy' } }, { signal: new AbortController().signal });
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(env.hub.pendingApprovals().length, 0);
    appendLines(projectFile(env.home, '/work/app', LIVE), [
      assistantLine(ctx, 'a-5', 'msg_5', { type: 'tool_use', id: 'toolu_5', name: 'Bash', input: { command: 'make deploy' } }, 0, 1000, { stop: 'tool_use' }),
    ]);
    await env.adapter.refresh();
    fs.appendFileSync(
      projectFile(env.home, '/work/app', LIVE),
      `${JSON.stringify({ type: 'user', uuid: 'u-5', sessionId: LIVE, cwd: '/work/app', timestamp: new Date().toISOString(), message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_5', content: 'deployed' }] } })}\n`,
    );
    await env.adapter.refresh();
    assert.equal(await pending, null);
  });

  it('pushes immediately when away and returns the phone decision', async () => {
    env.presence.set(true);
    const pending = env.adapter.handleHook('PermissionRequest', { session_id: LIVE, cwd: '/work/app', tool_name: 'Read', tool_input: { file_path: '/etc/hosts' } }, { signal: new AbortController().signal });
    await waitFor(() => env.hub.pendingApprovals().length === 1);
    const ap = env.hub.pendingApprovals()[0]!;
    assert.equal(ap.sessionId, `claude:${LIVE}`);
    env.hub.respondApproval(ap.id, 'allow');
    assert.deepEqual(await pending, { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow' } } });
  });

  it('never prompts for sessions Baton manages', async () => {
    env.presence.set(true);
    const s = await env.adapter.start({ cwd: t.dir, prompt: 'hello' });
    const r = await env.adapter.handleHook('PermissionRequest', { session_id: s.nativeId, cwd: t.dir, tool_name: 'Bash', tool_input: { command: 'ls' } }, { signal: new AbortController().signal });
    assert.equal(r, null);
    const hinted = await env.adapter.handleHook('PermissionRequest', { session_id: LIVE, cwd: '/work/app', tool_name: 'Bash', tool_input: { command: 'ls' } }, { managedHint: s.nativeId, signal: new AbortController().signal });
    assert.equal(hinted, null);
    assert.equal(env.hub.pendingApprovals().length, 0);
  });

  it('uses hook events for status and notices, without duplicate transition notices', async () => {
    await env.adapter.handleHook('Stop', { session_id: LIVE, cwd: '/work/app', stop_hook_active: false, last_assistant_message: 'All done.' }, { signal: new AbortController().signal });
    const notices = env.conn.of('notice');
    assert.equal(notices.length, 1);
    assert.equal(notices[0]?.kind, 'turn_complete');
    registry(env.home, 111, { sessionId: LIVE, cwd: '/work/app', startedAt: Date.now() - 60_000, entrypoint: 'cli', status: 'idle' });
    await env.adapter.refresh();
    assert.equal(get(env, LIVE)?.status, 'idle');
    assert.equal(env.conn.of('notice').length, 1, 'the registry transition adds no second notice');
  });

  it('derives notices from registry transitions for sessions without hooks', async () => {
    registry(env.home, 111, { sessionId: LIVE, cwd: '/work/app', startedAt: Date.now() - 60_000, entrypoint: 'cli', status: 'idle' });
    await env.adapter.refresh();
    const n1 = env.conn.of('notice');
    assert.equal(n1.length, 1);
    assert.equal(n1[0]?.kind, 'turn_complete');
    assert.equal(n1[0]?.title, 'Claude finished · app');
  });

  it('shows hook-only sessions as observed while their hooks keep coming', async () => {
    const OTHER = '60000000-0000-4000-8000-00000000000f';
    await env.adapter.handleHook('SessionStart', { session_id: OTHER, cwd: '/work/cli-run', source: 'startup', transcript_path: projectFile(env.home, '/work/cli-run', OTHER) }, { signal: new AbortController().signal });
    const s = get(env, OTHER);
    assert.equal(s?.control, 'observed');
    assert.equal(s?.cwd, '/work/cli-run');
    await env.adapter.handleHook('SessionEnd', { session_id: OTHER, cwd: '/work/cli-run', reason: 'exit' }, { signal: new AbortController().signal });
    assert.equal(get(env, OTHER), undefined, 'gone once it ends without a transcript');
  });
});
