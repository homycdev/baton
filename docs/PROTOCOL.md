# Baton wire protocol — v1

This is the contract between the **bridge** (`bridge/src/protocol.ts`) and the **Android app**
(`android/app/src/main/java/com/homycdev/baton/data/protocol/Protocol.kt`). Both files mirror this
document exactly; change all three together.

All timestamps are **epoch milliseconds** (number). All ids are strings. Unknown fields must be
ignored by both sides (forward compatibility). Optional fields may be omitted or `null`.

## 1. Transport

| Endpoint                         | Who            | Purpose |
|----------------------------------|----------------|---------|
| `GET  https://<host>:22866/`     | anyone         | `{"name":"baton-bridge","protocol":1}` liveness probe |
| `POST https://<host>:22866/pair` | phone          | exchange one-time pairing code for a device token |
| `GET  wss://<host>:22866/ws`     | paired phone   | the WebSocket below; header `Authorization: Bearer <token>` |
| `POST http://localhost/hooks/<Event>` over the Unix socket `~/.baton/run/hook.sock` (mode 0600) | `~/.baton/bin/baton-hook <Event>` run by Claude Code settings hooks | local only; no TCP port, no secret (see `docs/research/claude-control.md` E.4) |

* Default port **22866** ("BATON" on a phone keypad).
* Hook relay: `PermissionRequest` → `200` with the decision JSON, or `200` with an empty body for
  "no decision" (Claude Code keeps its own dialog). Every other event → `204` immediately.
* TLS: the bridge generates a self-signed ECDSA P-256 certificate on first run
  (`~/.baton/tls/`). The phone pins the **SHA-256 of the DER certificate** (lowercase hex, no
  separators) learned during pairing; hostname verification is not used.
* Tokens: 32 random bytes, base64url. The bridge stores only `sha256(token)`.
* WebSocket ping every 20 s (both directions allowed). Messages are UTF-8 JSON text frames.
* `--insecure` (development only) serves plain `http`/`ws` on the same port.

### 1.1 Pairing

QR code / deep link printed by `baton pair` (expires after 10 minutes, single use):

```
baton://pair?v=1&id=<machineId>&name=<url-encoded name>&code=<pairing code>&fp=<sha256 hex>&port=22866&hosts=<h1>,<h2>,...
```

`hosts` lists candidate addresses in preference order (LAN IPv4s, Tailscale 100.x / MagicDNS
name, `<hostname>.local`). The app tries them in order and remembers the first that works.
The code is also shown as text (`XXXX-XXXX`, Crockford base32) for manual pairing.

`POST /pair` request: `{"code":"ABCD-1234","device":{"name":"Pixel 10 Pro","model":"Pixel 10 Pro","platform":"android","appVersion":"1.0.0"}}`
Response 200: `{"token":"<token>","deviceId":"dev_…","machine":MachineInfo}`
Errors: 400 `{"error":"bad_request"}` (malformed body), 401 `{"error":"invalid_code"}`, 405 (method other than
POST), 410 `{"error":"expired"}`, 413 `{"error":"too_large"}` (body over 16 KB), 429 `{"error":"rate_limited"}`
with a `Retry-After` header in seconds (5 attempts per minute per address). There is no overall limit: after 30
wrong codes (from all addresses together) the outstanding pairing codes are cancelled and answer 410
`{"error":"expired"}`; a new `baton pair` code works at once. Link-local (fe80::/10) and Tailscale
(fd7a:115c:a1e0::/48) IPv6 peers are counted per address, other IPv6 peers per /64.

Development only: a bridge started with `--insecure` serves plain `http://` / `ws://` and adds `tls=0` to the link.

WebSocket auth: an upgrade without a valid token gets HTTP 401 `{"error":"unauthorized"}` with
`WWW-Authenticate: Bearer`. A revoked device's sockets close with code 4001 ("Device revoked"); bridge
shutdown closes them with 1001.

mDNS: the bridge advertises `_baton._tcp` with TXT `id=<machineId>`, `name=<name>`, `fp=<first 16 hex of fp>`, `v=1`.
The app uses it to refresh addresses of already-paired machines and to show "nearby" unpaired ones.

## 2. Frames

```jsonc
// client → bridge
{"type":"req","id":"c17","method":"session.send","params":{ ... }}
// bridge → client (exactly one per req)
{"type":"res","id":"c17","ok":true,"result":{ ... }}
{"type":"res","id":"c17","ok":false,"error":{"code":"not_controllable","message":"…"}}
// bridge → client, unsolicited
{"type":"evt","event":"session.updated","seq":42,"data":{ ... }}
```

`seq` increases by 1 per event per connection. Error codes: `bad_request`, `unauthorized`,
`not_found`, `not_controllable`, `unsupported`, `agent_unavailable`, `conflict`, `timeout`,
`internal`.

The client must send `hello` first; other requests before it fail with `bad_request`.

## 3. Methods (client → bridge)

| method | params | result |
|---|---|---|
| `hello` | `{protocol:1, client:{name,version,platform,device}}` | `HelloResult` |
| `ping` | `{}` | `{now}` |
| `sessions.list` | `{}` | `{sessions: Session[]}` |
| `session.subscribe` | `{sessionId, limit?=200}` | `{session: Session, items: TranscriptItem[], cursor?: string}` — also starts item events for that session on this connection |
| `session.unsubscribe` | `{sessionId}` | `{}` |
| `session.history` | `{sessionId, cursor, limit?=100}` | `{items: TranscriptItem[], cursor?: string}` — older items, oldest first; no `cursor` = beginning reached. A page (here and in `session.subscribe`) holds at most about 4 MB of serialized items, so it can contain fewer than `limit` items: page by `cursor`, never treat a short page as the end |
| `session.send` | `{sessionId, text}` | `{}` — while `running`, managed sessions steer/queue the message. For an observed session with `capabilities.nudge` it is delivered as a labelled note from Baton through the agent's cross-session inbox (not a user prompt) |
| `session.interrupt` | `{sessionId}` | `{}` |
| `session.start` | `{agent, cwd, prompt, model?, mode?, effort?, ultracode?, group?, isolate?}` | `{session: Session}` — `effort` must be one of `AgentInfo.efforts` when the agent lists them (else `bad_request`); `ultracode: true` needs `AgentInfo.ultracode` (else `unsupported`); fan-out fields: see §6 |
| `session.takeover` | `{sessionId}` | `{session: Session}` — resumes an `observed`/`history` session as `managed` (may fork: returned `session.id` can differ) |
| `session.setMode` | `{sessionId, mode}` | `{}` |
| `session.setModel` | `{sessionId, model}` | `{}` |
| `session.stop` | `{sessionId}` | `{}` — ends the managed process; session becomes `history` |
| `session.rename` | `{sessionId, title}` | `{}` |
| `session.setEffort` | `{sessionId, effort}` | `{}` — one of the agent's `AgentInfo.efforts` (else `bad_request`); applies from the next turn. `unsupported`: the agent cannot change effort at all; `not_controllable`: this session cannot (`capabilities.setEffort` false or absent) |
| `session.setUltracode` | `{sessionId, enabled}` | `{}` — multi-agent orchestration for the session's next turns: Claude Code's session-scoped `ultracode` setting; for Codex the `ultra` reasoning effort (`false` returns to the previous effort); `enabled` is a boolean. `unsupported` / `not_controllable` as for `session.setEffort` (`capabilities.ultracode`) |
| `session.discardWorktree` | `{sessionId, deleteBranch}` | `{}` — fan-out cleanup (§6): stops the session if live, removes its worktree (`git worktree remove --force`) and optionally its branch; `not_controllable` while it or another session is still open in the worktree on the computer. Destructive: the phone confirms first |
| `machine.rename` | `{name}` | `{machine: MachineInfo}` — renames this computer for every phone: saved in the bridge config, re-advertised over mDNS, broadcast as `machine.updated`. Trimmed (inner runs of white space become one space), 1–64 characters with at least one visible one, no control characters, line breaks or bidirectional overrides (else `bad_request`); `""` restores the hostname. On the computer: `baton rename <name>` / `baton rename --reset` |
| `approval.respond` | `{approvalId, decision, message?, answers?}` | `{}` — `decision`: `allow` \| `allowAlways` \| `deny`; `answers` for `question` approvals: `{ "<questionId>": "<option label or free text>" }` |
| `projects.list` | `{}` | `{projects: Project[]}` — Baton's own fan-out checkouts (`~/.baton/worktrees/…`) are left out |
| `fs.list` | `{path?}` (default home) | `{path, parent?, entries: [{name, path, isDir, isProject, trusted?}]}` — directories only, hidden dirs skipped; `trusted` on project folders only |
| `settings.update` | `{awayMode?, codexSharedServer?}` | `{settings: BridgeSettings}` — `codexSharedServer: true` makes the bridge run a shared `codex app-server` on Codex's default control socket; `codex` terminal sessions started afterwards attach to it and become fully controllable (live view, send/steer, interrupt, approvals). Off by default, because attached terminal sessions run their commands in the bridge's environment and lose their backend if the bridge stops (docs/research/codex-protocol.md §7.6–7.7) |
| `hooks.install` | `{}` | `{machine: MachineInfo}` — "Approve from phone": writes `~/.baton/bin/baton-hook` and merges Baton's hook entries into `~/.claude/settings.json` (backup first). Only on explicit user action |
| `hooks.uninstall` | `{}` | `{machine: MachineInfo}` — removes exactly Baton's entries |

## 4. Events (bridge → client)

| event | data | notes |
|---|---|---|
| `session.updated` | `{session: Session}` | upsert; sent to every connection for every session change |
| `session.removed` | `{sessionId}` | |
| `item.added` | `{sessionId, item: TranscriptItem}` | only to connections subscribed to the session |
| `item.updated` | `{sessionId, item: TranscriptItem}` | full replacement of an existing item |
| `item.delta` | `{sessionId, itemId, field, text}` | append `text` to `item.text` (`field:"text"`) or `item.tool.output` (`field:"output"`) |
| `approval.requested` | `{approval: Approval}` | to every connection |
| `approval.resolved` | `{approvalId, sessionId, decision, resolvedBy}` | `resolvedBy`: `phone` \| `local` \| `timeout` \| `cancelled` |
| `notice` | `Notice` | human-facing event: turn finished, needs input, error, … |
| `settings.updated` | `{settings: BridgeSettings}` | |
| `machine.updated` | `{machine: MachineInfo}` | e.g. away state changed |

## 5. Types

```ts
type Agent = 'claude' | 'codex';
type SessionStatus = 'running' | 'waiting' | 'idle' | 'error' | 'ended';
//   running: working on a turn · waiting: blocked on an approval/question · idle: live, ready for input
//   error: last turn failed (still live) · ended: no live process
type Control = 'managed' | 'observed' | 'history';

interface Session {
  id: string;                 // `${agent}:${nativeId}` — stable per machine
  agent: Agent;
  nativeId: string;           // Claude session UUID / Codex thread id
  title: string;
  cwd: string;
  projectName: string;        // basename(cwd); a run at the root of its fan-out worktree shows the repository's name
  gitBranch?: string;
  status: SessionStatus;
  control: Control;
  origin: 'baton' | 'cli' | 'desktop' | 'ide' | 'exec' | 'unknown';
  model?: string;
  mode?: string;              // id from AgentInfo.modes
  createdAt: number;
  updatedAt: number;
  turnStartedAt?: number;     // set while running
  lastActivity?: string;      // ≤ 200 chars: last assistant text or tool title
  pendingApprovals: number;
  usage?: { inputTokens?: number; outputTokens?: number; costUsd?: number; contextPercent?: number };
  capabilities: { send: boolean; interrupt: boolean; setMode: boolean; setModel: boolean;
                  takeover: boolean; rename: boolean; stop: boolean;
                  nudge: boolean;     // send = labelled note into an observed session (UI: "Nudge")
                  setEffort: boolean; ultracode: boolean;     // these three may be absent on the wire: absent = false
                  discardWorktree: boolean }; // set by the bridge: the session has a fan-out worktree (§6), is not
                                              // open elsewhere, and no other live session works in that worktree
  resumeCommand?: string;     // e.g. `claude --resume <id>` / `codex resume <id>` to continue on the computer
  waitingFor?: string;        // what a waiting session waits for, e.g. "permission prompt"
  progress?: { done: number; total: number; current?: string };  // latest plan/todos: "3/7"
  effort?: string;            // current reasoning effort, when known
  ultracode?: boolean;        // multi-agent orchestration is on (Codex: exactly when effort === "ultra")
  group?: { id: string; label?: string; index: number; size: number };   // fan-out run it belongs to (§6)
  worktree?: { path: string; branch: string; baseBranch?: string; repoPath: string };  // isolated fan-out checkout
}

type ItemKind = 'user' | 'assistant' | 'reasoning' | 'tool' | 'system' | 'error';

interface TranscriptItem {
  id: string;                 // stable across reloads
  kind: ItemKind;
  ts: number;
  text?: string;              // markdown (assistant), plain (user/system/error), summary (reasoning)
  streaming?: boolean;        // deltas still arriving
  tool?: ToolCall;            // kind === 'tool'
  turnId?: string;
  via?: 'nudge' | 'queued';   // user items: a note sent from Baton (cross-session message) or a message queued while busy
  from?: string;              // nudge sender name, e.g. "Baton"
}

type ToolKind = 'shell' | 'edit' | 'write' | 'read' | 'search' | 'web' | 'task' | 'todo' | 'mcp' | 'plan' | 'workflow' | 'other';

interface ToolCall {
  name: string;               // raw: Bash, Edit, commandExecution, fileChange, mcp__x__y …
  kind: ToolKind;
  title: string;              // "npm test", "Edit src/app.ts", "Read README.md"
  status: 'pending' | 'running' | 'ok' | 'error' | 'denied';
  input?: string;             // command text or pretty JSON, ≤ 4 KB
  output?: string;            // tail, ≤ 16 KB
  exitCode?: number;
  diff?: string;              // unified diff, ≤ 64 KB
  path?: string;
  todos?: { text: string; status: 'pending' | 'in_progress' | 'completed' }[];
  durationMs?: number;
  orchestration?: Orchestration;   // kind 'workflow' (a multi-agent run) or 'task' (one sub-agent)
}

interface Orchestration {
  name?: string;              // workflow name, or the sub-agent's description
  status: 'running' | 'completed' | 'failed' | 'cancelled';
  phases: { title: string; status: 'pending' | 'running' | 'done'; done: number; total: number }[];
  agents: { id: string; label: string; phase?: string;
            status: 'queued' | 'running' | 'done' | 'failed' | 'skipped';
            startedAt?: number; endedAt?: number;
            activity?: string;        // latest tool title or text, ≤ 120 chars
            tokens?: number }[];      // at most 100, newest first when trimmed
  agentsDone: number;
  agentsTotal: number;
  startedAt?: number;
  endedAt?: number;
}

type ApprovalKind = 'command' | 'edit' | 'tool' | 'question' | 'plan' | 'permissions';

interface Approval {
  id: string;
  sessionId: string;
  agent: Agent;
  kind: ApprovalKind;
  title: string;              // "Run command", "Edit file", "Use WebFetch", "Claude has a question", "Approve plan"
  summary: string;            // ≤ 500 chars; longer text keeps head and tail around ` … [N more characters] … `
  detail?: string;            // full input / plan markdown, ≤ 16 KB, shortened the same way
  diff?: string;              // ≤ 64 KB, shortened the same way
  cwd?: string;
  reason?: string;            // agent's justification
  risk: 'low' | 'medium' | 'high';
  questions?: { id: string; question: string; header?: string; multiSelect: boolean;
                options: { label: string; description?: string }[] }[];
  decisions: ('allow' | 'allowAlways' | 'deny')[];
  alwaysLabel?: string;       // what allowAlways does: "Always allow Bash(npm test:*) in this project"
  createdAt: number;
  expiresAt?: number;
  source: 'managed' | 'hook';
}

interface Notice {
  id: string;
  kind: 'turn_complete' | 'needs_input' | 'error' | 'session_started' | 'session_ended' | 'info';
  level: 'info' | 'success' | 'warning' | 'error';
  title: string;              // "Claude finished · baton-api"
  body?: string;              // last assistant message excerpt
  sessionId?: string;
  ts: number;
}

interface AgentInfo {
  available: boolean;
  version?: string;
  error?: string;
  models: { id: string; label: string; description?: string; isDefault?: boolean }[];
  modes:  { id: string; label: string; description?: string; isDefault?: boolean }[];
  efforts?: string[];
  defaultEffort?: string;
  ultracode?: boolean;        // supports session.setUltracode and session.start {ultracode}; Codex may list "ultra" in efforts
}

interface MachineInfo {
  id: string;                 // stable random id `m_…`
  name: string;               // user-editable, default = hostname
  hostname: string;
  os: 'macos' | 'linux' | 'windows';
  arch: string;
  bridgeVersion: string;
  protocol: 1;
  agents: { claude: AgentInfo; codex: AgentInfo };
  away: boolean;              // computed now
  hooksInstalled: boolean;    // this bridge's relay is wired into ~/.claude/settings.json (entries left by
                              // an earlier install location count as not installed; installing replaces them)
  hosts?: string[];           // addresses to reach this bridge, best first (LAN, Tailscale 100.x + MagicDNS,
                              // .local), re-read every minute and on each connect; a change is broadcast as
                              // machine.updated. Phones merge it into the paired computer (reported first,
                              // earlier ones after, at most 8), so joining Tailscale later needs no re-pairing
}

interface BridgeSettings {
  awayMode: 'auto' | 'on' | 'off';
  awayIdleSeconds: number;
  codexSharedServer: boolean;   // opt-in "Codex terminal control" (see below), default false
}

interface HelloResult {
  protocol: 1;
  machine: MachineInfo;
  settings: BridgeSettings;
  sessions: Session[];
  approvals: Approval[];      // currently pending
  serverTime: number;
}

interface Project { path: string; name: string; lastUsed: number; agents: Agent[]; sessionCount: number;
                   trusted?: boolean }   // Claude Code workspace trust; untrusted folders run phone-started Claude
                                         // sessions without their project settings and hooks (FsEntry has it too).
                                         // A trusted parent folder counts. Omitted when unknown, e.g. while Claude
                                         // Code is not available on the computer
```

### 5.1 Modes

Claude (`AgentInfo.modes` ids = SDK permission modes): `default` ("Ask"), `acceptEdits`
("Auto-edit"), `plan` ("Plan"), `auto` ("Auto": a safety check approves or blocks each action), `dontAsk`
("Don't ask": anything not already allowed is denied), `bypassPermissions` ("Full auto"). Every mode a Claude session
can report is listed.

Codex (ids = approval policy, sandbox implied): `untrusted` ("Ask"), `on-request` ("Auto"
— workspace-write sandbox), `never` ("Full auto" — danger-full-access sandbox).

### 5.2 Decisions → agents

| decision      | Claude (SDK canUseTool / PermissionRequest hook) | Codex app-server |
|---------------|-----------------------------------------------|------------------|
| `allow`       | `{behavior:"allow", updatedInput}`            | `accept`         |
| `allowAlways` | allow + `updatedPermissions` from suggestions | `acceptForSession` |
| `deny`        | `{behavior:"deny", message}`                  | `decline`        |

Approval kinds and their decisions:

| kind | `allow` | `allowAlways` | `deny` (+ `message`) |
|---|---|---|---|
| `command` / `edit` / `tool` / `permissions` | allow once | allow + persist the rule in `alwaysLabel` (only offered when the agent suggested one) | deny; `message` is told to the agent |
| `question` | submit `answers` (`{questionId: label}`; multi-select labels joined with `", "`; free text allowed) | — | dismiss |
| `plan` | approve the plan, keep the mode | approve and switch to Auto-edit (`acceptEdits`) | keep planning; `message` = feedback |

The phone should require device unlock / biometrics for `allowAlways`, for `high`-risk `allow`, and
for switching a session to a "Full auto" mode.

### 5.3 Risk heuristic

`high`: `rm -rf`/`rm -r` outside cwd, `sudo`, `git push --force`/`-f`, `git reset --hard`, `curl … | sh`,
`chmod -R`, `mkfs`, `dd`, writes outside cwd, `DROP TABLE`, `kubectl delete`, `terraform apply`.
`medium`: other shell commands that write/install (`npm i`, `pip install`, `git push`, `git commit`), file edits.
`low`: read-only tools and commands (`ls`, `cat`, `git status`, `grep`, web search/fetch).

Any command over 16 KB, and any approval whose detail (over 16 KB) or diff (over 64 KB) had to be shortened, is
`high`. `low` is an allow-list of read-only forms: redirections, command or process substitution, `VAR=`/`env`
prefixes, `find -exec/-delete`, `sed` other than `sed -n '<lines>p'`, `awk`, output-file options and package scripts
(`npm run …`) are never `low`. Edits are judged by their symlink-resolved path.

## 6. Fan-out (one task, several agents)

The phone runs one prompt on several targets at once (computer × agent × project), then compares the runs and keeps
the best:

1. The phone makes a group id (UUID) and sends one `session.start` per target, possibly to different computers, each
   with `group: {id, label, index, size}` (`label` = the prompt's first line, ≤ 60 characters; `index` from 0).
   The bridge checks it: `id` 1–64 letters, digits, `-` or `_`; whole numbers `0 ≤ index < size ≤ 100`; anything else
   is `bad_request`. `label` is shortened to one line of at most 60 characters.
2. `isolate: "worktree"` (the default when two runs share one git repository on a computer) makes the bridge create a
   git worktree for that run before starting it: `~/.baton/worktrees/<repo>-<group8>-<index>` on a new branch
   `baton/<group8>-<index>` from the repository's current HEAD (`group8` = first 8 characters of the group id). The
   session runs there and reports `worktree`. If `cwd` is not inside a git repository the start fails with
   `bad_request` ("not a git repository"); `isolate: "none"` runs in `cwd` as is.
   * The run starts in the same subfolder of the checkout as `cwd` (or the nearest parent the commit has).
   * The checkout holds the committed state of HEAD: uncommitted changes of the user's checkout stay where they are.
     `baseBranch` is the branch HEAD was on (absent for a detached HEAD).
   * The repository's git hooks do not run while the worktree is created.
   * Errors: a repository without commits is `bad_request`; an existing folder or branch of that name (the same run
     started twice, e.g. a retry after a timeout) is `conflict`; no `git` on the computer is `unsupported`.
   * If the agent then fails to start, the worktree and its branch are removed again.
   * Without `group`, a random 8-character id stands in for `group8` and the index is 0 (one isolated session).
3. Bridges persist `group` and `worktree` per session across restarts (`~/.baton/session-meta.json`, mode 0600). The
   phone assembles groups (also across computers) from sessions that share `group.id`. Records of sessions that no
   agent has listed for 30 days are dropped, unless their worktree is still on disk. A `session.takeover` that forks
   a run hands its `group` and `worktree` to the new session; an original that is still open on the computer keeps
   them too (both work in the same checkout; the phone shows one session per `index`, the one it controls). A run
   that goes on under a new id in the same process (Claude Code's `/clear` starts a new conversation) takes its
   `group` and `worktree` along.
4. Keeping a winner needs no special method: the phone stops the other runs (`session.stop`, or `session.interrupt`
   for runs it does not own) and can ask the winner to merge its branch with `session.send`. Losing runs' worktrees
   stay until the user discards them with `session.discardWorktree` (after a confirmation on the phone).
5. `session.discardWorktree` only ever removes the worktree this bridge created and recorded for the session (a folder
   directly inside `~/.baton/worktrees`, never a symlink) and only deletes `baton/…` branches; in the repository only
   that checkout's own bookkeeping changes (never `git worktree prune`, which would also drop the user's own worktrees
   whose folders are missing at the moment). A live managed run is stopped first; a run that is open elsewhere
   (`observed`, `capabilities.discardWorktree` false) is `not_controllable`, and so is any run whose worktree another
   live session still works in (its `cwd` is in the checkout: the original of a forked takeover, a terminal session
   opened there); these are checked before anything is stopped. A session without a worktree is `unsupported`
   (`not_found` when the bridge knows neither). Uncommitted work in the worktree is lost; with `deleteBranch: false`
   the branch and its commits stay. Afterwards the session (and any other session recorded in the same checkout)
   keeps its `group` and loses `worktree`; it is still named after the repository. If the branch cannot be deleted
   (say, it is checked out elsewhere) the worktree is still removed and the answer is `conflict` with the reason.
