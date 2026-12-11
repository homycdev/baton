import { promises as fs } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import type { Hub, HubConnection } from './hub.js';
import {
  BatonError,
  LIMITS,
  PROTOCOL_VERSION,
  type Agent,
  type AwayMode,
  type BridgeSettings,
  type Decision,
  type FsEntry,
  type HelloResult,
  type MachineInfo,
  type MethodName,
  type Project,
} from './protocol.js';
import { wireItems, wireProject } from './wire.js';

/** What the RPC layer needs from the rest of the bridge (implemented in bridge.ts). */
export interface BridgeContext {
  hub: Hub;
  machineInfo(): MachineInfo;
  settings(): BridgeSettings;
  /** Persist + broadcast `settings.updated` and `machine.updated`. */
  updateSettings(patch: Partial<BridgeSettings>): BridgeSettings;
  /** Install Baton's Claude Code hooks (backup + merge), then broadcast `machine.updated`. */
  installHooks(): Promise<void>;
  /** Remove exactly Baton's hook entries, then broadcast `machine.updated`. */
  uninstallHooks(): Promise<void>;
}

type Params = Record<string, unknown>;

function obj(p: unknown): Params {
  if (p == null) return {};
  if (typeof p !== 'object' || Array.isArray(p)) throw new BatonError('bad_request', 'params must be an object');
  return p as Params;
}

function str(p: Params, key: string): string {
  const v = p[key];
  if (typeof v !== 'string' || v.length === 0) throw new BatonError('bad_request', `Missing string param "${key}"`);
  return v;
}

function optStr(p: Params, key: string): string | undefined {
  const v = p[key];
  if (v == null) return undefined;
  if (typeof v !== 'string') throw new BatonError('bad_request', `Param "${key}" must be a string`);
  return v.length ? v : undefined;
}

function optInt(p: Params, key: string, min: number, max: number): number | undefined {
  const v = p[key];
  if (v == null) return undefined;
  if (typeof v !== 'number' || !Number.isFinite(v)) throw new BatonError('bad_request', `Param "${key}" must be a number`);
  return Math.max(min, Math.min(max, Math.floor(v)));
}

const DECISIONS: Decision[] = ['allow', 'allowAlways', 'deny'];
const AWAY_MODES: AwayMode[] = ['auto', 'on', 'off'];
const AGENTS: Agent[] = ['claude', 'codex'];

const PROJECT_MARKERS = [
  '.git', 'package.json', 'Cargo.toml', 'go.mod', 'pyproject.toml', 'build.gradle', 'build.gradle.kts',
  'settings.gradle.kts', 'pom.xml', 'CLAUDE.md', 'AGENTS.md', 'Makefile', 'Gemfile', 'composer.json',
];

function expandHome(p: string): string {
  if (p === '~') return os.homedir();
  if (p.startsWith('~/')) return path.join(os.homedir(), p.slice(2));
  return p;
}

async function isDirectory(p: string): Promise<boolean> {
  try {
    return (await fs.stat(p)).isDirectory();
  } catch {
    return false;
  }
}

async function listDirs(dir: string): Promise<{ path: string; parent?: string; entries: FsEntry[] }> {
  const abs = path.resolve(expandHome(dir));
  if (!(await isDirectory(abs))) throw new BatonError('not_found', `Not a directory: ${abs}`);
  const dirents = await fs.readdir(abs, { withFileTypes: true }).catch((e: NodeJS.ErrnoException) => {
    throw new BatonError('bad_request', `Cannot read ${abs}: ${e.code ?? e.message}`);
  });
  const dirs = dirents
    .filter((d) => (d.isDirectory() || d.isSymbolicLink()) && !d.name.startsWith('.'))
    .slice(0, 500);
  const entries: FsEntry[] = [];
  await Promise.all(
    dirs.map(async (d) => {
      const p = path.join(abs, d.name);
      if (d.isSymbolicLink() && !(await isDirectory(p))) return;
      let isProject = false;
      try {
        const inner = await fs.readdir(p);
        isProject = inner.some((n) => PROJECT_MARKERS.includes(n));
      } catch {
        /* unreadable: still list it */
      }
      entries.push({ name: d.name, path: p, isDir: true, isProject });
    }),
  );
  entries.sort((a, b) => Number(b.isProject) - Number(a.isProject) || a.name.localeCompare(b.name));
  const parent = path.dirname(abs);
  return { path: abs, parent: parent !== abs ? parent : undefined, entries };
}

async function mergedProjects(hub: Hub): Promise<Project[]> {
  const byPath = new Map<string, Project>();
  const lists = await Promise.all(
    hub.allAdapters().map((a) => a.projects().catch(() => [] as Project[])),
  );
  for (const list of lists) {
    for (const p of list) {
      const cur = byPath.get(p.path);
      if (!cur) {
        byPath.set(p.path, { ...p, agents: [...p.agents] });
      } else {
        cur.lastUsed = Math.max(cur.lastUsed, p.lastUsed);
        cur.sessionCount += p.sessionCount;
        for (const a of p.agents) if (!cur.agents.includes(a)) cur.agents.push(a);
      }
    }
  }
  return [...byPath.values()]
    .sort((a, b) => b.lastUsed - a.lastUsed)
    .slice(0, 60)
    .map(wireProject);
}

/**
 * Execute one request for one connection. Throws BatonError for expected failures; the server turns
 * any throw into an error response (non-Baton errors become `internal`).
 */
export async function handleRequest(
  ctx: BridgeContext,
  conn: HubConnection,
  method: MethodName | string,
  rawParams: unknown,
): Promise<unknown> {
  const hub = ctx.hub;
  const p = obj(rawParams);

  switch (method as MethodName) {
    case 'hello': {
      const result: HelloResult = {
        protocol: PROTOCOL_VERSION,
        machine: ctx.machineInfo(),
        settings: ctx.settings(),
        sessions: hub.listSessions(),
        approvals: hub.pendingApprovals(),
        serverTime: Date.now(),
      };
      return result;
    }

    case 'ping':
      return { now: Date.now() };

    case 'sessions.list':
      return { sessions: hub.listSessions() };

    case 'session.subscribe': {
      const id = str(p, 'sessionId');
      hub.requireSession(id);
      const limit = optInt(p, 'limit', 1, 1000) ?? LIMITS.defaultTail;
      const { adapter, nativeId } = hub.route(id);
      // Subscribe before loading so no live item is lost; the phone upserts by item id.
      hub.subscribe(conn, id);
      try {
        const page = await adapter.loadTranscript(nativeId, limit);
        return { session: hub.requireSession(id), items: wireItems(page.items), cursor: page.cursor };
      } catch (e) {
        hub.unsubscribe(conn, id);
        throw e;
      }
    }

    case 'session.unsubscribe': {
      hub.unsubscribe(conn, str(p, 'sessionId'));
      return {};
    }

    case 'session.history': {
      const id = str(p, 'sessionId');
      hub.requireSession(id);
      const { adapter, nativeId } = hub.route(id);
      const limit = optInt(p, 'limit', 1, 500) ?? LIMITS.defaultHistoryPage;
      const page = await adapter.loadHistory(nativeId, str(p, 'cursor'), limit);
      return { ...page, items: wireItems(page.items) };
    }

    case 'session.send': {
      const id = str(p, 'sessionId');
      const text = str(p, 'text');
      const s = hub.requireSession(id);
      if (!s.capabilities.send && !s.capabilities.nudge) {
        throw new BatonError('not_controllable', 'This session is running elsewhere. Take it over to send messages.');
      }
      const { adapter, nativeId } = hub.route(id);
      await adapter.send(nativeId, text);
      return {};
    }

    case 'session.interrupt': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.interrupt) throw new BatonError('not_controllable', 'Cannot interrupt this session');
      const { adapter, nativeId } = hub.route(id);
      await adapter.interrupt(nativeId);
      return {};
    }

    case 'session.start': {
      const agent = str(p, 'agent') as Agent;
      if (!AGENTS.includes(agent)) throw new BatonError('bad_request', `Unknown agent ${agent}`);
      const adapter = hub.adapter(agent);
      const info = adapter.info();
      if (!info.available) {
        throw new BatonError('agent_unavailable', info.error ?? `${agent} is not installed on this computer`);
      }
      const cwd = path.resolve(expandHome(str(p, 'cwd')));
      if (!(await isDirectory(cwd))) throw new BatonError('bad_request', `Folder does not exist: ${cwd}`);
      const session = await adapter.start({
        cwd,
        prompt: str(p, 'prompt'),
        model: optStr(p, 'model'),
        mode: optStr(p, 'mode'),
        effort: optStr(p, 'effort'),
      });
      return { session };
    }

    case 'session.takeover': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.takeover) throw new BatonError('unsupported', 'This session cannot be taken over');
      const { adapter, nativeId } = hub.route(id);
      return { session: await adapter.takeover(nativeId) };
    }

    case 'session.setMode': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.setMode) throw new BatonError('not_controllable', 'Cannot change the mode of this session');
      const { adapter, nativeId } = hub.route(id);
      await adapter.setMode(nativeId, str(p, 'mode'));
      return {};
    }

    case 'session.setModel': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.setModel) throw new BatonError('not_controllable', 'Cannot change the model of this session');
      const { adapter, nativeId } = hub.route(id);
      await adapter.setModel(nativeId, str(p, 'model'));
      return {};
    }

    case 'session.stop': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.stop) throw new BatonError('not_controllable', 'Only sessions started from Baton can be stopped');
      const { adapter, nativeId } = hub.route(id);
      await adapter.stop(nativeId);
      return {};
    }

    case 'session.rename': {
      const id = str(p, 'sessionId');
      const s = hub.requireSession(id);
      if (!s.capabilities.rename) throw new BatonError('unsupported', 'This session cannot be renamed');
      const { adapter, nativeId } = hub.route(id);
      await adapter.rename(nativeId, str(p, 'title').slice(0, 200));
      return {};
    }

    case 'approval.respond': {
      const decision = str(p, 'decision') as Decision;
      if (!DECISIONS.includes(decision)) throw new BatonError('bad_request', `Unknown decision ${decision}`);
      let answers: Record<string, string> | undefined;
      if (p.answers != null) {
        if (typeof p.answers !== 'object' || Array.isArray(p.answers)) {
          throw new BatonError('bad_request', 'answers must be an object');
        }
        answers = {};
        for (const [k, v] of Object.entries(p.answers as Record<string, unknown>)) {
          if (typeof v === 'string') answers[k] = v;
        }
      }
      hub.respondApproval(str(p, 'approvalId'), decision, optStr(p, 'message'), answers);
      return {};
    }

    case 'projects.list':
      return { projects: await mergedProjects(hub) };

    case 'fs.list':
      return listDirs(optStr(p, 'path') ?? os.homedir());

    case 'settings.update': {
      const patch: Partial<BridgeSettings> = {};
      const away = optStr(p, 'awayMode') as AwayMode | undefined;
      if (away !== undefined) {
        if (!AWAY_MODES.includes(away)) throw new BatonError('bad_request', `Unknown awayMode ${away}`);
        patch.awayMode = away;
      }
      const shared = p['codexSharedServer'];
      if (shared !== undefined && shared !== null) {
        if (typeof shared !== 'boolean') throw new BatonError('bad_request', 'Param "codexSharedServer" must be a boolean');
        patch.codexSharedServer = shared;
      }
      return { settings: ctx.updateSettings(patch) };
    }

    case 'hooks.install':
      await ctx.installHooks();
      return { machine: ctx.machineInfo() };

    case 'hooks.uninstall':
      await ctx.uninstallHooks();
      return { machine: ctx.machineInfo() };

    default:
      throw new BatonError('bad_request', `Unknown method ${String(method)}`);
  }
}
