import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { WebSocket } from 'ws';
import type { AgentAdapter, StartOptions, TranscriptPage } from '../../adapters/types.js';
import { Bridge, type BridgeOptions, type HookFunctions, type TrustChecker } from '../../bridge.js';
import type { Hub } from '../../hub.js';
import { log } from '../../log.js';
import { batonPaths } from '../../paths.js';
import type { Agent, AgentInfo, EventFrame, Project, ResponseFrame, Session, TranscriptItem } from '../../protocol.js';

if (!process.env.BATON_LOG) log.setLevel('error');

/** A fresh private temp directory (short path: Unix socket paths are limited to ~104 bytes). */
export function tempDir(prefix = 'bt-'): { dir: string; cleanup: () => void } {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  return { dir, cleanup: () => fs.rmSync(dir, { recursive: true, force: true }) };
}

export function makeSession(agent: Agent, nativeId: string, patch: Partial<Session> = {}): Session {
  const now = Date.now();
  return {
    id: `${agent}:${nativeId}`,
    agent,
    nativeId,
    title: 'Test session',
    cwd: '/tmp/project',
    projectName: 'project',
    status: 'idle',
    control: 'managed',
    origin: 'baton',
    createdAt: now,
    updatedAt: now,
    pendingApprovals: 0,
    capabilities: {
      send: true,
      interrupt: true,
      setMode: true,
      setModel: true,
      takeover: false,
      rename: true,
      stop: true,
      nudge: false,
    },
    ...patch,
  };
}

export function makeItem(id: string, text: string, kind: TranscriptItem['kind'] = 'assistant'): TranscriptItem {
  return { id, kind, ts: Date.now(), text };
}

/** In-memory adapter that records calls; drives the hub like a real adapter would. */
export class FakeAdapter implements AgentAdapter {
  hub?: Hub;
  readonly watched = new Set<string>();
  readonly sent: { nativeId: string; text: string }[] = [];
  readonly startCalls: StartOptions[] = [];
  readonly stopped: string[] = [];
  readonly interrupted: string[] = [];
  /** Merged into info() (efforts, ultracode, …). */
  infoPatch: Partial<AgentInfo> = {};
  /** Replaces the default start (which publishes a running managed session). */
  startImpl?: (opts: StartOptions) => Promise<Session>;
  /** Optional adapter methods; tests assign them where an agent supports them. */
  setEffort?(nativeId: string, effort: string): Promise<void>;
  setUltracode?(nativeId: string, enabled: boolean): Promise<void>;
  private startCount = 0;
  readonly hookCalls: { event: string; payload: unknown; managedHint?: string }[] = [];
  hookImpl: (event: string, payload: unknown, opts: { managedHint?: string; signal: AbortSignal }) => Promise<unknown> = async () =>
    null;
  disposed = false;
  sharedServer: boolean[] = [];

  constructor(
    readonly agent: Agent,
    private readonly sessions: string[] = ['s1'],
  ) {}

  async init(hub: Hub): Promise<void> {
    this.hub = hub;
    for (const id of this.sessions) hub.upsertSession(makeSession(this.agent, id));
  }

  info(): AgentInfo {
    return {
      available: true,
      version: '9.9.9-test',
      models: [{ id: 'm1', label: 'Model 1', isDefault: true }],
      modes: [{ id: 'default', label: 'Ask', isDefault: true }],
      ...this.infoPatch,
    };
  }

  async loadTranscript(nativeId: string, limit: number): Promise<TranscriptPage> {
    const items = [makeItem(`${nativeId}-u1`, 'hello', 'user'), makeItem(`${nativeId}-a1`, 'hi there')];
    return { items: items.slice(-limit), cursor: 'older' };
  }

  async loadHistory(nativeId: string, _cursor: string, _limit: number): Promise<TranscriptPage> {
    return { items: [makeItem(`${nativeId}-u0`, 'first', 'user')] };
  }

  watch(nativeId: string): void {
    this.watched.add(nativeId);
  }

  unwatch(nativeId: string): void {
    this.watched.delete(nativeId);
  }

  async start(opts: StartOptions): Promise<Session> {
    this.startCalls.push(opts);
    if (this.startImpl) return this.startImpl(opts);
    const s = makeSession(this.agent, `new-${this.startCount++}`, { cwd: opts.cwd, status: 'running', projectName: path.basename(opts.cwd) });
    this.hub?.upsertSession(s);
    return s;
  }

  async send(nativeId: string, text: string): Promise<void> {
    this.sent.push({ nativeId, text });
  }

  async interrupt(nativeId: string): Promise<void> {
    this.interrupted.push(nativeId);
  }
  async takeover(nativeId: string): Promise<Session> {
    return makeSession(this.agent, nativeId);
  }
  async setMode(): Promise<void> {}
  async setModel(): Promise<void> {}
  async stop(nativeId: string): Promise<void> {
    this.stopped.push(nativeId);
    const id = `${this.agent}:${nativeId}`;
    const s = this.hub?.getBaseSession(id);
    if (s) this.hub?.upsertSession({ ...s, status: 'ended', control: 'history', capabilities: { ...s.capabilities, send: false, interrupt: false, stop: false, takeover: true } });
  }
  async rename(): Promise<void> {}
  async projects(): Promise<Project[]> {
    return [];
  }

  async handleHook(event: string, payload: unknown, opts: { managedHint?: string; signal: AbortSignal }): Promise<unknown> {
    this.hookCalls.push({ event, payload, managedHint: opts.managedHint });
    return this.hookImpl(event, payload, opts);
  }

  async setSharedServer(enabled: boolean): Promise<void> {
    this.sharedServer.push(enabled);
  }

  async dispose(): Promise<void> {
    this.disposed = true;
  }
}

export class FakeHooks implements HookFunctions {
  isInstalled = false;
  installs = 0;
  lastOpts?: { scriptPath: string; socketPath: string };
  async install(opts: { scriptPath: string; socketPath: string }) {
    this.installs++;
    this.lastOpts = opts;
    this.isInstalled = true;
    return { settingsPath: '/tmp/fake/settings.json', backupPath: '/tmp/fake/settings.json.bak', events: ['PermissionRequest'] };
  }
  async uninstall(): Promise<boolean> {
    const was = this.isInstalled;
    this.isInstalled = false;
    return was;
  }
  installed(): boolean {
    return this.isInstalled;
  }
}

export interface TestBridge {
  bridge: Bridge;
  claude: FakeAdapter;
  codex: FakeAdapter;
  hooks: FakeHooks;
  home: string;
  stop(): Promise<void>;
}

/** Claude Code workspace trust from a fixed list of trusted folders (and their subfolders). */
export class FakeTrust implements TrustChecker {
  readonly asked: string[] = [];
  constructor(readonly trusted: string[] = []) {}
  async isTrusted(dir: string): Promise<boolean> {
    this.asked.push(dir);
    return this.trusted.some((t) => dir === t || dir.startsWith(t + path.sep));
  }
}

/**
 * A bridge on an ephemeral port with fake adapters, in a temp BATON_HOME (or `home`), mDNS off and
 * workspace trust not reported unless given. Real adapters are never constructed (they would read
 * ~/.claude and ~/.codex).
 */
export async function startTestBridge(
  overrides: Omit<Partial<BridgeOptions>, 'adapters'> & { claude?: FakeAdapter; codex?: FakeAdapter; home?: string } = {},
): Promise<TestBridge> {
  const { dir, cleanup } = overrides.home ? { dir: '', cleanup: () => undefined } : tempDir();
  const { claude = new FakeAdapter('claude'), codex = new FakeAdapter('codex', []), home: givenHome, ...rest } = overrides;
  const home = givenHome ?? path.join(dir, 'home');
  const hooks = new FakeHooks();
  const bridge = await Bridge.start({
    paths: batonPaths(home),
    workspaceTrust: null,
    port: 0,
    host: '127.0.0.1',
    insecure: true,
    mdns: false,
    hooks,
    presenceProbe: async () => ({ idleSeconds: 0, locked: false }),
    net: {
      interfaces: () => ({ en0: [{ address: '192.168.1.50', family: 'IPv4', internal: false, netmask: '255.255.255.0', mac: '00:11:22:33:44:55', cidr: '192.168.1.50/24' }] }),
      hostname: () => 'testhost',
      tailscale: async () => null,
      localHostName: async () => null,
    },
    ...rest,
    adapters: { claude, codex },
  });
  return {
    bridge,
    claude,
    codex,
    hooks,
    home,
    stop: async () => {
      await bridge.stop();
      cleanup();
    },
  };
}

/** Pair a device over HTTP with a fresh code; returns its token. */
export async function pairDevice(bridge: Bridge, name = 'Pixel Test'): Promise<{ token: string; deviceId: string; body: Record<string, unknown> }> {
  const { code } = await bridge.createPairing();
  const res = await fetch(`http://127.0.0.1:${bridge.port}/pair`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, device: { name, model: 'Pixel 10 Pro', platform: 'android', appVersion: '1.0.0' } }),
  });
  if (res.status !== 200) throw new Error(`pairing failed: ${res.status}`);
  const body = (await res.json()) as Record<string, unknown>;
  return { token: String(body.token), deviceId: String(body.deviceId), body };
}

/** Minimal protocol client for tests. */
export class TestClient {
  private nextId = 1;
  private readonly pending = new Map<string, (f: ResponseFrame) => void>();
  readonly events: EventFrame[] = [];
  private readonly waiters: { match: (e: EventFrame) => boolean; resolve: (e: EventFrame) => void }[] = [];
  closeCode?: number;
  readonly closed: Promise<number>;

  private constructor(readonly ws: WebSocket) {
    ws.on('message', (data) => {
      const frame = JSON.parse(String(data)) as ResponseFrame | EventFrame;
      if (frame.type === 'res') {
        const cb = this.pending.get(String(frame.id));
        this.pending.delete(String(frame.id));
        cb?.(frame);
      } else if (frame.type === 'evt') {
        this.events.push(frame);
        for (const w of [...this.waiters]) {
          if (w.match(frame)) {
            this.waiters.splice(this.waiters.indexOf(w), 1);
            w.resolve(frame);
          }
        }
      }
    });
    this.closed = new Promise((resolve) =>
      ws.on('close', (code) => {
        this.closeCode = code;
        resolve(code);
      }),
    );
  }

  static connect(url: string, token: string): Promise<TestClient> {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(url, { headers: { Authorization: `Bearer ${token}` } });
      let settled = false;
      ws.on('error', (e) => {
        if (!settled) {
          settled = true;
          reject(e);
        }
      });
      ws.once('open', () => {
        settled = true;
        resolve(new TestClient(ws));
      });
      ws.once('unexpected-response', (_req, res) => {
        res.resume();
        if (!settled) {
          settled = true;
          reject(new Error(`HTTP ${res.statusCode}`));
        }
        ws.terminate();
      });
    });
  }

  request(method: string, params: unknown = {}): Promise<ResponseFrame> {
    const id = `t${this.nextId++}`;
    return new Promise((resolve) => {
      this.pending.set(id, resolve);
      this.ws.send(JSON.stringify({ type: 'req', id, method, params }));
    });
  }

  async call<T = Record<string, unknown>>(method: string, params: unknown = {}): Promise<T> {
    const res = await this.request(method, params);
    if (!res.ok) throw new Error(`${method} failed: ${res.error.code}: ${res.error.message}`);
    return res.result as T;
  }

  waitForEvent(event: string, match: (e: EventFrame) => boolean = () => true, timeoutMs = 3000): Promise<EventFrame> {
    const existing = this.events.find((e) => e.event === event && match(e));
    if (existing) return Promise.resolve(existing);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`timed out waiting for ${event}`)), timeoutMs);
      this.waiters.push({
        match: (e) => e.event === event && match(e),
        resolve: (e) => {
          clearTimeout(timer);
          resolve(e);
        },
      });
    });
  }

  close(): void {
    this.ws.close();
  }
}

/** Status code of a WebSocket upgrade attempt that the server rejects (or 101 when it opens). */
export function upgradeStatus(url: string, headers: Record<string, string> = {}): Promise<number> {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { headers });
    let settled = false;
    ws.on('error', (e) => {
      if (!settled) {
        settled = true;
        reject(e);
      }
    });
    ws.once('open', () => {
      settled = true;
      resolve(101);
      ws.close();
    });
    ws.once('unexpected-response', (_req, res) => {
      res.resume();
      if (!settled) {
        settled = true;
        resolve(res.statusCode ?? 0);
      }
      ws.terminate();
    });
  });
}

export function sleep(ms: number): Promise<void> {
  return new Promise((r) => setTimeout(r, ms));
}
