#!/usr/bin/env node
/**
 * A fake `codex` CLI for the Codex adapter tests. Speaks the app-server JSON-RPC protocol
 * (0.146 shapes) over stdio (`codex app-server`) or WebSocket on the default control socket
 * (`codex app-server --listen unix://`), and answers `codex --version`.
 *
 * Environment:
 *   CODEX_HOME          where the control socket lives (shared mode)
 *   FAKE_CODEX_SEED     JSON file: { threads, turns, loaded?, locked? }
 *   FAKE_CODEX_CONTROL  Unix socket of the test's control server. Every message a client sends is
 *                       forwarded there; the test sends back { op: notify | request | exit | … }.
 *
 * Nothing here talks to a model or touches the real ~/.codex.
 */
import fs from 'node:fs';
import http from 'node:http';
import net from 'node:net';
import path from 'node:path';
import readline from 'node:readline';
import { WebSocketServer, type WebSocket } from 'ws';

type Json = Record<string, unknown>;

interface Client {
  id: number;
  send(msg: Json): void;
  initialized: boolean;
  subs: Set<string>;
}

interface Seed {
  threads?: Json[];
  turns?: Record<string, Json[]>;
  loaded?: string[];
  locked?: string[];
  noTurnsList?: boolean;
  /** model/list catalog (default: gpt-test + a hidden model). Hidden ones only with includeHidden. */
  models?: Json[];
  /** model/list page size (default: everything on one page). */
  modelPageSize?: number;
  /** Merged over the default config/read `config`. */
  config?: Json;
  /** Behave like an older server whose model/list has no `includeHidden`. */
  rejectIncludeHidden?: boolean;
  /** Shared mode: like codex, treat the first SIGTERM as a graceful drain that never finishes. */
  drainOnSigterm?: boolean;
}

const savedSettings = new Map<string, Json>();

const args = process.argv.slice(2);
if (args.includes('--version')) {
  process.stdout.write('codex-cli 0.146.0\n');
  process.exit(0);
}
if (args[0] !== 'app-server') {
  process.stderr.write(`fake codex: unsupported arguments ${args.join(' ')}\n`);
  process.exit(2);
}
const listenIdx = args.indexOf('--listen');
const listen = listenIdx >= 0 ? args[listenIdx + 1] : undefined;
const codexHome = process.env.CODEX_HOME ?? '/nonexistent-codex-home';

let seed: Seed = {};
try {
  if (process.env.FAKE_CODEX_SEED) seed = JSON.parse(fs.readFileSync(process.env.FAKE_CODEX_SEED, 'utf8')) as Seed;
} catch {
  seed = {};
}
// Threads created by an earlier fake process (a "crashed" server) survive, like rollouts on disk.
const stateFile = process.env.FAKE_CODEX_SEED ? `${process.env.FAKE_CODEX_SEED}.state` : undefined;
try {
  if (stateFile && fs.existsSync(stateFile)) {
    const saved = JSON.parse(fs.readFileSync(stateFile, 'utf8')) as Seed & { settings?: Record<string, Json>; counters?: Json };
    seed = { ...seed, threads: saved.threads, turns: saved.turns };
    if (saved.settings) for (const [k, v] of Object.entries(saved.settings)) savedSettings.set(k, v);
  }
} catch {
  /* start from the seed */
}

const threads = new Map<string, Json>();
for (const t of seed.threads ?? []) threads.set(String(t.id), { ...t });
const turns = new Map<string, Json[]>();
for (const [id, list] of Object.entries(seed.turns ?? {})) turns.set(id, list.map((x) => ({ ...x })));
const loaded = new Set<string>(seed.loaded ?? []);
const locked = new Set<string>(seed.locked ?? []);
const activeTurn = new Map<string, string>();
const settings = savedSettings;

function persist(): void {
  if (!stateFile) return;
  try {
    fs.writeFileSync(
      stateFile,
      JSON.stringify({ threads: [...threads.values()], turns: Object.fromEntries(turns), settings: Object.fromEntries(settings) }),
    );
  } catch {
    /* best effort */
  }
}

function settingsOf(id: string): Json {
  return settings.get(id) ?? { model: 'gpt-test', effort: 'low', approvalPolicy: 'on-request', collaborationMode: { mode: 'default', settings: { model: 'gpt-test', reasoning_effort: 'low', developer_instructions: null } } };
}
const clients = new Set<Client>();
let nextClientId = 1;
let nextThread = 1;
let nextTurn = 1;
let nextItem = 1;
let nextServerRequest = 0;

// --------------------------------------------------------------------------------- control channel

let control: net.Socket | undefined;
const controlQueue: string[] = [];

function toControl(obj: Json): void {
  const line = JSON.stringify(obj) + '\n';
  if (control && !control.destroyed) control.write(line);
  else controlQueue.push(line);
}

if (process.env.FAKE_CODEX_CONTROL) {
  const sock = net.connect(process.env.FAKE_CODEX_CONTROL);
  sock.on('connect', () => {
    control = sock;
    sock.write(JSON.stringify({ type: 'hello', pid: process.pid, mode: listen ? 'shared' : 'stdio' }) + '\n');
    for (const l of controlQueue.splice(0)) sock.write(l);
  });
  sock.on('error', () => undefined);
  const rl = readline.createInterface({ input: sock });
  rl.on('line', (line) => {
    try {
      onControl(JSON.parse(line) as Json);
    } catch {
      /* ignore */
    }
  });
}

function subscribersOf(threadId: unknown): Client[] {
  const all = [...clients].filter((c) => c.initialized);
  if (typeof threadId !== 'string') return all;
  return all.filter((c) => c.subs.has(threadId));
}

function notify(method: string, params: Json, threadId: unknown = params.threadId): void {
  for (const c of subscribersOf(threadId)) c.send({ method, params });
}

/** Parent of a spawned sub-agent thread (`parentThreadId` or `source.subAgent.thread_spawn`). */
function parentOf(thread: Json): string | undefined {
  if (typeof thread.parentThreadId === 'string') return thread.parentThreadId;
  const source = thread.source as Json | undefined;
  const sub = source && typeof source === 'object' ? (source.subAgent as Json | undefined) : undefined;
  const spawn = sub && typeof sub === 'object' ? (sub.thread_spawn as Json | undefined) : undefined;
  return spawn && typeof spawn.parent_thread_id === 'string' ? spawn.parent_thread_id : undefined;
}

function onControl(cmd: Json): void {
  switch (cmd.op) {
    case 'notify': {
      const params = (cmd.params ?? {}) as Json;
      const method = String(cmd.method);
      if (method === 'turn/started' && typeof params.threadId === 'string') {
        const turn = params.turn as Json | undefined;
        if (turn && typeof turn.id === 'string') activeTurn.set(params.threadId, turn.id);
      }
      if (method === 'thread/started' && params.thread && typeof params.thread === 'object') {
        // Like the real server: a spawned sub-agent's thread is followed by its parent's subscribers.
        const thread = params.thread as Json;
        const parent = parentOf(thread);
        if (typeof thread.id === 'string') {
          threads.set(thread.id, { ...thread });
          if (parent) for (const c of clients) if (c.subs.has(parent)) c.subs.add(thread.id);
        }
      }
      if (method === 'turn/completed' && typeof params.threadId === 'string') activeTurn.delete(params.threadId);
      if (cmd.all === true) for (const c of clients) c.send({ method, params });
      else notify(method, params);
      break;
    }
    case 'request': {
      const params = (cmd.params ?? {}) as Json;
      const id = typeof cmd.id === 'number' || typeof cmd.id === 'string' ? cmd.id : nextServerRequest++;
      const targets = subscribersOf(params.threadId ?? params.conversationId);
      for (const c of targets.length ? targets : [...clients]) c.send({ id, method: String(cmd.method), params });
      toControl({ type: 'requested', id });
      break;
    }
    case 'raw': {
      for (const c of clients) c.send(cmd.msg as Json);
      break;
    }
    case 'setActiveTurn':
      if (typeof cmd.threadId === 'string') {
        if (typeof cmd.turnId === 'string') activeTurn.set(cmd.threadId, cmd.turnId);
        else activeTurn.delete(cmd.threadId);
      }
      break;
    case 'lock':
      if (typeof cmd.threadId === 'string') locked.add(cmd.threadId);
      break;
    case 'storeTurn':
      // What the real server persists for a live turn (thread/turns/list serves it afterwards).
      if (typeof cmd.threadId === 'string' && cmd.turn && typeof cmd.turn === 'object') {
        turns.set(cmd.threadId, [...(turns.get(cmd.threadId) ?? []), cmd.turn as Json]);
      }
      break;
    case 'load':
      if (typeof cmd.threadId === 'string') loaded.add(cmd.threadId);
      break;
    case 'exit':
      process.exit(typeof cmd.code === 'number' ? cmd.code : 1);
      break;
    default:
      break;
  }
}

// ----------------------------------------------------------------------------------- protocol

function nowSecs(): number {
  return Math.floor(Date.now() / 1000);
}

function newThreadId(): string {
  for (;;) {
    const n = String(nextThread++).padStart(12, '0');
    const id = `019b0000-0000-7000-8000-${n}`;
    if (!threads.has(id)) return id;
  }
}

function threadStatus(id: string): Json {
  if (!loaded.has(id)) return { type: 'notLoaded' };
  return activeTurn.has(id) ? { type: 'active', activeFlags: [] } : { type: 'idle' };
}

function threadView(id: string): Json {
  const t = threads.get(id) ?? {};
  return { ...t, status: threadStatus(id), turns: [] };
}

function openResponse(id: string): Json {
  const t = threads.get(id) ?? {};
  const st = settingsOf(id);
  return {
    thread: threadView(id),
    model: st.model,
    modelProvider: 'openai',
    serviceTier: null,
    cwd: t.cwd ?? '/tmp',
    approvalPolicy: st.approvalPolicy,
    approvalsReviewer: 'user',
    sandbox: { type: 'workspaceWrite', writableRoots: [], networkAccess: false, excludeTmpdirEnvVar: false, excludeSlashTmp: false },
    activePermissionProfile: null,
    reasoningEffort: st.effort,
  };
}

function makeTurn(id: string, status: string): Json {
  return { id, items: [], itemsView: 'notLoaded', status, error: null, startedAt: nowSecs(), completedAt: null, durationMs: null };
}

function userItem(input: unknown): Json {
  return { type: 'userMessage', id: `item-${nextItem++}`, clientId: null, content: Array.isArray(input) ? input : [] };
}

class RpcFailure extends Error {
  constructor(
    readonly code: number,
    message: string,
  ) {
    super(message);
  }
}

function handle(client: Client, method: string, params: Json): unknown {
  if (method === 'initialize') {
    if (client.initialized) throw new RpcFailure(-32600, 'Already initialized');
    client.initialized = true;
    return { userAgent: 'fake_codex/0.146.0', codexHome, platformFamily: 'unix', platformOs: process.platform };
  }
  if (!client.initialized) throw new RpcFailure(-32600, 'Not initialized');
  const threadId = typeof params.threadId === 'string' ? params.threadId : '';
  switch (method) {
    case 'model/list': {
      if (seed.rejectIncludeHidden && params.includeHidden !== undefined) throw new RpcFailure(-32600, 'Invalid request: unknown field `includeHidden`');
      const catalog = seed.models ?? [
        {
          id: 'gpt-test',
          model: 'gpt-test',
          displayName: 'GPT Test',
          description: 'A fake model',
          hidden: false,
          isDefault: true,
          supportedReasoningEfforts: [
            { reasoningEffort: 'low', description: '' },
            { reasoningEffort: 'high', description: '' },
          ],
          defaultReasoningEffort: 'low',
        },
        { id: 'gpt-hidden', model: 'gpt-hidden', displayName: 'Hidden', description: '', hidden: true, isDefault: false, supportedReasoningEfforts: [], defaultReasoningEffort: 'low' },
      ];
      const visible = params.includeHidden === true ? catalog : catalog.filter((m) => m.hidden !== true);
      const size = seed.modelPageSize ?? visible.length;
      const start = typeof params.cursor === 'string' ? Number(params.cursor) : 0;
      return { data: visible.slice(start, start + size), nextCursor: start + size < visible.length ? String(start + size) : null };
    }
    case 'config/read':
      return {
        config: { model: 'gpt-test', approval_policy: 'on-request', sandbox_mode: 'workspace-write', sandbox_workspace_write: { network_access: true }, ...(seed.config ?? {}) },
        origins: {},
        layers: null,
      };
    case 'collaborationMode/list':
      return { data: [{ name: 'Plan', mode: 'plan', model: null, reasoning_effort: null }, { name: 'Default', mode: 'default', model: null, reasoning_effort: null }] };
    case 'thread/list': {
      const limit = typeof params.limit === 'number' ? params.limit : 50;
      const start = typeof params.cursor === 'string' ? Number(params.cursor) : 0;
      const all = [...threads.values()]
        .filter((t) => t.ephemeral !== true)
        .sort((a, b) => Number(b.updatedAt ?? 0) - Number(a.updatedAt ?? 0))
        .map((t) => threadView(String(t.id)));
      const data = all.slice(start, start + limit);
      return { data, nextCursor: start + limit < all.length ? String(start + limit) : null, backwardsCursor: null };
    }
    case 'thread/loaded/list':
      return { data: [...loaded], nextCursor: null };
    case 'thread/read': {
      if (!threads.has(threadId)) throw new RpcFailure(-32600, `thread not found: ${threadId}`);
      const view = threadView(threadId);
      if (params.includeTurns === true) view.turns = turns.get(threadId) ?? [];
      return { thread: view };
    }
    case 'thread/turns/list': {
      if (seed.noTurnsList) throw new RpcFailure(-32600, 'unknown variant `thread/turns/list`');
      if (!threads.has(threadId)) throw new RpcFailure(-32600, `thread not found: ${threadId}`);
      const list = [...(turns.get(threadId) ?? [])];
      const desc = params.sortDirection !== 'asc';
      if (desc) list.reverse();
      const limit = typeof params.limit === 'number' ? params.limit : list.length;
      const start = typeof params.cursor === 'string' ? Number(params.cursor) : 0;
      const view = params.itemsView === 'notLoaded' ? (t: Json) => ({ ...t, items: [], itemsView: 'notLoaded' }) : (t: Json) => t;
      const data = list.slice(start, start + limit).map(view);
      return { data, nextCursor: start + limit < list.length ? String(start + limit) : null, backwardsCursor: null };
    }
    case 'thread/start': {
      const id = newThreadId();
      threads.set(id, {
        id,
        sessionId: id,
        forkedFromId: null,
        parentThreadId: null,
        preview: '',
        ephemeral: false,
        isPinned: false,
        modelProvider: 'openai',
        createdAt: nowSecs(),
        updatedAt: nowSecs(),
        recencyAt: null,
        path: null,
        cwd: typeof params.cwd === 'string' ? params.cwd : '/tmp',
        cliVersion: '0.146.0',
        source: 'vscode',
        threadSource: null,
        agentNickname: null,
        agentRole: null,
        gitInfo: null,
        name: null,
      });
      const cfg = (params.config ?? {}) as Json;
      settings.set(id, {
        ...settingsOf(id),
        model: typeof params.model === 'string' ? params.model : 'gpt-test',
        effort: typeof cfg.model_reasoning_effort === 'string' ? cfg.model_reasoning_effort : 'low',
        approvalPolicy: params.approvalPolicy ?? 'on-request',
      });
      loaded.add(id);
      client.subs.add(id);
      persist();
      setImmediate(() => notify('thread/started', { thread: threadView(id) }, null));
      return openResponse(id);
    }
    case 'thread/resume': {
      if (!threads.has(threadId)) throw new RpcFailure(-32600, `thread not found: ${threadId}`);
      if (locked.has(threadId)) throw new RpcFailure(-32600, `thread ${threadId} already has an active writer`);
      loaded.add(threadId);
      client.subs.add(threadId);
      return openResponse(threadId);
    }
    case 'thread/fork': {
      const src = threads.get(threadId);
      if (!src) throw new RpcFailure(-32600, `thread not found: ${threadId}`);
      const id = newThreadId();
      threads.set(id, { ...src, id, sessionId: id, forkedFromId: threadId, name: null, source: 'vscode', createdAt: nowSecs(), updatedAt: nowSecs() });
      loaded.add(id);
      client.subs.add(id);
      persist();
      return openResponse(id);
    }
    case 'thread/unsubscribe':
      client.subs.delete(threadId);
      return { status: 'unsubscribed' };
    case 'thread/name/set': {
      if (typeof params.name !== 'string' || !params.name.trim()) throw new RpcFailure(-32600, 'name must not be empty');
      const t = threads.get(threadId);
      if (t) t.name = params.name;
      persist();
      setImmediate(() => notify('thread/name/updated', { threadId, threadName: params.name }));
      return {};
    }
    case 'thread/settings/update': {
      const next: Json = { ...settingsOf(threadId) };
      for (const k of ['model', 'effort', 'approvalPolicy', 'sandboxPolicy', 'collaborationMode']) if (params[k] !== undefined) next[k] = params[k];
      settings.set(threadId, next);
      persist();
      setImmediate(() => notify('thread/settings/updated', { threadId, threadSettings: { cwd: threads.get(threadId)?.cwd ?? '/tmp', ...next } }));
      return {};
    }
    case 'turn/start': {
      if (!threads.has(threadId)) throw new RpcFailure(-32600, `thread not found: ${threadId}`);
      // Overrides "apply to this turn and subsequent turns".
      const over: Json = {};
      for (const k of ['model', 'effort', 'approvalPolicy', 'sandboxPolicy', 'collaborationMode']) if (params[k] !== undefined) over[k] = params[k];
      if (Object.keys(over).length) settings.set(threadId, { ...settingsOf(threadId), ...over });
      const id = `turn-${nextTurn++}`;
      activeTurn.set(threadId, id);
      const turn = makeTurn(id, 'inProgress');
      const item = userItem(params.input);
      setImmediate(() => {
        notify('turn/started', { threadId, turn });
        notify('item/started', { threadId, turnId: id, item, startedAtMs: Date.now() });
        notify('item/completed', { threadId, turnId: id, item, completedAtMs: Date.now() });
      });
      return { turn };
    }
    case 'turn/steer': {
      const active = activeTurn.get(threadId);
      if (!active) throw new RpcFailure(-32600, 'no active turn to steer');
      if (params.expectedTurnId !== active) throw new RpcFailure(-32600, `expected active turn id \`${String(params.expectedTurnId)}\` but found \`${active}\``);
      const item = userItem(params.input);
      setImmediate(() => {
        notify('item/started', { threadId, turnId: active, item, startedAtMs: Date.now() });
        notify('item/completed', { threadId, turnId: active, item, completedAtMs: Date.now() });
      });
      return { turnId: active };
    }
    case 'turn/interrupt': {
      const active = activeTurn.get(threadId);
      if (!active || params.turnId !== active) throw new RpcFailure(-32600, 'no active turn to interrupt');
      activeTurn.delete(threadId);
      setImmediate(() => notify('turn/completed', { threadId, turn: { ...makeTurn(active, 'interrupted'), completedAt: nowSecs() } }));
      return {};
    }
    default:
      throw new RpcFailure(-32600, `unknown variant \`${method}\``);
  }
}

function onClientMessage(client: Client, line: string): void {
  let msg: Json;
  try {
    msg = JSON.parse(line) as Json;
  } catch {
    return;
  }
  toControl({ type: 'in', client: client.id, msg });
  if (typeof msg.method !== 'string') return; // a response to one of our requests, or junk
  if (msg.id === undefined) return; // notification (initialized)
  try {
    const result = handle(client, msg.method, (msg.params ?? {}) as Json);
    client.send({ id: msg.id, result });
  } catch (e) {
    const err = e instanceof RpcFailure ? { code: e.code, message: e.message } : { code: -32603, message: String(e) };
    client.send({ id: msg.id, error: err });
  }
}

// -------------------------------------------------------------------------------- transports

if (!listen) {
  const client: Client = {
    id: nextClientId++,
    initialized: false,
    subs: new Set(),
    send: (msg) => {
      process.stdout.write(JSON.stringify(msg) + '\n');
    },
  };
  clients.add(client);
  const rl = readline.createInterface({ input: process.stdin });
  rl.on('line', (line) => onClientMessage(client, line));
  rl.on('close', () => process.exit(0));
  process.stderr.write('fake codex app-server (stdio) ready\n');
} else {
  const dir = path.join(codexHome, 'app-server-control');
  const sock = path.join(dir, 'app-server-control.sock');
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const probe = net.connect(sock);
  probe.on('connect', () => {
    process.stderr.write('control socket is already in use\n');
    process.exit(1);
  });
  probe.on('error', () => {
    try {
      fs.unlinkSync(sock);
    } catch {
      /* none */
    }
    const server = http.createServer((_req, res) => {
      res.writeHead(426);
      res.end();
    });
    const wss = new WebSocketServer({ server, perMessageDeflate: false });
    wss.on('connection', (ws: WebSocket) => {
      const client: Client = {
        id: nextClientId++,
        initialized: false,
        subs: new Set(),
        send: (msg) => {
          if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(msg));
        },
      };
      clients.add(client);
      ws.on('message', (data) => onClientMessage(client, String(data)));
      ws.on('close', () => clients.delete(client));
      ws.on('error', () => clients.delete(client));
    });
    server.listen(sock, () => {
      fs.chmodSync(sock, 0o600);
      process.stderr.write('fake codex app-server (shared) listening\n');
    });
    const shutdown = (): void => {
      try {
        fs.unlinkSync(sock);
      } catch {
        /* gone */
      }
      process.exit(0);
    };
    let terms = 0;
    process.on('SIGTERM', () => {
      if (seed.drainOnSigterm && terms++ === 0) {
        process.stderr.write('fake codex app-server (shared) draining\n');
        return;
      }
      shutdown();
    });
    process.on('SIGINT', shutdown);
  });
}
