/** Adapter-level regressions for the review findings on the Claude adapter. */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { after, describe, it } from 'node:test';
import { listTranscriptFiles } from '../../adapters/claude/history.js';
import { ClaudeAdapter, type ClaudeAdapterOptions } from '../../adapters/claude/index.js';
import { encodeCursor } from '../../adapters/claude/transcript-page.js';
import { Hub } from '../../hub.js';
import type { TranscriptItem } from '../../protocol.js';
import { handleRequest, type BridgeContext } from '../../rpc.js';
import {
  FakePresence,
  FakeSdk,
  RecordingConnection,
  appendLines,
  assistantLine,
  atMs,
  fakeProbe,
  simpleConversation,
  tempDir,
  tick,
  userLine,
  waitFor,
  writeLines,
} from './helpers.js';

const HOUR = 3_600_000;
const START = 'Tue Dec  1 10:00:00 2026';
const never = () => new AbortController().signal;

const t = tempDir('btg-');
after(t.cleanup);
let n = 0;

interface Env {
  root: string;
  home: string;
  cwd: string;
  hub: Hub;
  conn: RecordingConnection;
  adapter: ClaudeAdapter;
  sdk: FakeSdk;
  presence: FakePresence;
}

const envs: Env[] = [];
after(async () => {
  for (const e of envs) await e.adapter.dispose();
});

function projectFile(home: string, cwd: string, id: string): string {
  return path.join(home, 'projects', cwd.replace(/[^a-zA-Z0-9]/g, '-'), `${id}.jsonl`);
}

function registry(home: string, pid: number, body: Record<string, unknown>): void {
  fs.writeFileSync(path.join(home, 'sessions', `${pid}.json`), JSON.stringify({ pid, procStart: START, kind: 'interactive', version: '2.1.345', ...body }));
}

async function makeEnv(opts: { setup?: (home: string, cwd: string) => void; trusted?: boolean; away?: boolean; extra?: Partial<ClaudeAdapterOptions> } = {}): Promise<Env> {
  const root = path.join(t.dir, `env${++n}`);
  const home = path.join(root, 'claude-home');
  const cwd = path.join(root, 'project');
  fs.mkdirSync(path.join(home, 'projects'), { recursive: true });
  fs.mkdirSync(path.join(home, 'sessions'), { recursive: true });
  fs.mkdirSync(cwd, { recursive: true });
  if (opts.trusted !== false) fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ projects: { [cwd]: { hasTrustDialogAccepted: true } } }));
  opts.setup?.(home, cwd);
  const sdk = new FakeSdk();
  const presence = new FakePresence(opts.away ?? false);
  const adapter = new ClaudeAdapter({
    presence,
    hookHoldMs: 60_000,
    claudeHome: home,
    sdk,
    processProbe: fakeProbe(new Set([111]), new Map([[111, START]])),
    cliVersionProbe: async () => '2.1.341',
    sessionEnv: async () => ({ PATH: '/usr/bin:/bin', HOME: root }),
    pollMs: HOUR,
    tailPollMs: HOUR,
    historyRescanMs: HOUR,
    watchFiles: false,
    ...opts.extra,
  });
  const hub = new Hub();
  const conn = new RecordingConnection();
  hub.attach(conn);
  hub.registerAdapter(adapter);
  await adapter.init(hub);
  const env = { root, home, cwd, hub, conn, adapter, sdk, presence };
  envs.push(env);
  return env;
}

function ctxFor(hub: Hub): BridgeContext {
  return {
    hub,
    machineInfo: () => {
      throw new Error('unused');
    },
    settings: () => ({ awayMode: 'auto', awayIdleSeconds: 120, codexSharedServer: false }),
    updateSettings: () => {
      throw new Error('unused');
    },
    installHooks: async () => undefined,
    uninstallHooks: async () => undefined,
  };
}

const added = (env: Env, sid: string) => env.conn.of('item.added').filter((e) => e.sessionId === sid).map((e) => e.item.id);

describe('wire numbers', () => {
  it('transcripts with sub-millisecond mtimes give integer timestamps', async () => {
    const SID = '71000000-0000-4000-8000-000000000001';
    let file = '';
    const env = await makeEnv({
      setup: (home, cwd) => {
        file = projectFile(home, cwd, SID);
        writeLines(file, simpleConversation({ sessionId: SID, cwd }));
        const secs = Date.now() / 1000 - 60 + 0.3065505;
        fs.utimesSync(file, secs, secs);
      },
    });
    const raw = fs.statSync(file).mtimeMs;
    for (const f of await listTranscriptFiles(env.home)) assert.ok(Number.isSafeInteger(f.mtimeMs), `${f.mtimeMs} (on disk ${raw})`);
    const s = env.hub.getSession(`claude:${SID}`);
    assert.ok(s);
    assert.ok(Number.isSafeInteger(s.updatedAt) && Number.isSafeInteger(s.createdAt), `${s.createdAt} ${s.updatedAt}`);
    assert.equal(s.updatedAt, Math.floor(raw), "a past session's update time is its file's");
    for (const p of await env.adapter.projects()) assert.ok(Number.isSafeInteger(p.lastUsed));
  });
});

describe('workspace trust for managed sessions', () => {
  it("a folder the user never trusted runs with the user's settings only, and the phone is told", async () => {
    const env = await makeEnv({ trusted: false });
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'hello' });
    assert.deepEqual(env.sdk.last().options.settingSources, ['user']);
    assert.deepEqual(env.sdk.defaultModeCalls.at(-1), { cwd: env.cwd, trusted: false });
    const notice = env.conn.of('notice').find((x) => x.sessionId === s.id && /Folder settings not loaded/.test(x.title));
    assert.ok(notice, JSON.stringify(env.conn.of('notice')));
  });

  it('a folder inside a trusted one loads all settings, like the CLI', async () => {
    const env = await makeEnv({
      trusted: false,
      setup: (home, cwd) => fs.writeFileSync(path.join(home, '.claude.json'), JSON.stringify({ projects: { [path.dirname(cwd)]: { hasTrustDialogAccepted: true } } })),
    });
    await env.adapter.start({ cwd: env.cwd, prompt: 'hello' });
    assert.deepEqual(env.sdk.last().options.settingSources, ['user', 'project', 'local']);
    assert.deepEqual(env.sdk.defaultModeCalls.at(-1), { cwd: env.cwd, trusted: true });
    assert.equal(env.conn.of('notice').filter((x) => /Folder settings/.test(x.title)).length, 0);
  });
});

describe('managed sessions', () => {
  it('a phone that subscribes mid-stream gets each streamed chunk exactly once', async () => {
    const env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'Say hello' });
    env.hub.subscribe(env.conn, s.id); // phone A is already watching
    const q = env.sdk.last();
    const base = { parent_tool_use_id: null, session_id: s.nativeId };
    q.emit({ ...base, type: 'stream_event', uuid: 'e1', event: { type: 'message_start', message: { id: 'msg_A' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e2', event: { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } } });
    q.emit({ ...base, type: 'stream_event', uuid: 'e3', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'Hello ' } } });
    await waitFor(() => env.conn.of('item.delta').length === 1, 2000, 'first chunk flushed');
    q.emit({ ...base, type: 'stream_event', uuid: 'e4', event: { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'world' } } });
    await new Promise((r) => setImmediate(r)); // read from the stream, not flushed yet
    const b = new RecordingConnection();
    env.hub.attach(b);
    const reply = (await handleRequest(ctxFor(env.hub), b, 'session.subscribe', { sessionId: s.id })) as { items: TranscriptItem[] };
    await tick(120);
    // The app buffers item events while subscribing and replays them on top of the snapshot.
    const snapshot = reply.items.find((i) => i.id === 'msg_A#0')?.text ?? '';
    const deltas = (c: RecordingConnection) => c.of('item.delta').filter((d) => d.itemId === 'msg_A#0').map((d) => d.text).join('');
    assert.equal(snapshot + deltas(b), 'Hello world');
    assert.equal(deltas(env.conn), 'Hello world');
  });

  it("an interrupt sent after a turn ended does not hide the next turn's error", async () => {
    const env = await makeEnv();
    const s = await env.adapter.start({ cwd: env.cwd, prompt: 'First' });
    const q = env.sdk.last();
    q.emit({ type: 'result', subtype: 'success', is_error: false, result: 'done', session_id: s.nativeId, uuid: 'r1' });
    await waitFor(() => env.hub.getSession(s.id)?.status === 'idle', 2000, 'idle');
    await env.adapter.interrupt(s.nativeId); // too late: nothing is running
    await env.adapter.send(s.nativeId, 'Second');
    q.emit({ type: 'result', subtype: 'error_during_execution', is_error: true, errors: ['Tool crashed'], session_id: s.nativeId, uuid: 'r2' });
    await waitFor(() => env.conn.of('notice').some((x) => x.kind === 'error'), 2000, 'error notice');
    assert.equal(env.hub.getSession(s.id)?.status, 'error');
  });

  it('taking a session over keeps when it was created', async () => {
    const SID = '71000000-0000-4000-8000-000000000005';
    const env = await makeEnv({ setup: (home, cwd) => writeLines(projectFile(home, cwd, SID), simpleConversation({ sessionId: SID, cwd })) });
    const sid = `claude:${SID}`;
    assert.equal(env.hub.getSession(sid)?.createdAt, atMs(0));
    const taken = await env.adapter.takeover(SID);
    assert.equal(taken.control, 'managed');
    assert.equal(taken.createdAt, atMs(0));
    await env.adapter.send(SID, 'continue');
    await env.adapter.stop(SID);
    assert.equal(env.hub.getSession(sid)?.createdAt, atMs(0));
  });
});

describe('transcripts of sessions running elsewhere', () => {
  const LIVE = '71000000-0000-4000-8000-000000000006';

  function liveEnv(extra: Partial<ClaudeAdapterOptions> = {}): Promise<Env> {
    return makeEnv({
      extra,
      setup: (home, cwd) => {
        registry(home, 111, { sessionId: LIVE, cwd, startedAt: Date.now() - 60_000, entrypoint: 'cli', status: 'busy' });
        writeLines(projectFile(home, cwd, LIVE), simpleConversation({ sessionId: LIVE, cwd }));
      },
    });
  }

  it('lines that a transcript load reads still reach watching phones', async () => {
    const env = await liveEnv();
    const sid = `claude:${LIVE}`;
    env.hub.subscribe(env.conn, sid);
    await env.adapter.loadTranscript(LIVE, 50);
    const ctx = { sessionId: LIVE, cwd: env.cwd };
    appendLines(projectFile(env.home, env.cwd, LIVE), [
      userLine(ctx, 'u-9', 'And the logout flow?', 20),
      assistantLine(ctx, 'a-9', 'msg_9', { type: 'tool_use', id: 'toolu_9', name: 'Read', input: { file_path: 'src/logout.ts' } }, 0, 21, { stop: 'tool_use' }),
    ]);
    // A phone pages back (or another subscribes) before the tail catches up: that load reads the new lines.
    await env.adapter.loadHistory(LIVE, encodeCursor('u-1'), 10);
    assert.deepEqual(added(env, sid), ['u-9', 'toolu_9']);
    await env.adapter.refresh();
    assert.deepEqual(added(env, sid), ['u-9', 'toolu_9'], 'sent once');
  });

  it('a tool result that a transcript load reads still answers a held permission request', async () => {
    const env = await liveEnv();
    const pending = env.adapter.handleHook('PermissionRequest', { session_id: LIVE, cwd: env.cwd, tool_name: 'Bash', tool_input: { command: 'make deploy' } }, { signal: never() });
    await tick(60);
    assert.equal(env.hub.pendingApprovals().length, 0, 'held silently while present');
    const file = projectFile(env.home, env.cwd, LIVE);
    const now = new Date().toISOString();
    fs.appendFileSync(
      file,
      [
        JSON.stringify({ type: 'assistant', uuid: 'a-5', sessionId: LIVE, cwd: env.cwd, timestamp: now, message: { id: 'msg_5', role: 'assistant', content: [{ type: 'tool_use', id: 'toolu_5', name: 'Bash', input: { command: 'make deploy' } }] } }),
        JSON.stringify({ type: 'user', uuid: 'u-5', sessionId: LIVE, cwd: env.cwd, timestamp: now, message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: 'toolu_5', content: 'deployed' }] } }),
      ].join('\n') + '\n',
    );
    await env.adapter.loadTranscript(LIVE, 50);
    assert.equal(await Promise.race([pending, tick(2000).then(() => 'still held')]), null);
  });

  it('a phone that leaves while the transcript loads leaves no file watcher behind', async () => {
    const env = await liveEnv({ watchFiles: true });
    const sid = `claude:${LIVE}`;
    env.hub.subscribe(env.conn, sid);
    await new Promise((r) => setImmediate(r)); // the load is under way
    env.hub.unsubscribe(env.conn, sid);
    await tick(200);
    const watchers = (env.adapter as unknown as { fileWatchers: Map<string, unknown> }).fileWatchers;
    assert.equal(watchers.size, 0);
  });

  it('a session opened before its transcript exists streams once the file appears', async () => {
    const LATE = '71000000-0000-4000-8000-000000000008';
    const env = await makeEnv({ setup: (home, cwd) => registry(home, 111, { sessionId: LATE, cwd, startedAt: Date.now() - 1000, entrypoint: 'cli', status: 'idle' }) });
    const sid = `claude:${LATE}`;
    assert.equal(env.hub.getSession(sid)?.control, 'observed');
    env.hub.subscribe(env.conn, sid);
    assert.deepEqual((await env.adapter.loadTranscript(LATE, 50)).items, []);
    const ctx = { sessionId: LATE, cwd: env.cwd };
    writeLines(projectFile(env.home, env.cwd, LATE), simpleConversation(ctx));
    await env.adapter.refresh();
    assert.deepEqual(added(env, sid), ['u-1', 'msg_1#0']);
    appendLines(projectFile(env.home, env.cwd, LATE), [userLine(ctx, 'u-2', 'Next step', 10)]);
    await env.adapter.refresh();
    assert.deepEqual(added(env, sid), ['u-1', 'msg_1#0', 'u-2']);
  });

  it('…also when a hook reported the transcript path first (the first lines are not swallowed)', async () => {
    const HOOKED = '71000000-0000-4000-8000-000000000009';
    const env = await makeEnv();
    const file = projectFile(env.home, env.cwd, HOOKED);
    await env.adapter.handleHook('SessionStart', { session_id: HOOKED, cwd: env.cwd, source: 'startup', transcript_path: file }, { signal: never() });
    const sid = `claude:${HOOKED}`;
    env.hub.subscribe(env.conn, sid);
    assert.deepEqual((await env.adapter.loadTranscript(HOOKED, 50)).items, []);
    writeLines(file, simpleConversation({ sessionId: HOOKED, cwd: env.cwd }));
    await env.adapter.refresh();
    assert.deepEqual(added(env, sid), ['u-1', 'msg_1#0']);
  });
});

describe('hook requests of sessions without a registry entry', () => {
  const UNREG = '71000000-0000-4000-8000-00000000000a';

  for (const away of [false, true]) {
    it(`reach the phone and stay there across registry scans (${away ? 'away' : 'present'})`, async () => {
      const env = await makeEnv({ away, setup: (home, cwd) => writeLines(projectFile(home, cwd, UNREG), simpleConversation({ sessionId: UNREG, cwd })) });
      const pending = env.adapter.handleHook('PermissionRequest', { session_id: UNREG, cwd: env.cwd, tool_name: 'Bash', tool_input: { command: 'make deploy' } }, { signal: never() });
      await waitFor(() => env.hub.pendingApprovals().length === 1, 2000, 'pushed: there is no dialog to wait for');
      await env.adapter.refresh();
      await env.adapter.refresh();
      assert.equal(env.hub.pendingApprovals().length, 1, 'a registry scan does not withdraw it');
      env.hub.respondApproval(env.hub.pendingApprovals()[0]!.id, 'allow');
      assert.deepEqual(await pending, { hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: { behavior: 'allow' } } });
    });
  }

  it('a hook-only session stays listed, with its request, while the request is held', async () => {
    const ONLY = '71000000-0000-4000-8000-00000000000b';
    const env = await makeEnv({ away: true });
    const pending = env.adapter.handleHook('PermissionRequest', { session_id: ONLY, cwd: env.cwd, tool_name: 'Bash', tool_input: { command: 'ls' } }, { signal: never() });
    await waitFor(() => env.hub.pendingApprovals().length === 1);
    // Its last hook was long ago (a session blocked on a prompt sends none).
    const rec = (env.adapter as unknown as { records: Map<string, { hook?: { at: number } }> }).records.get(ONLY);
    assert.ok(rec?.hook);
    rec.hook.at = Date.now() - 6 * 60_000;
    await env.adapter.refresh();
    assert.equal(env.hub.getSession(`claude:${ONLY}`)?.control, 'observed');
    assert.equal(env.hub.pendingApprovals().length, 1);
    env.hub.respondApproval(env.hub.pendingApprovals()[0]!.id, 'deny');
    await pending;
    await waitFor(() => env.hub.getSession(`claude:${ONLY}`) === undefined, 2000, 'unlisted once nothing is held');
  });
});
