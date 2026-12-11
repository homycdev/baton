/**
 * Opt-in end-to-end test against the real `codex` binary (BATON_CODEX_E2E=1).
 *
 * Isolation: a throwaway CODEX_HOME (BATON_CODEX_E2E_HOME or a fresh temp dir) whose config points
 * the model provider at a mock Responses API on 127.0.0.1, no credentials, file-based credential
 * store, analytics off, and HTTP(S)_PROXY set to a dead local port so any other outbound HTTP
 * request fails instead of leaving the machine. Never the real ~/.codex, never a real model call.
 */
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import fs from 'node:fs';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { after, before, describe, it } from 'node:test';
import { CodexAdapter } from '../../adapters/codex/index.js';
import { Hub } from '../../hub.js';
import type { TranscriptItem } from '../../protocol.js';
import { FakePresence, RecordingConnection, waitFor } from './helpers.js';

type Json = Record<string, unknown>;

const enabled = process.env.BATON_CODEX_E2E === '1';
const E2E_MARKER = '.baton-codex-e2e';

function findCodex(): string | undefined {
  if (process.env.BATON_CODEX_E2E_BIN) return process.env.BATON_CODEX_E2E_BIN;
  const r = spawnSync('sh', ['-c', 'command -v codex'], { encoding: 'utf8' });
  return r.status === 0 ? r.stdout.trim() || undefined : undefined;
}

/** Mock Responses API: scripted by the last input item. */
class MockResponses {
  readonly server: http.Server;
  readonly requests: { path: string; tools: string[]; last: string; effort?: string; output?: string }[] = [];
  readonly otherPaths: string[] = [];
  private stalled: http.ServerResponse[] = [];
  private seq = 0;
  private delegated = false;
  private waited = false;

  constructor() {
    this.server = http.createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on('data', (c: Buffer) => chunks.push(c));
      req.on('end', () => this.handle(req, res, Buffer.concat(chunks).toString('utf8')));
    });
  }

  async listen(): Promise<number> {
    await new Promise<void>((r) => this.server.listen(0, '127.0.0.1', () => r()));
    return (this.server.address() as AddressInfo).port;
  }

  async close(): Promise<void> {
    for (const r of this.stalled) r.destroy();
    this.server.closeAllConnections();
    await new Promise<void>((r) => this.server.close(() => r()));
  }

  private handle(req: http.IncomingMessage, res: http.ServerResponse, body: string): void {
    const url = req.url ?? '';
    if (req.method === 'POST' && /\/responses$/.test(url.split('?')[0])) {
      let parsed: Json = {};
      try {
        parsed = JSON.parse(body) as Json;
      } catch {
        /* empty */
      }
      const tools = (Array.isArray(parsed.tools) ? parsed.tools : []).map((t) => String((t as Json).name ?? (t as Json).type));
      const input = Array.isArray(parsed.input) ? (parsed.input as Json[]) : [];
      const lastItem = input[input.length - 1] ?? {};
      const lastUser = [...input].reverse().find((i) => i.type === 'message' && i.role === 'user');
      const userText = lastUser && Array.isArray(lastUser.content) ? (lastUser.content as Json[]).map((c) => String(c.text ?? '')).join('') : '';
      const last = lastItem.type === 'function_call_output' ? 'function_call_output' : userText;
      const reasoning = parsed.reasoning as Json | undefined;
      this.requests.push({ path: url, tools, last: last.slice(0, 40), effort: typeof reasoning?.effort === 'string' ? reasoning.effort : undefined });
      // Multi-agent tools come in a namespace (`multi_agent_v1` for a model without catalog metadata).
      const agentNs = (Array.isArray(parsed.tools) ? (parsed.tools as Json[]) : []).find(
        (t) => t.type === 'namespace' && Array.isArray(t.tools) && (t.tools as Json[]).some((f) => f.name === 'spawn_agent'),
      );
      if (lastItem.type === 'function_call_output') {
        const output = typeof lastItem.output === 'string' ? lastItem.output : JSON.stringify(lastItem.output ?? '');
        this.requests[this.requests.length - 1].output = output.slice(0, 200);
        const agentId = /\\?"agent_id\\?"\s*:\s*\\?"([^"\\]+)/.exec(output)?.[1];
        if (userText.includes('DELEGATE') && agentId && !this.waited) {
          this.waited = true;
          return this.call(res, 'wait_agent', { targets: [agentId], timeout_ms: 15_000 }, agentNs ? String(agentNs.name) : undefined);
        }
        return this.text(res, 'Command done');
      }
      if (userText.includes('DELEGATE') && agentNs && !this.delegated) {
        this.delegated = true;
        return this.call(res, 'spawn_agent', { message: 'SUBTASK say hi' }, String(agentNs.name));
      }
      if (userText.includes('SUBTASK')) return this.text(res, 'Sub-agent says hi');
      if (userText.includes('RUN_SHELL')) return this.shell(res, tools);
      if (userText.includes('STALL')) return this.stall(res);
      return this.text(res, 'Hello from mock');
    }
    if (req.method === 'GET' && /\/models/.test(url)) {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ data: [], models: [] }));
      return;
    }
    this.otherPaths.push(`${req.method} ${url}`);
    res.writeHead(404);
    res.end();
  }

  private start(res: http.ServerResponse): string {
    const id = `resp_${++this.seq}`;
    res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' });
    this.event(res, { type: 'response.created', response: { id } });
    return id;
  }

  private event(res: http.ServerResponse, e: Json): void {
    res.write(`event: ${String(e.type)}\ndata: ${JSON.stringify(e)}\n\n`);
  }

  private done(res: http.ServerResponse, id: string): void {
    this.event(res, {
      type: 'response.completed',
      response: { id, usage: { input_tokens: 100, input_tokens_details: { cached_tokens: 0 }, output_tokens: 10, output_tokens_details: { reasoning_tokens: 0 }, total_tokens: 110 } },
    });
    res.end();
  }

  private text(res: http.ServerResponse, text: string): void {
    const id = this.start(res);
    const itemId = `msg_${this.seq}`;
    this.event(res, { type: 'response.output_item.added', output_index: 0, item: { type: 'message', role: 'assistant', id: itemId, content: [] } });
    const mid = Math.floor(text.length / 2);
    for (const delta of [text.slice(0, mid), text.slice(mid)]) {
      this.event(res, { type: 'response.output_text.delta', item_id: itemId, output_index: 0, content_index: 0, delta });
    }
    this.event(res, { type: 'response.output_item.done', output_index: 0, item: { type: 'message', role: 'assistant', id: itemId, content: [{ type: 'output_text', text, annotations: [] }] } });
    this.done(res, id);
  }

  private shell(res: http.ServerResponse, tools: string[]): void {
    const id = this.start(res);
    let name: string;
    let args: Json;
    const justification = 'Baton e2e approval check';
    if (tools.includes('shell_command')) {
      name = 'shell_command';
      args = { command: 'echo baton-e2e', sandbox_permissions: 'require_escalated', justification };
    } else if (tools.includes('exec_command')) {
      name = 'exec_command';
      args = { cmd: 'echo baton-e2e', sandbox_permissions: 'require_escalated', justification };
    } else {
      name = 'shell';
      args = { command: ['bash', '-lc', 'echo baton-e2e'], sandbox_permissions: 'require_escalated', justification };
    }
    this.event(res, {
      type: 'response.output_item.done',
      output_index: 0,
      item: { type: 'function_call', id: `fc_${this.seq}`, call_id: `call_${this.seq}`, name, arguments: JSON.stringify(args) },
    });
    this.done(res, id);
  }

  private stall(res: http.ServerResponse): void {
    this.start(res);
    this.stalled.push(res);
  }

  private call(res: http.ServerResponse, name: string, args: Json, namespace?: string): void {
    const id = this.start(res);
    const item: Json = { type: 'function_call', id: `fc_${this.seq}`, call_id: `call_${this.seq}`, name, arguments: JSON.stringify(args) };
    if (namespace) item.namespace = namespace;
    this.event(res, { type: 'response.output_item.done', output_index: 0, item });
    this.done(res, id);
  }
}

describe('codex adapter: e2e with the real codex binary', { skip: enabled ? false : 'set BATON_CODEX_E2E=1 to run' }, () => {
  const binary = enabled ? findCodex() : undefined;
  let home = '';
  let ownHome = false;
  let mock: MockResponses;
  let hub: Hub;
  let adapter: CodexAdapter;
  const conn = new RecordingConnection();
  let threadId = '';
  let sid = '';

  before(async () => {
    assert.ok(binary, 'codex binary not found');
    const realHome = path.resolve(os.homedir(), '.codex');
    if (process.env.BATON_CODEX_E2E_HOME) {
      home = path.resolve(process.env.BATON_CODEX_E2E_HOME);
      assert.notEqual(home, realHome, 'refusing to use the real CODEX_HOME');
      assert.ok(!realHome.startsWith(home + path.sep), 'refusing a directory that contains the real CODEX_HOME');
      if (fs.existsSync(home)) {
        // Only wipe an empty directory or one an earlier run of this test created.
        const entries = fs.readdirSync(home);
        if (entries.length && !entries.includes(E2E_MARKER)) throw new Error('BATON_CODEX_E2E_HOME must be empty, missing, or an earlier e2e home');
        fs.rmSync(home, { recursive: true, force: true });
      }
      fs.mkdirSync(home, { recursive: true });
    } else {
      home = fs.mkdtempSync(path.join(os.tmpdir(), 'bce-'));
    }
    fs.writeFileSync(path.join(home, E2E_MARKER), '');
    ownHome = true;
    mock = new MockResponses();
    const port = await mock.listen();
    fs.mkdirSync(path.join(home, 'work'), { recursive: true });
    fs.writeFileSync(
      path.join(home, 'config.toml'),
      [
        'model = "mock-model"',
        'model_provider = "mock"',
        'approval_policy = "on-request"',
        'sandbox_mode = "workspace-write"',
        'cli_auth_credentials_store = "file"',
        '',
        '[analytics]',
        'enabled = false',
        '',
        '[model_providers.mock]',
        'name = "Mock Responses"',
        `base_url = "http://127.0.0.1:${port}/v1"`,
        'wire_api = "responses"',
        'request_max_retries = 0',
        'stream_max_retries = 0',
        '',
      ].join('\n'),
    );
    hub = new Hub();
    adapter = new CodexAdapter({
      presence: new FakePresence(),
      codexHome: home,
      codexBinary: binary,
      batonHome: path.join(home, 'b'),
      pathOverride: process.env.PATH ?? '/usr/bin:/bin',
      childEnv: {
        HTTP_PROXY: 'http://127.0.0.1:9',
        HTTPS_PROXY: 'http://127.0.0.1:9',
        ALL_PROXY: 'http://127.0.0.1:9',
        NO_PROXY: '127.0.0.1,localhost',
        RUST_LOG: 'warn',
      },
      reconnectDelaysMs: [200, 500, 1000],
      pollIntervalMs: 60_000,
      startDelayMs: 0,
      initWaitMs: 20_000,
      watchFs: false,
      sharedStartTimeoutMs: 20_000,
    });
    hub.registerAdapter(adapter);
    hub.attach(conn);
    await adapter.init(hub);
    await adapter.setSharedServer(false);
    await waitFor(() => adapter.info().available, 20_000, 'codex available');
  });

  after(async () => {
    hub?.detach(conn);
    await adapter?.dispose();
    await mock?.close();
    if (ownHome && !process.env.BATON_CODEX_E2E_KEEP) fs.rmSync(home, { recursive: true, force: true });
  });

  const internals = () => adapter as unknown as { privateServer?: { pid?: number; isReady: boolean }; sharedServer?: { pid?: number; isReady: boolean; owned: boolean } };

  it('handshake: version, models, modes', () => {
    const info = adapter.info();
    assert.equal(info.available, true);
    assert.match(info.version ?? '', /^\d+\.\d+\.\d+/);
    assert.ok(info.models?.some((m) => m.id === 'mock-model' && m.isDefault), 'configured model is the default');
    assert.deepEqual(info.modes?.slice(0, 3).map((m) => m.id), ['untrusted', 'on-request', 'never']);
    assert.equal(info.modes?.find((m) => m.isDefault)?.id, 'on-request');
  });

  it('start → mocked answer → idle; transcript from thread/turns/list', async () => {
    const s = await adapter.start({ cwd: path.join(home, 'work'), prompt: 'Say hello' });
    sid = s.id;
    threadId = s.nativeId;
    hub.subscribe(conn, sid);
    assert.equal(s.control, 'managed');
    assert.equal(s.origin, 'baton');
    await waitFor(() => mock.requests.length >= 1, 30_000, 'model request');
    await waitFor(() => hub.getSession(sid)?.status === 'idle' && !!hub.getSession(sid)?.lastActivity, 30_000, 'turn done');
    assert.equal(hub.getSession(sid)?.lastActivity, 'Hello from mock');
    const page = await adapter.loadTranscript(threadId, 50);
    const kinds = page.items.map((i) => `${i.kind}:${i.text ?? ''}`);
    assert.ok(kinds.includes('user:Say hello'), kinds.join(' | '));
    assert.ok(kinds.includes('assistant:Hello from mock'), kinds.join(' | '));
    await waitFor(() => conn.of('notice').some((n) => n.kind === 'turn_complete' && n.sessionId === sid), 10_000, 'turn notice');
  });

  it('escalated command → phone approval → accept → command runs', async () => {
    await adapter.send(threadId, 'RUN_SHELL now');
    await waitFor(() => hub.pendingApprovals().some((a) => a.sessionId === sid), 30_000, 'approval');
    const a = hub.pendingApprovals().find((x) => x.sessionId === sid)!;
    assert.equal(a.kind, 'command');
    assert.match(a.summary, /echo baton-e2e/);
    assert.equal(a.reason, 'Baton e2e approval check');
    assert.equal(hub.getSession(sid)?.status, 'waiting');
    hub.respondApproval(a.id, 'allow');
    await waitFor(() => mock.requests.some((r) => r.last === 'function_call_output'), 30_000, 'command output sent to the model');
    await waitFor(() => hub.getSession(sid)?.status === 'idle', 30_000, 'idle');
    const page = await adapter.loadTranscript(threadId, 50);
    const cmd = page.items.find((i) => i.tool?.kind === 'shell' || i.tool?.name === 'commandExecution');
    assert.ok(cmd, page.items.map((i) => `${i.kind}/${i.tool?.kind ?? ''}`).join(' | '));
    assert.equal(cmd.tool?.status, 'ok');
    assert.match(cmd.tool?.output ?? '', /baton-e2e/);
    assert.ok(page.items.some((i) => i.kind === 'assistant' && i.text === 'Command done'));
  });

  it('settings, rename and interrupt are accepted by the real server', async () => {
    await adapter.setMode(threadId, 'never');
    await adapter.setMode(threadId, 'untrusted');
    if (adapter.info().modes?.some((m) => m.id === 'plan')) {
      await adapter.setMode(threadId, 'plan');
      await adapter.setMode(threadId, 'on-request');
    }
    await adapter.setModel(threadId, 'mock-model');
    await adapter.rename(threadId, 'E2E renamed');
    await waitFor(() => hub.getSession(sid)?.title === 'E2E renamed', 10_000, 'rename');

    await adapter.send(threadId, 'STALL here');
    await waitFor(() => hub.getSession(sid)?.status === 'running', 30_000, 'running');
    await waitFor(() => mock.requests.some((r) => r.last.includes('STALL')), 30_000, 'stalled request');
    await adapter.interrupt(threadId);
    await waitFor(() => hub.getSession(sid)?.status === 'idle', 30_000, 'idle after interrupt');
  });

  it('effort: thread/start, thread/settings/update and ultra reach the model request', async () => {
    const info = adapter.info();
    // model/list {includeHidden}: the bundled catalog's efforts, "ultra" included (gpt-5.6-sol/terra in 0.146).
    assert.ok(info.efforts?.includes('high') && info.efforts.includes('low'), String(info.efforts));
    const s = await adapter.start({ cwd: path.join(home, 'work'), prompt: 'Effort check one', effort: 'high' });
    hub.subscribe(conn, s.id);
    assert.equal(s.effort, 'high');
    await waitFor(() => mock.requests.some((r) => r.last.includes('Effort check one')), 30_000, 'request 1');
    assert.equal(mock.requests.find((r) => r.last.includes('Effort check one'))?.effort, 'high');
    await waitFor(() => hub.getSession(s.id)?.status === 'idle', 30_000, 'idle 1');
    await adapter.setEffort(s.nativeId, 'low');
    await waitFor(() => hub.getSession(s.id)?.effort === 'low', 10_000, 'thread/settings/updated');
    await adapter.send(s.nativeId, 'Effort check two');
    await waitFor(() => mock.requests.some((r) => r.last.includes('Effort check two')), 30_000, 'request 2');
    assert.equal(mock.requests.find((r) => r.last.includes('Effort check two'))?.effort, 'low');
    await waitFor(() => hub.getSession(s.id)?.status === 'idle', 30_000, 'idle 2');
    if (info.ultracode) {
      await adapter.setUltracode(s.nativeId, true);
      await waitFor(() => hub.getSession(s.id)?.ultracode === true, 10_000, 'ultracode on');
      await adapter.send(s.nativeId, 'Effort check three');
      await waitFor(() => mock.requests.some((r) => r.last.includes('Effort check three')), 30_000, 'request 3');
      // 0.146 sends the deepest reasoning ("max") for "ultra"; delegation is the rest of it.
      assert.ok(['max', 'ultra'].includes(mock.requests.find((r) => r.last.includes('Effort check three'))?.effort ?? ''));
      await waitFor(() => hub.getSession(s.id)?.status === 'idle', 30_000, 'idle 3');
      await adapter.setUltracode(s.nativeId, false);
      await waitFor(() => hub.getSession(s.id)?.effort === 'low', 10_000, 'back to low');
    }
  });

  it('multi-agent: a scripted delegation gives a task card and an agents card that follow the sub-agent', async () => {
    const before = mock.requests.length;
    const s = await adapter.start({ cwd: path.join(home, 'work'), prompt: 'DELEGATE this' });
    hub.subscribe(conn, s.id);
    const workflowCards = (): TranscriptItem[] =>
      conn.events
        .filter((e) => (e.event === 'item.added' || e.event === 'item.updated') && (e.data as { sessionId: string }).sessionId === s.id)
        .map((e) => (e.data as { item: TranscriptItem }).item)
        .filter((i) => i.tool?.kind === 'workflow');
    // spawn_agent → wait_agent → (the sub-agent answers) → the wait's result arrives with a
    // <subagent_notification> message → the parent answers and its turn ends.
    await waitFor(() => mock.requests.slice(before).some((r) => r.last.includes('SUBTASK')), 30_000, 'sub-agent request');
    await waitFor(() => workflowCards().at(-1)?.tool?.orchestration?.status === 'completed' && hub.getSession(s.id)?.status === 'idle', 60_000, 'run completed').catch((e: unknown) => {
      throw new Error(`${String(e)}; requests: ${JSON.stringify(mock.requests.slice(before))}`);
    });
    assert.ok(mock.requests.slice(before).some((r) => r.output?.includes('agent_id')), 'spawn_agent ran');
    // thread/read gives the sub-agent's nickname (Codex names every spawned agent).
    await waitFor(() => workflowCards().at(-1)?.tool?.orchestration?.agents[0]?.label !== 'SUBTASK say hi', 5000, 'nickname label');
    const cards = workflowCards();
    const final = cards.at(-1)?.tool;
    assert.equal(final?.orchestration?.agents[0].status, 'done');
    assert.ok((final?.orchestration?.agents[0].tokens ?? 0) > 0, 'the sub-agent thread reported its tokens');
    assert.ok(cards.some((c) => c.tool?.orchestration?.agents[0].status === 'running'), 'seen running');
    // The reloaded transcript has the same cards.
    const page = await adapter.loadTranscript(s.nativeId, 50);
    const spawn = page.items.find((i) => i.tool?.kind === 'task' && i.tool.name === 'collab.spawnAgent');
    const card = page.items.find((i) => i.tool?.kind === 'workflow');
    assert.equal(spawn?.tool?.orchestration?.status, 'completed');
    assert.equal(card?.tool?.orchestration?.agentsDone, 1);
    assert.equal(page.items.indexOf(card!), page.items.indexOf(spawn!) + 1, 'right after the spawn');
    assert.equal(card?.tool?.orchestration?.agents[0].label, final?.orchestration?.agents[0].label, 'same label (the thread nickname)');
  });

  it('recovers when the app-server dies: reconnects and resumes the thread', async () => {
    const pid = internals().privateServer?.pid;
    assert.ok(pid);
    process.kill(pid, 'SIGKILL');
    await waitFor(() => !!internals().privateServer?.pid && internals().privateServer?.pid !== pid && !!internals().privateServer?.isReady, 30_000, 'new app-server');
    await waitFor(() => hub.getSession(sid)?.control === 'managed', 30_000, 'managed again');
    await adapter.send(threadId, 'Say hello again');
    await waitFor(() => mock.requests.filter((r) => r.last.includes('hello again')).length >= 1, 30_000, 'turn after restart');
    await waitFor(() => hub.getSession(sid)?.status === 'idle', 30_000, 'idle');
  });

  it('only talks to 127.0.0.1', () => {
    const pid = internals().privateServer?.pid;
    assert.ok(pid);
    let out = '';
    try {
      out = execFileSync('lsof', ['-a', '-n', '-P', '-i', '-p', String(pid)], { encoding: 'utf8' });
    } catch {
      out = '';
    }
    const remote = out
      .split('\n')
      .slice(1)
      .filter(Boolean)
      .filter((l) => !/127\.0\.0\.1|\[::1\]|localhost/.test(l));
    assert.deepEqual(remote, []);
    assert.deepEqual(mock.otherPaths, []);
  });

  it('stop → history; listed with origin baton; takeover resumes it', async () => {
    await adapter.stop(threadId);
    assert.equal(hub.getSession(sid)?.control, 'history');
    await (adapter as unknown as { refreshThreads(p: number): Promise<void> }).refreshThreads(1);
    assert.equal(hub.getSession(sid)?.origin, 'baton');
    const s = await adapter.takeover(threadId);
    assert.equal(s.control, 'managed');
    assert.equal(s.nativeId, threadId);
  });

  it('shared mode with the real listener: attach, work, stop the server Baton started', async () => {
    const sock = path.join(home, 'app-server-control', 'app-server-control.sock');
    if (Buffer.byteLength(sock) > 103) return;
    await adapter.stop(threadId);
    await adapter.setSharedServer(true);
    await waitFor(() => !!internals().sharedServer?.isReady, 30_000, 'shared ready');
    assert.equal(internals().sharedServer?.owned, true);
    assert.ok(fs.existsSync(sock));
    const sharedPid = internals().sharedServer?.pid;
    assert.ok(sharedPid);
    const s = await adapter.start({ cwd: path.join(home, 'work'), prompt: 'Say hello shared' });
    hub.subscribe(conn, s.id);
    await waitFor(() => mock.requests.some((r) => r.last.includes('hello shared')), 30_000, 'shared turn');
    await waitFor(() => hub.getSession(s.id)?.status === 'idle', 30_000, 'idle (shared)');
    await adapter.setSharedServer(false);
    await waitFor(() => {
      try {
        process.kill(sharedPid, 0);
        return false;
      } catch {
        return true;
      }
    }, 20_000, 'shared server stopped');
    assert.equal(fs.existsSync(sock), false);
    await waitFor(() => hub.getSession(s.id)?.control === 'managed', 30_000, 'moved back to private');
  });
});
