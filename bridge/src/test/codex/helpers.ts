/**
 * Test helpers for the Codex adapter: a temp CODEX_HOME / BATON_HOME, a wrapper script that runs
 * the fake app-server (fake-codex.js) as the `codex` binary, a control server to script it, and a
 * recording hub connection. Nothing here touches the real ~/.codex or ~/.baton.
 */
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';
import { CodexAdapter, type CodexAdapterOptions } from '../../adapters/codex/index.js';
import type { LockHolder, LockProbe, LockSnapshot } from '../../adapters/codex/locks.js';
import type { Presence } from '../../adapters/types.js';
import { Hub, type HubConnection } from '../../hub.js';
import { log } from '../../log.js';
import type { EventMap, EventName } from '../../protocol.js';

if (!process.env.BATON_LOG) log.setLevel('error');

type Json = Record<string, unknown>;

export function tempDir(prefix = 'bc-'): { dir: string; cleanup: () => void } {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  return { dir, cleanup: () => fs.rmSync(dir, { recursive: true, force: true }) };
}

export async function waitFor(cond: () => boolean, timeoutMs = 5000, what = 'condition'): Promise<void> {
  const start = Date.now();
  while (!cond()) {
    if (Date.now() - start > timeoutMs) throw new Error(`timed out waiting for ${what}`);
    await new Promise((r) => setTimeout(r, 5));
  }
}

export function tick(ms = 0): Promise<void> {
  return new Promise((r) => setTimeout(r, ms));
}

export class RecordingConnection implements HubConnection {
  readonly id = 'test-conn';
  readonly subscriptions = new Set<string>();
  readonly events: { event: string; data: unknown }[] = [];

  sendEvent<E extends EventName>(event: E, data: EventMap[E]): void {
    this.events.push({ event, data: JSON.parse(JSON.stringify(data)) });
  }

  of<E extends EventName>(event: E): EventMap[E][] {
    return this.events.filter((e) => e.event === event).map((e) => e.data as EventMap[E]);
  }

  clear(): void {
    this.events.length = 0;
  }
}

export class FakePresence implements Presence {
  isAway(): boolean {
    return false;
  }
  onChange(): () => void {
    return () => undefined;
  }
}

/** Lock probe returning whatever the test sets. */
export class FakeLockProbe implements LockProbe {
  holders = new Map<string, LockHolder[]>();
  calls = 0;
  async probe(): Promise<LockSnapshot> {
    this.calls++;
    return { holders: new Map(this.holders), files: new Set(this.holders.keys()), reliable: true, at: Date.now() };
  }
}

/** One fake app-server process, as seen through the control channel. */
export class FakeProcess {
  readonly inbox: { client: number; msg: Json }[] = [];
  readonly requested: unknown[] = [];
  closed = false;

  constructor(
    private readonly sock: net.Socket,
    readonly pid: number,
    readonly mode: 'stdio' | 'shared',
  ) {
    sock.on('close', () => {
      this.closed = true;
    });
    sock.on('error', () => undefined);
  }

  onLine(line: string): void {
    try {
      const m = JSON.parse(line) as Json;
      if (m.type === 'in') this.inbox.push({ client: Number(m.client), msg: m.msg as Json });
      else if (m.type === 'requested') this.requested.push(m.id);
    } catch {
      /* ignore */
    }
  }

  private cmd(obj: Json): void {
    if (!this.sock.destroyed) this.sock.write(JSON.stringify(obj) + '\n');
  }

  notify(method: string, params: Json, all = false): void {
    this.cmd({ op: 'notify', method, params, all });
  }

  request(method: string, params: Json, id?: number | string): void {
    this.cmd({ op: 'request', method, params, ...(id !== undefined ? { id } : {}) });
  }

  exit(code = 1): void {
    this.cmd({ op: 'exit', code });
  }

  lock(threadId: string): void {
    this.cmd({ op: 'lock', threadId });
  }

  load(threadId: string): void {
    this.cmd({ op: 'load', threadId });
  }

  /** Append a turn to the thread's stored history (thread/turns/list). */
  storeTurn(threadId: string, turn: Json): void {
    this.cmd({ op: 'storeTurn', threadId, turn });
  }

  /** Client → server messages with this method (requests and notifications). */
  calls(method: string): Json[] {
    return this.inbox.filter((m) => m.msg.method === method).map((m) => m.msg);
  }

  /** Client responses to server requests. */
  responses(): Json[] {
    return this.inbox.filter((m) => m.msg.method === undefined && m.msg.id !== undefined).map((m) => m.msg);
  }

  async waitCall(method: string, n = 1, timeoutMs = 5000): Promise<Json> {
    await waitFor(() => this.calls(method).length >= n, timeoutMs, `${method} #${n}`);
    return this.calls(method)[n - 1];
  }

  async waitResponse(id: unknown, timeoutMs = 5000): Promise<Json> {
    await waitFor(() => this.responses().some((r) => r.id === id), timeoutMs, `response to request ${String(id)}`);
    return this.responses().find((r) => r.id === id) as Json;
  }
}

export class ControlServer {
  readonly processes: FakeProcess[] = [];
  private readonly server: net.Server;
  private readonly sockets = new Set<net.Socket>();

  constructor(readonly socketPath: string) {
    this.server = net.createServer((sock) => {
      this.sockets.add(sock);
      sock.on('close', () => this.sockets.delete(sock));
      const rl = readline.createInterface({ input: sock });
      let proc: FakeProcess | undefined;
      rl.on('line', (line) => {
        if (proc) {
          proc.onLine(line);
          return;
        }
        try {
          const hello = JSON.parse(line) as Json;
          proc = new FakeProcess(sock, Number(hello.pid), hello.mode === 'shared' ? 'shared' : 'stdio');
          this.processes.push(proc);
        } catch {
          sock.destroy();
        }
      });
      sock.on('error', () => undefined);
    });
  }

  listen(): Promise<void> {
    return new Promise((resolve) => this.server.listen(this.socketPath, () => resolve()));
  }

  latest(mode?: 'stdio' | 'shared'): FakeProcess {
    const list = mode ? this.processes.filter((p) => p.mode === mode) : this.processes;
    const p = list[list.length - 1];
    if (!p) throw new Error('no fake process connected');
    return p;
  }

  async waitProcess(n: number, mode?: 'stdio' | 'shared', timeoutMs = 8000): Promise<FakeProcess> {
    await waitFor(() => (mode ? this.processes.filter((p) => p.mode === mode) : this.processes).length >= n, timeoutMs, `fake process #${n}`);
    return this.latest(mode);
  }

  /** Stops listening and drops every fake's control connection (fakes left running do not block it). */
  close(): Promise<void> {
    for (const sock of this.sockets) sock.destroy();
    this.sockets.clear();
    return new Promise((resolve) => this.server.close(() => resolve()));
  }
}

export interface FakeEnv {
  dir: string;
  codexHome: string;
  batonHome: string;
  binary: string;
  seedFile: string;
  control: ControlServer;
  cleanup(): Promise<void>;
}

const here = path.dirname(fileURLToPath(import.meta.url));

export async function makeFakeEnv(seed: Json = {}): Promise<FakeEnv> {
  // Not realpath'd: on macOS /var/folders/… is short enough for the shared control socket
  // (<CODEX_HOME>/app-server-control/app-server-control.sock ≤ 103 bytes); /private/var/… is not.
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'bc-'));
  const cleanup = (): void => fs.rmSync(dir, { recursive: true, force: true });
  const codexHome = dir;
  const batonHome = path.join(dir, 'b');
  fs.mkdirSync(batonHome, { recursive: true });
  const seedFile = path.join(dir, 'seed.json');
  fs.writeFileSync(seedFile, JSON.stringify(seed));
  const binary = path.join(dir, 'codex');
  const fake = path.join(here, 'fake-codex.js');
  fs.writeFileSync(binary, `#!/bin/sh\nexec '${process.execPath}' '${fake}' "$@"\n`, { mode: 0o755 });
  const control = new ControlServer(path.join(dir, 'c.sock'));
  await control.listen();
  return {
    dir,
    codexHome,
    batonHome,
    binary,
    seedFile,
    control,
    cleanup: async () => {
      await control.close();
      cleanup();
    },
  };
}

export interface Harness {
  env: FakeEnv;
  hub: Hub;
  adapter: CodexAdapter;
  conn: RecordingConnection;
  probe: FakeLockProbe;
  dispose(): Promise<void>;
}

export async function startHarness(seed: Json = {}, extra: Partial<CodexAdapterOptions> = {}, shared = false): Promise<Harness> {
  const env = await makeFakeEnv(seed);
  const probe = new FakeLockProbe();
  const hub = new Hub();
  const adapter = new CodexAdapter({
    presence: new FakePresence(),
    codexHome: env.codexHome,
    codexBinary: env.binary,
    batonHome: env.batonHome,
    pathOverride: process.env.PATH ?? '/usr/bin:/bin',
    childEnv: { FAKE_CODEX_SEED: env.seedFile, FAKE_CODEX_CONTROL: env.control.socketPath },
    lockProbe: probe,
    reconnectDelaysMs: [50, 100, 200],
    pollIntervalMs: 60_000,
    loadedPollMs: 100,
    startDelayMs: 0,
    initWaitMs: 10_000,
    watchFs: false,
    sharedStartTimeoutMs: 8000,
    ...extra,
  });
  hub.registerAdapter(adapter);
  const conn = new RecordingConnection();
  hub.attach(conn);
  await adapter.init(hub);
  await adapter.setSharedServer(shared);
  return {
    env,
    hub,
    adapter,
    conn,
    probe,
    dispose: async () => {
      hub.detach(conn);
      await adapter.dispose();
      await env.cleanup();
    },
  };
}

/** A Codex `Thread` as thread/list returns it. */
export function threadFixture(id: string, over: Json = {}): Json {
  return {
    id,
    sessionId: id,
    forkedFromId: null,
    parentThreadId: null,
    preview: 'Fix the flaky test\nand more details',
    ephemeral: false,
    isPinned: false,
    modelProvider: 'openai',
    createdAt: 1_765_400_000,
    updatedAt: 1_765_400_100,
    recencyAt: null,
    status: { type: 'notLoaded' },
    path: null,
    cwd: '/work/project-a',
    cliVersion: '0.146.0',
    source: 'cli',
    threadSource: null,
    agentNickname: null,
    agentRole: null,
    gitInfo: { sha: 'abc', branch: 'main', originUrl: null },
    name: null,
    turns: [],
    ...over,
  };
}

export const T1 = '019b1111-0000-7000-8000-000000000001';
export const T2 = '019b1111-0000-7000-8000-000000000002';
export const T3 = '019b1111-0000-7000-8000-000000000003';
export const T4 = '019b1111-0000-7000-8000-000000000004';
