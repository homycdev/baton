# Baton research: controlling Codex CLI 0.146.0 through `codex app-server`

Status: implementation reference for the bridge's `CodexAdapter` (`bridge/src/adapters/codex/`).
Researched 2026-12-11 on macOS 26 (arm64) against **codex-cli 0.146.0** (Homebrew build at
`/opt/homebrew/bin/codex`).

Source tags used throughout:

| tag | meaning |
|---|---|
| **[BIND]** | TypeScript bindings and JSON Schema generated from the installed 0.146.0 binary (`codex app-server generate-ts [--experimental] --out DIR`, `codex app-server generate-json-schema [--experimental] --out DIR`). These are authoritative for every shape in this document. |
| **[PROBE]** | Live, read-only experiment run on this machine (scripts listed in Appendix B). All output redacted. |
| **[SRC]** | openai/codex source at tag `rust-v0.146.0` (read through raw.githubusercontent.com). |
| **[README]** | `codex-rs/app-server/README.md` at tag `rust-v0.146.0`. |
| **[DOCS]** | developers.openai.com / learn.chatgpt.com docs. These track newer releases and may not match 0.146. |
| **UNVERIFIED** | Not confirmed by bindings, a probe, or 0.146 source. Treat as a hypothesis. |

Privacy: conversation text is replaced by `<text>`, thread/turn ids by placeholders, home paths by
`/Users/<user>`. No emails, hostnames, tokens or transcript content appear in this document.

---

## 0. TL;DR for implementers

1. **Wire format.** JSON-RPC 2.0 semantics, but the server **never sends `"jsonrpc"`** (requests that
   include it are accepted). Request `{id, method, params}`; response `{id, result}` or
   `{id, error:{code, message, data?}}`; notification `{method, params, emittedAtMs}`. `params` is
   **required** on every method except about ten "no params" methods (Appendix A.1). Client ids can be
   strings or numbers. Server-to-client request ids are integers counting up from 0 per server process.
   Responses can arrive out of order, so always match them by `id`. [PROBE][SRC]
2. **Transports.**
   - `stdio://` (default): newline-delimited JSON.
   - `unix://` / `unix://PATH`: **WebSocket over a Unix domain socket**. The default path is
     `$CODEX_HOME/app-server-control/app-server-control.sock` (socket 0600, directory 0700). One
     server accepts many clients at once.
   - `ws://IP:PORT`: experimental.

   With the `ws` npm package, connect with
   `new WebSocket('ws+unix://' + sock + ':/', { perMessageDeflate: false })`. The package offers
   permessage-deflate by default, and 0.146 drops the connection when it sees that offer ("socket hang
   up"). [PROBE]
3. **Handshake.** Send `initialize` with
   `{clientInfo:{name,title,version}, capabilities:{experimentalApi:true, optOutNotificationMethods:[…]}}`.
   The result is `{userAgent, codexHome, platformFamily, platformOs}`. Then send the `initialized`
   notification. Ask for `experimentalApi: true`: without it you cannot call `thread/turns/list`,
   `thread/items/list` or `thread/settings/update`. The first two are the **only** way to read the
   history of `historyMode:"paginated"` threads, and every thread on this machine is paginated. [PROBE]
4. **Discovery.** `thread/list` returns every thread persisted in `CODEX_HOME`, whichever process
   created it:

   | creator | `source` |
   |---|---|
   | terminal TUI | `cli` |
   | desktop app, or any `codex app-server` client | `vscode` |
   | `codex exec` | `exec` |
   | sub-agents | `{subAgent:…}` |

   Two defaults hide threads. `sourceKinds` defaults to `cli`+`vscode`, and omitting `modelProviders`
   keeps only the configured provider. Pass `sourceKinds` explicitly and `modelProviders: []`.
   `status` is per process: a thread owned by another process **always** reads `notLoaded`. [PROBE][BIND]
5. **Ownership.** Exactly one process can hold a thread open for writing. It holds a flock on
   `~/.codex/thread-writer-locks/<threadId>.lock`. From any other process, `thread/list`,
   `thread/read`, `thread/turns/list` and `thread/items/list` still work, and `thread/fork` creates a
   copy. `thread/resume` fails with
   `-32600 "thread <id> already has an active writer"`. [SRC][README][PROBE]
6. **Control.** These work only in the process that owns the thread:
   - `turn/start {threadId, input:[{type:"text", text, text_elements:[]}], …overrides}` returns `{turn}`.
   - `turn/steer {threadId, input, expectedTurnId}` returns `{turnId}`.
   - `turn/interrupt {threadId, turnId}` returns `{}`. The reply is deferred until the abort happens.

   Use `thread/settings/update` (experimental) to change model, mode or effort while the thread is idle.
   [BIND][SRC]
7. **Approvals.** The server sends these requests to the client:

   | request | reply |
   |---|---|
   | `item/commandExecution/requestApproval` | `{decision: "accept" \| "acceptForSession" \| {acceptWithExecpolicyAmendment} \| {applyNetworkPolicyAmendment} \| "decline" \| "cancel"}` |
   | `item/fileChange/requestApproval` | `{decision: "accept" \| "acceptForSession" \| "decline" \| "cancel"}` |
   | `item/permissions/requestApproval` | see §5.5 |
   | `item/tool/requestUserInput` | see §5.6 |
   | `mcpServer/elicitation/request` | see §5.7 |

   How they behave:
   - Each request goes to **every connection subscribed to the thread**.
   - Requests never time out.
   - The first answer wins, and `serverRequest/resolved` tells all clients.
   - Pending requests are replayed to clients that subscribe again.
   - A turn starting, completing or aborting cancels any pending requests.

   The approval request does **not** carry the diff (file changes), and `command` is optional. Cache
   items from `item/started` by `itemId`. [BIND][SRC][README]
8. **Live view of terminal sessions.** A TUI can be driven fully from the phone only when it runs on
   the same app-server as the bridge. In 0.146 a plain `codex` TUI **attaches automatically to the
   default control socket** when that socket exists ("LocalDaemon" mode; from source, not tested live). Sessions in an embedded TUI
   or the desktop app can only be watched:
   - Tail the rollout files (`~/.codex/sessions/YYYY/MM/DD/rollout-*.jsonl`): `item_completed`,
     `task_started`, `task_complete`, `turn_aborted`, `token_count`. They contain no deltas and no
     approval prompts.
   - Check who holds the writer lock with `lsof` to tell whether the session is live.
   - Optionally, use a `PermissionRequest` hook to answer approvals, which needs a hooks file the user
     has trusted. [SRC][PROBE]
9. **Hooks and notify.**
   - Hooks live in `hooks.json` or `[hooks]`. Any hook that is not admin-managed runs **only after the
     user trusts it**: `hooks.state."<key>".trusted_hash` must equal its `currentHash`.
   - `async: true` hooks are **not supported in 0.146**; they are skipped with a warning. [PROBE]
   - A `PermissionRequest` hook can return allow or deny.
   - Legacy `notify` passes one JSON argument at the end of each turn. This user already has a `notify`
     entry (the Computer Use helper). **Never replace it**; Baton does not need notify at all.
10. **Recommended architecture.**
    - **Default:** a private app-server owned by the bridge (stdio child) for threads Baton manages.
      Every other thread is observe-only. Takeover forks the thread when another process holds it,
      and resumes it otherwise.
    - **Opt-in "terminal control":** the bridge supervises one shared `codex app-server --listen unix://`
      on the default control socket. New `codex` terminal sessions attach to it, so the phone gets full
      live view, steering and approvals for TUI sessions.
    - **Desktop app** threads (the app runs its own private 0.176 app-server) are always observe-only.

---

## 1. Environment and version matrix

| item | value | source |
|---|---|---|
| CLI | `codex-cli 0.146.0`, Homebrew, `/opt/homebrew/bin/codex` | [PROBE] |
| Managed standalone install | **absent** (`~/.codex/packages/standalone/current/codex` missing) so `codex app-server daemon start/bootstrap` cannot work (see §7.6) | [PROBE] |
| Desktop app | Codex inside `/Applications/ChatGPT.app`, bundles its **own** `codex 0.176.0-alpha.10`. Runs `codex -c features.code_mode_host=true app-server --analytics-default-enabled …` as a **stdio child** of an Electron utility process: private, not reachable by Baton | [PROBE] (`ps`) |
| `CODEX_HOME` | `~/.codex` (`initialize.result.codexHome`) | [PROBE] |
| Threads on disk | about 100 active rollouts (`sessions/`, 97 of them zstd-compressed) and 40 archived. All `historyMode:"paginated"`. Versions from 0.98 to 0.176-alpha | [PROBE] |
| Features (`codex features list`) | `hooks` stable/on; `multi_agent`, `goals`, `guardian_approval` stable/on; `steer`, `sqlite`, `tui_app_server` removed (always on); `remote_control` removed/off; `exec_permission_approvals`, `request_permissions_tool` under development/off; `local_thread_store_compression` under development/off (yet 97 rollouts are `.zst`; which process compressed them is unknown) | [PROBE] |
| User config facts that matter | `notify = ["<Computer Use helper>", "turn-ended"]` is set. No `[hooks]` table and no `~/.codex/hooks.json`. `approval_policy` and `sandbox_mode` are unset, so defaults apply | [PROBE] (`config/read`, redacted) |
| `model/list` | returned **1** model (default `medium` effort; efforts `low…max`). The model configured in `config.toml` is **not** in that list, so always offer the configured model too | [PROBE] |
| Node (bridge runtime) | v25.1.0 locally. `zlib.zstdDecompressSync` exists, which is needed for `.jsonl.zst` rollouts. Older Node versions may lack it (backport version UNVERIFIED) | [PROBE] |

Version skew: the desktop app writes threads with 0.176 while the CLI is 0.146. One `~/.codex` is shared
by several Codex versions, so every parser in the bridge must **ignore unknown fields, item types and
event types**. Generate fresh bindings from whatever `codex` binary the bridge launches (§9.8).

---

## 2. Transport, framing and handshake

### 2.1 Transports [BIND `--help`, PROBE]

`codex app-server --listen <URL>` (from `codex app-server --help`, 0.146.0):

> Transport endpoint URL. Supported values: `stdio://` (default), `unix://`, `unix://PATH`, `ws://IP:PORT`, `off`

| transport | framing | clients | verified behavior |
|---|---|---|---|
| `stdio://` (default; also `--stdio`) | one JSON object per line on stdin/stdout. stderr carries logs | 1 (the parent process) | [PROBE] probes 1 to 4 and 6 to 9 |
| `unix://` | **WebSocket (RFC 6455) over a Unix socket**. Text frames, one JSON message per frame. HTTP/1.1 `GET /` upgrade; the request path is not checked and there is no auth [SRC `unix_socket.rs`]; access control is the socket's file mode | many | Socket created at `$CODEX_HOME/app-server-control/app-server-control.sock`, **mode 0600**, directory **0700**. A startup lock `$CODEX_HOME/app-server-control/app-server-startup.lock` is created. The socket is removed on SIGTERM; the lock stays. [PROBE probe10] |
| `unix://PATH` | same, at PATH | many | macOS limit: the path must be shorter than `SUN_LEN` (104 bytes), otherwise `path must be shorter than SUN_LEN`. **It still creates `$CODEX_HOME/app-server-control/app-server-startup.lock`.** [PROBE probe5] |
| `ws://IP:PORT` | WebSocket over TCP; `GET /readyz` and `/healthz`; a request carrying an `Origin` header gets 403 | many | Not probed. Non-loopback binds need `--ws-auth capability-token\|signed-bearer-token` plus `--ws-token-file`/`--ws-token-sha256` or `--ws-shared-secret-file`/`--ws-issuer`/`--ws-audience`/`--ws-max-clock-skew-seconds`. **Do not use for Baton**, which already has its own TLS link to the phone. [BIND help][SRC] |
| `off` | no listener | 0 | — |

Facts about the shared Unix listener, all from [PROBE probe10] in a throwaway `CODEX_HOME`:

- Two WebSocket clients connected at once. Each did its own `initialize`, and each received its own
  startup notification `remoteControl/status/changed`.
- A **second** `codex app-server --listen unix://` on the same `CODEX_HOME` exits with code 1:
  `Error: app-server control socket is already in use at <CODEX_HOME>/app-server-control/app-server-control.sock`.
- `codex app-server daemon version` works against **any** server listening on the default socket,
  not only the managed daemon, and exits 0. It is a cheap liveness and version probe:
  ```json
  {"status":"running","managedCodexPath":"<CODEX_HOME>/packages/standalone/current/codex","managedCodexVersion":null,"socketPath":"<CODEX_HOME>/app-server-control/app-server-control.sock","cliVersion":"0.146.0","appServerVersion":"0.146.0"}
  ```
  With nothing listening it fails with
  `Error: failed to connect to <CODEX_HOME>/app-server-control/app-server-control.sock … No such file or directory`.
- `codex app-server proxy [--sock PATH]` copies **raw bytes** between its stdin/stdout and the control
  socket. It does not translate framing: a client using the proxy must still perform the WebSocket
  upgrade and frame its messages over stdio. Verified (`HTTP/1.1 101 Switching Protocols`, then
  `initialize` and `thread/loaded/list` over frames). This is how a remote machine could reach a
  shared server over `ssh host codex app-server proxy`.
- The `ws` npm package (the bridge already depends on `ws@8`) works over the socket **only with
  `perMessageDeflate: false`**. With the default (deflate offered) the server closes the socket during
  the handshake and the client throws `ECONNRESET socket hang up`. Reproduced three times. WebSocket
  ping/pong works. [PROBE probe11]

Side effect worth knowing: `codex app-server` with any `unix://` listener creates
`$CODEX_HOME/app-server-control/` (0700) and an empty `app-server-startup.lock` inside it. My UDS probe
(probe5, which used a custom scratch socket path) therefore created that empty directory and lock in the
real `~/.codex`. No socket was left at the default path, so TUIs are unaffected (§7.6). A stdio
app-server does not create it (checked in a throwaway home).

### 2.2 Message framing [BIND JSON Schema `JSONRPCMessage`, PROBE]

```ts
// What actually appears on the wire. The schema allows "jsonrpc"; the server never emits it.
type Request      = { id: string | number; method: string; params?: unknown; trace?: { traceparent?: string; tracestate?: string } };
type Notification = { method: string; params?: unknown };                    // client → server: only "initialized"
type Response     = { id: string | number; result: unknown };
type ErrorResp    = { id: string | number; error: { code: number; message: string; data?: unknown } };
// server → client notifications additionally carry an envelope timestamp:
type ServerNotificationEnvelope = { method: string; params: unknown; emittedAtMs?: number };
```

Observed top-level key sets [PROBE]: `{id,result}`, `{error,id}`, `{method,params,emittedAtMs}`. A
request `id` can be a string (`"init-1"` was echoed unchanged) or a number, `0` included.

Server-to-client **requests** look like `{id, method, params}`. The ids are integers from a per-process
counter that starts at 0 [SRC `outgoing_message.rs`]. The client answers with `{id, result}`, or with
`{id, error}`, which the server treats as a failure (§5.1). A response whose id the server does not know
is **silently ignored**: no error comes back. [PROBE probe11] [SRC]

Ordering: notifications for one thread come in emission order on a connection. Responses to different
requests can be **reordered**. One run returned `id:3` before `id:2` (that run talked to a stray
server instance, but it shows requests are handled concurrently). Match by id. [PROBE]

### 2.3 `initialize` / `initialized` [BIND]

```ts
type InitializeParams = { clientInfo: ClientInfo; capabilities: InitializeCapabilities | null };
type ClientInfo = { name: string; title: string | null; version: string };
type InitializeCapabilities = {
  experimentalApi: boolean;                 // opt into experimental methods/fields
  requestAttestation: boolean;              // may be omitted in practice; leave false
  mcpServerOpenaiFormElicitation?: boolean; // opt into the "openai/form" elicitation mode
  optOutNotificationMethods?: string[] | null; // exact method names; no wildcards
};
type InitializeResponse = { userAgent: string; codexHome: string; platformFamily: string; platformOs: string };
```

Request and response as observed live (redacted; the probe used `clientInfo.name` `baton_probe`, version `0.0.1`, renamed here to what the bridge should send):

```json
{"id":1,"method":"initialize","params":{"clientInfo":{"name":"baton_bridge","title":"Baton","version":"0.1.0"},"capabilities":{"experimentalApi":true,"optOutNotificationMethods":["remoteControl/status/changed"]}}}
{"id":1,"result":{"userAgent":"baton_bridge/0.146.0 (Mac OS 26.7.3; arm64) unknown (baton_bridge; 0.1.0)","codexHome":"/Users/<user>/.codex","platformFamily":"unix","platformOs":"macos"}}
{"method":"initialized"}
```

Verified rules [PROBE probe1/probe1b/probe6]:

- Any request before `initialize` returns `{"code":-32600,"message":"Not initialized"}`.
- A second `initialize` returns `-32600 "Already initialized"`.
- Requests work **before** the client sends `initialized`, but send it anyway.
- `capabilities: null` is accepted (stable API only).
- Right after `initialize` the server sends one notification:
  `{"method":"remoteControl/status/changed","params":{"status":"disabled","serverName":"<host>","installationId":"<uuid>","environmentId":null},"emittedAtMs":…}`.
- `optOutNotificationMethods: ["remoteControl/status/changed"]` suppresses that notification.
  `["remoteControl/*"]` does **not**: matching is exact.
- `clientInfo.name` becomes part of `userAgent`, and core receives it as `app_server_client_name`. It
  appears as `"client"` in the legacy notify payload (§8.6) [SRC `hook_runtime.rs`]. Use a stable name
  such as `baton_bridge`.

### 2.4 Experimental gating [PROBE][BIND]

- Calling an experimental method without the capability fails with
  `-32600 "thread/turns/list requires experimentalApi capability"`.
- Sending an experimental field without it fails with
  `-32600 "thread/list.parentThreadId requires experimentalApi capability"`. [README] phrases this as
  "`<descriptor>` requires experimentalApi capability".
- Responses **still contain** the experimental fields (`Thread.extra`, `historyMode`,
  `canAcceptDirectInput`) even without the capability.
- Experimental methods (37): `thread/turns/list`, `thread/items/list`, `thread/settings/update`,
  `thread/search`, `thread/searchOccurrences`, `thread/backgroundTerminals/*`, `thread/memoryMode/set`,
  `memory/reset`, `thread/increment_elicitation`/`decrement_elicitation`, `thread/realtime/*`,
  `remoteControl/*`, `collaborationMode/list`, `environment/*`, `process/*`, `fuzzyFileSearch/session*`,
  `mock/experimentalMethod`. Experimental server request: `currentTime/read`. The full table is in
  Appendix A.
- Experimental-only fields that Baton may want:

  | type | fields |
  |---|---|
  | `ThreadListParams` | `parentThreadId`, `ancestorThreadId` |
  | `TurnStartParams` | `collaborationMode` (Plan mode), `additionalContext`, `permissions`, `environments` |
  | `ThreadResumeParams` | `excludeTurns`, `initialTurnsPage`, `path`, `history`, `permissions` |
  | `ThreadForkParams` | `beforeTurnId`, `excludeTurns`, `path` |
  | `CommandExecutionRequestApprovalParams` | `availableDecisions`, `additionalPermissions` |
  | `Thread` | `historyMode`, `canAcceptDirectInput`, `extra` |

### 2.5 Errors [SRC `error_code.rs`, PROBE]

| code | name | when |
|---|---|---|
| -32600 | INVALID_REQUEST | Most validation and state errors, including unknown methods (see below) |
| -32601 | METHOD_NOT_FOUND | defined in the source, but unknown methods actually return -32600 [PROBE] |
| -32602 | INVALID_PARAMS | e.g. `Input exceeds the maximum length of {MAX} characters.`, with `data: {input_error_code:"input_too_large", max_chars, actual_chars}` [SRC turn_processor] |
| -32603 | INTERNAL_ERROR | server failures |
| -32001 | OVERLOADED | "Server overloaded; retry later." Retry with backoff [DOCS]. Not observed |

Exact error messages (✓ = observed live in [PROBE]; the others come from [SRC]):

| situation | message |
|---|---|
| unknown method ✓ | ``Invalid request: unknown variant `does/not/exist`, expected one of `initialize`, `thread/start`, …`` |
| missing field ✓ | ``Invalid request: missing field `threadId` `` |
| `params` omitted on a method that needs it ✓ | ``Invalid request: missing field `params` `` |
| malformed thread id ✓ | `invalid thread id: invalid character: …` |
| `thread/read` on an unknown id ✓ | `thread not loaded: <id>` |
| `thread/read includeTurns:true` on a paginated thread ✓ | `paginated threads do not support thread/read(includeTurns=true)` |
| `thread/name/set` with an empty name ✓ | `thread name must not be empty` |
| `turn/start` on a thread not loaded here | `thread not found: <id>` (invalid request) |
| turn/start or turn/steer override validation | `invalid thread settings override: <err>`; `` `permissions` cannot be combined with `sandboxPolicy` `` |
| `turn/steer` | `expectedTurnId must not be empty` · `no active turn to steer` · ``expected active turn id `<a>` but found `<b>` `` · `cannot steer a review turn` / `cannot steer a compact turn` (with `data` = TurnError, `codexErrorInfo:{activeTurnNotSteerable:{turnKind}}`) · `input must not be empty` |
| `turn/interrupt` | `expected active turn id <a> but found <b>` · `no active turn to interrupt` · `failed to interrupt turn: <err>` |
| turn/start or turn/steer on a multi-agent-v2 sub-agent thread | `direct app-server input is not allowed for multi-agent v2 sub-agents` |
| resume/archive/delete while another process owns the thread | `thread <id> already has an active writer` (-32600) |
| resume while the thread is closing | `thread <id> is closing; retry thread/resume after the thread is closed` |
| remote image URLs in turn input | rejected (`REMOTE_IMAGE_URL_ERROR`, exact text UNVERIFIED). Send `localImage` paths |

### 2.6 Minimal client sketch (TypeScript, matches the bridge's `ws` dependency)

```ts
import { spawn } from 'node:child_process';
import readline from 'node:readline';
import { WebSocket } from 'ws';

type Msg = { id?: string | number; method?: string; params?: any; result?: any; error?: any };

export class CodexRpc {
  private nextId = 1;
  private pending = new Map<string | number, { resolve: (v: any) => void; reject: (e: any) => void }>();
  constructor(private send: (m: Msg) => void,
              private onNotification: (method: string, params: any) => void,
              private onServerRequest: (id: number | string, method: string, params: any) => void) {}

  static stdio(bin = 'codex', handlers: [CodexRpc['onNotification'], CodexRpc['onServerRequest']]) {
    const p = spawn(bin, ['app-server'], { stdio: ['pipe', 'pipe', 'pipe'] });
    const rpc = new CodexRpc((m) => p.stdin.write(JSON.stringify(m) + '\n'), ...handlers);
    readline.createInterface({ input: p.stdout }).on('line', (l) => rpc.dispatch(JSON.parse(l)));
    return { rpc, proc: p };
  }
  static unix(sock: string, handlers: [CodexRpc['onNotification'], CodexRpc['onServerRequest']]) {
    const ws = new WebSocket(`ws+unix://${sock}:/`, { perMessageDeflate: false }); // deflate offer breaks 0.146
    const rpc = new CodexRpc((m) => ws.send(JSON.stringify(m)), ...handlers);
    ws.on('message', (d) => rpc.dispatch(JSON.parse(d.toString())));
    return { rpc, ws, open: new Promise((r, j) => { ws.once('open', r); ws.once('error', j); }) };
  }
  dispatch(m: Msg) {
    if (m.method !== undefined && m.id !== undefined) return this.onServerRequest(m.id, m.method, m.params);
    if (m.method !== undefined) return this.onNotification(m.method, m.params);
    const p = this.pending.get(m.id!); if (!p) return; this.pending.delete(m.id!);
    m.error ? p.reject(Object.assign(new Error(m.error.message), { code: m.error.code, data: m.error.data })) : p.resolve(m.result);
  }
  request<T = any>(method: string, params: unknown = {}): Promise<T> {   // always send params ({} if none)
    const id = this.nextId++;
    return new Promise((resolve, reject) => { this.pending.set(id, { resolve, reject }); this.send({ id, method, params }); });
  }
  notify(method: string, params?: unknown) { this.send(params === undefined ? { method } : { method, params }); }
  respond(id: number | string, result: unknown) { this.send({ id, result }); }
  respondError(id: number | string, code: number, message: string) { this.send({ id, error: { code, message } }); }
}
```

Methods marked "no params" in Appendix A.1 (for example `account/rateLimits/read`) declare
`params: {"type":"null"}` in the schema. Send `params: null` or leave it out. Every other method
**requires** an object.

---

## 3. Threads and turns

### 3.1 The `Thread` object [BIND `v2/Thread.ts`]

```ts
type Thread = {
  id: string;                       // UUIDv7
  extra: ThreadExtra | null;        // [exp] implementation-specific
  sessionId: string;                // == id in every observed thread
  forkedFromId: string | null;
  parentThreadId: string | null;    // sub-agent parent (stays null for some spawned threads; also read source.subAgent.thread_spawn.parent_thread_id)
  preview: string;                  // usually the first user message → treat as private text
  ephemeral: boolean;               // never materialized on disk
  isPinned: boolean;
  historyMode: "legacy" | "paginated"; // [exp]
  modelProvider: string;            // e.g. "openai"
  createdAt: number;                // Unix SECONDS
  updatedAt: number;                // Unix seconds
  recencyAt: number | null;         // Unix seconds, recency ordering
  status: ThreadStatus;             // per-process! see 3.4
  path: string | null;              // [UNSTABLE] rollout path; may say ".jsonl" while the file on disk is ".jsonl.zst"
  cwd: string;
  cliVersion: string;               // version that created/last wrote the thread
  source: SessionSource;
  canAcceptDirectInput: boolean | null; // [exp] null for unloaded threads
  threadSource: string | null;      // client-supplied analytics label; null in every listed thread here
  agentNickname: string | null;
  agentRole: string | null;
  gitInfo: { sha: string | null; branch: string | null; originUrl: string | null } | null;
  name: string | null;              // user-set or auto title
  turns: Turn[];                    // only populated by some calls (see 3.3)
};
type ThreadStatus =
  | { type: "notLoaded" } | { type: "idle" } | { type: "systemError" }
  | { type: "active"; activeFlags: ("waitingOnApproval" | "waitingOnUserInput")[] };
type SessionSource = "cli" | "vscode" | "exec" | "appServer" | { custom: string } | { subAgent: SubAgentSource } | "unknown";
type SubAgentSource = "review" | "compact" | "memory_consolidation" | { other: string }
  | { thread_spawn: { parent_thread_id: string; depth: number; agent_path: string | null; agent_nickname: string | null; agent_role: string | null } };
```

Observed `thread/list` entry (TUI thread, redacted) [PROBE probe9]:

```json
{"id":"019fb26e-0000-7000-8000-000000000001","extra":null,"sessionId":"019fb26e-0000-7000-8000-000000000001",
 "forkedFromId":null,"parentThreadId":null,"preview":"<text>","ephemeral":false,"isPinned":false,
 "historyMode":"paginated","modelProvider":"openai","createdAt":1785405042,"updatedAt":1785406776,
 "recencyAt":1785406759,"status":{"type":"notLoaded"},"path":"/Users/<user>/.codex/sessions/YYYY/MM/DD/rollout-YYYY-MM-DDTHH-MM-SS-019fb26e-….jsonl",
 "cwd":"/Users/<user>/<project>","cliVersion":"0.146.0","source":"cli","canAcceptDirectInput":null,
 "threadSource":null,"agentNickname":null,"agentRole":null,"gitInfo":null,"name":null,"turns":[]}
```

Spawned sub-agent thread (redacted): `"source":{"subAgent":{"thread_spawn":{"parent_thread_id":"<id>","depth":1,"agent_path":null,"agent_nickname":"<text>","agent_role":"explorer"}}}`,
`"agentNickname":"<text>","agentRole":"explorer"` and `parentThreadId: null` (so read the parent from
`source`). Guardian sub-agents have `"source":{"subAgent":{"other":"guardian"}}`.

### 3.2 `thread/list` [BIND `v2/ThreadListParams.ts`, PROBE probe2/probe9, SRC]

```ts
type ThreadListParams = {
  cursor?: string | null;            // opaque
  limit?: number | null;             // default 25, clamped to 1..100 [SRC]; limit 200 → 100 rows + nextCursor [PROBE]
  sortKey?: "created_at" | "updated_at" | "recency_at" | null;   // default created_at
  sortDirection?: "asc" | "desc" | null;                         // default desc
  modelProviders?: string[] | null;  // omitted → configured provider only [SRC]; [] → all providers
  sourceKinds?: ThreadSourceKind[] | null; // omitted or [] → interactive = cli + vscode
  archived?: boolean | null;         // true → only archived; false/null → only non-archived
  isPinned?: boolean | null;
  cwd?: string | string[] | null;    // exact match
  useStateDbOnly?: boolean;          // true: read the state DB only (fast); default scans rollouts to repair metadata
  searchTerm?: string | null;        // substring of the extracted title
  parentThreadId?: string | null;    // [exp] direct children
  ancestorThreadId?: string | null;  // [exp] all descendants
};
type ThreadSourceKind = "cli" | "vscode" | "exec" | "appServer" | "subAgent" | "subAgentReview"
  | "subAgentCompact" | "subAgentThreadSpawn" | "subAgentOther" | "unknown";
type ThreadListResponse = { data: Thread[]; nextCursor: string | null; backwardsCursor: string | null };
```

Observed on this machine [PROBE]. Counts are per filter, limit 100:

| `sourceKinds` | rows | notes |
|---|---|---|
| omitted | 97 | cli and vscode only |
| `["cli"]` | 5 | TUI threads; cliVersions 0.146.0, 0.142.3, 0.98.0 |
| `["vscode"]` | 92 | desktop app threads, versions up to 0.176.0-alpha.10 |
| `["exec"]`, `["appServer"]`, `["unknown"]`, `["subAgentReview"]`, `["subAgentCompact"]` | 0 | |
| `["subAgent"]` | 17 | = `subAgentThreadSpawn` (5) + `subAgentOther` (12, guardian) |

More observations:

- **Every** row had `status: {"type":"notLoaded"}`. That includes the threads the desktop app has open
  right now: status describes this server process only.
- `useStateDbOnly: true` returned the same ids as the default scan, so use `true` for fast polling.
- The cursor is opaque. For `created_at` it looked like an ISO timestamp; never parse it.
- `thread/read` returns the same object shape (`{thread}`), with `turns: []`.
- `thread.path` ends in `.jsonl` even when only `.jsonl.zst` exists on disk (97 of 100). Check both.

Recommended discovery call:

```json
{"id":10,"method":"thread/list","params":{"limit":100,"sortKey":"updated_at","sortDirection":"desc",
  "modelProviders":[],"useStateDbOnly":true,
  "sourceKinds":["cli","vscode","exec","appServer","subAgentThreadSpawn","subAgentReview","subAgentCompact","subAgentOther","unknown"]}}
```

The UI should probably fold sub-agent threads under their parent rather than list them at top level.
Ephemeral threads (`codex exec --ephemeral`, `thread/start {ephemeral:true}`) are never persisted, so
they never appear here.

### 3.3 Reading history: `thread/read`, `thread/turns/list`, `thread/items/list` [BIND, PROBE probe3/probe9]

```ts
type ThreadReadParams  = { threadId: string; includeTurns?: boolean };
type ThreadReadResponse = { thread: Thread };

// [exp] the only way to page through a paginated thread
type ThreadTurnsListParams = { threadId: string; cursor?: string | null; limit?: number | null;
  sortDirection?: "asc" | "desc" | null;           // default "desc" (newest first)
  itemsView?: "notLoaded" | "summary" | "full" | null }; // default "summary"
type ThreadTurnsListResponse = { data: Turn[]; nextCursor: string | null; backwardsCursor: string | null };

type ThreadItemsListParams = { threadId: string; turnId?: string | null; cursor?: string | null; limit?: number | null;
  sortDirection?: "asc" | "desc" | null };          // default "asc"
type ThreadItemsListResponse = { data: { turnId: string; item: ThreadItem }[]; nextCursor: string | null; backwardsCursor: string | null };

type Turn = {
  id: string;
  items: ThreadItem[];
  itemsView: "notLoaded" | "summary" | "full";
  status: "completed" | "interrupted" | "failed" | "inProgress";
  error: TurnError | null;
  startedAt: number | null;     // Unix seconds
  completedAt: number | null;   // Unix seconds
  durationMs: number | null;
};
type TurnError = { message: string; codexErrorInfo: CodexErrorInfo | null; additionalDetails: string | null };
```

Verified behavior:

- `thread/read {threadId}` works on **any** persisted thread, including one the desktop app has open
  at that moment. It does not load the thread (`thread/loaded/list` stays empty afterwards).
- `thread/read {includeTurns:true}` fails on paginated threads (all of them):
  `paginated threads do not support thread/read(includeTurns=true)`.
- `thread/turns/list` with `itemsView:"full"` and `limit:100` read 13 turns in 29 ms (a 0.146 TUI
  thread) and 2 turns in 8 ms (a desktop thread that was live at the time). Reads work across processes.
- `itemsView:"summary"` returns only `[userMessage, agentMessage(final)]` per turn. `"notLoaded"`
  returns `items: []`.
- `thread/items/list` returns `{turnId, item}` pairs in ascending order. Combine it with `turnId` to
  expand one turn.

Observed `thread/turns/list` response (`limit:1`, `itemsView:"full"`, redacted):

```json
{"data":[{"id":"019fb289-0000-7000-8000-000000000002","items":[
   {"type":"userMessage","id":"item-34","clientId":null,"content":[{"type":"text","text":"<text>","text_elements":[]}]},
   {"type":"agentMessage","id":"item-35","text":"<text>","phase":"final_answer","memoryCitation":null}],
  "itemsView":"full","status":"completed","error":null,"startedAt":1785406759,"completedAt":1785406776,"durationMs":16871}],
 "nextCursor":"<opaque>","backwardsCursor":"<opaque>"}
```

Item ids are **opaque**. 0.146 TUI threads use `item-N`. 0.176 desktop threads use UUIDs, `msg_<hex>`,
`rs_<hex>`, `exec-<uuid>` and `call_<x>`.

Baton mapping:

- `loadTranscript(id, limit)` → `thread/turns/list {sortDirection:"desc", itemsView:"full", limit:N}`,
  then reverse the result. The `nextCursor` becomes Baton's `cursor`.
- `loadHistory(cursor)` → the same call with `cursor`.
- Turn-based paging is coarse: one turn can hold hundreds of items. To serve "newest *items*", page
  turns with `itemsView:"notLoaded"` and expand the last ones with `thread/items/list {turnId}`.

### 3.4 `thread/loaded/list` and status [BIND, PROBE, SRC `thread_status.rs`]

```ts
type ThreadLoadedListParams = { cursor?: string | null; limit?: number | null };
type ThreadLoadedListResponse = { data: string[]; nextCursor: string | null };   // ids loaded in THIS process
```

- On a fresh private server it returns `{"data":[],"nextCursor":null}`.
- The threads the desktop app had open did not show up: they live in a different process.
- Status logic [SRC]:
  - `active` while a turn runs or a pending-request counter is above 0. A pending permission request
    adds `waitingOnApproval`; a pending user-input request adds `waitingOnUserInput`.
  - `systemError` after a fatal session error, cleared when the next turn starts.
  - `idle` otherwise.
  - `notLoaded` when the thread is not in memory.
- `thread/status/changed {threadId, status}` fires only on an actual change.

Baton `SessionStatus` mapping:

| Codex status | Baton status |
|---|---|
| `active` with `waitingOn*` | `waiting` |
| `active` | `running` |
| `idle` | `idle` |
| `systemError` | `error` |
| `notLoaded` | derive from the rollout (§7.2) or show `idle`/`ended` |

### 3.5 `thread/start` [BIND `v2/ThreadStartParams.ts`, `v2/ThreadStartResponse.ts`, README]

**Not executed in research** (it is forbidden because it can spend tokens). Shapes come from [BIND].

```ts
type ThreadStartParams = {                    // every field optional
  model?: string | null; modelProvider?: string | null;
  serviceTier?: string | null;                // e.g. "priority"; null = default
  cwd?: string | null;
  approvalPolicy?: AskForApproval | null;
  approvalsReviewer?: "user" | "auto_review" | "guardian_subagent" | null;
  sandbox?: "read-only" | "workspace-write" | "danger-full-access" | null;
  permissions?: string | null;                // [exp] named profile (":read-only" | ":workspace" | ":danger-full-access"); not with sandbox
  config?: { [key: string]: JsonValue } | null; // config.toml overrides, e.g. {"model_reasoning_effort":"high"}
  serviceName?: string | null;
  baseInstructions?: string | null; developerInstructions?: string | null;
  personality?: "none" | "friendly" | "pragmatic" | null;
  ephemeral?: boolean | null;                 // true → nothing persisted (invisible to thread/list)
  sessionStartSource?: "startup" | "clear" | null;
  threadSource?: string | null;               // "client-supplied analytics source classification"
  historyMode?: "legacy" | "paginated" | null; // [exp]
  runtimeWorkspaceRoots?: string[] | null;    // [exp]
  environments?: { environmentId: string; cwd: string; runtimeWorkspaceRoots?: string[] }[] | null; // [exp]
  dynamicTools?: DynamicToolSpec[] | null;    // [exp] client-implemented tools → item/tool/call
  selectedCapabilityRoots?: …; allowProviderModelFallback?: boolean; experimentalRawEvents?: boolean; // [exp]
  multiAgentMode?: …;                         // deprecated, ignored
};
type ThreadStartResponse = {
  thread: Thread; model: string; modelProvider: string; serviceTier: string | null; cwd: string;
  runtimeWorkspaceRoots: string[]; instructionSources: string[];
  approvalPolicy: AskForApproval; approvalsReviewer: ApprovalsReviewer; sandbox: SandboxPolicy;
  activePermissionProfile: { id: string; extends: string | null } | null;
  reasoningEffort: string | null; multiAgentMode: …;
};
type AskForApproval = "untrusted" | "on-request" | "never"
  | { granular: { sandbox_approval: boolean; rules: boolean; skill_approval?: boolean; request_permissions?: boolean; mcp_elicitations: boolean } };
type SandboxPolicy =
  | { type: "dangerFullAccess" }
  | { type: "readOnly"; networkAccess: boolean }
  | { type: "externalSandbox"; networkAccess: "restricted" | "enabled" }
  | { type: "workspaceWrite"; writableRoots: string[]; networkAccess: boolean; excludeTmpdirEnvVar: boolean; excludeSlashTmp: boolean };
```

- There is **no `effort` on thread/start**. Use `config: {"model_reasoning_effort": "<effort>"}`, or
  `effort` on the first `turn/start`.
- The connection that calls thread/start is **subscribed automatically** [README]. The server emits
  `thread/started {thread}`. Whether every connection receives it or only the subscriber is UNVERIFIED.
- Threads created through `codex app-server` get `source: "vscode"`, because the CLI starts the
  app-server with `SessionSource::VSCode` [SRC `cli/src/main.rs`]. Baton cannot tell its own threads
  from desktop threads by `source`. **Record the thread ids it creates** in bridge state. `threadSource`
  is an analytics label of unknown effect: leave it unset.
- The rollout file appears lazily. A just-started thread with no turns can hold a writer lock while
  `thread/read` still answers "thread not loaded" in other processes. Observed: the desktop app held a
  lock for a thread id that neither `thread/list` nor `thread/read` knew about. [PROBE probe7]
- Example: `{"id":20,"method":"thread/start","params":{"cwd":"/Users/<user>/proj","approvalPolicy":"on-request","sandbox":"workspace-write","model":"<model>"}}`.
  The response, `{"id":20,"result":{"thread":{…,"status":{"type":"idle"}},"model":"<model>",…}}`,
  is then followed by `thread/started`.

Suggested Baton modes, the same presets the Codex TUI offers (exact TUI preset definitions UNVERIFIED):

| Baton mode id | approvalPolicy | sandbox | notes |
|---|---|---|---|
| `read-only` | `on-request` | `read-only` | asks before writes and network |
| `auto` (default) | `on-request` | `workspace-write` | writes in the workspace; asks to escalate |
| `full-access` | `never` | `danger-full-access` | no prompts |
| `plan` | (keep current) | (keep current) | [exp] `collaborationMode: {mode:"plan", settings:{model, reasoning_effort:null, developer_instructions:null}}` on turn/start or thread/settings/update; `collaborationMode/list` returned `plan` and `default` |

### 3.6 `thread/resume` [BIND, SRC `thread_processor.rs`, README]

**Not executed in research** (it is forbidden because it may mutate state).

```ts
type ThreadResumeParams = {
  threadId: string;
  history?: …; path?: string | null;           // [exp] resume from explicit history / rollout path
  model?, modelProvider?, serviceTier?, cwd?, approvalPolicy?, approvalsReviewer?, sandbox?, permissions?(exp),
  config?, baseInstructions?, developerInstructions?, personality?, runtimeWorkspaceRoots?(exp);
  excludeTurns?: boolean;                        // [exp] don't return turns
  initialTurnsPage?: { limit?: number; sortDirection?: "asc" | "desc"; itemsView?: "notLoaded" | "summary" | "full" }; // [exp]
};
type ThreadResumeResponse = ThreadStartResponse & {
  initialTurnsPage: TurnsPage | null; turnsBackwardsCursor: string | null; itemsBackwardsCursor: string | null; // [exp]
};
```

The server distinguishes three cases [SRC]:

1. **The thread is already loaded and running in this process.** The server rejoins it
   (`resume_running_thread`). It sends history to the caller and subscribes the caller **atomically**
   for new updates. Overrides are **ignored** while the thread runs. Pending server requests for the
   thread are **replayed** to the new subscriber (`replay_requests_to_connection_for_thread`).
2. **The thread is not loaded.** The server loads it from the store, takes the writer lock, applies
   the overrides and subscribes the caller. If another process holds the lock, it fails with
   `-32600 thread <id> already has an active writer`.
3. **The thread is closing.** It fails with
   `thread <id> is closing; retry thread/resume after the thread is closed`.

`thread/resume` is how a second client, such as the bridge on a shared server, attaches to a
TUI-owned thread. It is also how Baton re-attaches after reconnecting.

### 3.7 `thread/fork` [BIND, SRC]

```ts
type ThreadForkParams = { threadId: string; lastTurnId?: string | null; beforeTurnId?: string | null /*exp*/;
  path?: string | null /*exp*/; model?, modelProvider?, serviceTier?, cwd?, approvalPolicy?, approvalsReviewer?, sandbox?,
  permissions? /*exp*/, config?, baseInstructions?, developerInstructions?, personality?, ephemeral?: boolean | null,
  threadSource?: string | null, excludeTurns?: boolean /*exp*/, deferGoalContinuation?: boolean /*exp*/ };
type ThreadForkResponse = ThreadStartResponse;   // new thread (forkedFromId = source id)
```

The fork is built from the stored history, so it works while another process runs the source thread.
`lastTurnId` must not point at a turn that is still in progress [SRC]. **Use this for Baton
"takeover" of a thread that another process owns.** It returns a new id, as `AgentAdapter.takeover`
allows. The original keeps running in the TUI or desktop app.

### 3.8 Rename, unsubscribe, unload [BIND, PROBE, README]

```ts
type ThreadSetNameParams = { threadId: string; name: string };     // → {}   emits thread/name/updated {threadId, threadName?}
type ThreadUnsubscribeParams = { threadId: string };               // → { status: "notLoaded" | "notSubscribed" | "unsubscribed" }
```

- An empty name fails with `thread name must not be empty` [PROBE]. Whether `thread/name/set` needs
  the writer lock when another process owns the thread is UNVERIFIED.
- **Unloading** [README 0.146]: a thread stays loaded after its last subscriber leaves. Once it has
  had **no subscribers and no activity for 30 minutes**, the server runs `SessionEnd` hooks and emits
  `thread/status/changed → notLoaded` and `thread/closed {threadId}`. 0.146 has no API to unload a
  thread immediately and no documented key for the delay. Newer docs mention
  `thread_unload_delay_secs`, which is not in 0.146.
- Consequence: a private bridge server keeps the **writer lock** on every thread it loaded for up to
  30 minutes after Baton stops using it. During that window `codex resume <id>` in an embedded TUI
  fails. Mitigation: restart the private app-server once it has no running turns and no subscribed
  phones. On a shared server the problem does not exist, because the TUI attaches instead of competing
  for the lock.

### 3.9 `thread/settings/update` [exp] [BIND]

```ts
type ThreadSettingsUpdateParams = { threadId: string; cwd?; approvalPolicy?; approvalsReviewer?; sandboxPolicy?: SandboxPolicy;
  permissions?: string; model?: string; serviceTier?: string | null; effort?: string; summary?: "auto"|"concise"|"detailed"|"none";
  collaborationMode?: { mode: "plan" | "default"; settings: { model: string; reasoning_effort: string | null; developer_instructions: string | null } };
  multiAgentMode?; personality? };   // → {}   ("Override … for subsequent turns")
```

The server emits `thread/settings/updated {threadId, …ThreadSettings}`. That notification carries
`cwd, approvalPolicy, approvalsReviewer, sandboxPolicy, activePermissionProfile, model, modelProvider,
serviceTier, effort, summary, collaborationMode, multiAgentMode, personality`.

Map `setModel` and `setMode` to this call. The alternative is to stash the values and send them as
`turn/start` overrides, which "apply to this turn and subsequent turns" [BIND].

### 3.10 `turn/start`, `turn/steer`, `turn/interrupt` [BIND, SRC `turn_processor.rs`, README]

**None of these were executed** (they spend tokens).

```ts
type TurnStartParams = {
  threadId: string;
  clientUserMessageId?: string | null;   // echoed back as userMessage.clientId; use it to dedupe the phone's optimistic bubble
  input: UserInput[];
  cwd?, approvalPolicy?, approvalsReviewer?, sandboxPolicy?: SandboxPolicy, model?, serviceTier?,
  effort?: string | null,                // "low"|"medium"|"high"|"xhigh"|"max" (from model/list)
  summary?: "auto"|"concise"|"detailed"|"none" | null,
  personality?, outputSchema?: JsonValue | null,
  collaborationMode?(exp), additionalContext?(exp), environments?(exp), runtimeWorkspaceRoots?(exp),
  permissions?(exp), responsesapiClientMetadata?(exp), multiAgentMode?(deprecated)
};                                       // overrides "apply to this turn and subsequent turns"
type TurnStartResponse = { turn: Turn }; // immediately: {id, items:[], itemsView:"notLoaded", status:"inProgress", error:null, startedAt:null, completedAt:null, durationMs:null}

type UserInput =
  | { type: "text"; text: string; text_elements: { byteRange: { start: number; end: number }; placeholder: string | null }[] }
  | { type: "image"; url: string; detail?: "auto" | "low" | "high" | "original" }   // remote URLs are rejected by turn_processor
  | { type: "localImage"; path: string; detail?: … }
  | { type: "audio"; url: string } | { type: "localAudio"; path: string }
  | { type: "skill"; name: string; path: string } | { type: "mention"; name: string; path: string };

type TurnSteerParams = { threadId: string; clientUserMessageId?: string | null; input: UserInput[];
  expectedTurnId: string;                // required: must equal the active turn id
  additionalContext?(exp); responsesapiClientMetadata?(exp) };
type TurnSteerResponse = { turnId: string };   // no new turn/started; no model/cwd/sandbox/outputSchema overrides

type TurnInterruptParams = { threadId: string; turnId: string };   // → {}  (deferred until TurnAborted)
```

Example input:
`{"id":30,"method":"turn/start","params":{"threadId":"<id>","clientUserMessageId":"baton-7f3a","input":[{"type":"text","text":"<text>","text_elements":[]}]}}`.

- Text input is capped by `MAX_USER_INPUT_TEXT_CHARS`. Above the cap the server returns -32602 with
  `data.input_error_code = "input_too_large"`. The cap's value was not determined.
- `turn/interrupt` with an empty `turnId` is a "startup interrupt" and is acknowledged immediately. For
  a real turn the reply is deferred until the turn aborts. The turn then ends with
  `turn/completed {turn:{status:"interrupted"}}`. [SRC]
- What `turn/start` does while a turn is already active is UNVERIFIED: it is handed to core's
  `submit_user_input`. Baton should do this instead:

```
send(text):
  if activeTurnId (tracked from turn/started / turn/completed):
      try turn/steer {expectedTurnId: activeTurnId}
      on "no active turn to steer"               → turn/start
      on "expected active turn id `a` but found `b`" → retry steer with b
      on "cannot steer a review/compact turn"    → queue; turn/start after turn/completed
  else turn/start
```

### 3.11 Other methods worth knowing [BIND]

| method | params → result | Baton use |
|---|---|---|
| `model/list` | `{cursor?, limit?, includeHidden?}` → `{data: Model[], nextCursor}`. `Model = {id, model, displayName, description, hidden, isDefault, supportedReasoningEfforts:{reasoningEffort, description}[], defaultReasoningEffort, inputModalities, supportsPersonality, serviceTiers:{id,name,description}[], defaultServiceTier, additionalSpeedTiers, upgrade, upgradeInfo, availabilityNux}` | `AgentInfo.models` / `efforts`. Also add the model configured in `config.toml` |
| `config/read` | `{includeLayers?, cwd?}` → `{config, origins, layers}` | read `model`, `model_reasoning_effort`, `approval_policy`, `sandbox_mode`, `notify`, `hooks` (read-only!) |
| `hooks/list` | `{cwds?}` → see §8.1 | report whether Baton hooks are installed and trusted |
| `permissionProfile/list` | → `{data:[{id:":read-only"\|":workspace"\|":danger-full-access", description, allowed}], nextCursor}` | mode list |
| `collaborationMode/list` [exp] | → `{data:[{name, mode:"plan"\|"default", model, reasoning_effort}]}` | Plan mode |
| `account/read` | `{refreshToken?}` → `{account: {type:"apiKey"} \| {type:"chatgpt", email, planType} \| {type:"amazonBedrock",…} \| null, requiresOpenaiAuth}` | "logged in?" Never forward the email |
| `thread/archive` / `thread/unarchive` / `thread/delete` | `{threadId}` → `{}` / `{thread}` / `{}` | not needed. Delete is destructive |
| `thread/compact/start` | `{threadId}` → `{}` | optional "compact" button |
| `thread/metadata/update` | `{threadId, gitInfo?, isPinned?}` → `{thread}` | pin from phone |
| `thread/shellCommand` | `{threadId, command}` → `{}`. Runs **unsandboxed with full access** | do **not** expose |
| `review/start` | `{threadId, target:{type:"uncommittedChanges"} \| {type:"baseBranch",branch} \| {type:"commit",sha,title} \| {type:"custom",instructions}, delivery?: "inline"\|"detached"}` → `{turn, reviewThreadId}` | optional |
| `command/exec` | `{command: string[], cwd?, env?, tty?, streamStdin?, streamStdoutStderr?, timeoutMs?, sandboxPolicy?, …}` → `{exitCode, stdout, stderr}` | not needed |
| `fuzzyFileSearch` | `{query, roots, cancellationToken}` → `{files:[{root, path, match_type, file_name, score, indices}]}` | @-mention picker |
| `skills/list` | `{cwds?, forceReload?}` → `{data:[{cwd, skills:[{name, description, path, scope, enabled,…}], errors}]}` | optional |

---

## 4. Server notifications for a chat UI

### 4.1 Lifecycle and ordering [README 0.146, SRC `bespoke_event_handling.rs`]

```
thread/started {thread}                                   (thread/start or fork; the caller is auto-subscribed)
turn/started {threadId, turn}                             (turn.status "inProgress", items [])
  item/started {threadId, turnId, item, startedAtMs}      (item.status "inProgress" where applicable)
    item/<kind>/delta …                                   (0..n, keyed by itemId == item.id)
    [item/commandExecution/requestApproval  ← server→client request, see §5]
    [serverRequest/resolved {threadId, requestId}]
  item/completed {threadId, turnId, item, completedAtMs}  (final item; authoritative content)
  turn/plan/updated, turn/diff/updated, thread/tokenUsage/updated, account/rateLimits/updated (any time)
  error {error, willRetry, threadId, turnId}              (willRetry:true = stream retry; false = fatal for the turn)
turn/completed {threadId, turn}                           (status completed | interrupted | failed; turn.error set on failure)
thread/status/changed {threadId, status}                  (whenever the derived status flips)
```

The [README] states these rules:

- Every item goes through `item/started` → zero or more deltas → `item/completed`, and the delta
  `itemId` equals `item.id`.
- To build an `agentMessage`, concatenate `item/agentMessage/delta.delta` in arrival order for one
  `itemId`.
- To build a `commandExecution`, append `item/commandExecution/outputDelta` in order. The final item
  carries `aggregatedOutput`, `commandActions`, `status`, `exitCode` and `durationMs`.
- For command and file approvals the order is `item/started` (pending item) → `requestApproval` →
  client decision → `serverRequest/resolved` → `item/completed`. The final status can be `declined` or
  `failed`.

Live ordering of a real turn was **not observed**, because no turns were run (UNVERIFIED in detail).
Always render from `item/completed` when it arrives, and treat deltas as previews.

`turn/completed` [SRC]: the turn is `failed` when an error was recorded and `completed` otherwise.
StreamError emits `error` with `willRetry:true`. A fatal error emits `error` with `willRetry:false`,
then `turn/completed` with `status:"failed"`.

### 4.2 Notification reference (the subset Baton needs) [BIND]

| method | params | Baton handling |
|---|---|---|
| `thread/started` | `{thread: Thread}` | upsert session |
| `thread/status/changed` | `{threadId, status: ThreadStatus}` | session.status |
| `thread/name/updated` | `{threadId, threadName?: string}` | session.title |
| `thread/closed` | `{threadId}` | unloaded → `idle`/history |
| `thread/archived` / `thread/unarchived` / `thread/deleted` | `{threadId}` | hide/show |
| `thread/settings/updated` | `{threadId, …ThreadSettings}` (§3.9) | session.model / mode |
| `thread/tokenUsage/updated` | `{threadId, turnId, tokenUsage:{total: TokenUsageBreakdown, last: TokenUsageBreakdown, modelContextWindow: number\|null}}`; `TokenUsageBreakdown = {totalTokens, inputTokens, cachedInputTokens, cacheWriteInputTokens, outputTokens, reasoningOutputTokens}` | usage; `contextPercent ≈ last.inputTokens / modelContextWindow` (heuristic, UNVERIFIED vs TUI) |
| `turn/started` | `{threadId, turn: Turn}` | turnStartedAt; activeTurnId |
| `turn/completed` | `{threadId, turn: Turn}` | clear activeTurnId; notice `turn_complete` / `error` |
| `turn/plan/updated` | `{threadId, turnId, explanation: string\|null, plan: {step: string, status:"pending"\|"inProgress"\|"completed"}[]}` | todo list (ToolKind `todo`) |
| `turn/diff/updated` | `{threadId, turnId, diff: string}` (aggregated unified diff of the turn) | "changes" sheet |
| `item/started` | `{item: ThreadItem, threadId, turnId, startedAtMs}` | add transcript item (streaming) |
| `item/completed` | `{item: ThreadItem, threadId, turnId, completedAtMs}` | finalize item |
| `item/agentMessage/delta` | `{threadId, turnId, itemId, delta}` | appendDelta |
| `item/plan/delta` | `{threadId, turnId, itemId, delta}` | appendDelta (plan item) |
| `item/reasoning/summaryTextDelta` | `{threadId, turnId, itemId, delta, summaryIndex}` | reasoning preview |
| `item/reasoning/summaryPartAdded` | `{threadId, turnId, itemId, summaryIndex}` | new reasoning paragraph |
| `item/reasoning/textDelta` | `{threadId, turnId, itemId, delta, contentIndex}` | raw reasoning; usually opt out |
| `item/commandExecution/outputDelta` | `{threadId, turnId, itemId, delta}` | live terminal output (throttle) |
| `item/commandExecution/terminalInteraction` | `{threadId, turnId, itemId, processId, stdin}` | show "sent input" |
| `item/fileChange/patchUpdated` | `{threadId, turnId, itemId, changes: FileUpdateChange[]}` | live diff preview |
| `item/fileChange/outputDelta` | deprecated, no longer emitted | ignore |
| `item/mcpToolCall/progress` | `{threadId, turnId, itemId, message}` | tool progress line |
| `serverRequest/resolved` | `{threadId, requestId}` | dismiss approval on phone |
| `hook/started` / `hook/completed` | `{threadId, turnId: string\|null, run: HookRunSummary}`; `HookRunSummary = {id, eventName, handlerType, executionMode, scope, sourcePath, source, displayOrder, status:"running"\|"completed"\|"failed"\|"blocked"\|"stopped", statusMessage, startedAt, completedAt, durationMs, entries:{kind:"warning"\|"stop"\|"feedback"\|"context"\|"error", text}[]}` | system line |
| `error` | `{error: TurnError, willRetry: boolean, threadId, turnId}` | error item / notice |
| `warning` | `{threadId: string\|null, message}` | system line |
| `guardianWarning` | `{threadId, message}` | system line |
| `configWarning` / `deprecationNotice` | `{summary, details\|null, path?, range?}` / `{summary, details\|null}` | log only |
| `model/rerouted` | `{threadId, turnId, fromModel, toModel, reason:"highRiskCyberActivity"}` | system line |
| `account/rateLimits/updated` | `{rateLimits:{limitId, limitName, primary:{usedPercent, windowDurationMins, resetsAt}\|null, secondary, credits:{hasCredits, unlimited, balance}, individualLimit, spendControlReached, planType, rateLimitReachedType}}` | machine-level usage meter |
| `thread/goal/updated` / `thread/goal/cleared` | `{threadId, turnId\|null, goal:{threadId, objective, status:"active"\|"paused"\|"blocked"\|"usageLimited"\|"budgetLimited"\|"complete", tokenBudget, tokensUsed, timeUsedSeconds, createdAt, updatedAt}}` / `{threadId}` | optional |
| `mcpServer/startupStatus/updated` | `{threadId\|null, name, status:"starting"\|"ready"\|"failed"\|"cancelled", error, failureReason}` | log |
| `remoteControl/status/changed` | `{status:"disabled"\|"connecting"\|"connected"\|"errored", serverName, installationId, environmentId}` | opt out |
| `skills/changed`, `app/list/updated`, `fs/changed`, `account/updated`, `thread/realtime/*`, `windows*`, `fuzzyFileSearch/*`, `externalAgentConfig/*`, `command/exec/outputDelta`, `process/*`, `rawResponse*`, `item/autoApprovalReview/*` [UNSTABLE], `model/verification`, `model/safetyBuffering/updated`, `turn/moderationMetadata`, `thread/compacted` (deprecated), `thread/environment/*` | — | ignore |

Suggested `optOutNotificationMethods` (exact names): `remoteControl/status/changed`,
`item/reasoning/textDelta`, `rawResponseItem/completed`, `rawResponse/completed`, `fs/changed`,
`app/list/updated`, `skills/changed`, `fuzzyFileSearch/sessionUpdated`, `fuzzyFileSearch/sessionCompleted`,
and the eight `thread/realtime/*` methods. Keep everything else.

Audience: thread-scoped notifications (`turn/*`, `item/*`, `serverRequest/resolved`) go to connections
**subscribed** to the thread. A connection subscribes through thread/start, thread/resume or
thread/fork [SRC `thread_state.rs`, `outgoing_message.rs`]. `thread/started`, `thread/status/changed`
and `thread/name/updated` are probably broadcast to every connection (UNVERIFIED). On a shared server,
treat any `thread/started` you did not request as a new TUI session.

### 4.3 `ThreadItem` union (complete, 0.146.0) [BIND `v2/ThreadItem.ts`]

```ts
type ThreadItem =
  | { type: "userMessage"; id: string; clientId: string | null; content: UserInput[] }
  | { type: "hookPrompt"; id: string; fragments: { text: string; hookRunId: string }[] }
  | { type: "agentMessage"; id: string; text: string; phase: "commentary" | "final_answer" | null; memoryCitation: { entries: MemoryCitationEntry[]; threadIds: string[] } | null }
  | { type: "plan"; id: string; text: string }
  | { type: "reasoning"; id: string; summary: string[]; content: string[] }
  | { type: "commandExecution"; id: string; pluginId: string | null; scriptPath: string | null;
      command: string; cwd: string; processId: string | null;
      source: "agent" | "userShell" | "unifiedExecStartup" | "unifiedExecInteraction";
      status: "inProgress" | "completed" | "failed" | "declined";
      commandActions: ( { type: "read"; command: string; name: string; path: string }
                      | { type: "listFiles"; command: string; path: string | null }
                      | { type: "search"; command: string; query: string | null; path: string | null }
                      | { type: "unknown"; command: string } )[];
      aggregatedOutput: string | null; exitCode: number | null; durationMs: number | null }
  | { type: "fileChange"; id: string; changes: { path: string; kind: { type: "add" } | { type: "delete" } | { type: "update"; move_path: string | null }; diff: string }[];
      status: "inProgress" | "completed" | "failed" | "declined" }
  | { type: "mcpToolCall"; id: string; server: string; tool: string; status: "inProgress" | "completed" | "failed";
      arguments: JsonValue; appContext: { connectorId; linkId; resourceUri; appName; actionName } | null; mcpAppResourceUri?: string;
      pluginId: string | null; result: { content: JsonValue[]; structuredContent: JsonValue | null; _meta: JsonValue | null } | null;
      error: { message: string } | null; durationMs: number | null }
  | { type: "dynamicToolCall"; id: string; namespace: string | null; tool: string; arguments: JsonValue; status: "inProgress" | "completed" | "failed";
      contentItems: ({ type: "inputText"; text: string } | { type: "inputImage"; imageUrl: string } | { type: "inputAudio"; audioUrl: string })[] | null;
      success: boolean | null; durationMs: number | null }
  | { type: "collabAgentToolCall"; id: string; tool: "spawnAgent" | "sendInput" | "resumeAgent" | "wait" | "closeAgent";
      status: "inProgress" | "completed" | "failed"; senderThreadId: string; receiverThreadIds: string[];
      prompt: string | null; model: string | null; reasoningEffort: string | null;
      agentsStates: { [threadId: string]: { status: "pendingInit" | "running" | "interrupted" | "completed" | "errored" | "shutdown" | "notFound"; message: string | null } } }
  | { type: "subAgentActivity"; id: string; kind: "started" | "interacted" | "interrupted"; agentThreadId: string; agentPath: string }
  | { type: "webSearch"; id: string; query: string;
      action: { type: "search"; query?: string; queries?: string[] } | { type: "open_page"; url?: string } | { type: "find_in_page"; url?: string; pattern?: string } | { type: "other" } | null;
      results: JsonValue[] | null }
  | { type: "imageView"; id: string; path: string }
  | { type: "sleep"; id: string; durationMs: number }
  | { type: "imageGeneration"; id: string; status: string; revisedPrompt: string | null; result: string; savedPath?: string }
  | { type: "enteredReviewMode"; id: string; review: string }
  | { type: "exitedReviewMode"; id: string; review: string }
  | { type: "contextCompaction"; id: string };
```

Redacted real items [PROBE probe3]:

```json
{"type":"commandExecution","id":"exec-<uuid>","pluginId":null,"scriptPath":null,"command":"<text>","cwd":"/Users/<user>/<project>","processId":"23722","source":"unifiedExecStartup","status":"completed","commandActions":[{"type":"unknown","command":"<text>"}],"aggregatedOutput":"<text>","exitCode":0,"durationMs":0}
{"type":"mcpToolCall","id":"exec-<uuid>","server":"codex_apps","tool":"<connector>.<action>","status":"completed","arguments":{"<k>":"<text>"},"appContext":{"connectorId":"<id>","linkId":"<id>","resourceUri":null,"appName":"<text>","actionName":"<text>"},"pluginId":null,"result":{"content":["<…>"],"structuredContent":{"<k>":"<…>"},"_meta":null},"error":null,"durationMs":410}
{"type":"reasoning","id":"rs_<hex>","summary":[],"content":[]}
{"type":"webSearch","id":"call_<x>","query":"<text>","action":{"type":"search","query":null,"queries":["<text>"]},"results":[{"type":"text_result","domain":"<text>","ref_id":"<id>","snippet":"<text>","title":"<text>","url":"<text>"}]}
```

Mapping to Baton `TranscriptItem` / `ToolCall` (`bridge/src/protocol.ts`):

| ThreadItem | Baton kind / ToolKind | title / fields |
|---|---|---|
| userMessage | `user` | join `content[type=text].text`; images → "[image]" |
| agentMessage | `assistant` | `text`. `phase:"commentary"` = interim preamble (render dimmer); `"final_answer"` = answer |
| reasoning | `reasoning` | `summary.join("\n\n")` (empty arrays are common) |
| plan | tool `plan` | `text` |
| commandExecution | tool `shell` (or `read`/`search` when every `commandActions` entry is read/listFiles/search) | `command`; output `aggregatedOutput`; `exitCode`; status: inProgress→running, completed→ok (exitCode≠0 → error), failed→error, declined→denied |
| fileChange | tool `edit` (`write` when every kind is add) | path(s); `diff` = concatenated `changes[].diff` |
| mcpToolCall | tool `mcp` | `server.tool`; error → error |
| dynamicToolCall | tool `other` | `namespace.tool` |
| collabAgentToolCall / subAgentActivity | tool `task` | tool + receiver nicknames |
| webSearch | tool `web` | `query` |
| imageView / imageGeneration | tool `other` | path / "image" |
| sleep | `system` | "waited Ns" |
| enteredReviewMode / exitedReviewMode / contextCompaction / hookPrompt | `system` | label |
| unknown `type` (newer versions) | `system` | "unsupported item" (never crash) |

---

## 5. Server → client requests (approvals and questions)

### 5.1 Semantics shared by every server request [SRC `outgoing_message.rs`, `bespoke_event_handling.rs`, README]

- **Fan-out.** A thread-scoped request goes to **every connection currently subscribed** to that
  thread, all with the same `id`. Only one callback is registered.
- **First answer wins.** The first response settles the request. Later responses are dropped
  ("could not find callback"), and the server sends nothing back for them [PROBE: unknown id ignored].
- **Everyone learns the outcome.** Whatever settles a request, `serverRequest/resolved
  {threadId, requestId}` goes to the thread's subscribers, ordered on the thread listener after the
  request. Use it to dismiss the prompt on the phone when the terminal user answered first, and the
  reverse.
- **No timeout.** A request stays pending until it is answered, the turn transitions, or the process
  dies. The thread shows `status: active` with `waitingOnApproval` or `waitingOnUserInput`.
- **Disconnects.** When a connection closes, its pending requests **stay registered**. They are
  **replayed** to the next connection that subscribes (thread/resume rejoin), so a reconnecting bridge
  sees outstanding approvals again.
- **Turn transitions.** Pending requests are aborted (resolved) on TurnStarted, TurnComplete and
  TurnAborted, so `turn/interrupt` clears them.
- **Error replies.** A JSON-RPC error response, a deserialization failure or a dropped callback is
  handled per type:

  | request | outcome |
  |---|---|
  | command / file approval | denial; the item ends `failed` (turn-transition errors submit nothing) |
  | permissions | an empty turn-scoped grant |
  | requestUserInput | empty answers |
  | MCP elicitation | `cancel` on a turn transition, `decline` otherwise |

- **Missing details.** The request does not always carry enough to render it. File-change approvals
  carry **no diff** and command approvals may omit `command`. Keep a per-thread `itemId → last
  ThreadItem` map fed by `item/started`, `item/fileChange/patchUpdated` and `item/completed`. A replayed
  request can reference an item whose `item/started` this connection never saw. Show what the request
  holds and say the details are missing. Whether `thread/resume` on a running thread returns
  in-progress items is UNVERIFIED.

### 5.2 `item/commandExecution/requestApproval` [BIND]

```ts
type CommandExecutionRequestApprovalParams = {
  threadId: string; turnId: string; itemId: string;
  startedAtMs: number;
  approvalId?: string | null;        // null for normal shell approvals; UUID for zsh-exec-bridge sub-command callbacks (several per itemId)
  environmentId: string | null;
  reason?: string | null;            // e.g. why escalation/network is needed
  networkApprovalContext?: { host: string; protocol: "http" | "https" | "socks5Tcp" | "socks5Udp" } | null;
  command?: string | null; cwd?: string | null;
  commandActions?: CommandAction[] | null;
  additionalPermissions?: AdditionalPermissionProfile | null;           // [exp]
  proposedExecpolicyAmendment?: string[] | null;                        // command prefix to allow from now on
  proposedNetworkPolicyAmendments?: { host: string; action: "allow" | "deny" }[] | null;
  availableDecisions?: CommandExecutionApprovalDecision[] | null;      // [exp] ordered list to present
};
type CommandExecutionRequestApprovalResponse = { decision: CommandExecutionApprovalDecision };
type CommandExecutionApprovalDecision =
  | "accept"                                   // run once                         → core Approved
  | "acceptForSession"                         // and don't ask again this session → ApprovedForSession
  | { acceptWithExecpolicyAmendment: { execpolicy_amendment: string[] } }   // persist an allow rule → ApprovedExecpolicyAmendment
  | { applyNetworkPolicyAmendment: { network_policy_amendment: { host: string; action: "allow" | "deny" } } } // save host rule; "deny" → item declined
  | "decline"                                  // refuse; agent continues another way → Denied("rejected by user"), item declined
  | "cancel";                                  // refuse and stop the turn            → Abort, item declined
```

Wire example (constructed from bindings):

```json
{"id":0,"method":"item/commandExecution/requestApproval","params":{"threadId":"<thread>","turnId":"<turn>","itemId":"<item>","startedAtMs":1796990000000,"approvalId":null,"environmentId":null,"reason":"<text>","command":"<text>","cwd":"/Users/<user>/proj","commandActions":[{"type":"unknown","command":"<text>"}],"proposedExecpolicyAmendment":["npm","test"],"availableDecisions":["accept",{"acceptWithExecpolicyAmendment":{"execpolicy_amendment":["npm","test"]}},"cancel"]}}
{"id":0,"result":{"decision":"accept"}}
{"method":"serverRequest/resolved","params":{"threadId":"<thread>","requestId":0}}
```

The default decision set, when `availableDecisions` is absent, follows core's
`effective_available_decisions` [SRC]:

| request contains | decisions offered |
|---|---|
| network approval context | Approved, ApprovedForSession, NetworkPolicyAmendment(allow) if one was proposed, Abort |
| additional permissions | Approved, Abort |
| anything else | Approved, ApprovedExecpolicyAmendment if one was proposed, Abort |

`decline` is accepted on the wire even when it is not offered.

Baton mapping (`Decision = 'allow' | 'allowAlways' | 'deny'`):

| Baton decision | Codex decision |
|---|---|
| `allow` | `"accept"` |
| `allowAlways` | `{acceptWithExecpolicyAmendment: {execpolicy_amendment: proposedExecpolicyAmendment}}` when a proposal exists (persists a rule in `~/.codex/rules`); otherwise `"acceptForSession"` |
| `deny` | `"decline"` |
| "deny and stop" (extra UI action) | `"cancel"` |

After `cancel` the turn most likely ends with status `interrupted` (UNVERIFIED).

Legacy note: old `ExecCommandApprovalParams` used `command: string[]`. The v2 `command` is a single
display string.

### 5.3 `item/fileChange/requestApproval` [BIND]

```ts
type FileChangeRequestApprovalParams = { threadId: string; turnId: string; itemId: string; startedAtMs: number;
  reason?: string | null;           // e.g. extra write access
  grantRoot?: string | null };      // [UNSTABLE] asks to allow writes under this root for the session
type FileChangeRequestApprovalResponse = { decision: "accept" | "acceptForSession" | "decline" | "cancel" };
```

The diff is in the `fileChange` item: `item/started` with the same `itemId`, `changes[].diff` and
`changes[].kind`. Mapping: allow → `accept`, allowAlways → `acceptForSession`, deny → `decline`.

### 5.4 Error/abort semantics of approvals [SRC]

- `decline` → `ReviewDecision::Denied`. The tool call is rejected, the item ends `declined`, and the
  agent **keeps working** (it tries another approach).
- `cancel` → `ReviewDecision::Abort`. The item ends `declined` and the agent **stops** until the user's
  next instruction.
- An error response is treated as a denial. Do not reply with an error to mean "ask later". Simply
  leave the request unanswered: it waits forever.

### 5.5 `item/permissions/requestApproval` [BIND]

This request appears when the model calls the request-permissions tool (feature
`request_permissions_tool`, off here) or a granular `request_permissions` policy applies.

```ts
type PermissionsRequestApprovalParams = { threadId: string; turnId: string; itemId: string; environmentId: string | null;
  startedAtMs: number; cwd: string; reason: string | null;
  permissions: { network: { enabled: boolean | null } | null;
                 fileSystem: { read: string[] | null; write: string[] | null; globScanMaxDepth?: number;
                               entries?: { path: { type: "path"; path: string } | { type: "glob_pattern"; pattern: string } | { type: "special"; value: string };
                                           access: "read" | "write" | "deny" }[] } | null } };
type PermissionsRequestApprovalResponse = {
  permissions: { network?: { enabled: boolean | null }; fileSystem?: { read?: string[]; write?: string[]; entries?: … } }; // what you GRANT (subset)
  scope: "turn" | "session";
  strictAutoReview?: boolean;
};
```

To deny, reply `{"permissions":{},"scope":"turn"}` (an empty grant). An error reply has the same effect.

### 5.6 `item/tool/requestUserInput` (agent asks the user a question) [BIND]

```ts
type ToolRequestUserInputParams = { threadId: string; turnId: string; itemId: string;
  questions: { id: string; header: string; question: string; isOther: boolean; isSecret: boolean;
               options: { label: string; description: string }[] | null }[];
  autoResolutionMs: number | null };      // server may auto-resolve after this many ms (the bridge should show a countdown)
type ToolRequestUserInputResponse = { answers: { [questionId: string]: { answers: string[] } } };
```

This maps to the Baton `Approval{kind:'question', questions}`. Send selected option labels, or free
text when `isOther`. Never log answers to questions with `isSecret: true`.

### 5.7 `mcpServer/elicitation/request` [BIND]

```ts
type McpServerElicitationRequestParams = { threadId: string; turnId: string | null; serverName: string } & (
  | { mode: "form"; _meta: JsonValue | null; message: string; requestedSchema: McpElicitationSchema }   // MCP 2025-11-25 form schema
  | { mode: "openai/form"; … }                   // only with capabilities.mcpServerOpenaiFormElicitation
  | { mode: "url"; _meta: JsonValue | null; message: string; url: string; elicitationId: string });
type McpServerElicitationRequestResponse = { action: "accept" | "decline" | "cancel"; content: JsonValue | null; _meta: JsonValue | null };
```

`McpElicitationSchema = {type:"object", properties:{[k]: string|number|boolean|enum schema}, required?}`.
For Baton v1, render `form` as a simple question card or reply `decline`. Never open `url`-mode links
automatically: show the URL and let the user decide.

### 5.8 Requests the bridge must answer even though it has no UI for them

| method | when it appears | correct reply |
|---|---|---|
| `item/tool/call` (`DynamicToolCallParams = {threadId, turnId, callId, namespace\|null, tool, arguments}`) | only if the bridge registered `dynamicTools` on thread/start | `{contentItems:[{type:"inputText", text}], success}`. Baton should not register dynamic tools |
| `account/chatgptAuthTokens/refresh` (`{reason:"unauthorized", previousAccountId?}`) | only when the client logged in with externally supplied ChatGPT tokens (`account/login/start` in that mode) | Baton never does that. Reply with a JSON-RPC error |
| `attestation/generate` (`{}` → `{token}`) | only if `capabilities.requestAttestation: true` | keep the capability false |
| `currentTime/read` [exp] (`{threadId}` → `{currentTimeAt}`) | sent to the subscribed client when the clock tool needs client time (UNVERIFIED trigger) | `{"currentTimeAt": <whole Unix seconds>}`, e.g. `{"currentTimeAt": Math.floor(Date.now()/1000)}` |
| `execCommandApproval` / `applyPatchApproval` (legacy v1) | not used by v2 threads | `{decision: ReviewDecision}`, where `ReviewDecision = "approved" \| {approved_execpolicy_amendment:{proposed_execpolicy_amendment}} \| "approved_for_session" \| {network_policy_amendment:{network_policy_amendment}} \| {denied:{rejection}} \| "timed_out" \| "abort"` |

Anything unknown: reply `{"id":<id>,"error":{"code":-32601,"message":"unsupported by baton"}}` so the
turn does not hang.

### 5.9 Unanswered and cancellation summary

| situation | outcome |
|---|---|
| Nobody answers | The turn blocks indefinitely and the thread shows `active` + `waitingOnApproval`. Nothing times out. |
| The phone wants to retract its prompt | There is no "withdraw" message. Answer it (`decline`/`cancel`) or interrupt the turn. |
| Another client answered first | You receive `serverRequest/resolved {requestId}`. Dismiss the prompt and ignore late taps (a late reply is harmless and ignored). |
| `turn/interrupt` | Every pending request for the turn is resolved, `serverRequest/resolved` goes out for each, the turn completes `interrupted`, and the items end `declined` or `failed`. |
| The client disconnects | Requests stay pending and are replayed to the next subscriber. |
| The app-server exits | The turn is lost. The rollout keeps whatever was persisted (a later `thread/resume` reloads history; the turn is not continued). |

---

## 6. Threads owned by other processes: discovery, source detection, liveness

### 6.1 What `thread/list` sees [PROBE, SRC]

`thread/list` reads the state DB `~/.codex/state_5.sqlite`, and by default also scans and repairs from
the rollout JSONL files. That DB is shared by every Codex process on the machine using the same
`CODEX_HOME`, so a private bridge app-server sees all of these:

- threads from terminal TUIs, both the current 0.146 and older versions;
- threads from the desktop app (0.176-alpha, its own app-server);
- `codex exec` threads (none exist here, so this is UNVERIFIED live; it follows from the shared store);
- sub-agent threads;
- archived threads (`archived: true`).

It does **not** see ephemeral threads, or threads under another `CODEX_HOME`.

### 6.2 Origin detection

| creator | `thread.source` | rollout `session_meta.originator` | Baton `origin` |
|---|---|---|---|
| terminal `codex` TUI, embedded app-server (default today) | `"cli"` | `"codex-tui"` | `cli` |
| older CLI builds | `"cli"` | `"codex_cli_rs"` | `cli` |
| Codex desktop app (ChatGPT.app) | `"vscode"` | `"Codex Desktop"` | `desktop` |
| VS Code extension | `"vscode"` | `"codex_vscode"` | `ide` |
| `codex exec` | `"exec"` | UNVERIFIED | `exec` |
| **threads Baton creates through `codex app-server`** | `"vscode"` [SRC: CLI passes `SessionSource::VSCode`] | UNVERIFIED (see note) | `baton` (**track the ids yourself**) |
| TUI attached to a shared server (LocalDaemon, §7.6) | UNVERIFIED (`"vscode"` from the server default, or `"cli"`) | UNVERIFIED (probably `"codex-tui"`) | `cli` (learn it from the live `thread/started` + clientInfo) |
| sub-agents | `{subAgent:{thread_spawn:{parent_thread_id,…}}}` / `{subAgent:{other:"guardian"}}` / `"review"`… | parent's originator | fold under the parent |

Other useful signals:

- `cliVersion`: a 0.176-alpha thread is almost certainly a desktop thread.
- `gitInfo`, `cwd` and `agentRole` are also available.

Note (inference, UNVERIFIED): every observed `originator` equals the `clientInfo.name` that the
creating client sends (`codex-tui`, `Codex Desktop`, `codex_vscode`). If that holds, Baton-created
threads will carry Baton's own `clientInfo.name`, a second way to recognize them. The value can only be
read from the rollout's first line, because `thread/list` does not expose `originator`.

### 6.3 Is a thread live in another process? [SRC `thread-store/src/local/writer_lock.rs`, PROBE]

- **Writer locks.** `~/.codex/thread-writer-locks/<threadId>.lock` is created and held with an
  exclusive `File::try_lock()` (flock) by the process that has the thread open for writing. The file is
  **deleted** when the guard drops on a clean unload. A crash leaves an *unheld* file behind, and codex
  removes stale unheld files later. `.coordination.lock` is a short-lived mutex inside the same
  directory: ignore it.
- **The holder decides liveness, not the file.** Use `lsof`. Do not call `flock()` yourself: a probe
  that races codex can cause a spurious "already has an active writer" error in codex.

  ```
  $ lsof -F pcn -- ~/.codex/thread-writer-locks/*.lock     # 0.28 s wall for 4 files [PROBE]
  p65699            ← pid
  ccodex            ← command
  f17               ← fd
  n01a2648b-….lock  ← lock file (thread id)
  f38
  n01a26135-….lock
  ```

  Classify the pid with `ps -o args= -p <pid>`:

  | process | meaning |
  |---|---|
  | `…/ChatGPT.app/…/codex … app-server …` | desktop app |
  | the bridge's own server pid | managed by Baton |
  | `codex` or `codex resume …` with a TTY | terminal TUI |
  | `codex exec …` | exec |

- **What a held lock means.** "Loaded for writing somewhere": the thread is open, not necessarily busy.
  The desktop app held 4 locks while idle. One of those ids was unknown to both `thread/list` and
  `thread/read` (a new thread with no rollout yet). [PROBE]
- **Running or idle.** For a thread whose lock another process holds, tail its rollout. The latest
  `task_started` with no matching `task_complete`/`turn_aborted` for its `turn_id` means **running**.
  Otherwise it is **idle**. Approval waits are invisible in rollouts; see §8 for using hooks to detect
  them.
- **No holder** means the thread is not open anywhere. Show `history`, or `ended` if a turn was cut off
  (a `task_started` with no terminal event and no holder means the process died mid-turn).
- **Fast change detection.** `fs.watch(~/.codex/thread-writer-locks)` (files appear and disappear) plus
  `fs.watch` on today's `~/.codex/sessions/YYYY/MM/DD/` directory. Poll `thread/list` with
  `useStateDbOnly:true` every 10 to 30 s as a backstop.

### 6.4 What a bridge-owned app-server can do with a thread another process owns

| operation | result |
|---|---|
| `thread/list`, `thread/read` (no turns), `thread/turns/list`, `thread/items/list` | works [PROBE, a live desktop thread] |
| `thread/resume` | `-32600 thread <id> already has an active writer` [SRC/README] (not run) |
| `thread/archive`, `thread/delete` | same conflict error [README] |
| `turn/start`, `turn/steer`, `turn/interrupt` | fail: the thread is not loaded in this process (`thread not found`/`thread not loaded`) [SRC] |
| `thread/fork` | works: new thread from the stored history [SRC] |
| `thread/name/set` | UNVERIFIED |
| answering its approvals | impossible over JSON-RPC (they go to that process's own clients). Only a `PermissionRequest` hook (§8.4) can |

Once the other process **releases** the lock, `thread/resume` takes the thread over in place with the
same id. A TUI releases the lock when it exits. The desktop app unloads after inactivity (the 0.146
README says 30 minutes; the desktop's 0.176 may differ).

---

## 7. Observing terminal sessions live

### 7.1 Options

| approach | live deltas | approvals from phone | steer / interrupt | prerequisites | verdict |
|---|---|---|---|---|---|
| **A. Shared app-server on the default control socket.** The TUI auto-attaches (LocalDaemon) | yes | yes (fan-out, first wins) | yes | the bridge runs `codex app-server --listen unix://`; the TUI is started *after* it | **best fidelity**; opt-in (§9.1) |
| B. Explicit `codex --remote unix://<sock>` | yes | yes | yes | the user changes how they launch codex | same as A, explicit |
| C. Rollout tailing | no (completed items only) | no | no | none (read-only) | **always on**, for embedded TUIs and the desktop app |
| D. Hooks (`PermissionRequest`, `Stop`, `SessionStart`, `UserPromptSubmit`) | no | **yes, PermissionRequest allow/deny** | no | user-trusted hooks.json | opt-in for away mode |
| E. Legacy `notify` | no (turn end only) | no | no | edits `config.toml` (already in use by Computer Use) | **don't** |
| F. `codex remote-control` (ChatGPT cloud relay pairing) | n/a | n/a | n/a | OpenAI account relay | out of scope for Baton (not a local API) |
| G. Read sqlite directly (`state_5.sqlite`, `thread_history_1.sqlite`) | no | no | no | — | **don't**: private schema, WAL races. Use the app-server instead |

### 7.2 Rollout files (`~/.codex/sessions`) [SRC `rollout/src/policy.rs`, `compression.rs`, PROBE]

**Location and name:** `~/.codex/sessions/YYYY/MM/DD/rollout-YYYY-MM-DDTHH-MM-SS-<threadId>.jsonl`.
The date in the name is local time; the thread id is a UUIDv7.

**Compression:**

- A background worker zstd-compresses rollouts that are **at least 7 days old** (mtime) and no longer
  referenced. It writes `<name>.jsonl.zst` (level 3), verifies it, then deletes the `.jsonl`. It runs at
  most once per 6 hours, guarded by the marker `~/.codex/.tmp/rollout-compression.lock`.
- Writers turn a `.zst` back into `.jsonl` before appending (`materialize_rollout_for_append`). Readers
  try `.jsonl` first, then `.jsonl.zst`.
- So a **live** thread always has a plain `.jsonl`. A thread resumed after a week turns from `.zst` back
  into `.jsonl`.
- Node: `zlib.zstdDecompressSync(buf)` (Node 25 verified).
- Here 97 of 100 active rollouts are `.zst`.

**Line format** (`RolloutLine`), observed in every version on this machine, 0.98 to 0.176:

```json
{"timestamp":"2026-12-11T12:00:00.000Z","ordinal":42,"type":"<rollout item type>","payload":{…}}
```

- `timestamp` is ISO-8601 UTC with milliseconds.
- `ordinal` is a per-file line counter (0, 1, 2, …). It was present on line 0 in every version sampled.
- Recent versions add an optional top-level `"metadata"` object (`client_authored`, `user_input_order`,
  …). Ignore it.

Top-level `type` values counted over 161 files [PROBE]:

| type | count |
|---|---|
| `response_item` | 53,693 |
| `event_msg` | 39,710 |
| `turn_context` | 5,513 |
| `token_usage_record` | 2,422 (newer versions) |
| `session_meta` | 164 (**can appear more than once per file**: use the first) |
| `world_state` | 153 |
| `compacted` | 72 |
| `inter_agent_communication_metadata` | 34 |

`event_msg.payload.type` counts: `token_count` 17,146; `item_completed` 16,059; `agent_reasoning`
1,766; `task_started` 1,503; `task_complete` 1,460; `agent_message` 748; `thread_settings_applied` 631;
`user_message` 313; `turn_aborted` 40 (all `reason:"interrupted"`); `context_compacted` 23;
`raw_response_completed` 20; `thread_rolled_back` 1.

**Persistence policy** [SRC policy.rs] decides what a tailer can and cannot see:

- **Always persisted:** `session_meta`, `turn_context`, `compacted`, `world_state`, inter-agent
  communication, and these response items: message, agent_message, reasoning, function/custom/tool
  calls and outputs, web_search_call, image_generation_call, compaction. Plus these events:
  `task_started`, `task_complete`, `turn_aborted`, `token_count`, `thread_goal_updated`,
  `thread_rolled_back`, `thread_settings_applied`.
- **`item_completed`:** written for **every** item in `paginated` threads. In `legacy` threads only Plan
  and Sleep items get it.
- **Legacy-thread-only events:** `user_message`, `agent_message`, `agent_reasoning`,
  `entered/exited_review_mode`, `patch_apply_end`, `context_compacted`, `mcp_tool_call_end`,
  `web_search_end`, `image_generation_end`, `sub_agent_activity`. Older threads (for example 0.98) have
  these instead of `item_completed`.
- **Never persisted:** `item_started`, all deltas (agent message, reasoning, command output), exec
  begin/end, **approval requests**, plan updates/deltas, errors, warnings, stream errors, hook events.

What the payloads look like. These are field sets, the union across the versions present; values here
are placeholders:

```jsonc
// first line
{"type":"session_meta","payload":{"id":"<thread>","session_id":"<thread>","timestamp":"…","cwd":"/Users/<user>/proj",
  "originator":"codex-tui","cli_version":"0.146.0","source":"cli","thread_source":"user","model_provider":"openai",
  "history_mode":"paginated","base_instructions":{"text":"<text>"},"git":{"commit_hash":"<sha>","branch":"<b>","repository_url":"<url>"},
  /* optional: forked_from_id, parent_thread_id, agent_nickname, agent_role, agent_path, dynamic_tools, context_window,
     multi_agent_version, runtime_workspace_roots, subagent_history_start_ordinal, account_scoped, creator_* */ }}
// per turn: effective settings (source for "model / mode" of an observed thread)
{"type":"turn_context","payload":{"turn_id":"<turn>","cwd":"…","model":"<model>","effort":"medium","summary":"auto",
  "approval_policy":"on-request","sandbox_policy":{…},"approvals_reviewer":"user","permission_profile":…,"collaboration_mode":{…},
  "personality":"pragmatic","timezone":"…","current_date":"…", /* + instructions fields: private */ }}
{"type":"event_msg","payload":{"type":"task_started","turn_id":"<turn>","started_at":1796990000,"model_context_window":258400,"collaboration_mode_kind":"default"}}   // seconds; kind "default"|"plan"
{"type":"event_msg","payload":{"type":"item_completed","thread_id":"<thread>","turn_id":"<turn>","started_at_ms":1796990000100,"completed_at_ms":1796990000123,"item":{"type":"UserMessage","id":"item-1","client_id":null,"content":[{"type":"text","text":"<text>","text_elements":[]}]}}}
{"type":"event_msg","payload":{"type":"token_count","info":{"total_token_usage":{"input_tokens":0,"cached_input_tokens":0,"cache_write_input_tokens":0,"output_tokens":0,"reasoning_output_tokens":0,"total_tokens":0},"last_token_usage":{…same keys…},"model_context_window":258400},"rate_limits":null}}
{"type":"event_msg","payload":{"type":"task_complete","turn_id":"<turn>","last_agent_message":"<text>","started_at":1796990000,"completed_at":1796990017,"duration_ms":16871,"time_to_first_token_ms":900}}
{"type":"event_msg","payload":{"type":"turn_aborted","turn_id":"<turn>","reason":"interrupted","started_at":…,"completed_at":…,"duration_ms":…}}   // reasons: interrupted|replaced|review_ended|budget_limited
{"type":"event_msg","payload":{"type":"thread_settings_applied","thread_id":"<thread>","thread_settings":{"model":"<model>","model_provider_id":"openai","service_tier":…,"approval_policy":…,"approvals_reviewer":…,"permission_profile":…,"active_permission_profile":{"id":…},"cwd":…,"reasoning_effort":…,"personality":…,"collaboration_mode":{…}}}}
```

Units: `task_*`/`turn_aborted` `started_at`/`completed_at` are Unix **seconds**. `item_completed`
`*_at_ms` are **milliseconds**; ten rows had `0`, so treat 0 as unknown. A `task_started` without
`model_context_window` happened 21 times.

**`item_completed.item` is the core `TurnItem`, not the app-server `ThreadItem`.** Its variant names
are PascalCase and its fields snake_case, so translate. Field sets observed across versions:

| TurnItem `type` | fields | → ThreadItem |
|---|---|---|
| `UserMessage` | id, client_id, content (`[{type:"text",text,text_elements}` \| `{type:"local_image",…}]`) | userMessage |
| `AgentMessage` | id, content (`[{type:"Text",text}]`), phase (`commentary`/`final_answer`/null), delivery?, questions? | agentMessage (`text` = join content Text) |
| `Reasoning` | id, summary_text[], raw_content[] | reasoning (summary/content) |
| `Plan` | id, text | plan |
| `CommandExecution` | id, command (**string[] argv**), cwd, parsed_cmd, source (`"unified_exec_startup"`…), status (`completed`/`failed`/…), exit_code, duration (`{secs,nanos}`), aggregated_output, stdout, stderr, formatted_output, process_id, plugin_id, script_path | commandExecution (`command` = shell-join argv; `durationMs` = secs*1000+nanos/1e6) |
| `FileChange` | id, changes (**map path → `{type:"add",content}` \| `{type:"delete",content}` \| `{type:"update",unified_diff,move_path}`**), status, stdout, stderr | fileChange (`diff` = unified_diff, or synthesize from content) |
| `McpToolCall` | id, server, tool, arguments, status, result, duration, connectorId, appName, actionName, linkId, pluginId, environmentId, readOnlyHint (camelCase!) | mcpToolCall |
| `WebSearch` | id, query, action, results | webSearch |
| `ImageView` | id, path | imageView |
| `SubAgentActivity` | id, kind, agent_thread_id, agent_path, model, reasoning_effort | subAgentActivity |
| `ContextCompaction` | id | contextCompaction |
| `Extension` (newer versions) | id, kind (e.g. `"clock.sleep"`, `"web.search"`), status, … | sleep / webSearch / other |
| `HookPrompt`, `DynamicToolCall`, `CollabAgentToolCall`, `ImageGeneration`, `EnteredReviewMode`, `ExitedReviewMode` | from [SRC] items.rs (not observed) | same-named ThreadItem |

**Tailing algorithm:**

```
on new/changed rollout path P for thread T:
  if P endsWith .zst → history only (not live); read with zstdDecompressSync once
  keep {offset, partial} per file; read appended bytes; split on "\n"; keep the trailing partial line
  for each line: JSON.parse (skip on failure: the writer may be mid-line)
    session_meta (first only)   → origin/cwd/cliVersion/git
    turn_context                → model/effort/approval/sandbox for the session header
    event_msg.task_started      → status running, turnStartedAt = started_at
    event_msg.item_completed    → hub.addItem(translate(item)) (dedupe by item.id)
    event_msg.token_count       → usage (info may be null)
    event_msg.task_complete     → status idle; notice turn_complete (last_agent_message → private: only show on phone)
    event_msg.turn_aborted      → status idle; notice "interrupted"
    event_msg.thread_rolled_back→ reload transcript via thread/turns/list
    compacted / context_compacted → system item "context compacted"
    legacy user_message/agent_message/agent_reasoning (old threads) → translate likewise
    anything else               → ignore
  if file shrinks or inode changes (re-materialized from .zst) → reset offset, reload via thread/turns/list
```

Watch out: the *paginated* history API (`thread/turns/list`) reads a projection DB
(`thread_history_1.sqlite`). How quickly another process's writes reach that projection is UNVERIFIED.
For live updates trust the rollout. For initial and paged history use `thread/turns/list`.

### 7.3 `session_index.jsonl` [PROBE]

`~/.codex/session_index.jsonl` holds 132 lines. It is append-only, and each line is
`{"id":"<thread>","thread_name":"<text>","updated_at":"YYYY-MM-DDTHH:MM:SS.ffffff"}` (no timezone).
Later lines win. It only matters for titles, and `thread/list` already returns `name`. A companion
`session_index.jsonl.lock` exists. **Not needed by Baton.**

### 7.4 `archived_sessions/` [PROBE]

`~/.codex/archived_sessions/` is flat, with 40 files here, all `.jsonl.zst`. Archived threads appear in
`thread/list {archived:true}` with full `Thread` objects. Baton can ignore archives, or show them
read-only.

### 7.5 Other files (reference only; don't read or write)

| path | content |
|---|---|
| `state_5.sqlite` | `threads` table (id, rollout_path, created_at, updated_at, source, model_provider, cwd, title, sandbox_policy, approval_mode, tokens_used, archived, git_*, cli_version, first_user_message, agent_*, model, reasoning_effort, thread_source, preview, recency_at, history_mode, name, is_pinned, originator, …). Backs `thread/list` |
| `thread_history_1.sqlite` | `thread_turns`, `thread_items`, `thread_history_projection_state`. Backs paginated history |
| `logs_2.sqlite`, `goals_1.sqlite`, `memories_1.sqlite`, `queue_1.sqlite` | logs, goals, memories, queue |
| `.codex-global-state.sqlite`, `sqlite/codex.db` | desktop app state (automations, inbox, local thread catalog) |
| `history.jsonl`, `transcription-history.jsonl`, `dictation-history` | **private prompt history: never read** |
| `auth.json` | **credentials: never read** |
| `rules/` | execpolicy rules written by `acceptWithExecpolicyAmendment` |
| `ipc/ipc.sock` | no current owner (lsof). Purpose unknown; not part of app-server |
| `thread-writer-locks/` | §6.3 |
| `app-server-control/` | §7.6 |

### 7.6 Daemon, control socket, proxy, `--remote`, remote-control [SRC `tui/src/lib.rs`, `app-server-daemon`, PROBE]

**How the 0.146 TUI picks its backend.** This comes from tui/src/lib.rs; the code was read, but a TUI
was not launched against a socket.

1. `--remote <ADDR>` given (`ws://host:port` with an explicit port and path `/`, `wss://…`,
   `unix://`, `unix://PATH`; add `--remote-auth-token-env VAR` for ws auth): connect to that server.
2. Otherwise, if the **default control socket** (`$CODEX_HOME/app-server-control/app-server-control.sock`)
   exists and accepts a connection within ~50 ms, **and** daemon reuse is allowed: connect to it
   (**LocalDaemon**). Reuse is disallowed when any of these hold:
   - `-c` overrides were given;
   - user config is ignored;
   - `--strict-config` was given;
   - a non-replayable launch override was given, such as `--dangerously-bypass-hook-trust`.

   Which other flags count as non-replayable is UNVERIFIED.
3. Otherwise run an **embedded** in-process app-server (session source `cli`, clientInfo name
   `codex-tui`). This is what happens on this machine today.

In LocalDaemon or Remote mode, `codex resume <id>` is "persistent": it attaches to the already-running
thread and ignores resume overrides. Phone and terminal can therefore hand a live thread back and forth.

**Managed daemon.** `codex app-server daemon <bootstrap [--remote-control] | start | restart | stop |
version | enable-remote-control | disable-remote-control>`:

- It is designed for exactly this purpose: one background app-server on the control socket. State lives
  in `$CODEX_HOME/app-server-daemon/` (settings.json, app-server.pid, app-server-updater.pid,
  daemon.lock, app-server.stderr.log).
- Lifecycle commands print JSON:
  `{status: "alreadyRunning"|"started"|"restarted"|"stopped"|"notRunning"|"running", backend:"pid", pid, managedCodexPath, managedCodexVersion, socketPath, cliVersion, appServerVersion}`.
- Readiness is probed every 50 ms for up to 10 s. `bootstrap` also starts an hourly updater, and none of
  this survives a reboot.
- **On this machine `daemon start` fails:**
  `Error: managed standalone Codex install not found at $CODEX_HOME/packages/standalone/current/codex … Install it with: curl -fsSL https://chatgpt.com/codex/install.sh | sh`.
  It needs OpenAI's standalone installer, and the Homebrew build does not provide it. [PROBE, throwaway home]
- **Equivalent without the managed install:** run `codex app-server --listen unix://` under bridge or
  launchd supervision. It binds the same default socket, and both `daemon version` and the TUI's
  LocalDaemon probe accept it [PROBE probe10 for the socket and `daemon version`; the TUI part is from
  source].

**Proxy.** `codex app-server proxy [--sock PATH]` is a byte pipe from stdio to the control socket, so
the client still speaks WebSocket (§2.1).

**Remote control.** `codex remote-control [--json] start|stop|pair` and the experimental
`remoteControl/*` methods pair the app-server with ChatGPT's cloud relay. `remote_control` is
`removed/false` in features here, and the startup notification says `"status":"disabled"`. Not useful
for Baton.

### 7.7 Can a client of the shared server see and steer TUI threads?

**Yes, when the TUI is attached to that server (LocalDaemon or `--remote`):**

- The TUI's threads live in the shared process. `thread/loaded/list` returns them, and their
  `thread/status/changed` events are real.
- The bridge calls `thread/resume {threadId}` on a running thread and is **rejoined**: it gets history
  and is subscribed atomically, its overrides are ignored, and pending approvals are replayed.
- From then on the bridge receives every `item/*` and `turn/*` notification, can `turn/steer` and
  `turn/interrupt`, and receives the same approval requests as the TUI. The first answer wins, and both
  sides get `serverRequest/resolved`. Whether the TUI's own approval overlay closes on
  `serverRequest/resolved` is UNVERIFIED (0.146 TUI behavior). This is from [SRC], not live-tested.
- New TUI sessions appear as a `thread/started` from another connection. That is UNVERIFIED (broadcast
  audience); as a fallback, poll `thread/loaded/list` every few seconds.

**No, when the TUI is embedded.** That is the default on this machine and stays so whenever the socket
did not exist when the TUI started. Those threads are only observable (§6, §7.2).

**Never for desktop app threads.** The desktop runs its own private stdio app-server, 0.176.

Risks of the shared-server mode (all UNVERIFIED, decide with the user):

- Commands run by an attached TUI's agent execute inside the **app-server's process environment**
  (the bridge's or launchd's env, PATH and so on), not the terminal's shell environment. Only `cwd`
  comes from the TUI.
- When the shared server stops, attached TUIs lose their backend.
- A TUI started with `-c` flags silently falls back to embedded mode.
- The server version is fixed by the binary the bridge launches. TUIs of other versions connect to it,
  with possible protocol skew.

---

## 8. Hooks and `notify`

### 8.1 `hooks/list` [BIND, PROBE probe4/probe8]

```ts
type HooksListParams = { cwds?: string[] };                 // effective config per cwd (project hooks need a trusted project)
type HooksListResponse = { data: { cwd: string; hooks: HookMetadata[]; warnings: string[]; errors: { path: string; message: string }[] }[] };
type HookMetadata = {
  key: string;                       // "<sourcePath>:<event_snake>:<groupIndex>:<handlerIndex>"
  eventName: "preToolUse" | "permissionRequest" | "postToolUse" | "preCompact" | "postCompact" | "sessionStart"
           | "sessionEnd" | "userPromptSubmit" | "subagentStart" | "subagentStop" | "stop";
  handlerType: "command" | "prompt" | "agent";
  matcher: string | null; command: string | null;
  timeoutSec: number;                // ts-rs types it `bigint`; on the wire it is a plain JSON number
  statusMessage: string | null; additionalContextLimit: number | null;
  sourcePath: string;
  source: "system" | "user" | "project" | "mdm" | "sessionFlags" | "plugin" | "cloudRequirements" | "cloudManagedConfig"
        | "legacyManagedConfigFile" | "legacyManagedConfigMdm" | "unknown";
  pluginId: string | null; displayOrder: number; enabled: boolean; isManaged: boolean;
  currentHash: string;               // "sha256:<hex>"
  trustStatus: "managed" | "untrusted" | "trusted" | "modified";
};
```

On the real `~/.codex` the response was `{"data":[{"cwd":"<home>","hooks":[],"warnings":[],"errors":[]}]}`:
the user has **no hooks**.

A throwaway `CODEX_HOME` with a sample `hooks.json` (PermissionRequest, async Stop, SessionStart)
returned this [PROBE probe8, redacted]:

```json
{"data":[{"cwd":"<CODEX_HOME>","hooks":[
  {"key":"<CODEX_HOME>/hooks.json:permission_request:0:0","eventName":"permissionRequest","handlerType":"command",
   "matcher":"Bash|apply_patch","command":"/usr/bin/true baton-permission","timeoutSec":120,
   "statusMessage":"Waiting for approval on phone","additionalContextLimit":null,"sourcePath":"<CODEX_HOME>/hooks.json",
   "source":"user","pluginId":null,"displayOrder":0,"enabled":true,"isManaged":false,
   "currentHash":"sha256:bd70…d3e9","trustStatus":"untrusted"},
  {"key":"<CODEX_HOME>/hooks.json:session_start:0:0","eventName":"sessionStart","handlerType":"command","matcher":"startup|resume",
   "command":"/usr/bin/true baton-session-start","timeoutSec":600, "…":"…","displayOrder":1,"trustStatus":"untrusted"}],
 "warnings":["skipping async hook in <CODEX_HOME>/hooks.json: async hooks are not supported yet"],"errors":[]}]}
```

Verified facts:

- **`"async": true` hooks are skipped in 0.146**, with that warning. Every hook is synchronous, so a
  Stop hook delays the end of the turn until it exits.
- When `timeout` is absent, `timeoutSec` is **600**.
- The trust state lives in `config.toml` as
  `[hooks.state."<key>"] trusted_hash = "sha256:<currentHash>"` (optional `enabled = false`):

  | state | `trustStatus` |
  |---|---|
  | no entry | `untrusted` |
  | hash matches | `trusted` |
  | hash differs | `modified` |

  That is all from [PROBE] in the throwaway home. **Changing the hook's definition (its command string,
  for instance) invalidates trust**, so keep the hook command stable and put the logic in the bridge.
- Only `trusted` and `managed` hooks run [README]. The user grants trust in the TUI with `/hooks`, or
  per invocation with `codex --dangerously-bypass-hook-trust`. The README says to disable a hook by
  upserting `hooks.state.<key>.enabled=false` with `config/batchWrite`. Baton must **not** write trust
  entries on its own: that bypasses a user security decision and edits the user's config. Show the user
  the hook and let them approve it in `/hooks`.

### 8.2 Where hooks come from [SRC hooks, DOCS]

| location | notes |
|---|---|
| `~/.codex/hooks.json` | user; the key embeds the absolute path |
| `<repo>/.codex/hooks.json` | project; only for trusted projects. For linked git worktrees, read from the root checkout's `.codex/` |
| `/etc/codex/hooks.json` | system |
| a `[hooks]` table in any `config.toml` layer | same schema as hooks.json |
| plugin hooks | `pluginId` is set |
| managed requirements / MDM | `isManaged: true`, `trustStatus: "managed"`; cannot be configured |

hooks.json schema (Claude-Code-compatible shape):

```json
{
  "hooks": {
    "PermissionRequest": [
      { "matcher": "Bash|apply_patch",
        "hooks": [ { "type": "command", "command": "/Users/<user>/.baton/bin/baton-hook codex permission-request",
                     "timeout": 300, "statusMessage": "Waiting for approval on your phone" } ] }
    ],
    "SessionStart": [ { "matcher": "startup|resume", "hooks": [ { "type": "command", "command": "/Users/<user>/.baton/bin/baton-hook codex session-start", "timeout": 5 } ] } ]
  }
}
```

- `matcher` is a regex on the tool name for tool events: `Bash` for shell, `apply_patch` for patches,
  `mcp__<server>__<tool>` for MCP. For SessionStart it matches the session source.
- Handler fields: `type` (`command`; `prompt`/`agent` exist), `command`, `timeout` (s), `statusMessage`,
  `async` (unsupported in 0.146), `additionalContextLimit`, `commandWindows`.
- The 0.146 event set is the eleven events in `HookEventName` above. Newer docs list
  `Interrupt`/`PreModelRequest`/`PostModelRequest`: **not in 0.146**.
- Hosted tools such as web search do not trigger hooks [DOCS].

### 8.3 Hook stdin and stdout (0.146 generated schemas) [SRC `hooks/schema/generated/*.json`]

**Common input fields:** `session_id` (= thread id), `transcript_path` (string|null, the rollout path),
`cwd`, `hook_event_name`, `model`,
`permission_mode` (`"default"|"acceptEdits"|"plan"|"dontAsk"|"bypassPermissions"`), and `turn_id` on
turn-scoped events.

| event | extra input | output (stdout JSON) |
|---|---|---|
| `PermissionRequest` | `tool_name`, `tool_input` (Bash: `{command, …}`), `agent_id?`, `agent_type?` | `{"hookSpecificOutput":{"hookEventName":"PermissionRequest","decision":{"behavior":"allow"}}}` or `…{"behavior":"deny","message":"<reason>"}`. `interrupt`, `updatedInput` and `updatedPermissions` are not supported (fail closed); do not send them |
| `PreToolUse` | `tool_name`, `tool_input`, `tool_use_id` | `{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow"\|"deny","permissionDecisionReason":"…","updatedInput":…,"additionalContext":"…"}}`; legacy `{"decision":"approve"\|"block","reason":"…"}`. `"ask"` unsupported. What "allow" does to the normal approval flow is UNVERIFIED |
| `Stop` | `last_assistant_message` (string\|null), `stop_hook_active` | `{"continue":true,"decision":"block","reason":"…","stopReason":"…","suppressOutput":false,"systemMessage":"…"}` (`reason` required with `block`; exact block semantics UNVERIFIED) |
| `SessionStart` | `source`: `"startup"\|"resume"\|"clear"\|"compact"` | optional additional context (shape UNVERIFIED) |
| `UserPromptSubmit` | `prompt` (**private text**), `turn_id`, `agent_id?`, `agent_type?` | — |
| `SessionEnd` | — | runs before archive/delete/graceful shutdown for root threads, and on idle unload. Its timeout defaults to **1 s**, capped at **3 s** [README] |

**Decision aggregation for PermissionRequest** [SRC events/permission_request.rs]:

- Any `deny` wins.
- Otherwise any `allow` **skips the approval prompt** (auto-approves).
- Otherwise the normal approval flow runs: the TUI prompt, or the app-server approval request.
- Exit code **2** with stderr counts as deny, with stderr as the reason.
- Exit 0 with empty stdout means no decision.
- Malformed JSON marks the hook failed, with no decision.

While a hook runs, app-server clients get `hook/started` and `hook/completed` carrying
`run.statusMessage`.

### 8.4 Can hooks approve or deny? Yes: `PermissionRequest` (and `PreToolUse` deny)

This is the **only** way for Baton to answer approvals in an embedded TUI or the desktop app.

The PermissionRequest hook fires inside core for every thread of every process that loaded the hooks
and trusts them: TUI, desktop, the bridge's own server. The desktop part depends on the 0.176 build
loading the same `~/.codex/hooks.json`, which is UNVERIFIED. Recommended hook behavior:

1. The hook script POSTs its stdin JSON (minus `tool_input` bulk) to the bridge on loopback, then waits.
2. The bridge answers **no decision immediately** (exit 0, empty stdout) when any of these hold:
   - the thread is managed and subscribed by the bridge (the approval will arrive over JSON-RPC
     anyway, so don't double-prompt);
   - the user is **not away** (they will see the TUI prompt);
   - no phone is connected.
3. Otherwise it creates `Approval{source:'hook'}` and waits for the phone, up to `timeout − 5 s`. It
   prints `allow`/`deny` and exits 0. On timeout it prints nothing and exits 0, so the terminal prompt
   appears as usual.
4. If the user comes back to the computer while the hook waits, release it with no decision.
   Otherwise the terminal shows only the status message and no prompt.

Hooks cannot inject a user message into a TUI. Steering embedded TUIs is impossible.

### 8.5 Should Baton install hooks?

Only as an explicit opt-in step. The step must write `~/.codex/hooks.json` (or merge into an existing
one: never clobber), and then instruct the user to trust the hooks in `codex` → `/hooks`. Detect the
outcome with `hooks/list`:

```ts
const installed = entry.hooks.some(h => h.command?.includes('baton-hook codex') && h.trustStatus === 'trusted');
```

Report it as `MachineInfo.hooksInstalled`.

### 8.6 Legacy `notify` [SRC `hooks/src/legacy_notify.rs`, `core/src/hook_runtime.rs`, PROBE config/read]

- **When:** after each agent turn completes (`HookEvent::AfterAgent`). Codex runs `argv` = the
  configured array **plus one JSON argument**. The child is spawned without waiting, with stdio set to
  null and no timeout.
- **Payload:**
  ```json
  {"type":"agent-turn-complete","thread-id":"<thread>","turn-id":"<turn>","cwd":"/Users/<user>/proj",
   "client":"<clientInfo.name of the app-server client, omitted if none>",
   "input-messages":["<text>"],"last-assistant-message":"<text>"}
  ```
  `client` comes from `turn_context.app_server_client_name`. Whether interrupted turns or sub-agents
  also fire it is UNVERIFIED (the call site was not read).
- **This user's config:** `notify = ["<…>/Codex Computer Use.app/…/SkyComputerUseClient", "turn-ended"]`.
  Codex therefore runs `SkyComputerUseClient turn-ended '<json>'`. The desktop app's app-server reads the
  same `config.toml`, so this hook serves the Computer Use feature.
- **Rule:** never replace it. Baton does not need `notify`, because rollout tailing and app-server
  events give the same signal. If a future feature needs it, **chain** it (only with the user's explicit
  consent, because it edits `config.toml`):
  ```toml
  # before
  notify = ["/Users/<user>/.codex/computer-use/…/SkyComputerUseClient", "turn-ended"]
  # after (Baton saves the original array verbatim in its own state for uninstall)
  notify = ["/Users/<user>/.baton/bin/baton-notify", "--", "/Users/<user>/.codex/computer-use/…/SkyComputerUseClient", "turn-ended"]
  ```
  `baton-notify` takes the last argument as the JSON. It first spawns the original command (everything
  after `--`, plus the JSON) detached, so Computer Use keeps working even if Baton fails. Then it POSTs
  the JSON to the bridge with a 1 s timeout and exits 0. Uninstalling restores the saved array exactly.

---

## 9. Recommended bridge architecture for `CodexAdapter`

### 9.1 Topology

```
                   ┌───────────────────────── this Mac ─────────────────────────┐
 phone ⇄ bridge ── │ CodexAdapter                                                │
                   │  ├─ RpcConnection ──(stdio | ws+unix)──► codex app-server    │  ← owns Baton threads (+ attached TUIs in shared mode)
                   │  ├─ StoreObserver: thread/list poll + lock lsof + fs.watch   │  ← every other thread (TUI embedded, desktop, exec)
                   │  ├─ RolloutTailer (per watched observed thread)              │
                   │  └─ HookEndpoint (loopback HTTP, optional)                   │  ← PermissionRequest from embedded TUIs/desktop
                   └─────────────────────────────────────────────────────────────┘
```

| mode | how the server runs | what you get | costs |
|---|---|---|---|
| **Private (default)** | bridge spawns `codex app-server` (stdio) as a child. **Never** bind the default socket in this mode | full control of threads created or taken over by Baton. Everything else observed | locks held up to 30 min after use (§3.8). TUI threads are observe-only |
| **Shared (opt-in "Terminal control")** | if `codex app-server daemon version` reports `running`, connect to `$CODEX_HOME/app-server-control/app-server-control.sock`. Otherwise spawn `codex app-server --listen unix://` and supervise it | terminal `codex` sessions **started afterwards** auto-attach: live deltas, approvals, steer and interrupt from the phone; `codex resume <id>` attaches to phone-started threads | changes how the user's TUI runs (environment, lifetime, version: §7.7). Explain this and get consent. Restarting the server kills attached sessions |

Both modes use the same `RpcConnection` code. Only the transport differs.

Recommendation: ship Private first, because it is safe and needs no consent, and offer Shared as a
setting. If Shared is enabled, prefer keeping the server alive across bridge restarts: a detached child
plus a pidfile in `~/.baton/`, or a LaunchAgent with consent. A LaunchAgent has a minimal PATH, so
capture the user's login-shell environment for it, otherwise agent commands break (UNVERIFIED impact).

### 9.2 Startup sequence

1. Resolve the binary (`opts.codexBinary`, else `which codex`). Read `codex --version`, for example
   `codex-cli 0.146.0`, into `AgentInfo.version`. Warn when it differs from the version the bridge's
   bindings were generated for.
2. Connect (child stdio, or `ws+unix` with `perMessageDeflate:false`). Send `initialize`
   `{clientInfo:{name:"baton_bridge",title:"Baton",version}, capabilities:{experimentalApi:true, optOutNotificationMethods:[…§4.2]}}`,
   then `initialized`.
3. Make these calls in parallel:
   - `model/list {}` (then add the model from `config/read`);
   - `config/read {}` for `model`, `model_reasoning_effort`, `approval_policy`, `sandbox_mode`;
   - `permissionProfile/list`;
   - `collaborationMode/list`;
   - `hooks/list {cwds:[home]}` to set `hooksInstalled`;
   - `account/read {}`, to learn the auth type only. Drop `email` immediately.
4. `thread/list` with all source kinds, `modelProviders:[]`, `useStateDbOnly:true`,
   `sortKey:"updated_at"`, `limit:100`. Fetch one to three pages (newest first), map them to `Session`
   (§9.3) and send `hub.upsertSession`.
5. Run `thread/loaded/list`, which shows what the bridge's server owns, and the lock-holder scan
   (`lsof`), which shows what other processes own. Set `control` from the results.
6. Start the watchers: `fs.watch` on `thread-writer-locks/` and today's sessions directory (rotate at
   local midnight), plus a 15 s `thread/list` poll. In Shared mode, `thread/resume` every loaded thread
   that is not yet subscribed.

### 9.3 Session mapping

| Baton `Session` field | source |
|---|---|
| `id` / `nativeId` | `codex:<thread.id>` / `thread.id` |
| `title` | `thread.name ?? firstLine(thread.preview)`. The preview is private text, so send it only to the paired phone |
| `cwd`, `projectName`, `gitBranch` | `thread.cwd`, `basename(cwd)`, `thread.gitInfo?.branch` |
| `status` | §3.4. For observed threads, from rollout state plus the lock holder |
| `control` | `managed` = loaded in the bridge's server (`thread/loaded/list` or created/resumed by Baton); `observed` = another pid holds the writer lock; `history` = no holder |
| `origin` | §6.2; `baton` = id recorded by Baton |
| `model`, `mode` | `ThreadStart/ResumeResponse` or `thread/settings/updated` for managed threads; the last `turn_context` for observed threads |
| `createdAt`, `updatedAt` | `thread.createdAt*1000`, `thread.updatedAt*1000` (seconds → ms) |
| `turnStartedAt` | `turn/started`, or rollout `task_started.started_at*1000` |
| `pendingApprovals` | the number of open server requests for the thread (managed), plus open hook approvals |
| `usage` | `thread/tokenUsage/updated`, or rollout `token_count` |
| `resumeCommand` | `cd <cwd> && codex resume <threadId>` |
| `capabilities` | managed: `send, interrupt, setMode, setModel, rename, stop`. observed: `takeover` (fork). history: `takeover` (resume in place), `rename` (UNVERIFIED for locked threads) |

### 9.4 `AgentAdapter` methods → Codex calls

| method | implementation |
|---|---|
| `loadTranscript(id, n)` | `thread/turns/list {threadId:id, sortDirection:"desc", itemsView:"full", limit:k}`, translated with §4.3 and reversed. Cursor = `nextCursor` |
| `loadHistory(id, cursor, n)` | the same call with `cursor` |
| `watch(id)` | managed: make sure the bridge is subscribed (`thread/resume` if it is not). observed: start a `RolloutTailer` on `thread.path` (`.jsonl`) |
| `unwatch(id)` | stop the tailer. Managed: stay subscribed while a turn or approval is open, then `thread/unsubscribe` after about 5 min idle |
| `start({cwd,prompt,model,mode,effort})` | `thread/start {cwd, model, approvalPolicy, permissions\|sandbox (mode), config:{model_reasoning_effort:effort}}`. Record the id as Baton-owned. Then `turn/start {threadId, clientUserMessageId, input:[text]}` |
| `send(id, text)` | §3.10 algorithm (steer → start → queue) |
| `interrupt(id)` | `turn/interrupt {threadId, turnId: activeTurnId}`. Without an active turn, do nothing |
| `takeover(id)` | the holder is another pid → `thread/fork {threadId}` (new id; `forkedFromId` = id). No holder → `thread/resume {threadId, approvalPolicy, sandbox}` (same id). The holder is the bridge's own server → already managed |
| `setMode(id, m)` | `thread/settings/update {threadId, approvalPolicy, permissions:":read-only"\|":workspace"\|":danger-full-access"}`; `plan` → `collaborationMode` |
| `setModel(id, model)` | `thread/settings/update {threadId, model}` (add `effort` when the phone picks one) |
| `stop(id)` | `turn/interrupt` if a turn is active, then `thread/unsubscribe`. Mark history. Private mode: when the server has no running turns and no subscriptions, restart it to release writer locks |
| `rename(id, t)` | `thread/name/set {threadId, name:t}` (non-empty) |
| `projects()` | group `thread/list` results by `cwd`: `lastUsed` = max `updatedAt`, `sessionCount`, `agents:['codex']` |
| `dispose()` | close the connection. Private mode: SIGTERM the child (running turns are lost). Shared mode: leave the server running unless Baton started it **and** nothing is attached |

### 9.5 Approval pipeline (managed threads)

This uses the Hub API as it exists in `bridge/src/hub.ts`: `requestApproval(req) → {id, outcome}`,
`cancelApproval(id, 'local'|'cancelled')`, `cancelApprovalsForSession(sessionId)`, and
`ApprovalOutcome = {decision: Decision|'cancelled'|'timeout', message?, answers?: Record<string,string>}`.

```
onServerRequest(rid, method, params):
  sid = `codex:${params.threadId}`; approvalId = `codex_${serverEpoch}_${rid}`   // server ids restart at 0 per process
  switch method:
    item/commandExecution/requestApproval →
        req = {id: approvalId, sessionId: sid, kind:'command', source:'managed',
               title: params.command ?? cache[params.itemId]?.command ?? 'Run command',
               summary/detail: command + cwd + reason (+ networkApprovalContext.host), cwd: params.cwd, reason: params.reason,
               risk: risk.ts(command), decisions: ['allow','allowAlways','deny'],
               alwaysLabel: params.proposedExecpolicyAmendment ? `Always allow "${amendment.join(' ')}"` : 'Allow for this session'}
        decision map: allow → "accept"; allowAlways → {acceptWithExecpolicyAmendment:{execpolicy_amendment}} | "acceptForSession";
                      deny → "decline"; pass no timeoutMs (Codex requests never expire). 'cancelled' only comes from our own
                      cancelApproval (resolved elsewhere / turn over), so send no reply
    item/fileChange/requestApproval →
        kind:'edit', diff: cache[itemId].changes.map(c => c.diff).join('\n'), reason/grantRoot;
        allow → "accept"; allowAlways → "acceptForSession"; deny → "decline"
    item/permissions/requestApproval →
        kind:'permissions', summary: requested network/fileSystem; allow → {permissions: <requested>, scope:"turn"},
        allowAlways → {permissions: <requested>, scope:"session"}; deny → {permissions:{}, scope:"turn"}
    item/tool/requestUserInput →
        kind:'question', questions: params.questions.map(q => ({id:q.id, question:q.question, header:q.header,
        multiSelect:false, options:q.options ?? []})) (mask isSecret);
        reply {answers: Object.fromEntries(Object.entries(outcome.answers).map(([k,v]) => [k, {answers:[v]}]))}
    mcpServer/elicitation/request → kind:'tool' (form → questions; url → show URL, never auto-open) or reply {action:"decline", content:null, _meta:null}
    currentTime/read              → respond({currentTimeAt: Math.floor(Date.now()/1000)})
    item/tool/call | account/chatgptAuthTokens/refresh | attestation/generate | unknown → respondError(rid, -32601, "unsupported by baton")
onNotification('serverRequest/resolved', {threadId, requestId}) → hub.cancelApproval(`codex_${serverEpoch}_${requestId}`, 'local')
     (a no-op if the phone answered first; the Hub already finished that approval)
onNotification('turn/completed' | 'thread/closed', {threadId}) → hub.cancelApprovalsForSession(`codex:${threadId}`)
```

`Decision` in `protocol.ts` has no "deny and stop". If the phone UI gets a "Stop" button, send `"cancel"`
for it; that ends the turn (§5.4).

### 9.6 Resilience

- **Child exit (private) or socket close (shared).**
  1. Reject the pending RPCs.
  2. Mark managed sessions `error` and notify.
  3. Reconnect with backoff (1, 2, 5, 10, 30 s).
  4. Send `initialize` again.
  5. `thread/resume` each previously subscribed thread.

  If the **server** survived (shared mode), pending approvals are replayed. If the server restarted,
  running turns were lost: show an `interrupted` system item.
- **Unknown messages.**
  - Notifications: ignore.
  - Server requests: answer with an error.
  - Item types: show a generic system item.
  - Error codes: show the message.
- **Overload (-32001):** retry the same request with backoff, at most three times.
- **Lock conflict on resume:** offer to fork, or start observing.
- **Time:** Codex `createdAt` and `updatedAt` are seconds and Baton uses ms; item timestamps are ms.
  Convert at one boundary.

### 9.7 Security and privacy

- The control socket is 0600 inside a 0700 directory, so any process of the same user can connect,
  exactly like the TUI itself. Baton adds no new local exposure in Private mode. **Never** run a
  `ws://` listener: the phone link is Baton's own TLS channel.
- `thread/shellCommand` and `command/exec` run arbitrary commands, unsandboxed for shellCommand. Do not
  expose them to the phone.
- Never read `auth.json`, `history.jsonl` or `*.key`. Drop `account.email`. Do not log prompts,
  commands or outputs at info level.
- Hooks and notify edits touch the user's Codex config. Make them opt-in with explicit consent and a
  reversible uninstall. Never write trust hashes on the user's behalf.

### 9.8 Bindings and version skew

- Generate types at build time with
  `codex app-server generate-ts --experimental --out bridge/src/adapters/codex/generated` (701 files in
  0.146; 622 without `--experimental`). Commit them together with the codex version they came from.
- ts-rs emits `bigint` for some 64-bit integers: `HookMetadata.timeoutSec`/`displayOrder`,
  `HookRunSummary.startedAt`/`completedAt`/`durationMs`/`displayOrder`, `Config` and others (17 files).
  `JSON.parse` returns `number`, so treat those as `number` in hand-written types.
- The JSON Schema (`generate-json-schema --experimental`, 349 files) can validate frames in tests.
- At runtime, compare `codex --version` with the generated version. On a mismatch, log a warning and
  keep running: parsers ignore unknown fields.

### 9.9 Testing without spending tokens

- Use a throwaway `CODEX_HOME` (short path, because the socket path must stay under 104 bytes). There,
  `initialize`, `thread/list`, `hooks/list`, `config/read`, the shared-socket topology,
  `daemon version`, `proxy` and multi-client behavior all work offline. This is how §2.1 and §8.1 were
  verified.
- For turn and approval flows, point a throwaway `CODEX_HOME`'s `config.toml` at a local mock of the
  Responses API, for example `model_provider = "mock"` with
  `[model_providers.mock] base_url = "http://127.0.0.1:<port>/v1"` and `wire_api = "responses"`. The
  mock streams a scripted function call that triggers an approval. The exact 0.146 provider keys are
  UNVERIFIED. Never run turns against the real account in CI.

---

## 10. UNVERIFIED items and open questions

| # | item | how to settle it |
|---|---|---|
| 1 | Live ordering and the exact payloads of `item/*` deltas during a real turn | mock-provider test (§9.9) |
| 2 | Turn status after an approval answered with `cancel` (expected `interrupted`) | mock-provider test |
| 3 | Which connections get `thread/started`, `thread/status/changed`, `thread/name/updated` (all, or subscribers only) | two clients on a shared throwaway server plus a mock turn |
| 4 | `thread.source` and `originator` of threads created by (a) Baton through `codex app-server` and (b) a TUI attached through LocalDaemon | create a thread against a throwaway home with a mock provider |
| 5 | Whether a LocalDaemon TUI's commands run with the server's environment instead of the terminal's | mock turn running `env` |
| 6 | Whether the 0.146 TUI dismisses its approval overlay on `serverRequest/resolved` | manual test with an attached TUI |
| 7 | Which TUI flags (`--model`, `-a`, `-s`, …) disable LocalDaemon reuse | source reading of `tui/src/lib.rs` replay logic or a manual test |
| 8 | `turn/start` sent while a turn is active (queue, inject, or error?) | mock test |
| 9 | Whether `thread/name/set` works on a thread another process owns | test against a throwaway home with two servers |
| 10 | The 30-minute unload in 0.146 (README) vs 60 s / `thread_unload_delay_secs` in newer docs | wait-and-watch test |
| 11 | Whether the desktop app (0.176) honors `~/.codex/hooks.json` PermissionRequest hooks and the same trust entries | manual test with consent |
| 12 | Stop-hook `decision:"block"` semantics in Codex | mock test |
| 13 | The value of `MAX_USER_INPUT_TEXT_CHARS` | source |
| 14 | Whether `exec` threads appear with `source:"exec"` and which originator they carry | run `codex exec` in a throwaway home with a mock provider |
| 15 | Delay between another process's writes and their visibility through `thread/turns/list` (projection DB) | poll during a desktop turn |
| 16 | Whether `thread/resume` on a running thread returns in-progress items in `turns` | mock test |
| 17 | The exact JSON of `REMOTE_IMAGE_URL_ERROR` and the full `PermissionRequest`/`SessionStart` output contracts beyond the fields listed | read the schemas at `hooks/schema/generated` |

---

## Appendix A. Method inventory (generated from the 0.146.0 bindings)

### A.1 Client -> server requests (`ClientRequest`, 0.146.0)

`exp` = only accepted when `initialize.capabilities.experimentalApi = true` (absent from the stable bindings). Response type follows the `<Name>Params` -> `<Name>Response` convention. Methods whose params are "none" are declared with `params: undefined` in TypeScript and `{"type":"null"}` in the JSON schema (`params` not required); every other method REQUIRES a `params` object (omitting it fails with "Invalid request: missing field `params`").

| method | params type | response type | gate |
|---|---|---|---|
| `initialize` | `InitializeParams` | `InitializeResponse` | stable |
| `thread/start` | `ThreadStartParams` | `ThreadStartResponse` | stable |
| `thread/resume` | `ThreadResumeParams` | `ThreadResumeResponse` | stable |
| `thread/fork` | `ThreadForkParams` | `ThreadForkResponse` | stable |
| `thread/archive` | `ThreadArchiveParams` | `ThreadArchiveResponse` | stable |
| `thread/delete` | `ThreadDeleteParams` | `ThreadDeleteResponse` | stable |
| `thread/unsubscribe` | `ThreadUnsubscribeParams` | `ThreadUnsubscribeResponse` | stable |
| `thread/increment_elicitation` | `ThreadIncrementElicitationParams` | `ThreadIncrementElicitationResponse` | exp |
| `thread/decrement_elicitation` | `ThreadDecrementElicitationParams` | `ThreadDecrementElicitationResponse` | exp |
| `thread/name/set` | `ThreadSetNameParams` | `ThreadSetNameResponse` | stable |
| `thread/goal/set` | `ThreadGoalSetParams` | `ThreadGoalSetResponse` | stable |
| `thread/goal/get` | `ThreadGoalGetParams` | `ThreadGoalGetResponse` | stable |
| `thread/goal/clear` | `ThreadGoalClearParams` | `ThreadGoalClearResponse` | stable |
| `thread/metadata/update` | `ThreadMetadataUpdateParams` | `ThreadMetadataUpdateResponse` | stable |
| `thread/settings/update` | `ThreadSettingsUpdateParams` | `ThreadSettingsUpdateResponse` | exp |
| `thread/memoryMode/set` | `ThreadMemoryModeSetParams` | `ThreadMemoryModeSetResponse` | exp |
| `memory/reset` | (none: omit `params` or send `null`) | see bindings | exp |
| `thread/unarchive` | `ThreadUnarchiveParams` | `ThreadUnarchiveResponse` | stable |
| `thread/compact/start` | `ThreadCompactStartParams` | `ThreadCompactStartResponse` | stable |
| `thread/shellCommand` | `ThreadShellCommandParams` | `ThreadShellCommandResponse` | stable |
| `thread/approveGuardianDeniedAction` | `ThreadApproveGuardianDeniedActionParams` | `ThreadApproveGuardianDeniedActionResponse` | stable |
| `thread/backgroundTerminals/clean` | `ThreadBackgroundTerminalsCleanParams` | `ThreadBackgroundTerminalsCleanResponse` | exp |
| `thread/backgroundTerminals/list` | `ThreadBackgroundTerminalsListParams` | `ThreadBackgroundTerminalsListResponse` | exp |
| `thread/backgroundTerminals/terminate` | `ThreadBackgroundTerminalsTerminateParams` | `ThreadBackgroundTerminalsTerminateResponse` | exp |
| `thread/rollback` | `ThreadRollbackParams` | `ThreadRollbackResponse` | stable |
| `thread/list` | `ThreadListParams` | `ThreadListResponse` | stable |
| `thread/search` | `ThreadSearchParams` | `ThreadSearchResponse` | exp |
| `thread/searchOccurrences` | `ThreadSearchOccurrencesParams` | `ThreadSearchOccurrencesResponse` | exp |
| `thread/loaded/list` | `ThreadLoadedListParams` | `ThreadLoadedListResponse` | stable |
| `thread/read` | `ThreadReadParams` | `ThreadReadResponse` | stable |
| `thread/turns/list` | `ThreadTurnsListParams` | `ThreadTurnsListResponse` | exp |
| `thread/items/list` | `ThreadItemsListParams` | `ThreadItemsListResponse` | exp |
| `thread/inject_items` | `ThreadInjectItemsParams` | `ThreadInjectItemsResponse` | stable |
| `skills/list` | `SkillsListParams` | `SkillsListResponse` | stable |
| `skills/extraRoots/set` | `SkillsExtraRootsSetParams` | `SkillsExtraRootsSetResponse` | stable |
| `hooks/list` | `HooksListParams` | `HooksListResponse` | stable |
| `marketplace/add` | `MarketplaceAddParams` | `MarketplaceAddResponse` | stable |
| `marketplace/remove` | `MarketplaceRemoveParams` | `MarketplaceRemoveResponse` | stable |
| `marketplace/upgrade` | `MarketplaceUpgradeParams` | `MarketplaceUpgradeResponse` | stable |
| `plugin/list` | `PluginListParams` | `PluginListResponse` | stable |
| `plugin/installed` | `PluginInstalledParams` | `PluginInstalledResponse` | stable |
| `plugin/read` | `PluginReadParams` | `PluginReadResponse` | stable |
| `plugin/skill/read` | `PluginSkillReadParams` | `PluginSkillReadResponse` | stable |
| `plugin/share/save` | `PluginShareSaveParams` | `PluginShareSaveResponse` | stable |
| `plugin/share/updateTargets` | `PluginShareUpdateTargetsParams` | `PluginShareUpdateTargetsResponse` | stable |
| `plugin/share/list` | `PluginShareListParams` | `PluginShareListResponse` | stable |
| `plugin/share/checkout` | `PluginShareCheckoutParams` | `PluginShareCheckoutResponse` | stable |
| `plugin/share/delete` | `PluginShareDeleteParams` | `PluginShareDeleteResponse` | stable |
| `app/read` | `AppsReadParams` | `AppsReadResponse` | stable |
| `app/list` | `AppsListParams` | `AppsListResponse` | stable |
| `app/installed` | `AppsInstalledParams` | `AppsInstalledResponse` | stable |
| `fs/readFile` | `FsReadFileParams` | `FsReadFileResponse` | stable |
| `fs/writeFile` | `FsWriteFileParams` | `FsWriteFileResponse` | stable |
| `fs/createDirectory` | `FsCreateDirectoryParams` | `FsCreateDirectoryResponse` | stable |
| `fs/getMetadata` | `FsGetMetadataParams` | `FsGetMetadataResponse` | stable |
| `fs/readDirectory` | `FsReadDirectoryParams` | `FsReadDirectoryResponse` | stable |
| `fs/remove` | `FsRemoveParams` | `FsRemoveResponse` | stable |
| `fs/copy` | `FsCopyParams` | `FsCopyResponse` | stable |
| `fs/watch` | `FsWatchParams` | `FsWatchResponse` | stable |
| `fs/unwatch` | `FsUnwatchParams` | `FsUnwatchResponse` | stable |
| `skills/config/write` | `SkillsConfigWriteParams` | `SkillsConfigWriteResponse` | stable |
| `plugin/install` | `PluginInstallParams` | `PluginInstallResponse` | stable |
| `plugin/uninstall` | `PluginUninstallParams` | `PluginUninstallResponse` | stable |
| `turn/start` | `TurnStartParams` | `TurnStartResponse` | stable |
| `turn/steer` | `TurnSteerParams` | `TurnSteerResponse` | stable |
| `turn/interrupt` | `TurnInterruptParams` | `TurnInterruptResponse` | stable |
| `thread/realtime/start` | `ThreadRealtimeStartParams` | `ThreadRealtimeStartResponse` | exp |
| `thread/realtime/appendAudio` | `ThreadRealtimeAppendAudioParams` | `ThreadRealtimeAppendAudioResponse` | exp |
| `thread/realtime/appendText` | `ThreadRealtimeAppendTextParams` | `ThreadRealtimeAppendTextResponse` | exp |
| `thread/realtime/appendSpeech` | `ThreadRealtimeAppendSpeechParams` | `ThreadRealtimeAppendSpeechResponse` | exp |
| `thread/realtime/stop` | `ThreadRealtimeStopParams` | `ThreadRealtimeStopResponse` | exp |
| `thread/realtime/listVoices` | `ThreadRealtimeListVoicesParams` | `ThreadRealtimeListVoicesResponse` | exp |
| `review/start` | `ReviewStartParams` | `ReviewStartResponse` | stable |
| `model/list` | `ModelListParams` | `ModelListResponse` | stable |
| `modelProvider/capabilities/read` | `ModelProviderCapabilitiesReadParams` | `ModelProviderCapabilitiesReadResponse` | stable |
| `experimentalFeature/list` | `ExperimentalFeatureListParams` | `ExperimentalFeatureListResponse` | stable |
| `permissionProfile/list` | `PermissionProfileListParams` | `PermissionProfileListResponse` | stable |
| `experimentalFeature/enablement/set` | `ExperimentalFeatureEnablementSetParams` | `ExperimentalFeatureEnablementSetResponse` | stable |
| `remoteControl/enable` | `RemoteControlEnableParams` | `RemoteControlEnableResponse` | exp |
| `remoteControl/disable` | `RemoteControlDisableParams` | `RemoteControlDisableResponse` | exp |
| `remoteControl/status/read` | (none: omit `params` or send `null`) | see bindings | exp |
| `remoteControl/pairing/start` | `RemoteControlPairingStartParams` | `RemoteControlPairingStartResponse` | exp |
| `remoteControl/pairing/status` | `RemoteControlPairingStatusParams` | `RemoteControlPairingStatusResponse` | exp |
| `remoteControl/client/list` | `RemoteControlClientsListParams` | `RemoteControlClientsListResponse` | exp |
| `remoteControl/client/revoke` | `RemoteControlClientsRevokeParams` | `RemoteControlClientsRevokeResponse` | exp |
| `collaborationMode/list` | `CollaborationModeListParams` | `CollaborationModeListResponse` | exp |
| `mock/experimentalMethod` | `MockExperimentalMethodParams` | `MockExperimentalMethodResponse` | exp |
| `environment/add` | `EnvironmentAddParams` | `EnvironmentAddResponse` | exp |
| `environment/info` | `EnvironmentInfoParams` | `EnvironmentInfoResponse` | exp |
| `environment/status` | `EnvironmentStatusParams` | `EnvironmentStatusResponse` | exp |
| `mcpServer/oauth/login` | `McpServerOauthLoginParams` | `McpServerOauthLoginResponse` | stable |
| `config/mcpServer/reload` | (none: omit `params` or send `null`) | see bindings | stable |
| `mcpServerStatus/list` | `ListMcpServerStatusParams` | `ListMcpServerStatusResponse` | stable |
| `mcpServer/resource/read` | `McpResourceReadParams` | `McpResourceReadResponse` | stable |
| `mcpServer/tool/call` | `McpServerToolCallParams` | `McpServerToolCallResponse` | stable |
| `windowsSandbox/setupStart` | `WindowsSandboxSetupStartParams` | `WindowsSandboxSetupStartResponse` | stable |
| `windowsSandbox/readiness` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/login/start` | `LoginAccountParams` | `LoginAccountResponse` | stable |
| `account/login/cancel` | `CancelLoginAccountParams` | `CancelLoginAccountResponse` | stable |
| `account/logout` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/rateLimits/read` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/rateLimitResetCredit/consume` | `ConsumeAccountRateLimitResetCreditParams` | `ConsumeAccountRateLimitResetCreditResponse` | stable |
| `account/usage/read` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/workspaceMessages/read` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/sendAddCreditsNudgeEmail` | `SendAddCreditsNudgeEmailParams` | `SendAddCreditsNudgeEmailResponse` | stable |
| `feedback/upload` | `FeedbackUploadParams` | `FeedbackUploadResponse` | stable |
| `command/exec` | `CommandExecParams` | `CommandExecResponse` | stable |
| `command/exec/write` | `CommandExecWriteParams` | `CommandExecWriteResponse` | stable |
| `command/exec/terminate` | `CommandExecTerminateParams` | `CommandExecTerminateResponse` | stable |
| `command/exec/resize` | `CommandExecResizeParams` | `CommandExecResizeResponse` | stable |
| `process/spawn` | `ProcessSpawnParams` | `ProcessSpawnResponse` | exp |
| `process/writeStdin` | `ProcessWriteStdinParams` | `ProcessWriteStdinResponse` | exp |
| `process/kill` | `ProcessKillParams` | `ProcessKillResponse` | exp |
| `process/resizePty` | `ProcessResizePtyParams` | `ProcessResizePtyResponse` | exp |
| `config/read` | `ConfigReadParams` | `ConfigReadResponse` | stable |
| `externalAgentConfig/detect` | `ExternalAgentConfigDetectParams` | `ExternalAgentConfigDetectResponse` | stable |
| `externalAgentConfig/import` | `ExternalAgentConfigImportParams` | `ExternalAgentConfigImportResponse` | stable |
| `externalAgentConfig/import/recordHistory` | `ExternalAgentConfigImportHistoryRecordParams` | `ExternalAgentConfigImportHistoryRecordResponse` | stable |
| `externalAgentConfig/import/readHistories` | (none: omit `params` or send `null`) | see bindings | stable |
| `config/value/write` | `ConfigValueWriteParams` | `ConfigWriteResponse` | stable |
| `config/batchWrite` | `ConfigBatchWriteParams` | `ConfigWriteResponse` | stable |
| `configRequirements/read` | (none: omit `params` or send `null`) | see bindings | stable |
| `account/read` | `GetAccountParams` | `GetAccountResponse` | stable |
| `getConversationSummary` | `GetConversationSummaryParams` | `GetConversationSummaryResponse` | stable |
| `gitDiffToRemote` | `GitDiffToRemoteParams` | `GitDiffToRemoteResponse` | stable |
| `getAuthStatus` | `GetAuthStatusParams` | `GetAuthStatusResponse` | stable |
| `fuzzyFileSearch` | `FuzzyFileSearchParams` | `FuzzyFileSearchResponse` | stable |
| `fuzzyFileSearch/sessionStart` | `FuzzyFileSearchSessionStartParams` | `FuzzyFileSearchSessionStartResponse` | exp |
| `fuzzyFileSearch/sessionUpdate` | `FuzzyFileSearchSessionUpdateParams` | `FuzzyFileSearchSessionUpdateResponse` | exp |
| `fuzzyFileSearch/sessionStop` | `FuzzyFileSearchSessionStopParams` | `FuzzyFileSearchSessionStopResponse` | exp |

### A.2 Server -> client notifications (`ServerNotification`, 72 methods)

Every notification line on the wire is `{"method": ..., "params": ..., "emittedAtMs": <ms>}` (envelope field `emittedAtMs` is optional in the schema).

| method | params type |
|---|---|
| `error` | `ErrorNotification` |
| `thread/started` | `ThreadStartedNotification` |
| `thread/status/changed` | `ThreadStatusChangedNotification` |
| `thread/archived` | `ThreadArchivedNotification` |
| `thread/deleted` | `ThreadDeletedNotification` |
| `thread/unarchived` | `ThreadUnarchivedNotification` |
| `thread/closed` | `ThreadClosedNotification` |
| `skills/changed` | `SkillsChangedNotification` |
| `thread/name/updated` | `ThreadNameUpdatedNotification` |
| `thread/goal/updated` | `ThreadGoalUpdatedNotification` |
| `thread/goal/cleared` | `ThreadGoalClearedNotification` |
| `thread/environment/connected` | `EnvironmentConnectionNotification` |
| `thread/environment/disconnected` | `EnvironmentConnectionNotification` |
| `thread/settings/updated` | `ThreadSettingsUpdatedNotification` |
| `thread/tokenUsage/updated` | `ThreadTokenUsageUpdatedNotification` |
| `turn/started` | `TurnStartedNotification` |
| `hook/started` | `HookStartedNotification` |
| `turn/completed` | `TurnCompletedNotification` |
| `hook/completed` | `HookCompletedNotification` |
| `turn/diff/updated` | `TurnDiffUpdatedNotification` |
| `turn/plan/updated` | `TurnPlanUpdatedNotification` |
| `item/started` | `ItemStartedNotification` |
| `item/autoApprovalReview/started` | `ItemGuardianApprovalReviewStartedNotification` |
| `item/autoApprovalReview/completed` | `ItemGuardianApprovalReviewCompletedNotification` |
| `item/completed` | `ItemCompletedNotification` |
| `rawResponseItem/completed` | `RawResponseItemCompletedNotification` |
| `rawResponse/completed` | `RawResponseCompletedNotification` |
| `item/agentMessage/delta` | `AgentMessageDeltaNotification` |
| `item/plan/delta` | `PlanDeltaNotification` |
| `command/exec/outputDelta` | `CommandExecOutputDeltaNotification` |
| `process/outputDelta` | `ProcessOutputDeltaNotification` |
| `process/exited` | `ProcessExitedNotification` |
| `item/commandExecution/outputDelta` | `CommandExecutionOutputDeltaNotification` |
| `item/commandExecution/terminalInteraction` | `TerminalInteractionNotification` |
| `item/fileChange/outputDelta` | `FileChangeOutputDeltaNotification` |
| `item/fileChange/patchUpdated` | `FileChangePatchUpdatedNotification` |
| `serverRequest/resolved` | `ServerRequestResolvedNotification` |
| `item/mcpToolCall/progress` | `McpToolCallProgressNotification` |
| `mcpServer/oauthLogin/completed` | `McpServerOauthLoginCompletedNotification` |
| `mcpServer/startupStatus/updated` | `McpServerStatusUpdatedNotification` |
| `account/updated` | `AccountUpdatedNotification` |
| `account/rateLimits/updated` | `AccountRateLimitsUpdatedNotification` |
| `app/list/updated` | `AppListUpdatedNotification` |
| `remoteControl/status/changed` | `RemoteControlStatusChangedNotification` |
| `externalAgentConfig/import/progress` | `ExternalAgentConfigImportProgressNotification` |
| `externalAgentConfig/import/completed` | `ExternalAgentConfigImportCompletedNotification` |
| `fs/changed` | `FsChangedNotification` |
| `item/reasoning/summaryTextDelta` | `ReasoningSummaryTextDeltaNotification` |
| `item/reasoning/summaryPartAdded` | `ReasoningSummaryPartAddedNotification` |
| `item/reasoning/textDelta` | `ReasoningTextDeltaNotification` |
| `thread/compacted` | `ContextCompactedNotification` |
| `model/rerouted` | `ModelReroutedNotification` |
| `model/verification` | `ModelVerificationNotification` |
| `turn/moderationMetadata` | `TurnModerationMetadataNotification` |
| `model/safetyBuffering/updated` | `ModelSafetyBufferingUpdatedNotification` |
| `warning` | `WarningNotification` |
| `guardianWarning` | `GuardianWarningNotification` |
| `deprecationNotice` | `DeprecationNoticeNotification` |
| `configWarning` | `ConfigWarningNotification` |
| `fuzzyFileSearch/sessionUpdated` | `FuzzyFileSearchSessionUpdatedNotification` |
| `fuzzyFileSearch/sessionCompleted` | `FuzzyFileSearchSessionCompletedNotification` |
| `thread/realtime/started` | `ThreadRealtimeStartedNotification` |
| `thread/realtime/itemAdded` | `ThreadRealtimeItemAddedNotification` |
| `thread/realtime/transcript/delta` | `ThreadRealtimeTranscriptDeltaNotification` |
| `thread/realtime/transcript/done` | `ThreadRealtimeTranscriptDoneNotification` |
| `thread/realtime/outputAudio/delta` | `ThreadRealtimeOutputAudioDeltaNotification` |
| `thread/realtime/sdp` | `ThreadRealtimeSdpNotification` |
| `thread/realtime/error` | `ThreadRealtimeErrorNotification` |
| `thread/realtime/closed` | `ThreadRealtimeClosedNotification` |
| `windows/worldWritableWarning` | `WindowsWorldWritableWarningNotification` |
| `windowsSandbox/setupCompleted` | `WindowsSandboxSetupCompletedNotification` |
| `account/login/completed` | `AccountLoginCompletedNotification` |

### A.3 Server -> client requests (`ServerRequest`)

| method | params type | response type | gate |
|---|---|---|---|
| `item/commandExecution/requestApproval` | `CommandExecutionRequestApprovalParams` | `CommandExecutionRequestApprovalResponse` | stable |
| `item/fileChange/requestApproval` | `FileChangeRequestApprovalParams` | `FileChangeRequestApprovalResponse` | stable |
| `item/tool/requestUserInput` | `ToolRequestUserInputParams` | `ToolRequestUserInputResponse` | stable |
| `mcpServer/elicitation/request` | `McpServerElicitationRequestParams` | `McpServerElicitationRequestResponse` | stable |
| `item/permissions/requestApproval` | `PermissionsRequestApprovalParams` | `PermissionsRequestApprovalResponse` | stable |
| `item/tool/call` | `DynamicToolCallParams` | `DynamicToolCallResponse` | stable |
| `account/chatgptAuthTokens/refresh` | `ChatgptAuthTokensRefreshParams` | `ChatgptAuthTokensRefreshResponse` | stable |
| `attestation/generate` | `AttestationGenerateParams` | `AttestationGenerateResponse` | stable |
| `currentTime/read` | `CurrentTimeReadParams` | `CurrentTimeReadResponse` | exp |
| `applyPatchApproval` | `ApplyPatchApprovalParams` | `ApplyPatchApprovalResponse` | stable |
| `execCommandApproval` | `ExecCommandApprovalParams` | `ExecCommandApprovalResponse` | stable |

Client -> server notifications (`ClientNotification`): only `{"method":"initialized"}`.

### A.4 Experimental-only fields (diff of `generate-json-schema` with and without `--experimental`)

| type | experimental-only fields |
|---|---|
| `Thread` | `canAcceptDirectInput`, `extra`, `historyMode` (the server still returns them without the capability) |
| `ThreadStartParams` | `allowProviderModelFallback`, `dynamicTools`, `environments`, `experimentalRawEvents`, `historyMode`, `mockExperimentalField`, `multiAgentMode`, `permissions`, `runtimeWorkspaceRoots`, `selectedCapabilityRoots` |
| `ThreadStartResponse` / `ThreadResumeResponse` / `ThreadForkResponse` | `activePermissionProfile`, `multiAgentMode`, `runtimeWorkspaceRoots` (+ resume: `initialTurnsPage`, `itemsBackwardsCursor`, `turnsBackwardsCursor`) |
| `ThreadResumeParams` | `excludeTurns`, `history`, `initialTurnsPage`, `path`, `permissions`, `runtimeWorkspaceRoots` |
| `ThreadForkParams` | `beforeTurnId`, `deferGoalContinuation`, `excludeTurns`, `path`, `permissions`, `runtimeWorkspaceRoots` |
| `ThreadListParams` | `ancestorThreadId`, `parentThreadId` |
| `TurnStartParams` | `additionalContext`, `collaborationMode`, `environments`, `multiAgentMode`, `permissions`, `responsesapiClientMetadata`, `runtimeWorkspaceRoots` |
| `TurnSteerParams` | `additionalContext`, `responsesapiClientMetadata` |
| `CommandExecutionRequestApprovalParams` | `additionalPermissions`, `availableDecisions` |
| `CommandExecParams` | `permissionProfile` |
| `Config` / `ConfigRequirements` / `ThreadSettings` | `apps` / `allowedApprovalsReviewers`, `hooks`, `network` / `multiAgentMode` |

---

## Appendix B. Probes run for this document (all read-only)

Scripts are in `/private/tmp/claude-501/s/053240523383/scratchpad/codex-exp/` (scratch; not part of the
repo). Every printed value went through an allow-list redactor (`lib.mjs`).

| script | what it did | target |
|---|---|---|
| `probe1_handshake.mjs`, `probe1b.mjs` | framing, ids, initialize rules, error messages, experimental gating | real `~/.codex`, stdio |
| `probe2_threads.mjs` | `thread/list` filters, paging, sources, `thread/loaded/list` | real, stdio |
| `probe3_read.mjs` | `thread/read`, `thread/turns/list`, `thread/items/list` on two threads (one live in the desktop app) | real, stdio |
| `probe4_misc.mjs` | `model/list`, `config/read`, `hooks/list`, `account/read`, `permissionProfile/list`, `collaborationMode/list`, `configRequirements/read`, `experimentalFeature/list` | real, stdio |
| `probe5_uds.mjs` | `--listen unix://<scratch path>`: socket mode, WebSocket upgrade, requests over frames | real home, **custom socket path** |
| `probe6_optout.mjs` | `optOutNotificationMethods` exact vs wildcard | real, stdio |
| `probe7_one.mjs` | `thread/read` on a locked thread with no rollout; `ancestorThreadId` | real, stdio |
| `probe8_hooks.mjs` | `hooks/list` output, async-hook warning, trust states (`untrusted`/`trusted`/`modified`) | **throwaway** `CODEX_HOME` |
| `probe9_sample.mjs` | redacted sample `thread/list`/`turns/list`/`items/list` responses | real, stdio |
| `probe10_shared.mjs` | default control socket, two clients, `proxy`, `daemon version`, second-listener error | **throwaway** `CODEX_HOME` |
| `probe11_wslib.mjs` | `ws` npm client over UDS (`perMessageDeflate` must be false), ping/pong, unknown-id response ignored | **throwaway** `CODEX_HOME` |
| Python helpers (`rollout_*.py`, inline) | structural census of rollout files (keys and types only, no values) | real `~/.codex/sessions`, read-only |

Never run: `thread/start`, `thread/resume`, `turn/*`, `review/start`, archive/delete/rollback/name-set,
config writes, `daemon start` on the real home.

Side effects on the real `~/.codex`:

- Probe 5 created the empty directory `~/.codex/app-server-control/` (0700) with an empty
  `app-server-startup.lock`. Any `unix://` listener creates these; no socket was left at the default
  path, so TUIs are unaffected.
- App-server processes also update their own log and state databases (WAL files) as part of normal
  startup.

Reproducing the shape facts on any machine:

```bash
codex app-server generate-ts --experimental --out /tmp/codex-ts        # TypeScript bindings
codex app-server generate-json-schema --experimental --out /tmp/codex-schema
CODEX_HOME=/tmp/ch codex app-server --listen unix:// &                 # throwaway shared server (path < 104 bytes)
CODEX_HOME=/tmp/ch codex app-server daemon version                     # → {"status":"running",…}
```
