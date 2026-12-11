/**
 * Test helpers for the Claude adapter: temp dirs, a recording hub connection, a controllable
 * presence, a fake Agent SDK and synthetic transcript lines. Nothing here touches the real home.
 */
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import type { ModelInfo, Options, PermissionMode, SDKMessage, SDKUserMessage } from '@anthropic-ai/claude-agent-sdk';
import type { ClaudeSdk, FlagSettings, QueryHandle } from '../../adapters/claude/sdk.js';
import type { ProcessProbe } from '../../adapters/claude/registry.js';
import type { Presence } from '../../adapters/types.js';
import type { HubConnection } from '../../hub.js';
import { log } from '../../log.js';
import type { EventMap, EventName } from '../../protocol.js';

if (!process.env.BATON_LOG) log.setLevel('error');

export function tempDir(prefix = 'btc-'): { dir: string; cleanup: () => void } {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), prefix)));
  return { dir, cleanup: () => fs.rmSync(dir, { recursive: true, force: true }) };
}

export async function waitFor(cond: () => boolean, timeoutMs = 3000, what = 'condition'): Promise<void> {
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
    this.events.push({ event, data });
  }

  of<E extends EventName>(event: E): EventMap[E][] {
    return this.events.filter((e) => e.event === event).map((e) => e.data as EventMap[E]);
  }

  clear(): void {
    this.events.length = 0;
  }
}

export class FakePresence implements Presence {
  private listeners = new Set<(away: boolean) => void>();
  constructor(private away = false) {}

  isAway(): boolean {
    return this.away;
  }

  onChange(listener: (away: boolean) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  set(away: boolean): void {
    this.away = away;
    for (const l of [...this.listeners]) l(away);
  }

  get listenerCount(): number {
    return this.listeners.size;
  }
}

/** Probe where only `alive` pids exist; `starts` maps pid → ps lstart (missing: ps fails). */
export function fakeProbe(alive: Set<number>, starts: Map<number, string> = new Map()): ProcessProbe & { psCalls: number } {
  const probe = {
    psCalls: 0,
    isAlive: (pid: number) => alive.has(pid),
    startTime: async (pid: number) => {
      probe.psCalls++;
      return starts.get(pid);
    },
  };
  return probe;
}

// ------------------------------------------------------------------ fake SDK

export class FakeQuery implements QueryHandle {
  readonly inputs: SDKUserMessage[] = [];
  readonly interrupts: number[] = [];
  readonly modes: PermissionMode[] = [];
  readonly models: (string | undefined)[] = [];
  readonly flagSettings: FlagSettings[] = [];
  /** Makes applyFlagSettings reject with this message (Claude Code refusing a value). */
  refuseFlags: ((s: FlagSettings) => string | undefined) | undefined;
  closed = false;
  inputClosed = false;
  private queue: SDKMessage[] = [];
  private waiter: ((r: IteratorResult<SDKMessage>) => void) | undefined;
  private failer: ((e: unknown) => void) | undefined;
  private ended = false;
  private failure: unknown;

  constructor(
    readonly options: Options,
    prompt: AsyncIterable<SDKUserMessage>,
  ) {
    void (async () => {
      for await (const m of prompt) this.inputs.push(m);
      this.inputClosed = true;
      this.end(); // the CLI exits when its input closes
    })();
  }

  emit(m: unknown): void {
    if (this.ended) return;
    const w = this.waiter;
    if (w) {
      this.waiter = undefined;
      this.failer = undefined;
      w({ value: m as SDKMessage, done: false });
    } else {
      this.queue.push(m as SDKMessage);
    }
  }

  end(): void {
    if (this.ended) return;
    this.ended = true;
    const w = this.waiter;
    this.waiter = undefined;
    this.failer = undefined;
    if (w && this.queue.length === 0) w({ value: undefined, done: true });
  }

  fail(e: unknown): void {
    this.failure = e;
    this.ended = true;
    const f = this.failer;
    this.waiter = undefined;
    this.failer = undefined;
    f?.(e);
  }

  [Symbol.asyncIterator](): AsyncIterator<SDKMessage> {
    return {
      next: () => {
        const m = this.queue.shift();
        if (m) return Promise.resolve({ value: m, done: false });
        if (this.failure) return Promise.reject(this.failure);
        if (this.ended) return Promise.resolve({ value: undefined, done: true });
        return new Promise((resolve, reject) => {
          this.waiter = resolve;
          this.failer = reject;
        });
      },
      return: async () => {
        this.end();
        return { value: undefined, done: true };
      },
    };
  }

  async interrupt(): Promise<unknown> {
    this.interrupts.push(Date.now());
    return undefined;
  }

  async setPermissionMode(mode: PermissionMode): Promise<unknown> {
    this.modes.push(mode);
    return { mode };
  }

  async setModel(model?: string): Promise<void> {
    this.models.push(model);
  }

  async applyFlagSettings(settings: FlagSettings): Promise<void> {
    const refusal = this.refuseFlags?.(settings);
    if (refusal) throw new Error(refusal);
    this.flagSettings.push(settings);
  }

  async supportedModels(): Promise<ModelInfo[]> {
    return [
      { value: 'default', displayName: 'Default (recommended)', description: 'Default model' },
      { value: 'opus', displayName: 'Opus', description: 'Most capable' },
    ];
  }

  close(): void {
    this.closed = true;
    this.end();
  }

  /** Text of the user messages pushed so far. */
  promptTexts(): string[] {
    return this.inputs.map((m) => (typeof m.message.content === 'string' ? m.message.content : JSON.stringify(m.message.content)));
  }
}

export class FakeSdk implements ClaudeSdk {
  readonly queries: FakeQuery[] = [];
  readonly renames: { id: string; title: string; dir?: string }[] = [];
  readonly defaultModeCalls: { cwd: string; trusted?: boolean }[] = [];
  defaultModeValue: string | undefined;
  defaultEffortValue: string | undefined;

  query(params: { prompt: AsyncIterable<SDKUserMessage>; options: Options }): QueryHandle {
    const q = new FakeQuery(params.options, params.prompt);
    this.queries.push(q);
    return q;
  }

  async renameSession(id: string, title: string, dir?: string): Promise<void> {
    this.renames.push({ id, title, ...(dir ? { dir } : {}) });
  }

  async defaultMode(cwd: string, opts?: { trusted?: boolean }): Promise<string | undefined> {
    this.defaultModeCalls.push({ cwd, ...(opts ? { trusted: opts.trusted } : {}) });
    return this.defaultModeValue;
  }

  async defaultEffort(): Promise<string | undefined> {
    return this.defaultEffortValue;
  }

  last(): FakeQuery {
    const q = this.queries.at(-1);
    if (!q) throw new Error('no query started');
    return q;
  }
}

// ------------------------------------------------------------------ synthetic transcripts

const T0 = Date.parse('2026-12-01T10:00:00.000Z');

export function at(sec: number): string {
  return new Date(T0 + sec * 1000).toISOString();
}

export function atMs(sec: number): number {
  return T0 + sec * 1000;
}

export interface Ctx {
  sessionId: string;
  cwd: string;
  version?: string;
  gitBranch?: string;
  entrypoint?: string;
}

function common(ctx: Ctx, uuid: string, sec: number): Record<string, unknown> {
  return {
    parentUuid: null,
    isSidechain: false,
    userType: 'external',
    cwd: ctx.cwd,
    sessionId: ctx.sessionId,
    version: ctx.version ?? '2.1.341',
    gitBranch: ctx.gitBranch ?? 'main',
    entrypoint: ctx.entrypoint ?? 'cli',
    uuid,
    timestamp: at(sec),
  };
}

export function userLine(ctx: Ctx, uuid: string, content: unknown, sec: number, extra: Record<string, unknown> = {}): string {
  return JSON.stringify({ ...common(ctx, uuid, sec), type: 'user', message: { role: 'user', content }, permissionMode: 'default', ...extra });
}

export function assistantLine(
  ctx: Ctx,
  uuid: string,
  msgId: string,
  block: Record<string, unknown>,
  index: number,
  sec: number,
  opts: { stop?: string | null; model?: string; extra?: Record<string, unknown> } = {},
): string {
  return JSON.stringify({
    ...common(ctx, uuid, sec),
    type: 'assistant',
    message: {
      id: msgId,
      type: 'message',
      role: 'assistant',
      model: opts.model ?? 'claude-opus-4-5',
      content: [block],
      stop_reason: opts.stop === undefined ? null : opts.stop,
      usage: { input_tokens: 10, output_tokens: 5 },
    },
    apiBlockIndex: index,
    requestId: 'req_synthetic',
    ...(opts.extra ?? {}),
  });
}

export function toolResultLine(
  ctx: Ctx,
  uuid: string,
  toolUseId: string,
  content: unknown,
  sec: number,
  opts: { isError?: boolean; toolUseResult?: unknown } = {},
): string {
  return JSON.stringify({
    ...common(ctx, uuid, sec),
    type: 'user',
    message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: toolUseId, content, ...(opts.isError ? { is_error: true } : {}) }] },
    ...(opts.toolUseResult !== undefined ? { toolUseResult: opts.toolUseResult } : {}),
  });
}

export function writeLines(file: string, lines: string[]): void {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, lines.map((l) => `${l}\n`).join(''));
}

export function appendLines(file: string, lines: string[]): void {
  fs.appendFileSync(file, lines.map((l) => `${l}\n`).join(''));
}

/** A minimal two-turn conversation (prompt, assistant reply). */
export function simpleConversation(ctx: Ctx, prompt = 'Add a health check endpoint', reply = 'Done: the endpoint is at /health.'): string[] {
  return [
    JSON.stringify({ type: 'file-history-snapshot', messageId: 'm0', snapshot: {} }),
    userLine(ctx, 'u-1', prompt, 0),
    assistantLine(ctx, 'a-1', 'msg_1', { type: 'text', text: reply }, 0, 2, { stop: 'end_turn' }),
  ];
}

// ------------------------------------------------------------------ queued messages, nudges, workflows

/** An `attachment` line (Claude Code records queued messages and reminders this way). */
export function attachmentLine(ctx: Ctx, uuid: string, attachment: Record<string, unknown>, sec: number, extra: Record<string, unknown> = {}): string {
  return JSON.stringify({ ...common(ctx, uuid, sec), type: 'attachment', attachment, ...extra });
}

/** A message Claude took in mid-turn: a `queued_command` attachment (origin `human`, or `peer` for a cross-session note). */
export function queuedLine(
  ctx: Ctx,
  uuid: string,
  prompt: unknown,
  sec: number,
  opts: { origin?: Record<string, unknown>; mode?: string } = {},
): string {
  return attachmentLine(
    ctx,
    uuid,
    {
      type: 'queued_command',
      prompt,
      source_uuid: `src-${uuid}`,
      delivery_id: `dlv-${uuid}`,
      commandMode: opts.mode ?? 'prompt',
      origin: opts.origin ?? { kind: 'human' },
      timestamp: at(sec),
    },
    sec,
  );
}

/** The cross-session envelope a nudge travels in. */
export function envelope(from: string, body: string): string {
  return `<cross-session-message from-name="${from}">\n${body}\n</cross-session-message>`;
}

/** The `peer` origin Claude Code records for a cross-session note. */
export function peerOrigin(from: string, body: string): Record<string, unknown> {
  return { kind: 'peer', from: 'session', verifiedPeerPid: 4242, name: from, body };
}

/** A cross-session note that started a turn: a meta user line wrapping the envelope in an explanation. */
export function peerUserLine(ctx: Ctx, uuid: string, from: string, body: string, sec: number): string {
  const content = `A note arrived from elsewhere.\n${envelope(from, body)}\nReply only if it needs an answer.`;
  return userLine(ctx, uuid, content, sec, { isMeta: true, origin: peerOrigin(from, body), promptSource: 'system' });
}

/** A `<task-notification>` for a background task launched by `toolUseId`. */
export function taskNotificationText(taskId: string, toolUseId: string, status: string, summary: string): string {
  return `<task-notification>\n<task-id>${taskId}</task-id>\n<tool-use-id>${toolUseId}</tool-use-id>\n<output-file>/tmp/none</output-file>\n<status>${status}</status>\n<summary>${summary}</summary>\n</task-notification>`;
}

/** A Workflow script with a pure-literal meta block (the Workflow tool's contract). */
export function workflowScript(name: string, phases: string[]): string {
  const list = phases.map((p) => `{ title: '${p}', detail: 'synthetic detail' }`).join(', ');
  return `export const meta = {\n  name: '${name}',\n  description: 'A synthetic workflow',\n  phases: [${list}],\n}\nawait phase('${phases[0] ?? 'Only'}', async () => {})\n`;
}

/** One workflow journal line. */
export function journalLine(rec: Record<string, unknown>): string {
  return JSON.stringify(rec);
}
