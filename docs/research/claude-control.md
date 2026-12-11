# Baton research: controlling Claude Code from the bridge daemon

| | |
|---|---|
| Topic | How a per-computer Node/TypeScript daemon ("bridge") can **start and drive** Claude Code sessions, **discover and observe** sessions the user started elsewhere, and **answer approvals/questions remotely** from the Pixel app |
| Researched | 2026-12-11 on macOS 26 (arm64), Node v25.1.0, npm 11.6.2 |
| SDK examined | `@anthropic-ai/claude-agent-sdk` **0.3.341** (npm `latest`; `next` was 0.3.345), which bundles Claude Code **2.1.341** |
| CLIs on the research machine | Terminal CLI **2.1.132** (older 2.1.129 and 2.1.131 also kept); Claude Desktop's embedded Claude Code **2.1.345** |
| Method | Official docs (code.claude.com, fetched 2026-12-11); the SDK's `.d.ts` and `sdk.mjs`; JS readable inside the 2.1.132 CLI binary (read-only grep); structure-only inspection of `~/.claude` |
| Safety | No Claude prompts or sessions were started. Nothing under `~/.claude` was modified. Transcripts were read for **key names and types only**. No `*.key`, credential or auth files were opened. Every path, name and value below is a placeholder. |

**Evidence tags used throughout**

- **[DOC]** stated in the official docs (pages listed in section G).
- **[DTS]** read from SDK 0.3.341's type declarations (`sdk.d.ts`, `sdk-tools.d.ts`) or its compiled `sdk.mjs`.
- **[CODE-132]** read in the JavaScript embedded in the Claude Code **2.1.132** binary. That binary's JS is plain text. The 2.1.345 binary is compiled to bytecode and cannot be read this way.
- **[LOCAL]** observed in files on the research machine (written by a 2.1.345 desktop session), structure only.
- **[UNVERIFIED]** inference not confirmed by docs, code or a run. Treat as a hypothesis and test it.

---

## 0. TL;DR for implementers

1. **Managed sessions (Baton starts them).**
   - Use the Agent SDK's `query()` with **streaming input**: an `AsyncIterable<SDKUserMessage>` fed by the phone.
   - Use the SDK's **bundled** Claude Code binary. Never point `pathToClaudeCodeExecutable` at an older user CLI, because the SDK passes flags that 2.1.132 does not know (A.5).
   - Pass these explicitly:
     - `settingSources: ['user','project','local']`
     - `systemPrompt: {type:'preset', preset:'claude_code'}`. The default is a *minimal* prompt, not Claude Code's.
     - an explicit `permissionMode`. The default when omitted is ambiguous (A.4).
     - `canUseTool`, which bridges approvals to the phone
     - `includePartialMessages: true`
     - a pre-generated `sessionId`
2. **Observed sessions (the user started them in a terminal, the desktop app or an IDE).**
   - Enumerate them from the registry `~/.claude/sessions/<pid>.json`.
   - Check liveness with pid-alive **plus** `procStart == $(LC_ALL=C TZ=UTC ps -o lstart= -p <pid>)` (verified on 2.1.345 and in 2.1.132 code).
   - Tail `~/.claude/projects/<encoded-cwd>/<sessionId>.jsonl`.
   - Read-only: never write, delete or "clean up" anything there.
3. **Remote approvals for observed sessions.**
   - With the user's explicit consent in the app, install **global settings hooks**: a `PermissionRequest` hook plus a few `async` observer hooks.
   - The hooks call a tiny `baton-hook` shell script. It relays the hook JSON to the daemon over a Unix socket and always exits 0.
   - While the user is **away**, the daemon holds the request, pushes it to the phone and replies with the documented decision JSON.
   - While the user is **present**, it replies with an empty body, which means "no decision". The terminal dialog is shown at the same time as the hook runs and stays usable; this race was verified in code (B.9).
4. **Questions and plans use the same pipes.** `AskUserQuestion` and `ExitPlanMode` reach `canUseTool` and `PermissionRequest` hooks like any tool. Answer them with `allow` plus `updatedInput`: for questions, `{questions, answers}`; for plans, the original input.
5. **No double prompts.** Baton's global hooks also fire inside Baton's own SDK sessions, and there the hook and `canUseTool` race. The hook endpoint must return "no decision" **immediately** for session IDs that Baton manages.
6. **Version-gate everything.** The user's terminal CLI is 2.1.132 while the desktop and SDK use 2.1.34x. Install only hook events and fields that the **oldest** CLI on the machine supports (E.7).
7. **Policy.**
   - Anthropic's terms forbid third-party *products* from offering claude.ai login or routing subscription usage. API-key auth is expected for SDK-built products.
   - An end user running the unmodified CLI with their own login is fine.
   - Decide product-wise how managed sessions authenticate (A.13, F).

---

## 1. Environment and version matrix

| Component | Version | Location (placeholders) | Notes |
|---|---|---|---|
| Agent SDK | 0.3.341 | `node_modules/@anthropic-ai/claude-agent-sdk` | ESM. `engines.node >=18.14.0`. `claudeCodeVersion: "2.1.341"` [DTS] |
| SDK native CLI | 2.1.341 | `node_modules/@anthropic-ai/claude-agent-sdk-darwin-arm64/claude` | About 299 MiB (313,691,088 bytes). `--version` prints `2.1.341 (Claude Code)` [LOCAL] |
| Terminal CLI | 2.1.132 | `~/.local/bin/claude` → `~/.local/share/claude/versions/2.1.132` | From May 2026, so stale. Lacks agent view, the `Interrupt`/`MessageDisplay`/`PreModelSwitch` events and `CLAUDE_CODE_BRIDGE_SESSION_ID` [CODE-132] |
| Desktop-embedded CLI | 2.1.345 | `~/Library/Application Support/Claude/claude-code/<ver>/claude.app/Contents/MacOS/claude` | Spawned by Claude Desktop in SDK host mode (below) [LOCAL] |

**Version mapping.** SDK `0.3.N` bundles CLI `2.1.N` [DTS]. Throughout the docs, feature gates are given as CLI versions (for example "requires Claude Code v2.1.224 or later").

**How Claude Desktop runs Claude Code.** Observed with `ps` [LOCAL], flags only. This is a good model of "CLI parity in host mode".

```
claude --output-format stream-json --verbose --input-format stream-json \
  --permission-prompt-tool=stdio --permission-mode=default \
  --setting-sources=user,project,local \
  --include-partial-messages --replay-user-messages \
  --await-claim --await-initialize \
  --thinking-display <mode> --settings <json> --effort=<level> --model=<model> \
  --allowedTools=<list> --disallowedTools=<list>
```

`--await-claim` marks a pre-warmed spare process that a later session "claims". See `prewarm()` in A.11.

---

## A. Claude Agent SDK (TypeScript)

### A.1 Package facts [DTS]

- **Name.** `@anthropic-ai/claude-agent-sdk`. License: Anthropic Commercial Terms (see `LICENSE.md` in the package).
- **Peer dependencies.** None are marked optional, so npm 7+ installs them automatically:
  - `@anthropic-ai/sdk >=0.93.0` (1.20.0 got installed)
  - `@modelcontextprotocol/sdk ^1.29.0` (1.32.2)
  - `zod ^4.0.0` (4.6.7)
- **Optional dependencies (native CLIs, one per platform).** `-darwin-arm64`, `-darwin-x64`, `-linux-x64`, `-linux-arm64`, `-linux-x64-musl`, `-linux-arm64-musl`, `-win32-x64`, `-win32-arm64`. Each is pinned to the same version.
  - Do not install with `--omit=optional`. If you do, you must set `pathToClaudeCodeExecutable`.
- **Exports.** `.` (main), `./core`, `./bridge` (Remote Control internals, `@alpha`, do not use), `./browser`, `./extract`, `./sdk-tools` (tool input/output types).

### A.2 Runtime requirements

- **Node.** Node ≥ 18.14 [DTS]. Node 25 works for install and typecheck; no session was run.
- **Process model.** Each `query()` spawns **one Claude Code child process**. The SDK talks to it over stdin/stdout NDJSON ("stream-json") plus a control-request protocol [DTS]. Budget memory per live session and close idle ones. [UNVERIFIED] RSS is likely a few hundred MB per process.
- **OS user.** Run the daemon as the **same OS user** as the CLI. The registry, transcripts, the macOS Keychain login and the inbox sockets are all per-user [DOC]. Never run it as root.
- **Environment under launchd.** A launchd agent gets a minimal `PATH`. `env` replaces the child environment (A.4), so pass a realistic `PATH`. Otherwise Claude's Bash tool may not find tools such as `node`, `git` or Homebrew binaries. [UNVERIFIED] Claude Code's shell snapshot may partly hide this.
- **Persistence.** `persistSession` defaults to true, so SDK sessions write transcripts to `~/.claude/projects/...` like the CLI [DOC]. Terminal `/resume` and `--continue` exclude SDK sessions (entrypoints `sdk-ts`, `sdk-py`, `sdk-cli`) [DOC][DTS].
- **Network.** The CLI makes outbound HTTPS calls to the Anthropic API (or the configured provider or gateway).

### A.3 `query()` and the streaming input message [DTS]

```ts
export declare function query(_params: {
  prompt: string | AsyncIterable<SDKUserMessage>;
  options?: Options;
}): Query;

export declare type SDKUserMessage = {
  type: 'user';
  message: MessageParam;                 // Anthropic Messages API user message: {role:'user', content: string | ContentBlockParam[]}
  parent_tool_use_id: string | null;     // null for top-level user input
  isSynthetic?: boolean;
  tool_use_result?: unknown;
  priority?: 'now' | 'next' | 'later';   // when Claude reads a message pushed during a running turn
  origin?: SDKMessageOrigin;             // e.g. {kind:'human'}
  shouldQuery?: boolean;                 // false = append to transcript without starting a turn (merged into the next querying message)
  timestamp?: string;                    // ISO time on the originating device
  client_composed?: true;
  uuid?: UUID;                           // set it, then match result.user_message_uuids
  pasted_content?: MessageParam['content'][];
  inline_pastes?: string[];
  session_id?: string;
  agent_id?: string;
  subagent_type?: string;
  task_description?: string;
};
```

- **Single-shot vs streaming.**
  - A string `prompt` gives a single turn, after which the call ends.
  - An `AsyncIterable` keeps the session open. Every control method in A.6 (interrupt, mode or model switch, and so on) requires streaming input [DOC].
- **Messages sent mid-turn.** A message sent while tools are running reaches Claude after those tool calls finish. Claude answers it together with the earlier message, or in a new turn if the turn has ended [DOC].
- **`priority`.** Controls when such a message is read.
  - `'now'` with `origin:{kind:'human'}` can background the running work. This needs 2.1.286 or newer [DOC, as summarized earlier]. [UNVERIFIED] Exact UX.
- **Images.** Send `content: [{type:'image', source:{type:'base64', media_type:'image/png', data:'<b64>'}}, {type:'text', text:'<prompt>'}]` [DOC].
- **Turn results.** Each turn ends with a `result` message.
  - If the **last** turn ends in an error result, the `for await` loop yields that result and then **throws**. Wrap it in `try/catch`, then resume the session to continue [DOC].
  - An error result for an earlier turn does not throw while your generator still has messages to send [DOC].
- **Echoes of your messages.** `SDKUserMessageReplay` is the same shape as `SDKUserMessage` plus `isReplay: true`, `uuid`, `session_id` and `file_attachments?`. Desktop asks for replays with `--replay-user-messages`. The SDK has no named option for that flag; `extraArgs: {'replay-user-messages': null}` is the escape hatch. [UNVERIFIED] whether the SDK copes with it.

**Input queue pattern** (adapted from [DOC] "Feed messages from a chat interface"):

```ts
import { randomUUID } from 'node:crypto';
import type { SDKUserMessage } from '@anthropic-ai/claude-agent-sdk';

export class InputQueue implements AsyncIterable<SDKUserMessage> {
  private buf: SDKUserMessage[] = [];
  private wake: (() => void) | null = null;
  private closed = false;

  push(content: SDKUserMessage['message']['content'], opts: { uuid?: string; priority?: 'now' | 'next' | 'later' } = {}) {
    this.buf.push({
      type: 'user',
      message: { role: 'user', content },
      parent_tool_use_id: null,
      uuid: (opts.uuid ?? randomUUID()) as SDKUserMessage['uuid'],
      ...(opts.priority ? { priority: opts.priority } : {}),
    });
    this.wake?.();
  }
  close() { this.closed = true; this.wake?.(); }

  async *[Symbol.asyncIterator]() {
    while (true) {
      const next = this.buf.shift();
      if (next) { yield next; continue; }
      if (this.closed) return;
      await new Promise<void>((r) => (this.wake = r));
      this.wake = null;
    }
  }
}
```

### A.4 Options reference

The full `Options` type is at `sdk.d.ts` lines 1709–2710. The table covers every option the task asked about, plus the ones Baton is likely to need. "Flag" is what the SDK passes to the CLI; "init" means the value goes in the initialize control request rather than argv [DTS: `ProcessTransport.initialize()` in `sdk.mjs`].

| Option | Type | Default when omitted | Flag | Notes for Baton |
|---|---|---|---|---|
| `cwd` | `string` | the daemon's `process.cwd()` [UNVERIFIED] | spawn cwd | Always pass an absolute path |
| `model` | `string` | settings, then the account default | `--model` | You can change it later with `q.setModel()` |
| `permissionMode` | `'default' \| 'acceptEdits' \| 'bypassPermissions' \| 'plan' \| 'dontAsk' \| 'auto'` | **Conflicting sources**, see below | `--permission-mode` (only when set) | **Always pass it.** `bypassPermissions` also requires `allowDangerouslySkipPermissions: true` |
| `canUseTool` | `CanUseTool` (A.8) | none, so calls that need approval are **denied** in `default` mode | `--permission-prompt-tool=stdio` | Throws if combined with `permissionPromptToolName` [DTS] |
| `resume` | `string` (session id) | – | `--resume <id>` | Loads that session's history and appends to the same id |
| `resumeSessionAt` | `string` (message uuid) | – | `--resume-session-at <uuid>` | Resume a truncated history, up to that message |
| `forkSession` | `boolean` | `false` | `--fork-session` | With `resume`, writes to a **new** session id. Set `sessionId` too to choose it |
| `continue` | `boolean` | `false` | `--continue` | Most recent session in the cwd. Prefer an explicit `resume`. [UNVERIFIED] whether it picks up SDK-created sessions, which the docs say are excluded from `--continue` |
| `sessionId` | UUID `string` | auto-generated | `--session-id` | Must be a valid UUID. Cannot be combined with `continue` or `resume` unless `forkSession` is set [DTS]. **Pre-assign it**, so hooks and registry entries can be matched to managed sessions |
| `includePartialMessages` | `boolean` | `false` | `--include-partial-messages` | Emits `stream_event` (token deltas). The `ping` events in it double as liveness frames [DOC] |
| `pathToClaudeCodeExecutable` | `string` | the bundled native binary for the platform | – | Only needed if optional dependencies were skipped [DOC]. **Do not point it at CLI 2.1.132** (A.5) |
| `executable` | `'bun' \| 'deno' \| 'node'` | auto | – | Runtime used for a JS CLI entrypoint. Not relevant for the native binary [UNVERIFIED nuance] |
| `executableArgs` / `extraArgs` | `string[]` / `Record<string, string \| null>` | – | raw | `extraArgs` gives `--key value`, or `--key` for `null`. This is the escape hatch for unwrapped flags |
| `settingSources` | `('user' \| 'project' \| 'local')[]` | **Same as the CLI: user, project and local** (CLAUDE.md files, `.claude/` skills, agents, commands, hooks and permissions) [DOC] | `--setting-sources` (only when set) | `[]` disables all three. Managed policy and `~/.claude.json` always load. Auto memory and claude.ai MCP connectors load regardless [DOC]. Precedence: local over project over user |
| `systemPrompt` | `string \| string[] \| {type:'custom', prompt, snapshot?} \| {type:'preset', preset:'claude_code', append?, excludeDynamicSections?, snapshot?}` | **a minimal SDK prompt**: tool calling only, without Claude Code's instructions, including its safety ones [DOC] | init | **Pass `{type:'preset', preset:'claude_code'}` to match the CLI.** On resume a different `append` takes effect only after compaction [DOC] |
| `allowedTools` | `string[]` | `[]` | `--allowedTools` | Allow rules such as `"Bash(npm test)"`. A **bare tool name** auto-approves that tool, so `canUseTool` never sees it. The SDK warns with `CLAUDE_SDK_CAN_USE_TOOL_SHADOWED` |
| `disallowedTools` | `string[]` | `[]` | `--disallowedTools` | Deny rules |
| `tools` | `string[] \| {type:'preset', preset:'claude_code'}` | the default tool set | `--tools` | Restrict the built-in tools |
| `abortController` | `AbortController` | created internally | – | Aborting closes stdin and gives the CLI about 2 s to exit gracefully [DTS] |
| `env` | `Record<string, string \| undefined>` | the child inherits `process.env` [DTS] | – | **When passed, it *replaces* the environment and is not merged** [DOC]. Always use `{...process.env, ...extra}`. `CLAUDE_AGENT_SDK_CLIENT_APP=<name>/<ver>` adds Baton to the User-Agent [DOC] |
| `stderr` | `(data: string) => void` | – | – | The CLI's stderr. See also `debug` and `debugFile` (`--debug`, `--debug-file`) |
| `hooks` | `Partial<Record<HookEvent, HookCallbackMatcher[]>>` | – | init | In-process callback hooks (A.12) |
| `maxTurns` | `number` | unlimited | `--max-turns` | The result subtype is `error_max_turns` |
| `additionalDirectories` | `string[]` | `[]` | `--add-dir` (once per directory) | |
| `thinking` | `{type:'adaptive', display?:'summarized'\|'omitted'} \| {type:'enabled', budgetTokens?} \| {type:'disabled'}` | `{type:'adaptive'}` [DOC] | `--thinking=adaptive\|disabled`, `--max-thinking-tokens`, `--thinking-display` | Use `display:'summarized'` if the phone should show reasoning summaries |
| `effort` | `'low' \| 'medium' \| 'high' \| 'xhigh' \| 'max'` | model or settings default | `--effort` | |
| `persistSession` | `boolean` | `true` | `--no-session-persistence` when false | Keep it true so the user can see managed sessions later |
| `maxBudgetUsd` | `number` | – | `--max-budget-usd` | Result subtype `error_max_budget_usd` |
| `fallbackModel` | `string` | – | `--fallback-model` | Must differ from `model` (the SDK throws otherwise) |
| `mcpServers` / `mcpServersDelivery` | `Record<string, McpServerConfig>` / `'argv' \| 'initialize'` | – / **`'initialize'`** | `--mcp-config` or init | `'initialize'` delivery needs CLI ≥ 2.1.326. An older CLI exits at startup [DTS] |
| `permissionPromptToolName` | `string` | – | `--permission-prompt-tool <mcp tool>` | MCP-tool alternative to `canUseTool` |
| `permissionPrompts` | `'host' \| 'none'` | – | `--permission-prompts` | `'none'` stops calling `canUseTool`, but PermissionRequest hooks still decide. Needs CLI ≥ 2.1.259 [DOC] |
| `askWhenAutoModeCannotCheck` | `boolean` | – | init | In `auto` mode, ask through `canUseTool` when the classifier cannot decide. Needs SDK ≥ 0.3.339 [DOC] |
| `includeHookEvents` | `boolean` | `false` | `--include-hook-events` | Emits `hook_started`, `hook_progress` and `hook_response` messages |
| `toolConfig` | `{askUserQuestion?: {previewFormat?: 'markdown' \| 'html'}}` | – | init | Lets question options carry previews (A.9) |
| `title` | `string` | – | init | Session title |
| `settings` / `managedSettings` | `string \| Settings` / `Settings` | – | `--settings` / `--managed-settings` | Flag-level settings, the same tier the desktop uses |
| `agents`, `agent`, `plugins`, `skills`, `sandbox`, `outputFormat`, `enableFileCheckpointing`, `onElicitation`, `onUserDialog`, `sessionStore`, `forwardSubagentText`, `verbatimPrompts`, `promptSuggestions`, `agentProgressSummaries`, `taskBudget`, `betas`, `projectConfigRoot`, `resumeDropsTurn`, `planModeInstructions`, `toolAliases`, `spawnClaudeCodeProcess`, `loadTimeoutMs`, `strictMcpConfig`, `pluginDelivery` | see `sdk.d.ts` | | | Not needed for v1. `onUserDialog` handles other forwarded dialogs, such as the model choice after a refusal. Those dialogs **expire** after `dialogExpiry`, 5 minutes by default [DOC] |

**The `permissionMode` default when omitted is contradictory in the sources.**

- *Docs* (permission-modes): on CLI ≥ 2.1.302, `-p` and SDK runs with no mode set start in Manual, which appears as `default`.
- *`sdk.d.ts` 0.3.341*: when omitted, Claude Code picks the starting mode as it does for `claude -p`. That is `permissions.defaultMode` from loaded settings, else **`'auto'` where auto is the default**, else `'default'`.
- **Baton must always pass a mode.** To mirror the user's CLI, read `permissions.defaultMode` with `resolveSettings()` (A.11, `@alpha`) and fall back to `'default'`.

### A.5 What the SDK passes to the CLI, and why the user's 2.1.132 cannot be used [DTS + CODE-132]

- **Always passed:** `--output-format stream-json --verbose --input-format stream-json`.
- **Conditional flags** (from `ProcessTransport.initialize()`):
  - `--thinking=adaptive|disabled`, `--max-thinking-tokens`, `--thinking-display`
  - `--effort`, `--max-turns`, `--max-budget-usd`, `--task-budget`
  - `--model`, `--agent`, `--betas`, `--json-schema`, `--debug-file` or `--debug`
  - `--permission-prompt-tool=stdio` (when `canUseTool` is set), `--permission-prompts`
  - `--continue`, `--resume`, `--channels`
  - `--allowedTools`, `--disallowedTools`, `--tools`, `--mcp-config`
  - `--setting-sources`, `--strict-mcp-config`, `--permission-mode`
  - `--allow-dangerously-skip-permissions`, `--fallback-model`
  - `--include-hook-events`, `--include-partial-messages`, `--session-mirror`
  - `--project-config-root`, `--add-dir`, `--await-initialize`
  - `--plugin-dir` or `--plugin-dir-no-mcp`
  - `--fork-session`, `--resume-session-at`, `--resume-drops-turn`, `--session-id`
  - `--no-session-persistence`, `--initialize-fields`, `--managed-settings*`
- **Sent in the initialize request instead of argv:** the system prompt, hooks, agents, title and skills.
- **Flags the SDK can emit that 2.1.132 does not contain:**
  - `--await-initialize` (emitted whenever MCP servers are passed with the default `initialize` delivery)
  - `--initialize-fields`, `--permission-prompts`, `--project-config-root`, `--resume-drops-turn`, `--plugin-dir-no-mcp`, `--args-from-env`
- **Conclusion:** use the bundled 2.1.341 binary. Show the user's terminal CLI version in the app as information only.

### A.6 `Query` methods [DTS lines 3277–3723]

```ts
interface Query extends AsyncGenerator<SDKMessage, void> {
  interrupt(): Promise<SDKControlInterruptResponse | undefined>;      // ends the running turn with an error_during_execution result; session stays open
  setPermissionMode(mode: PermissionMode): Promise<SDKControlSetPermissionModeResponse | undefined>;
  setMcpPermissionModeOverride(serverName: string, mode: 'default' | 'auto' | null): Promise<{ warning?: string }>;
  setModel(model?: string): Promise<void>;
  setMaxThinkingTokens(n: number | null, thinkingDisplay?: 'summarized' | 'omitted' | 'highlights' | null): Promise<void>;
  applyFlagSettings(settings: /* Settings subset */ object): Promise<void>;
  updateSettings(source: 'localSettings' | 'userSettings', settings: Record<string, unknown>): Promise<void>; // WRITES settings files: never call without explicit user intent
  initializationResult(): Promise<SDKControlInitializeResponse>;     // commands, agents, models, account, output styles, claude_code_version, ...
  reinitialize(): Promise<SDKControlInitializeResponse>;              // after a transport gap: re-delivers pending can_use_tool requests (CLI >= 2.1.195)
  supportedCommands(): Promise<SlashCommand[]>;
  supportedModels(): Promise<ModelInfo[]>;
  supportedAgents(): Promise<AgentInfo[]>;
  mcpServerStatus(): Promise<McpServerStatus[]>;
  getContextUsage(opts?: { detail?: 'summary' | 'full' }): Promise<SDKControlGetContextUsageResponse>;
  readFile(path: string, options?: { maxBytes?: number; encoding?: 'utf-8' | 'base64' }): Promise<SDKControlReadFileResponse | null>;
  reloadPlugins(options?: object): Promise<unknown>;
  reloadSkills(): Promise<SDKControlReloadSkillsResponse>;
  reloadOutputStyles(): Promise<SDKControlReloadOutputStylesResponse>;
  accountInfo(): Promise<AccountInfo>;   // {email?, organization?, subscriptionType?, tokenSource?, apiKeySource?, apiProvider?}
  rewindFiles(userMessageId: string, options?: { dryRun?: boolean }): Promise<RewindFilesResult>; // needs enableFileCheckpointing
  seedReadState(path: string, mtime: number): Promise<void>;
  reconnectMcpServer(serverName: string): Promise<void>;
  toggleMcpServer(serverName: string, enabled: boolean): Promise<void>;
  readMcpResource(serverName: string, uri: string): Promise<SDKControlMcpReadResourceResponse>;
  setMcpServers(servers: Record<string, McpServerConfig>): Promise<McpSetServersResult>;
  streamInput(stream: AsyncIterable<SDKUserMessage>): Promise<void>;
  stopTask(taskId: string): Promise<void>;
  backgroundTasks(toolUseId?: string): Promise<boolean>;
  close(): void;
}
```

`SDKControlInitializeResponse` fields include:

- `commands`, `agents`, `output_style`, `available_output_styles`, `models`, `account`
- `claude_code_version?`, `hooks_applied?`, `hook_on_failure_supported?`, `mcp_servers_applied?`, `plugins_applied?`
- `fast_mode_state?`, `resumes_deferred_tool?`

### A.7 Output stream: the `SDKMessage` union [DTS line 6213]

The union has 40 members:

- `SDKAssistantMessage`, `SDKUserMessage`, `SDKUserMessageReplay`, `SDKResultMessage` (success or error)
- `SDKSystemMessage` (`subtype:'init'`), `SDKPartialAssistantMessage` (`type:'stream_event'`)
- `SDKCompactBoundaryMessage`, `SDKStatusMessage`, `SDKAPIRetryMessage`, `SDKControlRequestProgressMessage`
- `SDKModelRefusalFallbackMessage`, `SDKModelRefusalNoFallbackMessage`, `SDKLocalCommandOutputMessage`
- `SDKHookStartedMessage`, `SDKHookProgressMessage`, `SDKHookResponseMessage`, `SDKPluginInstallMessage`
- `SDKToolProgressMessage`, `SDKAuthStatusMessage`
- `SDKTaskNotificationMessage`, `SDKTaskStartedMessage`, `SDKTaskUpdatedMessage`, `SDKTaskProgressMessage`, `SDKBackgroundTasksChangedMessage`
- `SDKThinkingTokensMessage`, `SDKSessionStateChangedMessage`, `SDKWorkerShuttingDownMessage`, `SDKCommandsChangedMessage`
- `SDKNotificationMessage`, `SDKFilesPersistedEvent`, `SDKToolUseSummaryMessage`, `SDKMemoryRecallMessage`
- `SDKRateLimitEvent`, `SDKElicitationCompleteMessage`, `SDKPermissionDeniedMessage`, `SDKPromptSuggestionMessage`
- `SDKMirrorErrorMessage`, `SDKInformationalMessage`, `SDKConversationResetMessage`, `SDKSessionWritesLostMessage`

Every member carries `uuid` and `session_id`. The shapes Baton needs, abridged; `…` marks fields omitted here:

```ts
// session bootstrap
{ type:'system'; subtype:'init'; claude_code_version:string; cwd:string; model:string; permissionMode:PermissionMode;
  tools:string[]; mcp_servers:{name,status,source?}[]; slash_commands:string[]; skills:string[]; agents?:string[];
  plugins:{name,path,version?}[]; output_style:string; apiKeySource:ApiKeySource; betas?:string[];
  effort?:'low'|'medium'|'high'|'xhigh'|'max'|null; capabilities?:string[]; … }

// full assistant message (one per API message; content = text | thinking | tool_use blocks)
{ type:'assistant'; message:BetaMessage; parent_tool_use_id:string|null; error?:SDKAssistantMessageError;
  request_id?; agent_id?; subagent_type?; timestamp?; context_usage?; usage_report?; aborted?:true; supersedes?:UUID[]; … }
// SDKAssistantMessageError = 'authentication_failed'|'oauth_org_not_allowed'|'account_on_hold'|'billing_error'|'rate_limit'
//   |'overloaded'|'invalid_request'|'model_not_found'|'server_error'|'max_output_tokens'|'cloud_credential_error'|'unknown'

// token streaming (includePartialMessages)
{ type:'stream_event'; event:BetaRawMessageStreamEvent; parent_tool_use_id:string|null; ttft_ms?; user_message_uuid(s)?; }

// authoritative turn-state signal
{ type:'system'; subtype:'session_state_changed'; state:'idle'|'running'|'requires_action'; }

// end of each turn
{ type:'result'; subtype:'success'; is_error:boolean; result:string; num_turns:number; duration_ms; duration_api_ms;
  stop_reason:string|null; total_cost_usd:number; usage; modelUsage:Record<string,ModelUsage>;
  permission_denials:SDKPermissionDenial[]; terminal_reason?:TerminalReason; deferred_tool_use?:SDKDeferredToolUse;
  credential_expires_at?:string; user_message_uuid(s)?; structured_output?; origin?; … }
{ type:'result'; subtype:'error_during_execution'|'error_max_turns'|'error_max_budget_usd'|'error_max_structured_output_retries';
  errors:string[]; startup_failure_reason?; invalid_config_file?{path,is_global,…}; terminal_reason?; total_cost_usd; … }
// TerminalReason = 'completed'|'max_turns'|'tool_deferred'|'aborted_streaming'|'aborted_tools'|'hook_stopped'
//   |'stop_hook_prevented'|'background_requested'|'blocking_limit'|'rapid_refill_breaker'|'prompt_too_long'|'image_error'
//   |'model_error'|'api_error'|'malformed_tool_use_exhausted'|'budget_exhausted'|'structured_output_retry_exhausted'
//   |'tool_deferred_unavailable'|'turn_setup_failed'

{ type:'system'; subtype:'status'; status:'compacting'|'requesting'|null; permissionMode?; compact_result?; compact_error? }
{ type:'system'; subtype:'api_retry'; attempt; max_retries; retry_delay_ms; error_status:number|null; error:SDKAssistantMessageError; no_response? }
{ type:'system'; subtype:'permission_denied'; tool_name; tool_use_id; agent_id?; decision_reason_type?; decision_reason?; message }
{ type:'system'; subtype:'notification'; key; text; priority:'low'|'medium'|'high'|'immediate'; color?; timeout_ms? }
{ type:'system'; subtype:'compact_boundary'; compact_metadata:{ trigger:'manual'|'auto'; pre_tokens; post_tokens?; duration_ms?; … } }
{ type:'system'; subtype:'informational'; content; level:'info'|'notice'|'suggestion'|'warning'; tool_use_id?; prevent_continuation?; tag? }
{ type:'system'; subtype:'task_started'; task_id; tool_use_id?; description; subagent_type?; is_backgrounded?; task_type?; … }
{ type:'system'; subtype:'task_progress'; task_id; description; usage:{total_tokens,tool_uses,duration_ms}; last_tool_name?; summary? }
{ type:'system'; subtype:'task_notification'; task_id; status:'completed'|'failed'|'stopped'; output_file; summary; usage?; … }
{ type:'system'; subtype:'task_updated'; task_id; patch:{status?:'pending'|'running'|'completed'|'failed'|'killed'|'paused'; …} }
{ type:'system'; subtype:'hook_started'|'hook_progress'|'hook_response'; hook_id; hook_name; hook_event; stdout?; stderr?; output?; exit_code?; outcome? }
{ type:'tool_progress'; tool_use_id; tool_name; parent_tool_use_id; elapsed_time_seconds; heartbeat?; description?; … }
{ type:'auth_status'; isAuthenticating:boolean; output:string[]; error? }
{ type:'rate_limit_event'; rate_limit_info:{ status:'allowed'|'allowed_warning'|'rejected'; resetsAt?; rateLimitType?:'five_hour'|'seven_day'|…; utilization?; … } }
{ type:'conversation_reset'; new_conversation_id; trigger?:'clear'|'plan_mode_exit'|'fresh_session'|'onboarding' }
{ type:'system'; subtype:'session_writes_lost'; error_code:'ENOSPC'|'EDQUOT'; lost:('transcript'|'global_config')[] }
```

**End-of-turn logic for the phone.**

- Treat `session_state_changed{state:'idle'}` as the authoritative "Claude is done, waiting for you" signal.
- `requires_action` means an approval or question is pending.
- `result` carries the cost and the outcome.
- In streaming mode, `total_cost_usd` is cumulative for the session [DOC as summarized earlier].

### A.8 Permissions and `canUseTool` [DOC + DTS]

**Evaluation order** [DOC]:

1. Hooks.
2. Deny rules.
3. Ask rules. `AskUserQuestion` and MCP tools that require user interaction always fall through to the callback.
4. Permission mode.
5. Allow rules.
6. `canUseTool`. It is skipped in `dontAsk` mode, where unapproved calls are denied, and with `permissionPrompts:'none'`, where PermissionRequest hooks still decide.

```ts
export declare type CanUseTool = (toolName: string, input: Record<string, unknown>, options: {
  signal: AbortSignal;                 // fires when the request is cancelled (see below)
  suggestions?: PermissionUpdate[];    // "always allow"-style updates Claude Code proposes
  blockedPath?: string;
  mcpServer?: { name: string; source: string };
  decisionReason?: string;
  title?: string; displayName?: string; description?: string;   // ready-made UI strings
  defaultToNo?: boolean;
  autoModeUnchecked?: true;
  suppressAlwaysAllowRule?: boolean;   // hide "always allow" in the UI
  toolUseID: string;                   // Anthropic tool_use id (toolu_...)
  agentID?: string;                    // set when a subagent asks
  requestId: string;                   // control-request id; idempotency key
  matchedAskRule?: { source: string; toolName: string; ruleContent?: string };
}) => Promise<PermissionResult | null>;

export declare type PermissionResult =
  | { behavior: 'allow'; updatedInput?: Record<string, unknown>; updatedPermissions?: PermissionUpdate[];
      toolUseID?: string; decisionClassification?: PermissionDecisionClassification }
  | { behavior: 'deny'; message: string; interrupt?: boolean;
      toolUseID?: string; decisionClassification?: PermissionDecisionClassification };

export declare type PermissionDecisionClassification = 'user_temporary' | 'user_permanent' | 'user_reject' | 'config';

export declare type PermissionUpdate =
  | { type: 'addRules' | 'replaceRules' | 'removeRules'; rules: { toolName: string; ruleContent?: string }[];
      behavior: 'allow' | 'deny' | 'ask'; destination: PermissionUpdateDestination }
  | { type: 'setMode'; mode: PermissionMode; destination: PermissionUpdateDestination }
  | { type: 'addDirectories' | 'removeDirectories'; directories: string[]; destination: PermissionUpdateDestination };
export declare type PermissionUpdateDestination = 'userSettings' | 'projectSettings' | 'localSettings' | 'session' | 'cliArg';
```

Semantics to rely on:

- **No timeout.** Permission prompts and `AskUserQuestion` stay open until they are answered [DOC]. The callback may stay pending for hours. `dialogExpiry` (default `"5m"`, CLI ≥ 2.1.224) applies only to *other* forwarded dialogs and to held cross-session messages [DOC].
- **Cancellation.** `signal` aborts when the request becomes moot. Dismiss the phone prompt when that happens. Causes:
  - a settings-file PermissionRequest hook decided first. The CLI sends `{"type":"control_cancel_request","request_id":"<id>"}` and the SDK aborts the signal [CODE-132]
  - an interrupt
  - the session closing
- **`null` return.** Valid only if you already wrote the `control_response` for `requestId` through your own channel. Otherwise the tool call hangs forever [DOC].
- **Reconnects.** After a transport gap, call `q.reinitialize()`. Pending `can_use_tool` requests are re-delivered (CLI ≥ 2.1.195), so key phone prompts by `requestId` and make the handler idempotent [DTS].
- **Compatibility.** Before CLI 2.1.207 an `allow` without `updatedInput` was rejected. Always echo `updatedInput: input` on allow for compatibility [DOC]. More than 4096 `updatedPermissions` entries make the result invalid [DOC].
- **Shadowing.** A bare tool name in `allowedTools`, or `bypassPermissions` mode, means `canUseTool` is never called.
- **Waiting without holding a process.** A *PreToolUse* hook can return `permissionDecision:'defer'` in `-p`/SDK mode with a single tool call. The result then has `terminal_reason:'tool_deferred'` and `deferred_tool_use{id,name,input}`; resume the same session later to continue [DOC]. This is optional and not needed for v1.

### A.9 `AskUserQuestion` [DOC + DTS `sdk-tools.d.ts`]

It reaches `canUseTool` (and PermissionRequest hooks) with `toolName === 'AskUserQuestion'`. It is not available inside subagents [DOC].

```ts
// input (AskUserQuestionInput; tuple types flattened for readability)
{
  questions: Array<{                       // 1..4 questions
    question: string;                      // full text; also the KEY in answers
    header: string;                        // short chip label, <= 12 chars
    options: Array<{ label: string; description: string; preview?: string }>; // 2..4 options; preview needs toolConfig.askUserQuestion.previewFormat
    multiSelect: boolean;
  }>;
  answers?: Record<string, string>;        // filled by the answering client
  annotations?: Record<string, { preview?: string; notes?: string }>;
  metadata?: { source?: string };
}
```

- **Answer** with `{ behavior:'allow', updatedInput:{ questions: input.questions, answers:{ [questionText]: '<label>' } } }`.
  - **Multi-select:** join labels with `", "`. The docs also accept an array, but the `.d.ts` declares `string`, so join.
  - **Free text:** put the user's text as the value.
  - **Notes:** `annotations[questionText].notes` can carry notes.
- With **hooks**, plain `allow` does nothing useful here. It must carry `updatedInput` with the `answers` [DOC].
- **Output** (`AskUserQuestionOutput`): `{questions, answers, response?, annotations?: {[q]: {preview?, notes?, unanswered?: 'skipped'|'replied_in_chat'|'dismissed'}}, afkTimeoutMs?}`.
- **Dismissed on the phone:** return `deny` with a message such as "User dismissed the question". [UNVERIFIED] Whether the SDK has a structured "unanswered" path (capability `ask_user_question_unanswered_v1`).

### A.10 `ExitPlanMode` [DOC + DTS]

- **Input.** `ExitPlanModeInput` is `{allowedPrompts?: {tool:'Bash', prompt}[] (deprecated), [k: string]: unknown}`. Before your callback or hook sees it, Claude Code injects `plan` (markdown) and `planFilePath` [DOC].
- **Approve:** `{behavior:'allow', updatedInput: input}`. `updatedInput` is required.
  - To leave plan mode into a specific mode, add `updatedPermissions:[{type:'setMode', mode:'acceptEdits', destination:'session'}]`.
  - Approving through the **hook** path restores the mode that was active before plan mode unless `setMode` is given [DOC].
- **Reject with feedback:** `{behavior:'deny', message:'<what to change>'}`. Claude stays in plan mode and revises.
- **Output:** `{plan: string|null, isAgent, filePath?, hasTaskTool?, planWasEdited?, awaitingLeaderApproval?, requestId?}`.

### A.11 Session helpers (read the same files the CLI writes) [DTS]

```ts
listSessions(o?: { dir?: string; limit?: number; offset?: number; includeWorktrees?: boolean /*default true*/;
                   includeProgrammatic?: boolean /*default true: SDK, daemon and tool-spawned sessions*/; sessionStore?: SessionStore }): Promise<SDKSessionInfo[]>;
// SDKSessionInfo = { sessionId; summary; lastModified; fileSize?; customTitle?; firstPrompt?; gitBranch?; cwd?; tag?; createdAt?; archived? }
getSessionInfo(sessionId: string, o?: { dir?: string; sessionStore? }): Promise<SDKSessionInfo | undefined>;
getSessionMessages(sessionId: string, o?: { dir?: string; limit?: number; offset?: number; includeSystemMessages?: boolean; sessionStore? }): Promise<SessionMessage[]>;
// SessionMessage = { type:'user'|'assistant'|'system'; uuid; session_id; message:unknown; parent_tool_use_id; parent_agent_id }
listSubagents(sessionId: string, o?): Promise<string[]>;
getSubagentMessages(sessionId: string, agentId: string, o?): Promise<SessionMessage[]>;
// MUTATING helpers: they write to ~/.claude; call only on explicit user action
renameSession(id, title, o?); tagSession(id, tag|null, o?); archiveSession(id, o?); unarchiveSession(id, o?);
deleteSession(id, o?); forkSession(id, o?): Promise<{ sessionId: string }>;
// settings inspection without spawning a CLI (@alpha)
resolveSettings(o?: { cwd?; settingSources?; managedSettings?; serverManagedSettings? }): Promise<{ effective: Settings; provenance; sources; machinePolicy? }>;
// warm start
startup(p?: { options?: Options; initializeTimeoutMs?: number }): Promise<WarmQuery>;   // WarmQuery.query(prompt) -> Query
prewarm(p?: { options?: Options; initializeTimeoutMs?: number }): Promise<SpareProcess>; // @alpha; spare.claim({prompt, options:{cwd, model}}) -> Query
```

Privacy note: `summary`, `firstPrompt` and `customTitle` contain conversation-derived text. Show them only on the user's own paired phone and never send them to third parties (E.6).

### A.12 In-process SDK hooks (`options.hooks`) [DTS + DOC]

```ts
type HookCallback = (input: HookInput, toolUseID: string | undefined, options: { signal: AbortSignal }) => Promise<HookJSONOutput>;
interface HookCallbackMatcher { matcher?: string; hooks: HookCallback[]; timeout?: number /* seconds */; onFailure?: 'continue' | 'block' }
type HookJSONOutput = SyncHookJSONOutput | { async: true; asyncTimeout?: number };
```

The 0.3.341 `HookEvent` list has 35 events; see B.3. Timeouts differ from settings hooks in one important way [DOC]:

- A **timed-out SDK `PreToolUse` callback blocks the tool call.** The tool result tells Claude the hook did not respond.
- A timed-out *settings* command hook does not block unless `onFailure:"block"` is set.

Baton does not need SDK hooks for v1, because `canUseTool` plus messages are enough. They are useful later, for example to add context.

### A.13 Authentication and policy

**Credential precedence** in Claude Code, which the SDK simply spawns [DOC authentication]:

1. Cloud-provider variables: `CLAUDE_CODE_USE_BEDROCK`, `_VERTEX` or `_FOUNDRY`.
2. `ANTHROPIC_AUTH_TOKEN`.
3. `ANTHROPIC_API_KEY`. Interactive mode asks once; `-p` always uses it.
4. `apiKeyHelper` output.
5. `CLAUDE_CODE_OAUTH_TOKEN`, a one-year token from `claude setup-token`.
6. `ant` profile or federation credentials.
7. Subscription OAuth from `/login`.

**Where the `/login` credentials live.**

- macOS: in the **Keychain**. If the Keychain rejects the write, `~/.claude/.credentials.json` with mode 0600 instead.
- Linux: `~/.claude/.credentials.json`.
- With `CLAUDE_CONFIG_DIR` set, credentials are keyed to that directory [DOC].

**Does the SDK reuse the user's Claude Code login?**

- **Yes, in practice.** The child is the normal CLI with the normal resolution order. If the daemon runs as the same user with the Keychain unlocked and no API key variables are set, it uses the stored claude.ai login.
- **Evidence.** [DOC] gives the precedence. [DTS] `credential_expires_at` on results refers to the stored login.
- [UNVERIFIED by execution] No session was run. The Keychain may be locked for a launchd agent before GUI login or over SSH.

**Policy** [DOC legal-and-compliance, overview; paraphrased]:

- OAuth sign-in is meant for subscribers using Claude Code and Anthropic's native apps.
- Developers building products or services, explicitly including those built on the Agent SDK, should use API-key auth, Console or a cloud provider.
- Third parties may not offer claude.ai login in their apps, route requests through Free/Pro/Max/Ultra credentials on behalf of users, or collect, store or intermediate claude.ai credentials or tokens.
- Products must not use "Claude Code" (or Anthropic's names) in their own product names or logos.
- The docs explicitly do *not* restrict an end user signing in to the **unmodified** Claude Code binary with their own subscription.
- Pro/Max/Ultra usage limits assume ordinary individual use of Claude Code and the Agent SDK.

**Implications for Baton.**

- (a) **Observed sessions, hooks and the inbox socket** never touch credentials. They are pure local control of the user's own CLI, so they carry no policy issue.
- (b) **SDK-managed sessions** spawn the unmodified CLI under the user's own login on the user's own machine. For a personal tool this is the "end user runs Claude Code" case.
  - If Baton is ever distributed as a product, follow the "use API keys" guidance or get approval. Offer an "API key" mode, either `ANTHROPIC_API_KEY` in `env` or `apiKeyHelper`.
  - Never read or copy credentials.
  - Recorded as an open question in F.
- (c) **Branding.** Show "Claude Code" only as a plain-text description of what runs, never as part of Baton's own naming.
- **Visibility to the user.** `q.accountInfo()` and `system/init.apiKeySource` reveal which credential is in use, so show it. `result.credential_expires_at` lets you warn when the login is about to expire.

### A.14 Timeouts, retries and liveness [DOC env-vars]

- **Variables:**
  - `API_TIMEOUT_MS` (default 600000)
  - `CLAUDE_CODE_MAX_RETRIES` (default 10, capped at 15)
  - `CLAUDE_ENABLE_STREAM_WATCHDOG` and `CLAUDE_STREAM_IDLE_TIMEOUT_MS` (default 300000)
  - `CLAUDE_ASYNC_AGENT_STALL_TIMEOUT_MS`
- **What the phone sees:** `api_retry` messages show back-off. `stream_event` `ping` frames with `includePartialMessages` show the stream is alive.
- **Bridge watchdog.** If neither messages nor control traffic arrive for N minutes while `state=running`, show "stalled" on the phone. Do not kill automatically.

---

## B. Hooks (settings-file hooks)

### B.1 Where hooks live, their structure and how they merge [DOC]

```json
{
  "hooks": {
    "<EventName>": [
      {
        "matcher": "<tool name | list | regex>",
        "hooks": [
          { "type": "command", "command": "<shell string>", "timeout": 30 }
        ]
      }
    ]
  }
}
```

- **Locations:**
  - `~/.claude/settings.json` (user)
  - `.claude/settings.json` (project)
  - `.claude/settings.local.json` (local)
  - managed policy settings
  - plugin `hooks/hooks.json` (while the plugin is enabled)
  - skill frontmatter and agent frontmatter
- **Merging:** entries from all levels **merge**; they do not override each other.
- **Kill switches:**
  - `disableAllHooks: true` turns hooks off. Outside managed settings, only the managed value counts.
  - `allowManagedHooksOnly` (managed) runs only organization hooks.
  - `strictPluginOnlyCustomization` (managed) locks hooks to plugins.
- **Live reload.** When settings files are edited while Claude Code runs, the file watcher normally picks up hook changes automatically [DOC hooks-guide]. The `ConfigChange` event fires and can block a reload.
- **Workspace trust.**
  - *Interactive* sessions hold back **all** settings-file hooks, including the user's own `~/.claude/settings.json`, until the workspace-trust dialog is accepted for the folder.
  - `-p` and SDK sessions treat the folder as trusted [DOC].
  - So Baton's approval hooks do not run in a folder the user has not trusted. There the dialog is the only path; that is expected.
- **Cloud sessions** do not read the local `~/.claude/settings.json` [DOC].

### B.2 Handler types and fields [DOC]

**Common fields:**

- `type`: `"command" | "http" | "mcp_tool" | "prompt" | "agent"`
- `if`: one permission-rule pattern such as `"Bash(git *)"`, evaluated only on tool events
- `timeout`: seconds
- `statusMessage`
- `once`: honored only in skill frontmatter

**`command` fields:**

- `command`
- `args`: exec form, no shell
- `shell`: `"bash"` (meaning `sh` on macOS and Linux) or `"powershell"`
- `async`: run in the background; output is not used for decisions
- `asyncRewake`: run in the background and wake Claude on exit 2
- `onFailure`: `"continue" | "block"`, CLI ≥ 2.1.295

Shell form runs `sh -c "<command>"`, so `$HOME` and pipes work. **Use shell form for compatibility with 2.1.132.** [UNVERIFIED] that 2.1.132 supports `args`.

**`http` fields:**

- `url`
- `headers`: values may interpolate `$VAR` or `${VAR}`, but **only** for names listed in `allowedEnvVars`
- `allowedEnvVars`
- `timeout`
- `onFailure`
- `statusMessage`

The request is a `POST` of the hook JSON with `Content-Type: application/json`.

**Admin restrictions on http hooks:**

- `allowedHttpHookUrls`: array of URL patterns with `*`, merged across files. Unset means any URL.
- `httpHookAllowedEnvVars`.

Both exist in 2.1.132 [CODE-132: the string `allowedHttpHookUrls` is present].

**Which handler types each event supports** [DOC]:

| Handler types | Events |
|---|---|
| All five | `PermissionDenied`, `PostToolBatch`, `PostToolUse`, `PostToolUseFailure`, `PreToolUse`, `Stop`, `SubagentStop`, `TaskCompleted`, `TaskCreated`, `TeammateIdle`, `UserPromptExpansion`, `UserPromptSubmit` |
| All except `agent` | `PermissionRequest` |
| `command`, `http`, `mcp_tool` | `ConfigChange`, `CwdChanged`, `DirectoryAdded`, `Elicitation`, `ElicitationResult`, `FileChanged`, `InstructionsLoaded`, `Interrupt`, `MessageDisplay`, `Notification`, `PostCompact`, `PostModelSwitch`, `PreCompact`, `PreModelSwitch`, `PreSkillShellCommand`, `SessionEnd`, `StopFailure`, `SubagentStart`, `WorktreeCreate`, `WorktreeRemove` |
| `command`, `mcp_tool` | `SessionStart` (**no http**) |
| `command` only | `Setup` |

### B.3 Event list by version

- **2.1.132 (29 events)** [CODE-132]:
  - `PreToolUse`, `PostToolUse`, `PostToolUseFailure`, `PostToolBatch`
  - `Notification`, `UserPromptSubmit`, `UserPromptExpansion`
  - `SessionStart`, `SessionEnd`, `Stop`, `StopFailure`
  - `SubagentStart`, `SubagentStop`, `PreCompact`, `PostCompact`
  - `PermissionRequest`, `PermissionDenied`, `Setup`
  - `TeammateIdle`, `TaskCreated`, `TaskCompleted`
  - `Elicitation`, `ElicitationResult`, `ConfigChange`
  - `WorktreeCreate`, `WorktreeRemove`, `InstructionsLoaded`, `CwdChanged`, `FileChanged`
- **2.1.341 / 2.1.345 (35 events)** [DTS]: the 29 above plus `Interrupt` (CLI ≥ 2.1.335 [DOC]), `PreModelSwitch`, `PostModelSwitch`, `DirectoryAdded`, `MessageDisplay` and `PreSkillShellCommand`.
- **Unknown event names.** [UNVERIFIED] How an older CLI treats an unknown event name in `settings.json`: a warning, the key ignored, or the file rejected. **Never write events the oldest local CLI lacks** (E.7).

**Events Baton uses:**

| Event | Why |
|---|---|
| `PermissionRequest` | Answer approvals remotely |
| `Notification` | Escalate a prompt when the user appears away: `permission_prompt` fires after about 6 s without typing |
| `UserPromptSubmit`, `Stop`, `StopFailure`, `Interrupt` (≥ 2.1.335), `PostToolUse`, `PostToolUseFailure`, `SessionEnd` | Turn state, and superseding pending approvals |
| `SessionStart` | Instant discovery, as a command hook |
| `PreToolUse` | Optional: learn `tool_use_id` for correlation |

### B.4 Hook input (stdin, or the HTTP POST body) [DOC + DTS]

**Common fields** (`BaseHookInput`):

```json
{
  "session_id": "<uuid>",
  "transcript_path": "~/.claude/projects/<encoded-cwd>/<uuid>.jsonl",
  "cwd": "<absolute cwd>",
  "permission_mode": "default",
  "hook_event_name": "<Event>",
  "prompt_id": "<id, optional>",
  "agent_id": "<optional, when inside a subagent>",
  "agent_type": "<optional>",
  "effort": { "level": "<optional>" }
}
```

The docs also list `scratchpad_dir` on current versions. `transcript_path` is written asynchronously and may lag the latest messages [DOC].

**Per-event extras**, abridged; types come from `sdk.d.ts`:

| Event | Extra fields |
|---|---|
| `PreToolUse` | `tool_name`, `tool_input`, `tool_use_id`, `mcp_server?{name,source}` |
| `PermissionRequest` | `tool_name`, `tool_input`, `permission_suggestions?: PermissionUpdate[]`, `mcp_server?`. **There is no `tool_use_id`** [DOC]. It runs only when Claude Code is about to show a permission dialog, or would auto-deny a call that cannot prompt |
| `PostToolUse` | `tool_name`, `tool_input`, `tool_response`, `tool_use_id`, `duration_ms?`, `mcp_server?` |
| `PostToolUseFailure` | as `PostToolUse` plus error fields. Fires only when a tool that **started** fails; a dialog rejection does **not** fire it [DOC] |
| `PermissionDenied` | Auto-mode classifier denials only. Not dialog rejections, PreToolUse blocks or deny rules [DOC] |
| `Notification` | `message`, `title?`, `notification_type` (the matcher): `permission_prompt`, `idle_prompt`, `auth_success`, `auth_storage_failure`, `elicitation_dialog`, `elicitation_url_dialog`, `elicitation_complete`, `elicitation_response`, `agent_needs_input`, `agent_completed`, `quota_auto_resume_*`, `plugin_notification` |
| `UserPromptSubmit` | `prompt` (**user text, sensitive**), `source?: 'user'\|'sdk'\|'system'\|'loop_wakeup'\|'schedule_wakeup'\|'poll_event'`, `session_title?` |
| `Stop` | `stop_hook_active`, `last_assistant_message?` (**sensitive**), `background_tasks?`, `session_crons?`. It does not run after a user interrupt; use `Interrupt`. API errors fire `StopFailure` instead [DOC] |
| `StopFailure` | `error`, `error_details?`, `last_assistant_message?` |
| `SessionStart` | `source: 'startup'\|'resume'\|'clear'\|'compact'\|'fork'`, `model?`, `agent_type?`, `session_title?`, … |
| `SessionEnd` | `reason: 'clear'\|'resume'\|'logout'\|'prompt_input_exit'\|'other'` |

**Exact `PermissionRequest` example** (shape from [DOC], values are placeholders):

```json
{
  "session_id": "<uuid>",
  "transcript_path": "~/.claude/projects/<encoded-cwd>/<uuid>.jsonl",
  "cwd": "<cwd>",
  "permission_mode": "default",
  "hook_event_name": "PermissionRequest",
  "tool_name": "Bash",
  "tool_input": { "command": "<command>", "description": "<description>" },
  "permission_suggestions": [
    { "type": "addRules", "rules": [{ "toolName": "Bash", "ruleContent": "<command>" }], "behavior": "allow", "destination": "localSettings" }
  ]
}
```

`permission_suggestions` is **not** the exact list of buttons in the dialog. Some dialogs, such as file edits, ignore it [DOC]. On the phone, offer "Allow once", "Deny" (with an optional message) and, when suggestions exist, "Always allow (<rule>)".

### B.5 Output contract [DOC]

**Exit codes for command hooks:**

- `0`: success. Stdout is parsed as JSON **only** if it is exactly one JSON object surrounded by nothing but whitespace.
- `2`: blocking error. Stderr is the reason, and the effect depends on the event.
- Any other code: non-blocking error. A notice is shown and the action proceeds, unless `onFailure:"block"` is set.

**`PermissionRequest` ignores exit code 2.** To allow or deny you must print the decision JSON.

**HTTP responses:**

- 2xx with an empty body means success with no output, so **no decision**.
- 2xx with a JSON object is parsed like command stdout.
- 2xx with any other body, a non-2xx status or a connection failure is a non-blocking error.
- A timeout cancels the hook.

**Universal JSON fields** (`SyncHookJSONOutput`):

```ts
{ continue?: boolean; stopReason?: string; suppressOutput?: boolean; systemMessage?: string; terminalSequence?: string;
  decision?: 'approve' | 'block'; reason?: string; hookSpecificOutput?: { hookEventName: '<Event>'; ... } }
```

**`async` command hooks** run in the background, so their output cannot make decisions [DOC].

### B.6 Decisions: `PreToolUse` and `PermissionRequest` [DOC + DTS]

**PreToolUse** runs on **every** tool call, whether or not a permission check is needed:

```json
{ "hookSpecificOutput": {
    "hookEventName": "PreToolUse",
    "permissionDecision": "allow | deny | ask | defer",
    "permissionDecisionReason": "<text>",
    "updatedInput": { "...": "replaces the whole input" },
    "additionalContext": "<text for Claude>" } }
```

- **Precedence** across hooks: deny, then defer, then ask, then allow [DOC].
- `updatedInput` must include unchanged fields.
- `defer` drops `updatedInput`.
- Prefer **PermissionRequest** for approvals. PreToolUse "allow" also skips rule checks and would turn Baton into a policy engine.

**PermissionRequest** decision:

```json
{ "hookSpecificOutput": { "hookEventName": "PermissionRequest",
    "decision": { "behavior": "allow",
                  "updatedInput": { "...": "optional; REQUIRED for AskUserQuestion and ExitPlanMode" },
                  "updatedPermissions": [ { "type": "addRules", "rules": [{"toolName":"Bash","ruleContent":"npm test"}], "behavior": "allow", "destination": "localSettings" } ] } } }
```

```json
{ "hookSpecificOutput": { "hookEventName": "PermissionRequest",
    "decision": { "behavior": "deny", "message": "<why>", "interrupt": false } } }
```

- A hook cannot approve something a deny rule refuses [DOC].
- `updatedInput` is re-checked against deny and ask rules [DOC]. **Omit `updatedInput` for ordinary tools**; send it only for `AskUserQuestion` (with `answers`) and `ExitPlanMode`.
- `setMode` accepts `default`, `auto`, `acceptEdits`, `dontAsk`, `bypassPermissions`, `plan`, and `manual` as an alias for `default` [DOC].

### B.7 Timeouts and failure handling [DOC]

| Kind | Default timeout |
|---|---|
| `command`, `http`, `mcp_tool` | 600 s |
| `prompt` | 30 s |
| `agent` | 60 s |
| `UserPromptSubmit`, `Interrupt`, `PreModelSwitch`, `PostModelSwitch` | 30 s |
| `MessageDisplay` | 10 s |
| `SessionEnd` | Shared budget of 1.5 s by default, extendable up to 60 s |

- **On timeout** the hook is cancelled and its output discarded. On most events that means **no decision**. A timed-out settings `PreToolUse` hook does **not** block unless `onFailure:"block"` is set (CLI ≥ 2.1.295).
- **Long waits in `PermissionRequest` are safe in interactive and host modes.** The dialog or host prompt is already live in parallel (B.9). Only in `-p` mode without a host does a pending hook hold the run, which is the desired "approve from phone" behaviour.
- [UNVERIFIED] Whether there is a maximum `timeout`. Baton uses 3600 s.

### B.8 Matchers [DOC]

- `"*"`, `""` or an omitted matcher match everything.
- A string of only letters, digits, `_`, `-`, space, `,` and `|` is an exact name or a list (`"Edit|Write"`).
- Anything else is an **unanchored JavaScript regex** (`"mcp__.*"`).
- Tool events match on the tool name.
- `Notification` matches `notification_type`, `SessionStart` matches `source`, `SessionEnd` matches `reason`, and `StopFailure` matches `error`.
- The `if` field holds one permission-rule pattern, evaluated only on tool events.

### B.9 Does the UI wait while a hook blocks? Race semantics

**Interactive terminal UI** [CODE-132: the permission handler first pushes the dialog to the queue, then starts the hooks asynchronously; whichever resolver claims first wins]:

1. A tool needs permission. **The dialog is shown immediately** and is interactive.
2. In parallel:
   - The request goes to the Remote Control bridge, if one is connected.
   - It goes to channel permission callbacks, if any.
   - `PermissionRequest` hooks start.
3. The **first to claim wins**: a local keypress, a Remote Control answer, a channel answer or a hook decision.
   - **Hook decides first:** the dialog is removed and the bridge request is cancelled.
   - **User or Remote Control answers first:** the hook's later result is **ignored**. The hook is **not aborted** and keeps running until it exits or times out.
   - **Hook returns no decision** (empty output): nothing happens and the dialog stays. This is the **fall-through**.
4. **Exception:** an internal flag (`awaitAutomatedChecksBeforeDialog`) makes hooks run *before* the dialog in some subagent or background contexts. [UNVERIFIED] Exactly when.

**SDK / host mode**, which covers Claude Desktop, the VS Code extension and Baton's own SDK sessions:

- [CODE-132] `Promise.race(PermissionRequest hooks, can_use_tool control request)`.
  - Hook decides first: the SDK request is cancelled with `control_cancel_request`, which fires `canUseTool`'s `signal`.
  - Hook gives no decision: the host's answer is awaited.
  - Host answers first: the hook is ignored.
- [DOC] For 2.1.34x, the docs say the hooks run alongside the host and whichever decides first applies.
- **Baton consequence:** the global hook also races inside **Baton's managed SDK sessions**. Return "no decision" immediately for those session IDs, or both paths will prompt the phone.

**Non-interactive `-p` without a host:** PermissionRequest hooks run where the call would otherwise be auto-denied. A decision applies; no decision means a deny [DOC].

**Version caveat:** the race was verified in 2.1.132 code. For 2.1.34x it is consistent with [DOC] but not code-verified, because that binary's JS is compiled to bytecode.

### B.10 `Notification` timing as a presence heuristic [DOC]

- **Terminal sessions:**
  - `permission_prompt` fires about 6 s after the prompt appears **only if the user has not typed**. Each keystroke defers it.
  - `idle_prompt` fires about 60 s after Claude finished if the user has not typed since and no background agent runs.
- **Sessions hosted through `canUseTool`** (Desktop, VS Code; CLI ≥ 2.1.233): `permission_prompt` fires about 6 s after the request regardless of typing. It does not fire if the request was already answered, including by a PermissionRequest hook. `CLAUDE_CODE_DISABLE_PERMISSION_PROMPT_NOTIFY_HOOKS=1` disables it there.
- The hook runs even with desktop notifications turned off [DOC].
- **Baton uses this as the "smart escalate" trigger** (E.4): hold silently while the user is present, and push to the phone once `permission_prompt` arrives for that session.

### B.11 Environment variables visible to hooks [DOC]

| Variable | Value | Availability |
|---|---|---|
| `CLAUDE_PROJECT_DIR` | project root | |
| `CLAUDE_CODE_REMOTE` | `"true"` | cloud environments only |
| `CLAUDE_CODE_BRIDGE_SESSION_ID` | `session_...` id | while Remote Control is connected; CLI ≥ 2.1.199 |
| `CLAUDE_CODE_MESSAGING_SOCKET`, `CLAUDE_CODE_MESSAGING_TOKEN` | the session's inbox socket and auth token | when messaging is on (C.7) |
| `CLAUDE_PLUGIN_ROOT` | plugin directory | plugin hooks only |

---

## C. Local session discovery (strictly read-only)

**Ground rules for Baton:**

- Read-only.
- Never open `*.key` files, `.credentials.json` or anything under `ide/`, `statsig/` or `telemetry/`.
- Never forward conversation text unless the user opted in to mirroring, and then only to the paired phone over Baton's encrypted channel.
- Honor `CLAUDE_CONFIG_DIR` if it is set; it replaces `~/.claude`.

### C.1 `~/.claude` layout [LOCAL + DOC claude-directory]

- **Top-level files:**
  - `settings.json` (user settings; Baton changes it only through the consented installer, E.4)
  - `history.jsonl`, `stats-cache.json`, `.last-cleanup`, `.oauth_refresh.lock.owner`
- **Top-level directories:**
  - `projects/` (transcripts), `sessions/` (live-session registry), `session-env/`, `shell-snapshots/`
  - `file-history/`, `todos/`, `tasks/`, `plans/`, `paste-cache/`, `plugins/`
  - `ide/`, `cache/`, `debug/`, `downloads/`, `backups/`, `state/`, `spares/`, `statsig/`, `telemetry/`
- **Newer CLIs** with background sessions or agent view also use `daemon/roster.json`, `jobs/<id>/state.json` and `daemon.log`. The docs call these unstable; they were absent on the research machine.
- **Retention:** transcripts older than `cleanupPeriodDays` (default 30) are deleted [DOC].

### C.2 The live-session registry `~/.claude/sessions/<pid>.json`

- **Lifecycle** [DOC]: one small file per **running** session. It is removed on exit, and leftovers from crashes are cleared on the next launch.
- **Shape** observed on 2.1.345 (desktop-hosted session), structure only [LOCAL]:

```json
{
  "pid": 12345,
  "sessionId": "<uuid>",
  "cwd": "<absolute cwd>",
  "startedAt": 1796979600000,
  "procStart": "Fri Dec 11 09:00:00 2026",
  "version": "2.1.345",
  "peerProtocol": 1,
  "peerFeatures": ["notify_idle", "reply_across_default_dirs", "artifact_yield"],
  "kind": "interactive",
  "entrypoint": "claude-desktop",
  "hostSessionId": "local_<uuid>",
  "pidDomain": "darwin",
  "asksForConvertedSkills": null,
  "messagingSocketPath": "/tmp/cc-socks/<pid>.sock",
  "name": "<session name>",
  "nameSource": "user",
  "nameSince": 1796979600000,
  "status": "busy",
  "updatedAt": 1796979600000,
  "statusUpdatedAt": 1796979600000,
  "bridgeSessionId": "session_<id>"
}
```

- **Fields the 2.1.132 reader parses** [CODE-132]:
  - `messagingSocketPath`, `cwd`, `startedAt`, `procStart`, `name`
  - `kind` ∈ `interactive|bg|daemon|daemon-worker`
  - `sessionId`, `jobId`, `bridgeSessionId`, `logPath`
  - `status` ∈ `busy|idle|waiting`, `waitingFor`, `updatedAt`
  - `entrypoint`, `agent`, `state`, `detail`, `tempo` ∈ `active|idle|blocked`, `needs`, `peerProtocol`, `tmux`
  - Only files whose names match `/^\d+\.json$/` are read.
- **`waitingFor` values** [DOC agent-view]: `'permission prompt' | 'input needed' | 'sandbox request' | 'worker request' | 'dialog open'`.
- **Sibling key files.** `sessions/<pid>.<64-hex>.key` exist with mode 0600 and about 108 bytes. They are presumably peer-auth material. **Never read them.**
- **`entrypoint` values:**
  - `claude-desktop` [LOCAL]
  - `sdk-ts`, `sdk-py`, `sdk-cli` [DTS]
  - terminal sessions probably `cli` [UNVERIFIED]

**Liveness algorithm.** It is the same as Claude Code's own `listAllLiveSessions` [CODE-132], with the `procStart` format verified on 2.1.345 [LOCAL]:

```
alive(pid, reg) = processExists(pid)
                  && (reg.procStart === undefined
                      || psStart(pid) === undefined            // ps failed: be lenient, as Claude Code is
                      || psStart(pid) === reg.procStart)       // guards against PID reuse
psStart(pid)    = trim( `LC_ALL=C TZ=UTC ps -o lstart= -p <pid>` )
```

- `ps` must run with `TZ=UTC`. Without it the string is off by the local UTC offset [LOCAL].
- Claude Code itself unlinks stale files when the pid is dead, except on WSL. **Baton must not**; it only skips them.
- Claude Code also probes the socket for peers, with a connect timeout of 250 ms [CODE-132]. Baton does not need that.

### C.3 Transcripts `~/.claude/projects/<encoded-cwd>/<sessionId>.jsonl`

**Directory name** [DOC]:

- The absolute cwd with **every non-alphanumeric character replaced by `-`**. For example, `/Users/alice/src/my_app` becomes `-Users-alice-src-my-app`. Names always start with `-`; pass `--` to CLI tools.
- Names longer than 200 characters are truncated to 200 and a hash is appended. [UNVERIFIED] The hash algorithm, so fall back to a search.
- `CLAUDE_CONFIG_DIR` plus `CLAUDE_CODE_PROJECT_DIR_NAME` can override the location.
- **Best source of the path:** the `transcript_path` field in any hook event, otherwise this rule, otherwise a search for `projects/*/<sessionId>.jsonl`.

**Stability:** the docs state that the entry format is internal and changes between versions. Parse tolerantly.

**Per-session siblings** [LOCAL]. All live under `<encoded-cwd>/<sessionId>/` unless noted:

- `custom-title.json`: `{customTitle, by, at, onServer}`
- `tool-results/*.txt`: large tool outputs
- `subagents/**/agent-<id>.jsonl` with `agent-<id>.meta.json`. The meta file has `{agentType, isBuiltIn, description, workflowPhase, spawnDepth, requestShape, requestNonInteractive, model, modelNotNamed, pickedEffortModel, inWorkflowRun}`.
- `journal.jsonl`, `workflows/`
- **Legacy file** in the project directory itself, `<encoded-cwd>/sessions-index.json`: `{version:1, originalPath, entries:[{sessionId, fullPath, fileMtime, firstPrompt, messageCount, created, modified, gitBranch, projectPath, isSidechain}]}`. It was last written months ago on this machine, so **do not rely on it**. `firstPrompt` is sensitive.

**Line types** observed in a 2.1.345 desktop transcript [LOCAL]:

- `user`, `assistant`, `system` (subtype `informational` seen), `attachment`
- `custom-title`, `agent-name`, `last-prompt`, `bridge-session`, `relocated`
- `queue-operation` (operation `enqueue`/`dequeue`)
- `file-history-snapshot`, `file-history-delta`, `tools-used`
- `api-request`, `api-request-route`, `api-request-blob`, `api-request-shape`
- `data-flow-records`, `atis-latch`

Older CLIs also write `summary` lines [UNVERIFIED for 2.1.132]. **Ignore unknown types.**

**Common fields on `user` and `assistant` lines:**

- `uuid`, `parentUuid`, `sessionId`, `timestamp` (ISO)
- `cwd`, `gitBranch`, `version`, `entrypoint`, `userType` (`"external"`), `isSidechain`
- `message`, `dataFlowOn`

**`assistant` line fields:**

- **Extras:** `requestId`, `requestedModel`, `effort`, `apiBlockIndex`, `thinkingDisplay`, `thinkingDurationMs`, `wireToolInputs`, `madeBy`, `slug`.
- **`message`** is an Anthropic message: `id`, `type`, `role`, `model`, `content[]` (block types seen: `text`, `thinking`, `tool_use`), `stop_reason`, `stop_sequence`, `usage`, `container`, `context_management`, `diagnostics`, `input_transformations`, `stop_details`.
- **One message, several lines.** Several `assistant` lines can share one `message.id`, one per content block, as `apiBlockIndex` suggests. Merge them by `message.id`. [UNVERIFIED] exact semantics.

**`user` line fields:**

- **Extras:** `promptId`, `toolUseResult`, `sourceToolAssistantUUID`, `toolResultScreened`, `sandboxed`, `isMeta`, `origin`, `permissionMode`, `promptSource`, `clientPlatform`, `turnOrigin`.
- **`permissionDecision`:** `{decision: "accept", reasonType, source, ruleSource?}`. This is useful to learn how an approval was resolved.
- **`message.content`** is a string, text blocks or `tool_result` blocks (`tool_use_id`, `content`, `is_error?`).

**Small line shapes** (placeholders):

| Type | Fields |
|---|---|
| `custom-title` | `{customTitle, sessionId}` |
| `agent-name` | `{agentName}` |
| `last-prompt` | `{lastPrompt, leafUuid}` (**sensitive**) |
| `relocated` | `{relocatedCwd}` |
| `bridge-session` | `{bridgeSessionId, lastSequenceNum, ownerAccountUuid, ownerOrganizationUuid}` (**treat the account IDs as sensitive**) |
| `queue-operation` | `{operation, ...}` |
| `attachment` | carries typed attachments, for example `hook_success`, `hook_system_message`, `remote_session_change`, `auto_mode`, `date` |

**Size:** transcripts reach MBs; one observed session is about 1.7 MB and 549 lines. `api-request*` lines can be large and carry full payloads. Skip them without retaining them.

### C.4 `~/.claude/history.jsonl` [LOCAL]

- **Shape:** one line per submitted prompt, `{display: string, pastedContents: {"<n>": {id: number, type: "text", content?: string, contentHash?: string}}, timestamp: <ms>, project: "<absolute cwd>", sessionId: "<uuid>"}`.
- **Sensitive.** `display` and `pastedContents` contain the user's prompts.
- **Allowed use:** if Baton needs "recent projects" or a "last activity per session" list, read **only** `project`, `sessionId` and `timestamp`.

### C.5 Live detection and state derivation (recommended algorithm)

1. **Discover.**
   - Watch `~/.claude/sessions/` with `fs.watch` and poll it every 2 s anyway, since watch events are not reliable on every filesystem.
   - Parse each `<digits>.json`. If parsing fails because of a partial write, retry on the next tick.
   - Apply the liveness check from C.2.
2. **Identify:** `(machineId, sessionId)` is the key, `pid` is the process, and `kind` plus `entrypoint` give the source: terminal, desktop, SDK or background.
3. **State.**
   - Prefer the registry's `status`, `waitingFor` and `statusUpdatedAt`, written by newer CLIs.
   - Otherwise derive it from hook events: `UserPromptSubmit` means busy, `PermissionRequest` means waiting for permission, `Stop`/`Interrupt`/`StopFailure` mean idle.
   - Last resort: the transcript tail. A last `assistant` line with `stop_reason: end_turn` and no later `user` line means idle.
4. **Title:** `name` in the registry, else the latest `custom-title` line, else `agent-name`, else the basename of the cwd.
5. **Transcript:** as in C.3. Tail by byte offset, keep the partial last line, survive truncation (offset beyond size means re-read), and handle a `relocated` cwd.
6. **Ended:** the registry file disappears or the pid is dead, or `SessionEnd` fires.

### C.6 Other official readers

- **`claude agents --json`** (newer CLIs with agent view; absent in 2.1.132) is documented as the supported way to read session state from outside Claude Code [DOC agent-view].
  - Fields: `cwd`, `kind` (`'interactive'|'background'`), `startedAt`, `id`, `state` (`working|blocked|done|failed|stopped`), `pid`, `status` (`busy|waiting|idle`), `waitingFor`, `sessionId`, `name`.
  - Related commands: `claude attach|logs|stop|respawn|rm <id>` and `claude daemon status`.
  - **Not executed during this research.** [UNVERIFIED] Whether it starts a supervisor daemon as a side effect.
  - Recommended: use it when the CLI version supports it, compare it with the registry, and fall back to the registry.
- **SDK `listSessions()` and `getSessionMessages()`** (A.11) are read-only parsers of the same transcript files. They are good for a "history" screen, without writing a custom parser for old sessions.

### C.7 The cross-session inbox socket (send text to a live session)

- **What it is.** Since CLI 2.1.224, each session with messaging enabled binds a per-session Unix socket [DOC], at `messagingSocketPath` in the registry: `/tmp/cc-socks/<pid>.sock`, or `/tmp/cc-socks-<uid>/...`.
  - Access is restricted to the OS user.
  - An optional first line, `{"type":"auth","token":"<CLAUDE_CODE_MESSAGING_TOKEN>"}`, is required only on native Windows.
  - The connection must send a complete line within 30 s.
- **Wire format** [CODE-132; internal, so UNVERIFIED for 2.1.34x]: connect, write one NDJSON line, end.

```js
{"type":"user",
 "message":{"role":"user","content":"<cross-session-message from-name=\"Baton\">\n<text>\n</cross-session-message>"},
 "priority":"next"}
// control messages: {"type":"control","action":"rename","name":"<new name>"}   (only "rename" observed; other actions UNVERIFIED)
```

- `from-name` is sanitized: the characters `"`, newline, carriage return, `<` and `>` are stripped.
- **Semantics** [DOC]:
  - It arrives as a message **from another session, not from the user**. It cannot approve anything, and slash commands do not run.
  - It is delivered between tool calls, or starts a turn when the session is idle.
  - The inbound policy `crossSessionInbound` is `accept|hold|refuse`. When unset, delivery depends on the sessions' permission-mode classes: a sender asserting no class is **held** for sessions that bypass permissions.
  - The desktop app cannot show the hold dialog, so held messages expire after `dialogExpiry`.
- **Use in Baton:** an opt-in "nudge" (for example "continue" or "also run the tests") to an observed session. It is not a substitute for a real user prompt (E.3).

---

## D. Official Remote Control and mobile features (awareness)

- **What it is.** It continues a **local** Claude Code session from claude.ai/code or the Claude mobile app [DOC remote-control].
  - Transport is **outbound HTTPS only**.
  - While connected, the session's transcript is stored on Anthropic's servers.
- **Requirements.** A Pro, Max, Ultra, Team or Enterprise subscription; **API keys are not supported**. Admins can disable it.
- **Entry points:**
  - `claude remote-control`: server mode, with `--spawn same-dir|worktree|session` and `--capacity <n>` (default 32)
  - `claude --remote-control` for an interactive session
  - `/remote-control` inside a session
  - Claude Desktop and VS Code toggles
- **Settings:**
  - `remoteControlAtStartup`
  - `disableRemoteControl`
  - `dialogExpiry`: `"60s"|"5m"|"10m"|"never"`, default `"5m"`, for *other* forwarded dialogs
- **Mobile push.** The Claude app can push "actions required".
  - Pushes are skipped while you type in the connected terminal.
  - `CLAUDE_CLIENT_PRESENCE_FILE` (CLI ≥ 2.1.181) is a marker file that, while it exists, suppresses pushes for permission prompts and questions. Outside server mode, a screen-lock listener is meant to create and delete it. This is the official **presence/away** concept, and Baton's away-mode can mirror it (E.4).
- **Forwarded prompts.** Permission prompts and `AskUserQuestion` stay open until answered [DOC].
- **Coexistence with Baton:**
  - Remote Control is one more participant in the same first-claim race as the local dialog and Baton's hook [CODE-132]. Whoever answers first wins, and the others are cancelled or ignored.
  - Expose `bridgeSessionId` (`session_...`) from the registry as an "Open in Claude app" deep link. [UNVERIFIED] The exact URL form, believed to be `https://claude.ai/code/<bridgeSessionId>`.
- **SDK `./bridge` export.** It contains `createCodeSession`, `attachBridgeSession` and so on. It is `@alpha` internal plumbing for Remote Control; **do not build on it**.
- **Background sessions and agent view.** See C.6. On CLIs that have them, Baton can list background jobs and offer stop and respawn actions through the documented `claude` subcommands. These are mutating commands and need user intent.
- **Baton's differentiation:**
  - multi-machine, multi-tool (Codex and Claude) dashboards
  - API-key users, which Remote Control does not support
  - LAN or self-hosted transport
  - custom away-mode policy and haptics
  - managed sessions started from the phone

---

## E. Recommendations for Baton

### E.1 Architecture

```
Pixel app ⇄ (WebSocket, E2E-encrypted, paired) ⇄ baton-bridge (Node, per computer)
    ├─ ManagedSessionManager  — Agent SDK query() per phone-started session (E.2)
    ├─ ObservedSessionWatcher — registry + transcript tail, read-only (E.3)
    ├─ HookServer             — HTTP over Unix socket ~/.baton/run/hook.sock (E.4)
    │     ⇐ baton-hook (sh+curl) ⇐ Claude Code settings hooks (user-consented install)
    └─ PresenceService        — away / present / auto (screen lock, idle, manual toggle)
```

### E.2 Managed sessions: options that behave like the user's CLI

```ts
import { query, resolveSettings, type Options, type Query, type SDKMessage,
         type CanUseTool, type PermissionResult, type PermissionMode } from '@anthropic-ai/claude-agent-sdk';
import { randomUUID } from 'node:crypto';

export const managedSessionIds = new Set<string>();   // consulted by the hook server (E.4)

export async function startManagedSession(p: {
  cwd: string; model?: string; mode?: PermissionMode; resumeId?: string; fork?: boolean; firstPrompt?: string;
}) {
  const sessionId = p.resumeId && !p.fork ? p.resumeId : randomUUID();
  managedSessionIds.add(sessionId);

  // CLI parity for the starting mode: permissions.defaultMode from user/project/local settings, else 'default'
  let mode: PermissionMode = p.mode ?? 'default';
  if (!p.mode) {
    try {
      const s = await resolveSettings({ cwd: p.cwd, settingSources: ['user', 'project', 'local'] }); // @alpha, read-only
      const dm = s.effective.permissions?.defaultMode as PermissionMode | undefined;
      if (dm) mode = dm;
    } catch { /* keep 'default' */ }
  }

  const input = new InputQueue();                    // A.3
  const abortController = new AbortController();
  const options: Options = {
    cwd: p.cwd,
    ...(p.resumeId
      ? { resume: p.resumeId, ...(p.fork ? { forkSession: true, sessionId } : {}) }
      : { sessionId }),
    settingSources: ['user', 'project', 'local'],          // explicit; same as the documented default
    systemPrompt: { type: 'preset', preset: 'claude_code' }, // CLI system prompt (SDK default is minimal)
    permissionMode: mode,                                     // never rely on the omitted default
    ...(mode === 'bypassPermissions' ? { allowDangerouslySkipPermissions: true } : {}),
    canUseTool: makeCanUseTool(sessionId),                    // phone approvals (A.8)
    includePartialMessages: true,                             // live tokens on the phone
    thinking: { type: 'adaptive', display: 'summarized' },    // optional: show reasoning summaries
    ...(p.model ? { model: p.model } : {}),                   // else settings/account default, like the CLI
    toolConfig: { askUserQuestion: { previewFormat: 'markdown' } },
    env: {
      ...process.env,                                         // env REPLACES the child env, so spread it
      PATH: loginShellPath(),                                 // launchd PATH is minimal (A.2)
      CLAUDE_AGENT_SDK_CLIENT_APP: 'baton-bridge/0.1.0',
      BATON_MANAGED_SESSION: sessionId,                       // lets baton-hook short-circuit (E.4)
    },
    stderr: (line) => log.debug({ sessionId, line }),
    abortController,
    // pathToClaudeCodeExecutable: (omit; bundled 2.1.341)
  };

  const q = query({ prompt: input, options });
  if (p.firstPrompt) input.push(p.firstPrompt);
  void pump(q, sessionId);
  return { sessionId, q, input, abortController };
}

async function pump(q: Query, sessionId: string) {
  try {
    for await (const m of q) phone.emit(sessionId, mapMessage(m)); // see mapping table below
  } catch (e) {
    phone.emit(sessionId, { type: 'session.error', message: String(e) }); // last turn errored; offer "resume"
  } finally {
    managedSessionIds.delete(sessionId);
  }
}
```

**`canUseTool` bridge, including questions and plans:**

```ts
function makeCanUseTool(sessionId: string): CanUseTool {
  return async (toolName, input, o) => {
    const kind = toolName === 'AskUserQuestion' ? 'question' : toolName === 'ExitPlanMode' ? 'plan' : 'tool';
    const answer = phone.ask({                         // idempotent by requestId (re-delivery after reinitialize())
      sessionId, kind, requestId: o.requestId, toolUseId: o.toolUseID, agentId: o.agentID,
      toolName, input, title: o.title, displayName: o.displayName, description: o.description,
      decisionReason: o.decisionReason, blockedPath: o.blockedPath,
      suggestions: o.suggestions ?? [], suppressAlwaysAllow: o.suppressAlwaysAllowRule ?? false,
    });
    const aborted = new Promise<'aborted'>((r) => o.signal.addEventListener('abort', () => r('aborted'), { once: true }));
    const a = await Promise.race([answer, aborted]);
    if (a === 'aborted') {                            // hook answered first, interrupt, or close
      phone.dismiss(sessionId, o.requestId);
      return { behavior: 'deny', message: 'Cancelled' };   // ignored by the CLI at this point
    }
    return toPermissionResult(a, input);
  };
}

function toPermissionResult(a: PhoneAnswer, input: Record<string, unknown>): PermissionResult {
  switch (a.type) {
    case 'allow_once':   return { behavior: 'allow', updatedInput: input, decisionClassification: 'user_temporary' };
    case 'allow_always': return { behavior: 'allow', updatedInput: input, updatedPermissions: [a.suggestion], decisionClassification: 'user_permanent' };
    case 'answers':      return { behavior: 'allow', decisionClassification: 'user_temporary',
                                  updatedInput: { questions: input.questions, answers: a.answers /* {[questionText]: 'Label' | 'A, B' | 'free text'} */ } };
    case 'approve_plan': return { behavior: 'allow', updatedInput: input,
                                  ...(a.thenMode ? { updatedPermissions: [{ type: 'setMode', mode: a.thenMode, destination: 'session' }] } : {}) };
    case 'deny':         return { behavior: 'deny', message: a.message || 'Denied from Baton', interrupt: !!a.stop, decisionClassification: 'user_reject' };
  }
}
```

**Phone controls mapped to SDK calls:**

| Phone action | SDK call |
|---|---|
| Send prompt or image | `input.push(contentBlocks)`. Set `uuid` and match `result.user_message_uuids` |
| Stop the current turn | `q.interrupt()` |
| End the session | `input.close()`, then `abortController.abort()` if it hangs |
| Change mode | `q.setPermissionMode(m)` |
| Change model | `q.setModel(id)` |
| Change thinking | `q.setMaxThinkingTokens(n, 'summarized')` |
| Context gauge | `q.getContextUsage()` |
| Slash-command palette | `q.supportedCommands()`, then send `"/cmd args"` as a prompt. [UNVERIFIED in this pass] that slash commands are sent this way in streaming mode |
| Model list | `q.supportedModels()` |
| Background tasks | `task_*` messages, `q.stopTask(id)` |
| After a WebSocket gap | the phone re-syncs from the daemon's buffer. If the CLI transport itself was interrupted, call `q.reinitialize()` |

**Lifecycle.**

- Keep one CLI child per active managed session.
- Close it after N minutes idle and reopen with `resume: sessionId` on demand. The history reloads; the prompt cache may be cold, which costs more.
- **Never `resume` a session id that the registry shows as live in another process.** Use `forkSession: true` instead, or two writers will interleave in one transcript.
- **Warm start, optional:** `startup()`, or the `@alpha` `prewarm()` plus `spare.claim()`, for an instant "New session".

**Message mapping (SDK to phone):**

| SDK | Phone |
|---|---|
| `system/init` | session header: model, mode, CLI version, tools, commands |
| `stream_event` | `content_block_delta`: `text_delta`, `thinking_delta`, `input_json_delta` → live text, reasoning summary, tool argument preview |
| `assistant` | final message; tool-use cards |
| `user` with `tool_result` | tool result (truncate on the daemon) |
| `session_state_changed` | `running`, `requires_action` (prompt waiting) or `idle` (done) |
| `result` | turn footer: cost, duration, turns, `terminal_reason`, errors |
| `status` | "compacting…" |
| `api_retry` | "retrying 3/10" |
| `rate_limit_event` | usage banner |
| `compact_boundary` | divider |
| `task_*` | background-task list |
| `notification`, `informational` | toast |
| `auth_status` and assistant `error:'authentication_failed'` | re-login hint, to be done on the computer |
| `permission_denied` | info row |

### E.3 Observed sessions (registry, transcript tail, optional nudges)

```ts
import { readdir, readFile } from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { homedir } from 'node:os';
import { join } from 'node:path';
const pexec = promisify(execFile);
const CFG = process.env.CLAUDE_CONFIG_DIR ?? join(homedir(), '.claude');

async function psStart(pid: number): Promise<string | undefined> {
  try {
    const { stdout } = await pexec('ps', ['-o', 'lstart=', '-p', String(pid)],
      { env: { ...process.env, LC_ALL: 'C', TZ: 'UTC' }, timeout: 1000 });
    return stdout.trim() || undefined;
  } catch { return undefined; }
}
function pidAlive(pid: number): boolean {
  try { process.kill(pid, 0); return true; } catch (e: any) { return e?.code === 'EPERM'; }
}

const KEEP = ['sessionId','cwd','startedAt','procStart','version','kind','entrypoint','name','status','waitingFor',
              'statusUpdatedAt','updatedAt','messagingSocketPath','bridgeSessionId','peerProtocol','tmux'] as const;

export async function scanLiveSessions() {
  const dir = join(CFG, 'sessions');
  const live: any[] = [];
  for (const f of await readdir(dir).catch(() => [] as string[])) {
    if (!/^\d+\.json$/.test(f)) continue;                 // never touch <pid>.<hex>.key
    const pid = Number(f.slice(0, -5));
    let reg: any;
    try { reg = JSON.parse(await readFile(join(dir, f), 'utf8')); } catch { continue; } // partial write; next tick
    if (!pidAlive(pid)) continue;                         // stale: skip, never delete
    if (reg.procStart) { const s = await psStart(pid); if (s && s !== reg.procStart) continue; } // PID reuse
    live.push({ pid, ...Object.fromEntries(KEEP.filter((k) => k in reg).map((k) => [k, reg[k]])) });
  }
  return live;
}

export const projectDirName = (cwd: string) => cwd.replace(/[^a-zA-Z0-9]/g, '-'); // >200 chars: hashed suffix → fallback search
```

**Transcript tailer:**

- Track the byte offset per file and read only the appended bytes. Split on `\n` and keep the remainder.
- Wrap `JSON.parse` in try/catch per line, and cap line length (for example 8 MB).
- `switch (o.type)`:
  - `'user'`, `'assistant'`: mirror if the user opted in; otherwise derive status only.
  - `'custom-title'`, `'agent-name'`: title.
  - `'relocated'`: cwd.
  - everything else: ignore.

**What to show by default** (privacy-preserving):

- machine, title, cwd basename, source (terminal, desktop, SDK, background)
- status and `waitingFor`, model (from `assistant.message.model`), last activity time
- names of the current tool and of recent tools, turn count

Mirroring conversation text is **opt-in per machine**.

**Sending input to an observed session, in order of preference:**

1. **Answer what it is waiting for.** Use hooks (E.4): approvals, `AskUserQuestion` answers and plan approvals arrive as real user decisions.
2. **Nudge it through the inbox socket** (C.7) when `messagingSocketPath` exists and the CLI is ≥ 2.1.224. It is clearly labeled as coming from "Baton", and Claude treats it as a peer message, not a user command.
3. **Take it over.** When the session has **ended** (no live registry entry), open it as a managed SDK session with `resume: <sessionId>`. While it is live, offer **fork** (`resume` plus `forkSession: true`), which leaves the original untouched.
4. **Remote Control deep link** when `bridgeSessionId` is present.
5. **tmux**, optional and advanced. The 2.1.132 reader knows a `tmux` registry field. [UNVERIFIED] Its shape. `tmux send-keys` could type a real prompt into the TUI. It is fragile, so keep it behind an explicit toggle.

### E.4 Remote approvals: hooks plus away mode

**Install (consented).**

- Only when the user turns on "Approve from phone" for a machine. **The research task did not modify any settings, and implementation agents must not do so without that consent.**
- The installer:
  1. reads `~/.claude/settings.json`; if parsing fails, it aborts and shows the error;
  2. writes a timestamped backup next to it;
  3. **merges** Baton's entries. It never replaces existing hooks. Entries are identified by their command path `…/.baton/bin/baton-hook`;
  4. writes atomically (temp file plus rename) and keeps 2-space JSON;
  5. offers a one-tap **uninstall** that removes exactly Baton's entries.
- **Alternative to avoid editing `settings.json` by hand:** ship a Claude Code **plugin** whose `hooks/hooks.json` holds the same entries. Enabling it still records `enabledPlugins` in settings. [UNVERIFIED] Packaging details.
- Write only event names supported by the **oldest** CLI on the machine. Detect versions from `claude --version` on `PATH`, the registry's `version` fields and the desktop bundle.

**Hook entries for 2.1.132 and newer:**

```json
{
  "hooks": {
    "PermissionRequest":  [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" PermissionRequest", "timeout": 3600 }] }],
    "Notification":       [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" Notification", "timeout": 10, "async": true }] }],
    "UserPromptSubmit":   [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" UserPromptSubmit", "timeout": 10, "async": true }] }],
    "PostToolUse":        [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" PostToolUse", "timeout": 10, "async": true }] }],
    "PostToolUseFailure": [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" PostToolUseFailure", "timeout": 10, "async": true }] }],
    "Stop":               [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" Stop", "timeout": 10, "async": true }] }],
    "StopFailure":        [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" StopFailure", "timeout": 10, "async": true }] }],
    "SessionStart":       [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" SessionStart", "timeout": 10, "async": true }] }],
    "SessionEnd":         [{ "hooks": [{ "type": "command", "command": "\"$HOME/.baton/bin/baton-hook\" SessionEnd", "timeout": 2 }] }]
  }
}
```

- **Add `Interrupt`** (async) only when every local CLI is ≥ 2.1.335.
- **`PreToolUse`** (async) is optional. Add it only if you need `tool_use_id` correlation, since it spawns a process on **every** tool call.
- **Why `command` plus a Unix socket instead of `type:"http"`:**
  - It fails silently when the daemon is down: the script exits 0 with no output.
  - It needs no environment variable or token in Claude Code's environment. An `http` hook can read secrets only from Claude Code's process environment, which terminal sessions do not have.
  - The Unix socket (0600) is unreachable from browsers, so there is no localhost CSRF.
  - It also works for `SessionStart`, which does not support `http`.
  - A `type:"http"` variant to `http://127.0.0.1:<port>/hooks/<Event>` with a header token is possible where the daemon is guaranteed to run and a secret can be provided.

**`~/.baton/bin/baton-hook`** (POSIX sh plus curl; macOS ships curl with `--unix-socket`):

```sh
#!/bin/sh
# Usage: baton-hook <HookEventName>   — stdin: hook JSON; stdout: decision JSON or nothing; ALWAYS exit 0.
EVENT="$1"
SOCK="${BATON_HOOK_SOCKET:-$HOME/.baton/run/hook.sock}"
case "$EVENT" in
  PermissionRequest) MAX=3590 ;;   # < hook timeout (3600) so we exit cleanly before Claude Code kills us
  SessionEnd)        MAX=1    ;;   # SessionEnd has a ~1.5 s shared budget
  *)                 MAX=5    ;;
esac
if [ ! -S "$SOCK" ]; then cat >/dev/null; exit 0; fi
OUT=$(curl --silent --fail --max-time "$MAX" --unix-socket "$SOCK" \
        -H 'Content-Type: application/json' -H "X-Baton-Managed: ${BATON_MANAGED_SESSION:-}" \
        --data-binary @- "http://localhost/hooks/$EVENT" 2>/dev/null) || exit 0
[ -n "$OUT" ] && printf '%s\n' "$OUT"
exit 0
```

- Never exit with 2. For `PreToolUse`, exit 2 would block the tool.
- `BATON_MANAGED_SESSION` is set only in Baton's SDK sessions through `env`. Hooks inherit Claude Code's environment, so the header lets the daemon short-circuit even before the session-id lookup. [UNVERIFIED] Hook subprocess environment inheritance, which is likely. The session-id lookup is the primary guard.

**Daemon hook-server contract.** It is HTTP over the Unix socket.

- **`POST /hooks/PermissionRequest`.** The body is the hook input (B.4). Reply with `200` and an empty body for **no decision**, or `200` with `application/json` and the decision object (B.6).
- **`POST /hooks/<other>`.** Reply with `204` or `200` and an empty body, immediately. These are observer events.

```ts
app.post('/hooks/PermissionRequest', async (req, res) => {
  const ev = req.body as PermissionRequestHookInput;
  if (managedSessionIds.has(ev.session_id) || req.get('X-Baton-Managed')) return res.status(200).end(); // SDK path owns it
  const pr = approvals.open({                       // also correlates with the latest PreToolUse (same session, tool, deep-equal input)
    machineId, sessionId: ev.session_id, cwd: ev.cwd, transcriptPath: ev.transcript_path,
    toolName: ev.tool_name, toolInput: ev.tool_input, suggestions: ev.permission_suggestions ?? [],
    agentId: ev.agent_id, mode: ev.permission_mode, receivedAt: Date.now(),
  });
  res.on('close', () => { if (!res.writableFinished) approvals.closeElsewhere(pr.id); }); // hook killed / session gone
  const out = await approvals.settle(pr, { deadlineMs: 3_580_000 });  // answered | superseded | expired | present
  if (out.kind !== 'answered') return res.status(200).end();         // fall through: local dialog/host decides
  return res.status(200).json({ hookSpecificOutput: { hookEventName: 'PermissionRequest', decision: out.decision } });
});
```

**Away-mode policy:**

| Presence | On `PermissionRequest` | Escalation |
|---|---|---|
| **Present** (default) | Hold silently and do not push. Reply "no decision" on supersede. A "Never hold when present" setting replies immediately | When `Notification{notification_type:'permission_prompt'}` arrives for the same session (the user has not typed for about 6 s, B.10), or presence flips to away, push to the phone. The held request can still be answered from the phone |
| **Away** | Push immediately: high-priority push plus the in-app prompt with a haptic pattern | Hold until answered, superseded, or the deadline (about 59 min), then "no decision" |
| **Auto** | Away when the screen is locked, the HID idle time exceeds N minutes, or the user toggled "Away" on the phone. Otherwise present | Optionally mirror the state to a `CLAUDE_CLIENT_PRESENCE_FILE` marker so official Remote Control pushes do not duplicate Baton's |

**Exception: sessions that cannot show a dialog.** A `claude -p` run with no host UI has no dialog. There the hook fires only because the call would otherwise be auto-denied, and holding it silently would stall the run.

- **How to detect them:** registry `entrypoint` of `sdk-cli`, `sdk-ts` or `sdk-py` that is not a Baton-managed id, or no registry entry at all. [UNVERIFIED] Whether `-p` runs register in `sessions/`.
- **Policy:** treat these as **away**: push immediately, or reply "no decision" at once if the user disabled phone approvals for headless runs.

Presence detection itself (screen lock and idle on macOS, Linux and Windows) belongs to the daemon research topic.

**Phone answers to decision JSON:**

| Phone answer | Decision |
|---|---|
| Allow once | `{"behavior":"allow"}`. No `updatedInput` for ordinary tools |
| Always allow | `{"behavior":"allow","updatedPermissions":[<chosen permission_suggestion>]}`. Show the exact rule and destination; `localSettings` is the usual suggestion |
| Deny | `{"behavior":"deny","message":"<optional user text>"}` |
| Deny and stop | add `"interrupt": true` |
| Questions | `{"behavior":"allow","updatedInput":{"questions":<tool_input.questions>,"answers":{"<question text>":"<label>"}}}` |
| Approve plan | `{"behavior":"allow","updatedInput":<tool_input>}`, optionally with `"updatedPermissions":[{"type":"setMode","mode":"acceptEdits","destination":"session"}]` |
| Reject plan | `{"behavior":"deny","message":"<feedback>"}` |

**Supersede rules.** A held request is resolved elsewhere: dismiss the phone card and reply with an empty body.

- **Same session and tool, input deep-equal:** `PostToolUse` or `PostToolUseFailure`.
- **Same session:** `UserPromptSubmit`, `Stop`, `StopFailure`, `Interrupt`, `SessionEnd`. These clear **all** held requests of the session.
- **Registry:** `status` leaves `waiting`, or `waitingFor` no longer says "permission prompt".
- **Transcript tail:** a `tool_result` for the matching `tool_use` appears; the `user` line's `permissionDecision` tells how it was decided.
- **Connection:** the hook connection closes (`res` close).
- **Local denials** fire no hook event of their own: `PostToolUseFailure` and `PermissionDenied` do not cover dialog rejections [DOC]. Rely on the later events, the registry or the transcript.
- **Parallel requests.** Subagents can create several pending requests per session. Correlate by tool name plus input; session-level events clear all of them.

**Security of remote approval:**

- The phone can make the computer run commands. Require:
  - pairing with a per-device key and end-to-end encryption
  - per-request nonces with expiry
  - an Android BiometricPrompt for "Always allow", for `bypassPermissions` mode changes, and optionally for any Bash allow
- Show the full command or diff before any approval.
- Log approval decisions locally, as metadata only.

### E.5 Haptic-worthy events (input for the Android and haptics work)

| Event | Source | Suggested feel |
|---|---|---|
| Approval needed | `canUseTool` request; held `PermissionRequest` escalated | strongest "attention" pattern; repeat once if unanswered after 2 min |
| Question from Claude | `AskUserQuestion` | "attention, softer" |
| Plan ready | `ExitPlanMode` | "attention plus confirm" |
| Turn finished | `session_state_changed: idle` or the `Stop` hook | short "success" tick |
| Error | `result.is_error`, `StopFailure`, assistant `error`, exhausted `api_retry` | double "failure" buzz |
| Usage warning | `rate_limit_event` with status `allowed_warning` or `rejected` | "warning" pattern |
| Approval resolved elsewhere | supersede | silent card dismissal, no haptic |

### E.6 Risks and edge cases

1. **Version skew.**
   - Terminal 2.1.132 and desktop/SDK 2.1.34x coexist.
   - Hook events, registry fields and flags differ. Gate per version (E.7), and never pass 2.1.132 as `pathToClaudeCodeExecutable`.
   - Offer an "update your CLI" hint, but do not auto-update.
2. **Internal formats.** Registry and transcript schemas are internal and change. Parse tolerantly, feature-detect fields, prefer the documented `claude agents --json` where available, and keep parsers isolated.
3. **The `permissionMode` default** is contradictory between the docs and `.d.ts` (A.4). Always pass a mode.
4. **Minimal default system prompt.** Forgetting `systemPrompt: {type:'preset', preset:'claude_code'}` yields an agent without Claude Code's instructions or safety guidance.
5. **Double prompting.** The global hook races with the SDK's `canUseTool` in Baton's own sessions, and with Desktop/VS Code dialogs. Short-circuit managed sessions. For host sessions, a hook decision wins and dismisses the host dialog, which is intended when away.
6. **Exit code 2 is ignored on `PermissionRequest`.** Only the JSON decision counts.
7. **Exit code 2 blocks on `PreToolUse`.** The relay must never exit 2.
8. **Hook timeouts or a missing daemon** mean "no decision" and the dialog remains. That is safe; never default to allow.
9. **`allowedHttpHookUrls`, `disableAllHooks`, `allowManagedHooksOnly`, `strictPluginOnlyCustomization`** (managed policy) can silently disable Baton's hooks. Detect them via `resolveSettings().provenance` and tell the user.
10. **Workspace trust.** Interactive sessions in untrusted folders run no settings hooks, so approvals there are only possible locally.
11. **Untrusted repositories in SDK mode.** SDK and `-p` sessions treat folders as trusted, so a repository's `.claude/settings.json` hooks **run** in Baton-managed sessions. Warn when starting a managed session in a folder never opened interactively, and consider `--settings '{"disableAllHooks": true}'` for such runs.
12. **Remote Control coexistence.** The bridge, the local dialog and Baton's hook all race, and the first answer wins. Make UI copy clear: "Answered on another device".
13. **`PermissionRequest` lacks `tool_use_id`.** Correlation is heuristic. Multiple identical parallel calls are possible; resolve in FIFO order.
14. **Several hooks returning `updatedInput`** for the same call conflict. Baton should not rewrite inputs.
15. **SessionEnd budget** is 1.5 s. Do not do work there; rely on the registry.
16. **Privacy:**
    - `UserPromptSubmit.prompt`, `Stop.last_assistant_message`, `PostToolUse.tool_response`, transcripts, `history.jsonl`, `firstPrompt`, `summary` and `last-prompt` are sensitive.
    - The relay forwards the whole stdin to the local daemon, so the daemon must drop fields it does not need before anything leaves the machine.
    - Never send data to third-party services. Push payloads should carry only an opaque id; the phone fetches details over the E2E channel.
17. **Auth policy** for SDK sessions on claude.ai login if Baton is distributed (A.13).
18. **Concurrent writers.** Resuming a live session from the SDK forks the history in one file. Check the registry first, and use `forkSession`.
19. **Inbox-socket messages are not user messages.** Claude cannot treat them as approvals, and sessions that bypass permissions may hold them; Desktop holds can expire.
20. **Process and memory.** Each managed session is a CLI process. Cap concurrent managed sessions and reap idle ones.
21. **launchd environment.** `PATH` and the Keychain behave differently. Test managed sessions started by a launchd-run daemon.
22. **Retention.** Transcripts are deleted after `cleanupPeriodDays`. The phone must not assume old sessions persist.
23. **Settings edits by Baton** fire `ConfigChange` in running sessions, which can block them. Re-read after writing and report failures. Never edit project or local settings files.

### E.7 Version-gating table

| Feature | Minimum CLI | Evidence |
|---|---|---|
| `PermissionRequest`, `Notification`, `Stop`, `StopFailure`, `SessionStart`, `SessionEnd`, `UserPromptSubmit`, `PostToolUse(Failure)` hooks | ≤ 2.1.132 | [CODE-132] |
| `http` hook type, `async`/`asyncRewake`, `defer` decision | ≤ 2.1.132 | [CODE-132] strings present |
| Hook `onFailure` | 2.1.295 | [DOC] |
| `Interrupt` hook | 2.1.335 | [DOC] |
| `PreModelSwitch`, `PostModelSwitch`, `DirectoryAdded`, `MessageDisplay`, `PreSkillShellCommand` | > 2.1.132 (present in 2.1.341) | [CODE-132 absent] [DTS present] |
| `CLAUDE_CLIENT_PRESENCE_FILE` | 2.1.181 | [DOC] |
| `CLAUDE_CODE_BRIDGE_SESSION_ID` in hooks | 2.1.199 | [DOC] |
| Cross-session inbox, `dialogExpiry` | 2.1.224 | [DOC] |
| `permission_prompt` Notification in `canUseTool`-hosted sessions | 2.1.233 | [DOC] |
| SDK `reinitialize()` re-delivery of pending prompts | 2.1.195 | [DTS] |
| SDK allow without `updatedInput` accepted | 2.1.207 | [DOC] |
| `permissionPrompts` option | 2.1.259 | [DOC] |
| `pluginDelivery:'initialize'` | 2.1.261 | [DTS] |
| `projectConfigRoot` | 2.1.275 | [DOC] |
| `priority:'now'` with human origin backgrounds work | 2.1.286 | [DOC] |
| Omitted `permissionMode` starts as `default` (docs) | 2.1.302 | [DOC] (contradicted by [DTS]) |
| `mcpServersDelivery:'initialize'` (SDK default) | 2.1.326 | [DTS] |
| `askWhenAutoModeCannotCheck` | SDK 0.3.339 | [DOC] |
| `claude agents --json` (agent view) | > 2.1.132 | [DOC] [LOCAL absent] |

---

## F. Open questions and UNVERIFIED items

1. **Default `permissionMode` when omitted** on CLI 2.1.34x: `default` (docs) or `auto`-where-available (`.d.ts`)? Moot if Baton always passes it, but worth confirming.
2. **Interactive race on 2.1.34x.** Does the dialog-first, first-claim-wins behaviour verified in 2.1.132 code still hold? It is consistent with the docs. Confirm with a manual test: hold the hook, answer locally, check that the dialog closes and the hook result is ignored.
3. **Long `PermissionRequest` timeouts.** Is there a maximum `timeout` value? Does an in-flight hook (still running after a local answer) delay or affect subsequent permission requests in the same session?
4. **Unknown hook event names.** How do older CLIs treat them in `settings.json`: ignore the key, warn, or invalidate the file? This determines whether a single settings file can serve mixed versions.
5. **Exec form.** Does 2.1.132 support `args` on command hooks?
6. **Hook subprocess environment.** Do hook subprocesses inherit variables passed through the SDK `env` (`BATON_MANAGED_SESSION`)? The session-id check covers the case if not.
7. **Inbox socket.**
   - Is the 2.1.132 message format still accepted by 2.1.34x?
   - What is the full list of `{"type":"control","action":…}` actions?
   - How is a Baton-originated message (no permission class, not an own child) treated in default-mode sessions: delivered or held?
8. **`claude agents --json`.** Does it start the background supervisor or daemon as a side effect? Not run during research.
9. **Auth policy.** Is a personal-use daemon that drives the unmodified CLI through the Agent SDK under the user's own claude.ai login acceptable? What about distributing Baton publicly? An API-key mode is the safe default for distribution. This needs a product or legal decision.
10. **Keychain from launchd.** Does SDK-spawned Claude Code reach the Keychain login when the daemon runs as a LaunchAgent, before login, while locked, or over SSH?
11. **Prompting an observed interactive session as the user.** No documented local API was found apart from Remote Control, a peer message through the inbox, or resume or fork. The `tmux` registry field's shape is unknown.
12. **Remote Control deep link.** Is `https://claude.ai/code/<bridgeSessionId>` the right URL, and does it open the Claude Android app?
13. **Transcript details.** How does the 200-character project-directory hash suffix work? Are `assistant` lines really split per content block (`apiBlockIndex`)? Which line types did 2.1.132 write?
14. **Slash commands from the SDK.** Confirm that `"/compact"` and similar commands work when sent as streaming user messages.
15. **Upgrade the stale terminal CLI?** The user's terminal CLI is 2.1.132 from May 2026. Upgrading would unlock agent view, the `Interrupt` hook and registry `waitingFor`, but that is the user's call.

---

## G. Sources

**Official documentation** (code.claude.com, Markdown versions fetched 2026-12-11):

- **Agent SDK:**
  - `docs/en/agent-sdk/overview.md`
  - `docs/en/agent-sdk/typescript.md`
  - `docs/en/agent-sdk/permissions.md`
  - `docs/en/agent-sdk/user-input.md`
  - `docs/en/agent-sdk/sessions.md`
  - `docs/en/agent-sdk/streaming-vs-single-mode.md`
  - `docs/en/agent-sdk/hooks.md`
  - `docs/en/agent-sdk/claude-code-features.md`
  - `docs/en/agent-sdk/modifying-system-prompts.md`
  - `docs/en/agent-sdk/quickstart.md`
- **Claude Code:**
  - `docs/en/hooks.md`, `docs/en/hooks-guide.md`
  - `docs/en/settings-reference.md`, `docs/en/env-vars.md`
  - `docs/en/permission-modes.md`, `docs/en/authentication.md`, `docs/en/legal-and-compliance.md`
  - `docs/en/remote-control.md`, `docs/en/cross-session-messaging.md`, `docs/en/agent-view.md`
  - `docs/en/sessions.md`, `docs/en/claude-directory.md`
  - `docs/en/headless.md`, `docs/en/cli-reference.md`, `docs/en/desktop.md`, `docs/en/channels-reference.md`

**Package:** `npm view @anthropic-ai/claude-agent-sdk` (0.3.341 `latest`, 0.3.345 `next`). In the installed package: `package.json`, `sdk.d.ts` (Options at lines 1709–2710, Query at 3277–3723, the SDKMessage union at 6213), `sdk-tools.d.ts`, `sdk.mjs` (`ProcessTransport.initialize()` flag construction), `README.md`.

**Local verification** (read-only):

- `strings`/`perl` extraction from `~/.local/share/claude/versions/2.1.132`:
  - the permission-dialog/hook race
  - `createCanUseTool`'s `Promise.race`
  - the session-registry reader and `listAllLiveSessions` liveness (`LC_ALL=C TZ=UTC ps -o lstart= -p`)
  - the UDS client (`sendToUdsSocket`, `sendControlToUdsSocket`)
  - the hook-event list
- `ps` of the running desktop-hosted CLI (flags only).
- Key and type listing of `~/.claude/sessions/*.json`, `~/.claude/projects/**` and `~/.claude/history.jsonl`, plus a comparison of `procStart` against `ps` output (equality only; no values recorded).
- `claude-agent-sdk-darwin-arm64/claude --version` (prints the version only; no session).
