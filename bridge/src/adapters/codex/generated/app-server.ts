/**
 * Hand-vendored subset of the `codex app-server` v2 protocol types.
 *
 * Source: `codex app-server generate-ts --experimental` from **codex-cli 0.146.0**
 * (docs/research/codex-protocol.md §9.8). Only the shapes the Baton bridge uses are copied, with
 * these deliberate deviations:
 *   - ts-rs `bigint` fields are typed `number` (JSON.parse yields numbers);
 *   - request param types list only the fields Baton sends (every omitted field is optional);
 *   - nothing here is trusted: all incoming data is re-checked by the parsers in `../items.ts`,
 *     `../sessions.ts` and `../approvals.ts`, because one CODEX_HOME is shared by many Codex
 *     versions (0.98 … 0.176) and newer servers add fields, item types and notifications.
 */

/** Version of the codex CLI these bindings were generated from. */
export const CODEX_BINDINGS_VERSION = '0.146.0';

export type RequestId = string | number;

export type JsonValue = number | string | boolean | JsonValue[] | { [key: string]: JsonValue } | null;

// ---------------------------------------------------------------------------------------------
// Handshake
// ---------------------------------------------------------------------------------------------

export interface ClientInfo {
  name: string;
  title: string | null;
  version: string;
}

export interface InitializeCapabilities {
  experimentalApi: boolean;
  requestAttestation: boolean;
  mcpServerOpenaiFormElicitation?: boolean;
  optOutNotificationMethods?: string[] | null;
}

export interface InitializeParams {
  clientInfo: ClientInfo;
  capabilities: InitializeCapabilities | null;
}

export interface InitializeResponse {
  userAgent: string;
  codexHome: string;
  platformFamily: string;
  platformOs: string;
}

// ---------------------------------------------------------------------------------------------
// Threads and turns
// ---------------------------------------------------------------------------------------------

export type ThreadActiveFlag = 'waitingOnApproval' | 'waitingOnUserInput';

export type ThreadStatus =
  | { type: 'notLoaded' }
  | { type: 'idle' }
  | { type: 'systemError' }
  | { type: 'active'; activeFlags: ThreadActiveFlag[] };

export type SubAgentSource =
  | 'review'
  | 'compact'
  | 'memory_consolidation'
  | {
      thread_spawn: {
        parent_thread_id: string;
        depth: number;
        agent_path: string | null;
        agent_nickname: string | null;
        agent_role: string | null;
      };
    }
  | { other: string };

export type SessionSource =
  | 'cli'
  | 'vscode'
  | 'exec'
  | 'appServer'
  | { custom: string }
  | { subAgent: SubAgentSource }
  | 'unknown';

export type ThreadSourceKind =
  | 'cli'
  | 'vscode'
  | 'exec'
  | 'appServer'
  | 'subAgent'
  | 'subAgentReview'
  | 'subAgentCompact'
  | 'subAgentThreadSpawn'
  | 'subAgentOther'
  | 'unknown';

export interface GitInfo {
  sha: string | null;
  branch: string | null;
  originUrl: string | null;
}

export interface Thread {
  id: string;
  sessionId: string;
  forkedFromId: string | null;
  parentThreadId: string | null;
  /** Usually the first user message: private text. */
  preview: string;
  ephemeral: boolean;
  isPinned: boolean;
  historyMode?: 'legacy' | 'paginated';
  modelProvider: string;
  /** Unix seconds. */
  createdAt: number;
  /** Unix seconds. */
  updatedAt: number;
  recencyAt: number | null;
  /** Per server process: threads owned by another process always read `notLoaded`. */
  status: ThreadStatus;
  /** [UNSTABLE] rollout path; may end in `.jsonl` while only `.jsonl.zst` exists. */
  path: string | null;
  cwd: string;
  cliVersion: string;
  source: SessionSource;
  canAcceptDirectInput?: boolean | null;
  threadSource: string | null;
  agentNickname: string | null;
  agentRole: string | null;
  gitInfo: GitInfo | null;
  name: string | null;
  turns: Turn[];
}

export type TurnStatus = 'completed' | 'interrupted' | 'failed' | 'inProgress';
export type TurnItemsView = 'notLoaded' | 'summary' | 'full';

export interface TurnError {
  message: string;
  codexErrorInfo: JsonValue | null;
  additionalDetails: string | null;
}

export interface Turn {
  id: string;
  items: ThreadItem[];
  itemsView: TurnItemsView;
  status: TurnStatus;
  error: TurnError | null;
  /** Unix seconds. */
  startedAt: number | null;
  /** Unix seconds. */
  completedAt: number | null;
  durationMs: number | null;
}

export interface TextElement {
  byteRange: { start: number; end: number };
  placeholder: string | null;
}

export type UserInput =
  | { type: 'text'; text: string; text_elements: TextElement[] }
  | { type: 'image'; url: string; detail?: string }
  | { type: 'localImage'; path: string; detail?: string }
  | { type: 'audio'; url: string }
  | { type: 'localAudio'; path: string }
  | { type: 'skill'; name: string; path: string }
  | { type: 'mention'; name: string; path: string };

export type CommandAction =
  | { type: 'read'; command: string; name: string; path: string }
  | { type: 'listFiles'; command: string; path: string | null }
  | { type: 'search'; command: string; query: string | null; path: string | null }
  | { type: 'unknown'; command: string };

export type CommandExecutionStatus = 'inProgress' | 'completed' | 'failed' | 'declined';
export type PatchApplyStatus = 'inProgress' | 'completed' | 'failed' | 'declined';
export type PatchChangeKind = { type: 'add' } | { type: 'delete' } | { type: 'update'; move_path: string | null };

export interface FileUpdateChange {
  path: string;
  kind: PatchChangeKind;
  /** Unified diff for updates; the raw file content for add/delete. */
  diff: string;
}

export type McpToolCallStatus = 'inProgress' | 'completed' | 'failed';

export interface McpToolCallResult {
  content: JsonValue[];
  structuredContent: JsonValue | null;
  _meta: JsonValue | null;
}

export interface McpToolCallAppContext {
  connectorId: string;
  linkId: string | null;
  resourceUri: string | null;
  appName: string | null;
  actionName: string | null;
}

export type WebSearchAction =
  | { type: 'search'; query: string | null; queries: string[] | null }
  | { type: 'openPage'; url: string | null }
  | { type: 'findInPage'; url: string | null; pattern: string | null }
  | { type: 'other' };

export type CollabAgentTool = 'spawnAgent' | 'sendInput' | 'resumeAgent' | 'wait' | 'closeAgent';

export type ThreadItem =
  | { type: 'userMessage'; id: string; clientId: string | null; content: UserInput[] }
  | { type: 'hookPrompt'; id: string; fragments: { text: string; hookRunId: string }[] }
  | { type: 'agentMessage'; id: string; text: string; phase: 'commentary' | 'final_answer' | null; memoryCitation: JsonValue | null }
  | { type: 'plan'; id: string; text: string }
  | { type: 'reasoning'; id: string; summary: string[]; content: string[] }
  | {
      type: 'commandExecution';
      id: string;
      pluginId: string | null;
      scriptPath: string | null;
      command: string;
      cwd: string;
      processId: string | null;
      source: 'agent' | 'userShell' | 'unifiedExecStartup' | 'unifiedExecInteraction';
      status: CommandExecutionStatus;
      commandActions: CommandAction[];
      aggregatedOutput: string | null;
      exitCode: number | null;
      durationMs: number | null;
    }
  | { type: 'fileChange'; id: string; changes: FileUpdateChange[]; status: PatchApplyStatus }
  | {
      type: 'mcpToolCall';
      id: string;
      server: string;
      tool: string;
      status: McpToolCallStatus;
      arguments: JsonValue;
      appContext: McpToolCallAppContext | null;
      pluginId: string | null;
      result: McpToolCallResult | null;
      error: { message: string } | null;
      durationMs: number | null;
    }
  | {
      type: 'dynamicToolCall';
      id: string;
      namespace: string | null;
      tool: string;
      arguments: JsonValue;
      status: 'inProgress' | 'completed' | 'failed';
      contentItems:
        | ({ type: 'inputText'; text: string } | { type: 'inputImage'; imageUrl: string } | { type: 'inputAudio'; audioUrl: string })[]
        | null;
      success: boolean | null;
      durationMs: number | null;
    }
  | {
      type: 'collabAgentToolCall';
      id: string;
      tool: CollabAgentTool;
      status: 'inProgress' | 'completed' | 'failed';
      senderThreadId: string;
      receiverThreadIds: string[];
      prompt: string | null;
      model: string | null;
      reasoningEffort: string | null;
      agentsStates: { [threadId: string]: { status: string; message: string | null } | undefined };
    }
  | { type: 'subAgentActivity'; id: string; kind: 'started' | 'interacted' | 'interrupted'; agentThreadId: string; agentPath: string }
  | { type: 'webSearch'; id: string; query: string; action: WebSearchAction | null; results: JsonValue[] | null }
  | { type: 'imageView'; id: string; path: string }
  | { type: 'sleep'; id: string; durationMs: number }
  | { type: 'imageGeneration'; id: string; status: string; revisedPrompt: string | null; result: string; savedPath?: string }
  | { type: 'enteredReviewMode'; id: string; review: string }
  | { type: 'exitedReviewMode'; id: string; review: string }
  | { type: 'contextCompaction'; id: string };

export type ThreadItemType = ThreadItem['type'];

export interface ThreadListParams {
  cursor?: string | null;
  limit?: number | null;
  sortKey?: 'created_at' | 'updated_at' | 'recency_at' | null;
  sortDirection?: 'asc' | 'desc' | null;
  modelProviders?: string[] | null;
  sourceKinds?: ThreadSourceKind[] | null;
  archived?: boolean | null;
  useStateDbOnly?: boolean;
}

export interface ThreadListResponse {
  data: Thread[];
  nextCursor: string | null;
  backwardsCursor: string | null;
}

export interface ThreadLoadedListResponse {
  data: string[];
  nextCursor: string | null;
}

export interface ThreadReadResponse {
  thread: Thread;
}

export interface ThreadTurnsListParams {
  threadId: string;
  cursor?: string | null;
  limit?: number | null;
  sortDirection?: 'asc' | 'desc' | null;
  itemsView?: TurnItemsView | null;
}

export interface ThreadTurnsListResponse {
  data: Turn[];
  nextCursor: string | null;
  backwardsCursor: string | null;
}

// ---------------------------------------------------------------------------------------------
// Policies, settings, start/resume/fork
// ---------------------------------------------------------------------------------------------

export type AskForApproval =
  | 'untrusted'
  | 'on-request'
  | 'never'
  | {
      granular: {
        sandbox_approval: boolean;
        rules: boolean;
        skill_approval?: boolean;
        request_permissions?: boolean;
        mcp_elicitations: boolean;
      };
    };

export type SandboxMode = 'read-only' | 'workspace-write' | 'danger-full-access';

export type SandboxPolicy =
  | { type: 'dangerFullAccess' }
  | { type: 'readOnly'; networkAccess: boolean }
  | { type: 'externalSandbox'; networkAccess: 'restricted' | 'enabled' }
  | {
      type: 'workspaceWrite';
      writableRoots: string[];
      networkAccess: boolean;
      excludeTmpdirEnvVar: boolean;
      excludeSlashTmp: boolean;
    };

export type ModeKind = 'plan' | 'default';

export interface CollaborationMode {
  mode: ModeKind;
  settings: { model: string; reasoning_effort: string | null; developer_instructions: string | null };
}

export type ThreadHistoryMode = 'legacy' | 'paginated';

export interface ThreadStartParams {
  model?: string | null;
  cwd?: string | null;
  approvalPolicy?: AskForApproval | null;
  sandbox?: SandboxMode | null;
  config?: { [key: string]: JsonValue } | null;
  /** [exp] Persisted history contract; app-server threads default to "legacy" (messages only). */
  historyMode?: ThreadHistoryMode | null;
}

/** Shared by thread/start, thread/resume and thread/fork responses. */
export interface ThreadOpenResponse {
  thread: Thread;
  model: string;
  modelProvider: string;
  serviceTier: string | null;
  cwd: string;
  approvalPolicy: AskForApproval;
  approvalsReviewer?: string;
  sandbox: SandboxPolicy;
  activePermissionProfile?: { id: string; extends: string | null } | null;
  reasoningEffort: string | null;
}

export interface ThreadResumeParams {
  threadId: string;
  excludeTurns?: boolean;
}

export interface ThreadForkParams {
  threadId: string;
  excludeTurns?: boolean;
}

/**
 * Reasoning effort names come from the model catalog (`Model.supportedReasoningEfforts`); 0.146
 * lists low, medium, high, xhigh, max and — for multi-agent v2 models such as gpt-5.6-sol —
 * "ultra" ("Maximum reasoning with automatic task delegation"). The `multiAgentMode` fields of
 * thread/start, turn/start and thread/settings/update are deprecated and ignored: "Use
 * `effort: "ultra"` for proactive multi-agent behavior" (and `ThreadSettings.multiAgentMode` is
 * always "explicitRequestOnly"). Verified against the 0.146 binary with a mock provider: "ultra"
 * is accepted by thread/start config, thread/settings/update and turn/start, and reaches the model
 * as reasoning effort "max".
 */
export type ReasoningEffort = string;

export interface ThreadSettingsUpdateParams {
  threadId: string;
  approvalPolicy?: AskForApproval | null;
  sandboxPolicy?: SandboxPolicy | null;
  model?: string | null;
  effort?: ReasoningEffort | null;
  collaborationMode?: CollaborationMode | null;
}

export interface ThreadSettings {
  cwd: string;
  approvalPolicy: AskForApproval;
  sandboxPolicy: SandboxPolicy;
  model: string;
  modelProvider: string;
  effort: string | null;
  collaborationMode: CollaborationMode;
}

export interface TurnStartParams {
  threadId: string;
  clientUserMessageId?: string | null;
  input: UserInput[];
  approvalPolicy?: AskForApproval | null;
  sandboxPolicy?: SandboxPolicy | null;
  model?: string | null;
  effort?: string | null;
  collaborationMode?: CollaborationMode | null;
}

export interface TurnStartResponse {
  turn: Turn;
}

export interface TurnSteerParams {
  threadId: string;
  clientUserMessageId?: string | null;
  input: UserInput[];
  expectedTurnId: string;
}

export interface TurnSteerResponse {
  turnId: string;
}

export interface TurnInterruptParams {
  threadId: string;
  turnId: string;
}

export interface ThreadUnsubscribeResponse {
  status: 'notLoaded' | 'notSubscribed' | 'unsubscribed';
}

// ---------------------------------------------------------------------------------------------
// Models and config
// ---------------------------------------------------------------------------------------------

export interface Model {
  id: string;
  model: string;
  displayName: string;
  description: string;
  hidden: boolean;
  supportedReasoningEfforts: { reasoningEffort: ReasoningEffort; description: string }[];
  defaultReasoningEffort: ReasoningEffort;
  isDefault: boolean;
}

export interface ModelListParams {
  cursor?: string | null;
  limit?: number | null;
  /** Include models hidden from the default picker (e.g. the one config.toml names). */
  includeHidden?: boolean | null;
}

export interface ModelListResponse {
  data: Model[];
  nextCursor: string | null;
}

/** `config/read` → `config` is the effective config.toml (snake_case keys). Read-only for Baton. */
export interface ConfigReadResponse {
  config: { [key: string]: JsonValue | undefined };
}

export interface CollaborationModeMask {
  name: string;
  mode: ModeKind | null;
  model: string | null;
  reasoning_effort: string | null;
}

export interface CollaborationModeListResponse {
  data: CollaborationModeMask[];
}

// ---------------------------------------------------------------------------------------------
// Notifications (params)
// ---------------------------------------------------------------------------------------------

export interface ThreadTokenUsage {
  total: TokenUsageBreakdown;
  last: TokenUsageBreakdown;
  modelContextWindow: number | null;
}

export interface TokenUsageBreakdown {
  totalTokens: number;
  inputTokens: number;
  cachedInputTokens: number;
  cacheWriteInputTokens: number;
  outputTokens: number;
  reasoningOutputTokens: number;
}

export interface TurnPlanStep {
  step: string;
  status: 'pending' | 'inProgress' | 'completed';
}

// ---------------------------------------------------------------------------------------------
// Server → client requests
// ---------------------------------------------------------------------------------------------

export interface NetworkApprovalContext {
  host: string;
  protocol: 'http' | 'https' | 'socks5Tcp' | 'socks5Udp';
}

export interface NetworkPolicyAmendment {
  host: string;
  action: 'allow' | 'deny';
}

export interface AdditionalFileSystemPermissions {
  read: string[] | null;
  write: string[] | null;
  globScanMaxDepth?: number;
  entries?: { path: JsonValue; access: 'read' | 'write' | 'deny' }[];
}

export interface PermissionProfile {
  network: { enabled: boolean | null } | null;
  fileSystem: AdditionalFileSystemPermissions | null;
}

export type CommandExecutionApprovalDecision =
  | 'accept'
  | 'acceptForSession'
  | { acceptWithExecpolicyAmendment: { execpolicy_amendment: string[] } }
  | { applyNetworkPolicyAmendment: { network_policy_amendment: NetworkPolicyAmendment } }
  | 'decline'
  | 'cancel';

export interface CommandExecutionRequestApprovalParams {
  threadId: string;
  turnId: string;
  itemId: string;
  startedAtMs: number;
  approvalId?: string | null;
  environmentId: string | null;
  reason?: string | null;
  networkApprovalContext?: NetworkApprovalContext | null;
  command?: string | null;
  cwd?: string | null;
  commandActions?: CommandAction[] | null;
  additionalPermissions?: PermissionProfile | null;
  proposedExecpolicyAmendment?: string[] | null;
  proposedNetworkPolicyAmendments?: NetworkPolicyAmendment[] | null;
  availableDecisions?: CommandExecutionApprovalDecision[] | null;
}

export type FileChangeApprovalDecision = 'accept' | 'acceptForSession' | 'decline' | 'cancel';

export interface FileChangeRequestApprovalParams {
  threadId: string;
  turnId: string;
  itemId: string;
  startedAtMs: number;
  reason?: string | null;
  grantRoot?: string | null;
}

export interface PermissionsRequestApprovalParams {
  threadId: string;
  turnId: string;
  itemId: string;
  environmentId: string | null;
  startedAtMs: number;
  cwd: string;
  reason: string | null;
  permissions: PermissionProfile;
}

export interface PermissionsRequestApprovalResponse {
  permissions: { network?: { enabled: boolean | null }; fileSystem?: AdditionalFileSystemPermissions };
  scope: 'turn' | 'session';
}

export interface ToolRequestUserInputQuestion {
  id: string;
  header: string;
  question: string;
  isOther: boolean;
  isSecret: boolean;
  options: { label: string; description: string }[] | null;
}

export interface ToolRequestUserInputParams {
  threadId: string;
  turnId: string;
  itemId: string;
  questions: ToolRequestUserInputQuestion[];
  autoResolutionMs: number | null;
}

export interface ToolRequestUserInputResponse {
  answers: { [questionId: string]: { answers: string[] } };
}

export type McpServerElicitationRequestParams = {
  threadId: string;
  turnId: string | null;
  serverName: string;
} & (
  | { mode: 'form'; _meta: JsonValue | null; message: string; requestedSchema: McpElicitationSchema }
  | { mode: 'openai/form'; _meta: JsonValue | null; message: string; requestedSchema: JsonValue }
  | { mode: 'url'; _meta: JsonValue | null; message: string; url: string; elicitationId: string }
);

export interface McpElicitationSchema {
  type: 'object';
  properties: { [key: string]: { [key: string]: JsonValue | undefined } | undefined };
  required?: string[];
}

export interface McpServerElicitationRequestResponse {
  action: 'accept' | 'decline' | 'cancel';
  content: JsonValue | null;
  _meta: JsonValue | null;
}

/** Legacy v1 `ReviewDecision` (execCommandApproval / applyPatchApproval). */
export type ReviewDecision =
  | 'approved'
  | { approved_execpolicy_amendment: { proposed_execpolicy_amendment: string[] } }
  | 'approved_for_session'
  | { denied: { rejection: string } }
  | 'timed_out'
  | 'abort';
