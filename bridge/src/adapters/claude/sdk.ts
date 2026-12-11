/**
 * The slice of the Claude Agent SDK the adapter uses, behind an interface so tests can drive
 * managed sessions with a fake. The real SDK is imported lazily (it is large) on first use.
 */
import type {
  ModelInfo,
  Options,
  PermissionMode,
  SDKMessage,
  SDKUserMessage,
  SettingSource,
} from '@anthropic-ai/claude-agent-sdk';

/** The control surface of a running `query()` that Baton needs. */
export interface QueryHandle extends AsyncIterable<SDKMessage> {
  interrupt(): Promise<unknown>;
  setPermissionMode(mode: PermissionMode): Promise<unknown>;
  setModel(model?: string): Promise<void>;
  supportedModels(): Promise<ModelInfo[]>;
  close(): void;
}

export interface ClaudeSdk {
  query(params: { prompt: AsyncIterable<SDKUserMessage>; options: Options }): QueryHandle;
  /** Persist a session title (appends a custom-title entry; call only on explicit user action). */
  renameSession(sessionId: string, title: string, dir?: string): Promise<void>;
  /**
   * The starting mode Claude Code would pick from settings in `cwd` (trust-filtered), if any. With
   * `trusted: false` only the user's settings count (the folder's own are not loaded, see trust.ts).
   */
  defaultMode(cwd: string, opts?: { trusted?: boolean }): Promise<string | undefined>;
}

export const PERMISSION_MODES: readonly PermissionMode[] = ['default', 'acceptEdits', 'bypassPermissions', 'plan', 'dontAsk', 'auto'];

export function isPermissionMode(v: unknown): v is PermissionMode {
  return typeof v === 'string' && (PERMISSION_MODES as readonly string[]).includes(v);
}

/**
 * Settings files a managed session loads: all of them, like the CLI, in a folder the user trusted in
 * Claude Code; otherwise only the user's own (`~/.claude/settings.json`), so a repository's
 * `.claude/settings*.json` cannot add hooks, allow rules or environment before any approval.
 */
export function settingSourcesFor(trusted: boolean): SettingSource[] {
  return trusted ? ['user', 'project', 'local'] : ['user'];
}

export const EFFORT_LEVELS = ['low', 'medium', 'high', 'xhigh', 'max'] as const;
export type Effort = (typeof EFFORT_LEVELS)[number];

export function isEffort(v: unknown): v is Effort {
  return typeof v === 'string' && (EFFORT_LEVELS as readonly string[]).includes(v);
}

let realSdk: Promise<ClaudeSdk> | undefined;

/** The real Agent SDK (imported on first call). */
export function loadRealSdk(): Promise<ClaudeSdk> {
  realSdk ??= import('@anthropic-ai/claude-agent-sdk').then(
    (sdk): ClaudeSdk => ({
      query: (params) => sdk.query(params),
      renameSession: (id, title, dir) => sdk.renameSession(id, title, dir ? { dir } : undefined),
      defaultMode: async (cwd, opts) => {
        const resolved = await sdk.resolveSettings({ cwd, settingSources: settingSourcesFor(opts?.trusted ?? true) });
        const mode = sdk.filterEscalatingDefaultMode(resolved).permissions?.defaultMode;
        return typeof mode === 'string' ? mode : undefined;
      },
    }),
  );
  realSdk.catch(() => {
    realSdk = undefined; // allow a retry after a failed import
  });
  return realSdk;
}
