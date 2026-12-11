/**
 * Codex modes (docs/PROTOCOL.md §5.1): ids are approval policies with an implied sandbox, plus
 * `plan` (collaboration mode) when the server offers it. The user's config.toml supplies defaults
 * and is only ever read (`config/read`), never written.
 */
import type { ModeOption, ModelOption } from '../../protocol.js';
import type {
  AskForApproval,
  CollaborationMode,
  Model,
  SandboxMode,
  SandboxPolicy,
} from './generated/app-server.js';
import { modeFromPolicy } from './rollout.js';
import { bool, isRecord, strArr, text } from './util.js';

export const MODE_ASK = 'untrusted';
export const MODE_AUTO = 'on-request';
export const MODE_FULL = 'never';
export const MODE_PLAN = 'plan';

const BASE_MODES: ModeOption[] = [
  { id: MODE_ASK, label: 'Ask', description: 'Asks before edits and before commands that are not known to be safe' },
  { id: MODE_AUTO, label: 'Auto', description: 'Edits and runs commands inside the project sandbox; asks to go beyond it' },
  { id: MODE_FULL, label: 'Full auto', description: 'Never asks; no sandbox (danger-full-access)' },
];

const PLAN_MODE: ModeOption = { id: MODE_PLAN, label: 'Plan', description: 'Codex plan mode: proposes a plan before changing anything' };

export function isKnownMode(mode: string, planSupported: boolean): boolean {
  return mode === MODE_ASK || mode === MODE_AUTO || mode === MODE_FULL || (planSupported && mode === MODE_PLAN);
}

export interface WorkspaceWriteDefaults {
  writableRoots: string[];
  networkAccess: boolean;
  excludeTmpdirEnvVar: boolean;
  excludeSlashTmp: boolean;
}

/** The parts of the user's effective config Baton uses as defaults. */
export interface CodexDefaults {
  model?: string;
  effort?: string;
  /** Mode id derived from `approval_policy`. */
  mode?: string;
  sandboxMode?: string;
  workspaceWrite: WorkspaceWriteDefaults;
  modelProvider?: string;
}

export function parseConfig(res: unknown): CodexDefaults {
  const cfg: Record<string, unknown> = isRecord(res) && isRecord(res.config) ? res.config : {};
  const ww = isRecord(cfg.sandbox_workspace_write) ? cfg.sandbox_workspace_write : {};
  return {
    model: text(cfg.model),
    effort: text(cfg.model_reasoning_effort),
    mode: modeFromPolicy(cfg.approval_policy),
    sandboxMode: text(cfg.sandbox_mode),
    modelProvider: text(cfg.model_provider),
    workspaceWrite: {
      writableRoots: strArr(ww.writable_roots),
      networkAccess: bool(ww.network_access) ?? false,
      excludeTmpdirEnvVar: bool(ww.exclude_tmpdir_env_var) ?? false,
      excludeSlashTmp: bool(ww.exclude_slash_tmp) ?? false,
    },
  };
}

/** `thread/start` policy for a mode (undefined: leave the user's config in charge). */
export function startPolicy(mode: string | undefined): { approvalPolicy: AskForApproval; sandbox: SandboxMode } | undefined {
  switch (mode) {
    case MODE_ASK:
      return { approvalPolicy: 'untrusted', sandbox: 'workspace-write' };
    case MODE_AUTO:
      return { approvalPolicy: 'on-request', sandbox: 'workspace-write' };
    case MODE_FULL:
      return { approvalPolicy: 'never', sandbox: 'danger-full-access' };
    default:
      return undefined;
  }
}

/** `thread/settings/update` / `turn/start` policy overrides for a (non-plan) mode. */
export function policyOverrides(mode: string, defaults: CodexDefaults): { approvalPolicy: AskForApproval; sandboxPolicy: SandboxPolicy } | undefined {
  const workspace: SandboxPolicy = {
    type: 'workspaceWrite',
    writableRoots: defaults.workspaceWrite.writableRoots,
    networkAccess: defaults.workspaceWrite.networkAccess,
    excludeTmpdirEnvVar: defaults.workspaceWrite.excludeTmpdirEnvVar,
    excludeSlashTmp: defaults.workspaceWrite.excludeSlashTmp,
  };
  switch (mode) {
    case MODE_ASK:
      return { approvalPolicy: 'untrusted', sandboxPolicy: workspace };
    case MODE_AUTO:
      return { approvalPolicy: 'on-request', sandboxPolicy: workspace };
    case MODE_FULL:
      return { approvalPolicy: 'never', sandboxPolicy: { type: 'dangerFullAccess' } };
    default:
      return undefined;
  }
}

export function collaborationMode(kind: 'plan' | 'default', model: string, effort: string | undefined): CollaborationMode {
  return { mode: kind, settings: { model, reasoning_effort: effort ?? null, developer_instructions: null } };
}

export function modeOptions(defaults: CodexDefaults, planSupported: boolean): ModeOption[] {
  const def = defaults.mode && defaults.mode !== MODE_PLAN ? defaults.mode : MODE_AUTO;
  const modes = BASE_MODES.map((m) => (m.id === def ? { ...m, isDefault: true } : { ...m }));
  if (planSupported) modes.push({ ...PLAN_MODE });
  return modes;
}

export interface ModelCatalog {
  models: ModelOption[];
  /** Every effort a listed model (or the config) offers, lowest first. */
  efforts: string[];
  /** model slug → its supported efforts / default effort. */
  byId: Map<string, { efforts: string[]; defaultEffort?: string }>;
  defaultModel?: string;
  /** The configured `model_reasoning_effort`, else the default model's default effort. */
  defaultEffort?: string;
}

/**
 * Codex 0.146 multi-agent mode: the reasoning effort "ultra" ("Maximum reasoning with automatic
 * task delegation"). The `multiAgentMode` fields of thread/start, turn/start and
 * thread/settings/update are deprecated and ignored ("Use `effort: "ultra"` for proactive
 * multi-agent behavior"), so Baton's ultracode for Codex is this effort.
 */
export const EFFORT_ULTRA = 'ultra';

const EFFORT_ORDER = ['none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', EFFORT_ULTRA];

/** Efforts lowest first (unknown names after the known ones, in their given order). */
export function sortEfforts(efforts: Iterable<string>): string[] {
  const list = [...new Set(efforts)];
  return list
    .map((e, i) => ({ e, i, rank: EFFORT_ORDER.indexOf(e) }))
    .sort((a, b) => (a.rank < 0 ? 99 : a.rank) - (b.rank < 0 ? 99 : b.rank) || a.i - b.i)
    .map((x) => x.e);
}

export function parseModels(res: unknown, defaults: CodexDefaults): ModelCatalog {
  const data = isRecord(res) && Array.isArray(res.data) ? res.data : [];
  const byId = new Map<string, { efforts: string[]; defaultEffort?: string }>();
  const models: ModelOption[] = [];
  const effortSet = new Set<string>();
  let serverDefault: string | undefined;
  for (const raw of data) {
    if (!isRecord(raw)) continue;
    const m = raw as Partial<Model> & Record<string, unknown>;
    const slug = text(m.model) ?? text(m.id);
    // First mention wins (pages can repeat a model).
    if (!slug || byId.has(slug)) continue;
    const efforts = Array.isArray(m.supportedReasoningEfforts)
      ? m.supportedReasoningEfforts
          .map((e) => (isRecord(e) ? text(e.reasoningEffort) : undefined))
          .filter((e): e is string => !!e)
      : [];
    byId.set(slug, { efforts, defaultEffort: text(m.defaultReasoningEffort) });
    if (m.hidden === true && slug !== defaults.model) continue;
    for (const e of efforts) effortSet.add(e);
    if (m.isDefault === true) serverDefault ??= slug;
    const opt: ModelOption = { id: slug, label: text(m.displayName) ?? slug };
    if (text(m.description)) opt.description = m.description;
    models.push(opt);
  }
  const defaultModel = defaults.model ?? serverDefault;
  if (defaults.model && !models.some((m) => m.id === defaults.model)) {
    models.unshift({ id: defaults.model, label: defaults.model, description: 'From your Codex config' });
  }
  for (const m of models) if (m.id === defaultModel) m.isDefault = true;
  // The configured effort is offered even when the listed models do not name it.
  if (defaults.effort) effortSet.add(defaults.effort);
  const defaultEffort = defaults.effort ?? (defaultModel ? byId.get(defaultModel)?.defaultEffort : undefined);
  const out: ModelCatalog = { models, efforts: sortEfforts(effortSet), byId, defaultModel };
  if (defaultEffort) out.defaultEffort = defaultEffort;
  return out;
}

/**
 * Efforts the model offers: its own list when model/list described it, else every known effort
 * (a model the catalog does not list, e.g. one only named in config.toml).
 */
export function effortsFor(catalog: ModelCatalog, model: string | undefined): string[] {
  const own = model ? catalog.byId.get(model)?.efforts : undefined;
  return own && own.length ? own : catalog.efforts;
}

/** Whether the model runs Codex's multi-agent ("ultra") effort. */
export function supportsUltra(catalog: ModelCatalog, model: string | undefined): boolean {
  return catalog.efforts.includes(EFFORT_ULTRA) && effortsFor(catalog, model).includes(EFFORT_ULTRA);
}

/** Whether `collaborationMode/list` offers plan mode. */
export function planSupportedFrom(res: unknown): boolean {
  const data = isRecord(res) && Array.isArray(res.data) ? res.data : [];
  return data.some((m) => isRecord(m) && m.mode === 'plan');
}
