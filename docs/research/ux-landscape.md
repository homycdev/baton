# Baton: UX landscape and Material 3 Expressive design

Research doc, UX track. Date: 2026-12-11. Scope: competitor survey, feature priorities, Material 3 Expressive (M3E) design guidance, information architecture, and a screen-by-screen UX spec for the Baton Android app. Baton is Kotlin and Jetpack Compose, Pixel-first, with a Node/TypeScript bridge on each computer that talks to the phone over WebSocket.

**Confidence labels**
- **VERIFIED**: checked this session against a primary artifact: AndroidX AAR or sources jar, Android SDK `android.jar` or `api-versions.xml`, official docs, or local CLI output (Codex CLI 0.146.0, Claude Code CLI 2.1.132).
- **UNVERIFIED**: third-party claims, inferences, or things I could not check. Treat as hypotheses.
- Unlabelled design recommendations are proposals, not facts.

**Privacy note.** No conversation text from local agent transcripts was used. Protocol shapes below come from generated schemas and public docs. Placeholder values only.

---

## 0. TL;DR: key findings and decisions

1. **The market gap is a native Android "mission control" that works across machines and agents.**
   - The first-party remotes are single-vendor. Claude Code Remote Control lives in the Claude app. Codex remote control lives in the ChatGPT app.
   - Both route through the vendor's cloud.
   - Most indie apps are iOS-first: Remodex, Punk Code, Kibbler, Moshi, Sozoro. Happy, Paseo and Litter are cross-platform, but none of them is built around Android-only surfaces.
   - Baton's lane:
     - One inbox for Claude Code and Codex across all of the user's computers.
     - LAN or Tailnet first, with no transcript storage in a third-party cloud.
     - Android-only surfaces: Live Updates, Quick Settings tiles, rich haptics.
2. **Approvals are the hero interaction.** Every competitor's top complaints are about approvals:
   - missed or late pushes;
   - stale or duplicated prompts that were already answered on the desktop;
   - approval UI that is too easy to miss or too easy to fat-finger.
   
   Baton's core loop is **Notice → Triage → Decide → Steer → Verify**, optimized to finish in under 5 seconds for the low-risk case.
3. **A unified session-state model** (section 2.6) drives triage, notifications, the QS tile, and the widget. Both agents expose the signals needed. **VERIFIED**:
   - Codex app-server `ThreadStatus` has `activeFlags: "waitingOnApproval" | "waitingOnUserInput"`.
   - Claude Code exposes `PermissionRequest`, `Notification`, `Stop` and `StopFailure` hooks, or Agent SDK `canUseTool`.
4. **Approval decisions map 1:1 to agent-native permission primitives.** Baton keeps no rule engine of its own. Exact JSON is in section 2.7. **VERIFIED**:
   - Codex: `"accept" | "acceptForSession" | {acceptWithExecpolicyAmendment} | {applyNetworkPolicyAmendment} | "decline" | "cancel"`.
   - Claude: `behavior: allow|deny` plus `updatedPermissions[]` with `destination: session|localSettings|projectSettings|userSettings`.
   
   Risk labels are advisory UI only. High and Critical require hold-to-approve, and Critical also requires biometric step-up. "Always allow" always shows the exact rule and the file it is written to.
5. **Notifications** (section 4.8):
   - Approvals use a high-importance heads-up with actions. Allow uses `setAuthenticationRequired(true)`, API 31, so it needs an unlocked device.
   - Running sessions the user explicitly started or follows get an Android 16 **Live Update** (`ProgressStyle`):
     - plan steps become segments;
     - approvals become points;
     - the status-bar chip shows text shorter than 7 characters, which the docs guarantee to show in full: `Review`, `3/7`, `12m`.
   - Chat-like and promotional uses stay out of Live Updates, per Google's guidelines.
6. **Visual system: dark-first, Pixel-native, built on M3E.**
   - Palette: a static "graphite + periwinkle + amber" brand scheme generated with Material Color Utilities (TonalSpot, spec 2021).
   - Options: wallpaper dynamic color and an AMOLED-black variant.
   - Type: Google Sans Flex for UI and Google Sans Code for code. Both are SIL OFL.
   - Shapes: `MaterialShapes` used as agent, machine and status glyphs. Running sessions use a `LoadingIndicator` with per-agent polygon sets.
   - Motion: `MotionScheme.expressive()`.
7. **Haptics, "the new Pixel vibration APIs".** A semantic vocabulary of about 19 moments (section 4.12) on a capability ladder:
   - `VibrationEffect.Builder` with presets, envelopes and automatic fallback. **API 37.2 (`VERSION_CODES_FULL.CINNAMON_BUN_2` = 3700002), the December 2026 platform release.** The haptics guide calls it "Android 16 (26Q4)", but the class only exists in the 37.2 `android.jar`.
   - Then `BasicEnvelopeBuilder` (API 36).
   - Then `Composition` primitives (API 30/31).
   - Then `HapticFeedbackConstants`.
   
   A **Haptics Lab** screen exposes device capabilities and lets users audition and tune patterns. The approval notification channel gets a distinctive custom waveform through `NotificationChannel.setVibrationEffect` (API 35).
8. **Build path.** Material3 **1.5.0** stable (Compose BOM 2026.12.00) requires **compileSdk 37** per its AAR metadata. Only android-36 and 36.1 are installed.
   - **Path B (recommended):** install `platforms;android-37.0`, or 37.2 to compile the new haptics APIs directly. Then compileSdk 37 with targetSdk 36 for the MVP, which avoids Android 17's local-network permission enforcement.
   - **Path A (zero-install):** compileSdk 36.1 plus `material3:1.5.0-alpha18`, with Compose UI 1.11.x. Details in section 5.1.

---

## 1. Competitive landscape (as of December 2026)

### 1.1 Architecture taxonomy

| Pattern | How it works | Examples | Pros | Cons |
|---|---|---|---|---|
| First-party cloud relay | CLI or desktop app registers with the vendor cloud over outbound HTTPS. The phone app talks to the vendor cloud. | Claude Code Remote Control, Codex via ChatGPT app | Zero networking setup; vendor push; polished | Single vendor; data on vendor servers; outages and auth friction; 1 session limits (Claude interactive) |
| CLI wrapper + relay | Wrapper process spawns the agent CLI and mirrors I/O to a relay server. Phone connects to the relay. | Happy (original CLI), Omnara (original) | Works with any terminal | Wrapping breaks local UX (garbled input after remote→local); relay outages |
| Local bridge/daemon + direct connection | Daemon on each computer speaks the agent's native API (Codex app-server, Claude hooks/SDK). Phone connects directly over LAN or Tailscale, optionally via relay. | Sozoro (ex CC Pocket), Remodex, Paseo, Litter, Happy Agent daemon, **Baton** | Native structured events (approvals, diffs, plans); privacy; low latency | Reachability when off-LAN; push needs some cloud or persistent connection |
| Terminal in browser | Local server exposes PTYs over HTTP/WebSocket and renders a web terminal. | VibeTunnel, claudecodeui shell tab, porterminal | Works with every CLI; full fidelity | Terminal on a phone is painful; approvals are keystrokes; no structured triage |
| SSH/mosh terminal apps | Phone SSH client attaches to tmux; agent hooks send pushes. | Moshi, MT (Mosh Terminal), Termius, Blink, Termux + tmux + Tailscale | Universal, no extra daemon | Same as above, plus key handling and reconnect pains |
| Desktop orchestrators | Desktop app runs many agents in worktrees with diff/PR review; some add a phone companion. | Conductor, Crystal → Nimbalyst | Great at parallelism and review | Desk-bound; mobile is secondary |

### 1.2 Product notes

#### Claude Code Remote Control + Claude app (first-party)

Sources: [mobile docs](https://code.claude.com/docs/en/mobile), [Remote Control docs](https://code.claude.com/docs/en/remote-control), [hooks](https://code.claude.com/docs/en/hooks). All **VERIFIED**: fetched copy at `.../scratchpad/ux/cc-remote-control.md`.

**Architecture**
- `claude remote-control` (alias `claude rc`) runs a server mode. Alternatives: `claude --remote-control` / `--rc`, or `/remote-control` (`/rc`) inside a session.
- Connections are outbound HTTPS only. The CLI registers with the Anthropic API and polls.
- Transcripts are stored on Anthropic servers.
- Server-mode flags:
  - `--name`, `--remote-control-session-name-prefix`
  - `-c/--continue` (v2.1.200+), `--session-id`
  - `--spawn same-dir|worktree|session`, `--capacity <N>` (default 32), `--[no-]create-session-in-dir`
  - `--permission-mode`, `--settings <file>` (v2.1.321+), `--chrome/--no-chrome`, `-d/--debug[=filter]`, `--verbose`
- Pressing space shows a QR code.
- Phone surfaces: the Claude iOS and Android app (Code tab) and claude.ai/code.

**Features**
- Session list.
- Live transcript.
- Permission prompts and `AskUserQuestion` forwarded to the phone. These stay open until answered. Some other dialogs expire after 5 minutes (`dialogExpiry`).
- Permission modes Manual, Accept edits, Plan and Auto. Bypass is not available from the app.
- Model and effort control from the device (v2.1.238+ / v2.1.234+).
- Fork from browser (v2.1.277+).
- Diff pane.
- Prefill link: `claude.ai/code/new?repo=&branch=&mode=plan|code&model=&q=`.
- Push settings under `/config`: "Push when Claude decides" and "Push when actions required".
- Push is skipped while you type in the connected terminal.
- `CLAUDE_CLIENT_PRESENCE_FILE` is a marker file that suppresses pushes while you are at the machine. The docs suggest a screen-lock listener. This is direct precedent for Baton's **away mode**.

**Limits**
- One remote session per interactive process.
- Server mode gives up after about 10 minutes of network outage.
- Pro, Max, Ultra, Team or Enterprise plan required. Not available with API keys, Bedrock, or a custom base URL.
- HIPAA orgs have it disabled.
- **Local check (VERIFIED):** the installed Claude Code 2.1.132 refuses `claude remote-control` with "Version 2.1.139 or higher is required". The docs reference features up to v2.1.340. Baton's bridge must detect agent CLI versions and surface update hints. It must also not depend on Remote Control.

**Praise and complaints**
- Praised as a great remote viewer that is not mobile-first ([Builder.io](https://www.builder.io/blog/claude-code-mobile-phone)).
- Simon Willison notes the one-session-at-a-time limit ([post](https://simonwillison.net/2026/Feb/25/claude-code-remote-control/)).
- HN thread ([item 47148454](https://news.ycombinator.com/item?id=47148454)) complaints:
  - stop doesn't interrupt;
  - disconnects;
  - sessions vanish;
  - stuck in plan mode;
  - raw XML in the transcript;
  - one session only;
  - QR only shown on later runs;
  - GitHub connection required;
  - duplicate prompts that were already approved on the desktop.
- HN wishes: reliable interrupt and reconnect, multiple sessions, start sessions from the phone, push when waiting, a mission-control view, voice, diff and file viewing.
- [dev.to (shimo4228)](https://dev.to/shimo4228/claude-code-from-iphone-plugging-3-holes-in-remote-control-17cf):
  - can't start sessions from the phone (workaround: tmux + `claude --remote-control`);
  - login expiry needs a desktop browser;
  - keychain issues for git push.

**Lessons for Baton**
- Implement presence-aware push.
- Resolve and dismiss prompts answered elsewhere.
- Make interrupt reliable.
- Allow starting sessions from the phone.
- Support many concurrent sessions.

#### Codex remote control via ChatGPT app (first-party)

Sources: [OpenAI announcement](https://openai.com/index/work-with-codex-from-anywhere/) (May 14, 2026), [remote connections docs](https://learn.chatgpt.com/docs/remote-connections), [9to5Mac](https://9to5mac.com/2026/05/14/openai-brings-codex-control-to-chatgpt-for-iphone-and-android/).

**Architecture**
- Host: the Codex/ChatGPT desktop app. Set up in desktop Settings > Connections > "Control this Mac or PC" via QR. SSH remote hosts are supported.
- Traffic goes over the OpenAI relay.
- Available on all ChatGPT plans, including Free and Go, per the announcement.

**Features**
- Thread list and live threads.
- Approvals and answering questions.
- Model changes.
- Starting new threads.
- Reviewing diffs, test results, terminal output and screenshots.
- Notifications.
- Handoff between hosts.

**CLI side (VERIFIED, local `codex --help`, 0.146.0)**
- `codex remote-control [experimental]` with `start | stop | pair` ("Create and print a short-lived manual pairing code") and `--json`.
- `codex app-server --listen stdio:// | unix:// | ws://IP:PORT`, plus `daemon` and `proxy` subcommands.

**App-server remote-control RPCs (VERIFIED)** via `codex app-server generate-ts --experimental` into `.../scratchpad/ux/codex-schema/ts-exp`. This upgrades the third-party report ([danielvaughan](https://codex.danielvaughan.com/2026/06/06/codex-cli-remote-control-mobile-pairing-app-server-v2-remodex/)) to verified:

```ts
// requests (experimental)
"remoteControl/enable"  params {ephemeral?: boolean}  -> {status, serverName, installationId, environmentId: string|null}
"remoteControl/disable" params {ephemeral?: boolean}  -> same shape
"remoteControl/status/read"                            -> same shape
"remoteControl/pairing/start"  params {manualCode?: boolean}
     -> {pairingCode: string, manualPairingCode: string|null, environmentId: string, expiresAt: bigint}
"remoteControl/pairing/status" params {pairingCode?: string|null, manualPairingCode?: string|null} -> {claimed: boolean}
"remoteControl/client/list"    params {environmentId, cursor?, limit?, order?: "asc"|"desc"}
     -> {data: RemoteControlClient[], nextCursor: string|null}
"remoteControl/client/revoke"  params {environmentId, clientId} -> {}
// notification
"remoteControl/status/changed" {status: "disabled"|"connecting"|"connected"|"errored", serverName, installationId, environmentId}
// RemoteControlClient = {clientId, displayName, deviceType, platform, osVersion, deviceModel, appVersion, lastSeenAt: bigint|null}
```

These RPCs pair with OpenAI's cloud environment, not with a third-party app. Baton should treat them as a status signal at most. Baton drives Codex through the regular app-server thread and turn API (section 2.6). The "client list + revoke" model is a good pattern to copy for Baton's per-machine device list.

**Complaints**
- [openai/codex#22773](https://github.com/openai/codex/issues/22773) (closed as not planned):
  - 403s;
  - contradictory host status and a stale thread list;
  - late or missing push;
  - a wrong "Implement this plan?" prompt after compaction;
  - stale plan cards blocking steering;
  - faint or oversized plan and approval UI;
  - slow streaming on large sessions;
  - tasks stall while the phone is locked;
  - battery drain.
- [OpenAI forum 1381134](https://community.openai.com/t/codex-approval-requests-should-trigger-mobile-push-notifications/1381134): approvals are "too easy to miss". Users ask for:
  - push for approval waits;
  - a persistent "Waiting for approval" status;
  - badges;
  - a prominent approve button;
  - notification text naming the action;
  - preferences and repeating alerts.

**Lessons for Baton**
- Notification copy must name the action, for example "Allow `git push origin main`?".
- Show a persistent waiting state with an elapsed timer.
- Use one escalation re-alert.
- Clear stale cards when the server reports `serverRequest/resolved`.
- Virtualize long transcripts.

#### Happy (slopus/happy)

Sources: [GitHub](https://github.com/slopus/happy) (about 25k stars, MIT), [site](https://happy.engineering/).

**Architecture**
- Original `happy` CLI wrapper (`happy claude|codex`), now in maintenance.
- Self-hostable `happy-server` relay (TypeScript).
- End-to-end encryption. Exact algorithms are **UNVERIFIED**:
  - QR with a one-time public key;
  - the phone returns a sealed account key;
  - per-session random keys.
- Push via a Cloudflare Worker (APNs/FCM).
- Now ships native iOS (Swift) and **Android (Kotlin/Compose)** apps, plus Happy Desktop and the Happy Agent daemon (SQLite, survives restarts).

**Features**
- Push on permission, finish and clarification.
- Allow/Deny with remember-for-session.
- Slash commands.
- Voice (ElevenLabs, 20 free minutes per 30 days).
- Multi-session.
- Offline history.

**Complaints (GitHub issues)**
- Hosted relay outages: [#319](https://github.com/slopus/happy/issues/319), [#323](https://github.com/slopus/happy/issues/323), [#1866](https://github.com/slopus/happy/issues/1866).
- Push not delivered or blank: [#1383](https://github.com/slopus/happy/issues/1383), [#1464](https://github.com/slopus/happy/issues/1464), [#1511](https://github.com/slopus/happy/issues/1511), [#1870](https://github.com/slopus/happy/issues/1870).
- Codex permission stuck: [#302](https://github.com/slopus/happy/issues/302), [#661](https://github.com/slopus/happy/issues/661).
- `AskUserQuestion` shown as a permission: [#375](https://github.com/slopus/happy/issues/375).
- Garbled input after remote→local: [#613](https://github.com/slopus/happy/issues/613).
- "Error" status while connected: [#732](https://github.com/slopus/happy/issues/732).
- Lost history: [#527](https://github.com/slopus/happy/issues/527).
- Missed messages after backgrounding: [#1308](https://github.com/slopus/happy/issues/1308).
- Sending a message aborts a pending permission: [#1735](https://github.com/slopus/happy/issues/1735).
- Feature request for actionable Allow/Deny buttons in pushes: [#1908](https://github.com/slopus/happy/issues/1908).
- Request to suppress pushes when driven locally: [#1918](https://github.com/slopus/happy/issues/1918).
- Android:
  - each push tap stacks another screen ([#1901](https://github.com/slopus/happy/issues/1901));
  - composer stranded mid-screen ([#1900](https://github.com/slopus/happy/issues/1900));
  - machine forgotten after restart ([#1998](https://github.com/slopus/happy/issues/1998));
  - text selection scrolls away ([#2149](https://github.com/slopus/happy/issues/2149)).

**Lessons for Baton**
- Notification taps must use `singleTop` / `launchMode` with deep-link dedupe.
- Keep pending approvals separate from composing.
- Treat questions as a separate type from permissions.
- Persist pairing in the Keystore.
- Make transcript text selection first-class.
- A fork, "Happier", adds Gemini and OpenCode, which shows demand for multi-agent support.

#### Omnara

Sources: [GitHub](https://github.com/omnara-ai/omnara), [HN 44878650](https://news.ycombinator.com/item?id=44878650).
- Began as a Claude Code wrapper (`pip install omnara`) with push, email and SMS alerts and one-tap approvals. Priced at $9/month after 10 sessions.
- Praised for push approvals and a clean UI.
- Concerns:
  - data stored on their servers;
  - code review on a phone is tedious;
  - copy-paste bugs;
  - no Android at launch.
- Has since pivoted to a managed agent platform (`omnarad` daemon, Postgres event log; Apache-2.0). **Lesson:** "approve from phone" alone is not a moat. Triage, steering and verification matter.

#### VibeTunnel (amantus-ai)

Sources: [GitHub](https://github.com/amantus-ai/vibetunnel), [steipete](https://steipete.me/posts/2025/vibetunnel-turn-any-browser-into-your-mac-terminal).
- macOS menu-bar app plus a Node server. `vt` forwards a PTY.
- Web UI built with Lit and ghostty-web.
- Remote access via Tailscale, ngrok or Cloudflare.
- Auth modes: PAM, env user/pass, SSH keys, or none.
- Git follow mode and activity indicators.
- iOS app in progress. No Windows support.
- **Lesson:** full terminal fidelity is a power-user escape hatch, not the primary phone UX. Baton should offer it later (P2), read-only first.

#### claudecodeui / CloudCLI (siteboon)

Source: [GitHub](https://github.com/siteboon/claudecodeui).
- Responsive web UI for Claude Code, Cursor CLI and Codex.
- Chat, shell terminal, file explorer, git explorer.
- Reads sessions from `~/.claude`.
- Tools disabled by default.
- AGPL-3.0. Published as npm `@cloudcli-ai/cloudcli`, Node 22+.
- **Lesson:** discovering existing sessions from disk is expected. Users don't want to start everything through the remote tool.

#### Sozoro (formerly CC Pocket)

Source: [App Store id6759188790](https://apps.apple.com/us/app/id6759188790).
- A bridge runs on the computer. It is started by the Mac app or with `npx sozoro-bridge@latest`.
- The phone connects directly, with no relay. Firebase is used only for optional push.
- Supports Tailscale and QR or pairing links.
- Multi-agent: Codex, Claude and Antigravity.
- Session cards show 5-hour and weekly usage plus context usage.
- One unified approvals list across sessions.
- Diffs with line comments, git operations, voice, an offline message queue, and a terminal.
- Rated 5.0 from 8 ratings.
- Closest competitor to Baton's architecture. iOS-first; an Android version is **UNVERIFIED**.

#### Remodex

Sources: [GitHub (Emanuele-web04/remodex)](https://github.com/Emanuele-web04/remodex), [App Store id6760243963](https://apps.apple.com/us/app/6760243963). Which repo is canonical is **UNVERIFIED**; forks such as iCodex exist.
- iOS app plus `phodex-bridge`, a Node launchd daemon that talks to `codex app-server`.
- QR with an Ed25519 identity key.
- Key agreement and encryption: X25519 + HKDF, then AES-256-GCM.
- Keychain-based trusted reconnect.
- Default relay `wss://api.phodex.app/relay`, or self-hosted.
- **Lesson:** device-identity pinning plus trusted reconnect is table stakes.

#### Paseo (getpaseo/paseo)

Sources: [GitHub](https://github.com/getpaseo/paseo) (AGPL-3.0), [HN 47530027](https://news.ycombinator.com/item?id=47530027).
- TypeScript daemon, Expo mobile and web apps, Electron desktop app, and a CLI.
- Agents: Claude Code, Codex, OpenCode, Copilot, Pi and more.
- Worktrees, split panes, a git panel, voice.
- Optional E2E relay on Cloudflare Durable Objects.

#### Litter (dnakov/litter)

- Native iOS and Android Codex client with a shared Rust core (UniFFI).
- Discovery over Bonjour, Tailscale or LAN, plus SSH.
- iOS listing "Kitty Litter": [App Store id6759521788](https://apps.apple.com/app/id6759521788).

#### Smaller iOS-first apps

- **Punk Code** ([App Store](https://apps.apple.com/be/app/punk-code/id6759588982)):
  - approve or deny without unlocking;
  - parallel instances;
  - voice;
  - modes Plan, Ask, Auto and Dangerous.
- **Kibbler** ([App Store](https://apps.apple.com/mx/app/kibbler/id6756947351)): iOS app plus a JetBrains plugin, with an Approval Mode that shows diffs. This is the most likely match for "Kibitz".
- **CodeRemote:** not found. Similar apps:
  - [Remote Codetrol](https://apps.apple.com/cv/app/remote-codetrol/id6755246569)
  - [Forge Remote](https://apps.apple.com/us/app/forge-remote/id6760141378)
  - [Code Messenger](https://apps.apple.com/app/code-messenger/id6759791291)
  - Claude Code Notifier Companion
- **Lesson:** "approve without unlocking" is popular but risky. Baton allows it only for read-only and low risk, as a user opt-in.

#### Terminal route

- **Moshi** ([App Store](https://apps.apple.com/us/app/6757859949)): SSH/mosh client with webhook alerts.
- **MT – Mosh Terminal** ([Product Hunt](https://www.producthunt.com/products/mt-mosh-terminal)): Claude and Codex hooks send push, and tapping a push resumes the tmux session.
- DIY: tmux + Tailscale + Termius, Blink, Echo or Termux.
- Users praise the universality and complain about tiny keys, reconnect pains, and no structure.

#### Desktop orchestrators

- **Conductor** ([site](https://www.conductor.build/docs), YC):
  - Mac app, Apple Silicon only;
  - runs Claude Code, Codex, Cursor, OpenCode and others in parallel, each in its own worktree;
  - per-workspace diff, checks, PR, merge, archive.
- **Crystal** (stravu) was discontinued in February 2026 and became **Nimbalyst** ([site](https://www.nimbalyst.com/)):
  - desktop app with kanban sessions and worktrees;
  - iOS companion;
  - MIT license.
- **Lesson:** "workspace = branch/worktree + diff + PR" is the mental model power users bring to the phone. Baton's session detail should expose branch and worktree, the diff, and the PR status.

### 1.3 Feature matrix

Y = yes, P = partial or via workaround, N = no, ? = not verified.

| Product | Multi-machine | Claude | Codex | Live transcript | Approvals | Push | Voice | Diff | Start session | Files | Terminal | Android native | No vendor cloud |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Claude RC + Claude app | Y | Y | N | Y | Y | Y | ? | Y | P (server mode, cloud) | ? | N | Y | N |
| Codex via ChatGPT app | Y | N | Y | Y | Y | Y | ? | Y | Y | ? | P (output) | Y | N |
| Happy | Y | Y | Y | Y | Y | Y | Y | ? | Y (daemon) | ? | N | Y | Y (self-host relay) |
| Omnara (original) | P | Y | ? | Y | Y | Y | ? | ? | ? | ? | N | P | N |
| VibeTunnel | N | Y (any CLI) | Y (any CLI) | P (raw TTY) | P (keys) | ? | N | N | Y | ? | Y | N (web) | Y |
| claudecodeui | N | Y | Y | Y | P | ? | ? | P | Y | Y | Y | N (web) | Y |
| Sozoro | ? | Y | Y | Y | Y (unified list) | Y | Y | Y (+comments) | ? | ? | Y | ? | Y |
| Remodex | ? | N | Y | Y | Y | ? | ? | ? | ? | ? | N | N | P (relay) |
| Paseo | ? | Y | Y | Y | ? | ? | Y | Y | Y | ? | Y | Y (Expo) | Y (opt. relay) |
| Litter | Y | N | Y | Y | ? | ? | ? | ? | ? | ? | N | Y | Y |
| Moshi / MT | Y | Y (any) | Y (any) | P (raw) | P (keys) | Y (hooks) | P | N | Y | N | Y | N | Y |
| **Baton (target)** | **Y** | **Y** | **Y** | **Y** | **Y (risk-aware)** | **Y** | **Y (on-device)** | **Y** | **Y** | P1 | P2 | **Y** | **Y** |

### 1.4 Recurring complaints and Baton's design response

| Complaint, seen across products | Evidence | Baton response |
|---|---|---|
| Missed or late approval pushes | codex#22773, forum 1381134, happy#1383/#1511 | Dedicated HIGH channel. Copy names the action. Persistent "waiting Xm" state. One escalation re-alert at 10 min while away. Live Update chip switches to `Review`. QS tile and widget counts. |
| Stale or duplicate prompts already answered on desktop | HN 47148454, codex#22773 | Bridge emits `resolved` events (Codex `serverRequest/resolved`; Claude hook completion). The phone collapses the card to "Resolved on MacBook · Allowed" and cancels the notification. |
| Stop doesn't stop | HN 47148454 | Stop is a first-class control: the composer send button morphs to stop. Codex `turn/interrupt`; Claude SDK interrupt or SIGINT. Show a "Stopping…" then "Stopped" state, with a forced kill after a timeout (bridge). |
| Disconnects, vanished sessions, lost machine after restart | Happy #1998, HN | Pairing persisted in the Keystore. Auto-reconnect with backoff and network callbacks. The cached transcript stays visible read-only. The bridge owns session state, so the phone is a view. |
| Can't start sessions from phone | dev.to, HN | New-session sheet: machine → project → agent → mode → prompt. |
| Transcript noise: raw XML, giant outputs, slow streaming | HN, codex#22773 | Typed tool cards. "Explored N files" grouping. Collapsed outputs with tail. Lazy list virtualization. Server-side truncation. |
| Approval UI too easy to miss or too easy to fat-finger | forum 1381134 | Hero "Needs you" stack. Swipe or hold gestures with haptic thresholds. No fling-to-approve. Risk labels. Biometric for Critical. |
| Privacy of relays | Omnara HN, happy#1833 | LAN or Tailnet first. If a push relay is ever added, it carries content-free wake-ups only (section 2.8). |
| Notification tap stacks screens (Android) | happy#1901 | `launchMode="singleTop"` plus Navigation 3 back-stack dedupe on deep link. |
| Battery drain while phone locked | codex#22773 | No polling. Socket only when foreground or followed. FGS limits respected. Lifecycle-aware streaming (section 2.8). |

### 1.5 Where Baton can win

1. **Android-native depth:**
   - Live Updates with `ProgressStyle`, and `MetricStyle` on API 37;
   - QS tiles and Glance widgets;
   - Pixel Watch notification bridging;
   - rich haptics with the newest `VibrationEffect.Builder`;
   - M3 Expressive.
2. **Both agents and every machine in one triage list.** Neither first-party app does this.
3. **Risk-aware approvals** that map exactly to agent-native permission rules, so desk and phone behave the same.
4. **Local-first privacy.** Direct connection, with no transcript leaving the user's machines and phone.
5. **Presence-aware notifications (away mode).** Quiet when the user is at the desk, loud when away.

---

## 2. Feature priorities

### 2.1 Product principles

1. **Glanceable first.** Answer "does anything need me?" within 1 second, from the status-bar chip, the QS tile, the widget, or the top of Home.
2. **Decide safely with one hand.** Use thumb-zone bottom sheets and gestures with physical feedback. Never allow fling-to-approve, and never approve from a list swipe.
3. **Agent-native semantics.** Mirror Claude and Codex permission rules exactly, so desk and phone behave the same. Baton keeps no second rule engine in the MVP.
4. **The bridge is the source of truth; the phone is a remote.** Every action carries a client request ID and is idempotent. Resolved-elsewhere is a normal state, not an error.
5. **Calm by default.** Alert and haptic strength scale with importance and frequency. Presence-aware (away mode). Guidance on choosing between buzzy haptics and none: "choose no haptics" (developer.android.com haptics design principles).
6. **Local-first privacy.** Transcripts and code stay on the user's machines and phone.

### 2.2 MVP (P0): must ship

| ID | Feature | Why (evidence) | Acceptance criteria |
|---|---|---|---|
| P0-1 | **QR pairing + trusted reconnect** (per-device token, TLS key pinning, revoke) | Remodex/Happy pattern; happy#1998 | Pair in under 60 s. Survives phone reboot and app update. Fingerprint mismatch hard-blocks. Revoking from phone or bridge works both ways. |
| P0-2 | **Multi-machine triage Home** | HN "mission control"; neither first-party app does both agents | All sessions from all paired machines in one list, sorted by urgency (section 2.6). Machine and agent filter chips. State changes appear within 1 s on LAN. Offline machines show cached state. |
| P0-3 | **Session detail**: live transcript, typed tool cards, plan/todo card, follow-tail | Raw-XML and noise complaints | Streaming text. Low-signal tools grouped ("Explored 7 files"). Outputs collapsed to a tail. Text selection and copy work. "N new" pill when scrolled up. |
| P0-4 | **Approvals**: sheet, inline card, notification actions; questions and plan approvals | Top complaint everywhere | Risk label with reasons. Swipe (Low/Med) or hold (High/Crit). Once, session and always map to native rules (section 2.7). Deny with message. Deny & stop. Resolved-elsewhere sync. `AskUserQuestion` / `request_user_input` render as option buttons. `ExitPlanMode` renders as a plan card. |
| P0-5 | **Composer**: send, steer or queue, interrupt, quick replies, slash passthrough | HN "stop doesn't stop" | Send works while running (Codex `turn/steer`; Claude queue). Stop is always reachable within 1 tap. Quick-reply chips are contextual. |
| P0-6 | **Diff viewer** (per turn, per file) | Diff review is the #2 phone task | Unified diff, syntax colors, wrap toggle, per-file collapse, next/prev change. |
| P0-7 | **Notifications**: channels, heads-up approvals, finished/failed, grouping, deep-link dedupe | Missed pushes; happy#1901 | Approval copy names the action. Tapping opens the exact request. No duplicate screens. `POST_NOTIFICATIONS` onboarding. |
| P0-8 | **Live Update for started or followed sessions** (`ProgressStyle`, chip text) | Android 16 differentiator; cheap with core 1.17+ | Chip shows `3/7`, `Review`, or `12m`. The notification ends when the turn completes. Only sessions the user starts or follows get one. |
| P0-9 | **Reconnect and offline** | Disconnect complaints | Exponential backoff from 1 to 30 s. Immediate retry on network change and on app foreground. Cached transcripts in Room. Drafts queue while offline. |
| P0-10 | **New session sheet** | dev.to and HN: "can't start from phone" | Machine → project (recent dirs) → agent → mode/model → prompt → Start. Choices remembered per project. |
| P0-11 | **Security basics** | Trust | Optional biometric app lock. Biometric step-up for Critical approvals. Activity (audit) log of every remote decision. |
| P0-12 | **Haptic vocabulary + basic Haptics Lab** (capability readout, audition) | User request: "new API for pixel vibrations" | Section 4.12 moments implemented with the fallback ladder. Strength setting: Off / Subtle / Standard / Strong. |
| P0-13 | **Theme**: dark/light/system, brand palette, wallpaper-color toggle | Pixel-native feel | Section 3.3. |
| P0-14 | **Capability badges** for managed vs observed sessions | Discovery expectations (claudecodeui) | Sessions found on disk but not attached show "View only" with an explanation and an "Attach / resume" action if the bridge supports it. |

### 2.3 Fast follow (P1)

- **Away mode** with bridge-side presence (section 2.10). The MVP ships a manual Desk/Away toggle only.
- **QS tiles**: "Needs you" and "Away mode" (section 4.9).
- **Glance widget**: "Agents" summary (section 4.9).
- **Push-to-talk dictation** with on-device ASR and repo vocabulary biasing (section 4.3). In the MVP, Gboard voice typing already covers basic dictation.
- **`MetricStyle` and semantic colors on API 37**, for elapsed, step and wait metrics and danger/caution/safe tinting.
- **Usage and limit chips**: Codex `account/rateLimits/*`, Claude quota notifications.
- **Read-only file browser** with "mention in prompt".
- **Diff line comments** that send "Re: `path:line` …" to the agent.
- **Image attachments**: camera or screenshot to prompt.
- **MCP elicitation forms**.
- **Adaptive layouts** for Pixel Fold and Tablet: list-detail, plus diff as a third pane.

### 2.4 Delighters (P2)

- **Haptics Lab editor**: drag envelope control points; import/export via `VibrationEffect.parseFromXml` (API 37.2).
- **Pixel Watch**: approvals with hold-to-approve and watch haptics; tile with counts.
- **"While you were away" digest card** on unlock: what finished, what failed, what waits.
- **Spoken summaries** via on-device TTS ("Codex finished on Studio: 4 files changed, tests passing").
- **Keep-awake control** per machine while agents run (bridge runs `caffeinate -i` on macOS), and Wake-on-LAN.
- **Templates and saved prompts**; scheduled sessions.
- **Read-only live terminal / log tail** for dev servers; a full terminal later.
- **Ambient desk mode**: phone docked on its charger shows a dashboard.
- **Cross-machine search and multi-select batch actions** (archive, mute).

### 2.5 Explicit non-goals for MVP

- A full terminal emulator.
- Editing files on the phone.
- Git write operations from UI buttons. The user asks the agent instead.
- iOS.
- Agents other than Claude Code and Codex.
- A cloud relay.
- Phone-side auto-approve rules.

### 2.6 Unified session-state model (drives Home, notifications, tile, widget)

| State | Codex signals (app-server v2, **VERIFIED** from generated schema) | Claude Code signals (**VERIFIED** from hooks docs) | Label | Color role | Glyph |
|---|---|---|---|---|---|
| `NEEDS_APPROVAL` | Server requests `item/commandExecution/requestApproval`, `item/fileChange/requestApproval`, `item/permissions/requestApproval` (v1: `execCommandApproval`, `applyPatchApproval`); `ThreadStatus {type:"active", activeFlags:["waitingOnApproval"]}` | `PermissionRequest` hook (or Agent SDK `canUseTool`) pending; `Notification` `permission_prompt` fires after about 6 s as a fallback | "Needs approval" | tertiary (amber) | `MaterialShapes.Burst` + shield icon |
| `NEEDS_INPUT` | `item/tool/requestUserInput` (experimental), `mcpServer/elicitation/request`, activeFlags `waitingOnUserInput` | `PermissionRequest` for `AskUserQuestion` or `ExitPlanMode`; `Notification` `elicitation_dialog`, `agent_needs_input` | "Needs reply" / "Plan to review" | primary | `MaterialShapes.Puffy` + question icon |
| `FAILED` | `turn/completed` with `TurnStatus "failed"`; `ThreadStatus "systemError"`; `error` notification | `StopFailure` | "Failed" | error | `MaterialShapes.Triangle` + "!" |
| `DONE_UNREAD` | `turn/completed` "completed", not yet opened on phone | `Stop`; `Notification` `agent_completed` | "Done · 2m ago" | success (custom) | `MaterialShapes.Cookie9Sided` + check |
| `RUNNING` | `turn/started` until `turn/completed`; `ThreadStatus "active"` with no flags | Between `UserPromptSubmit` and `Stop` | "Running · 4m" | primary | `LoadingIndicator` with the agent's polygon set |
| `INTERRUPTED` | `TurnStatus "interrupted"` | `Interrupt` event | "Stopped" | onSurfaceVariant | `MaterialShapes.Square` |
| `IDLE` | `ThreadStatus "idle"` | After `Stop`, once viewed | "Idle" | onSurfaceVariant | `MaterialShapes.Circle` (outline) |
| `RATE_LIMITED` (sub-state) | `account/rateLimits/updated` | `Notification` `quota_auto_resume_*` | "Waiting for limit · 1h12m" | secondary | `MaterialShapes.Cookie4Sided` + hourglass |
| `OFFLINE` (overlay) | Bridge heartbeat missed for more than 15 s | same | "Offline since 14:02" | outline, desaturated | `MaterialShapes.PixelCircle` |
| `OBSERVED` (capability) | `ThreadStatus "notLoaded"` / discovered on disk | Transcript found without bridge hooks | "View only" | outlineVariant | none, uses a badge |

**Triage order:**
1. `NEEDS_APPROVAL`, by risk descending, then wait time descending.
2. `NEEDS_INPUT`.
3. `FAILED`.
4. `DONE_UNREAD`.
5. `RUNNING`, by last activity.
6. `IDLE`.
7. `OFFLINE`, at the bottom of each machine group.

Never use color alone. Every state has a label, an icon and a shape, which helps color-blind users and anyone using grayscale (Bedtime mode) or color-correction settings.

### 2.7 Approval model

**Request kinds.** Each is rendered differently and never conflated:
- `command`
- `fileChange`
- `permissions` (Codex sandbox escalation)
- `network` (host allow)
- `mcpTool`
- `question` (Claude `AskUserQuestion`, 1 to 4 questions; Codex `request_user_input`)
- `planApproval` (Claude `ExitPlanMode`)
- `elicitation` (MCP)

This avoids happy#375, where questions were shown as permissions.

**Decision mapping (VERIFIED shapes):**

| Baton action | Claude Code (`PermissionRequest` hook → `hookSpecificOutput.decision`; the Agent SDK `canUseTool` result uses the same field names, though whether it requires `updatedInput` on allow is UNVERIFIED) | Codex (JSON-RPC result to `item/commandExecution/requestApproval`: `{decision}`) |
|---|---|---|
| Allow once | `{"behavior":"allow"}` | `{"decision":"accept"}` |
| Allow for this session | `{"behavior":"allow","updatedPermissions":[{"type":"addRules","rules":[{"toolName":"Bash","ruleContent":"npm test"}],"behavior":"allow","destination":"session"}]}` | `{"decision":"acceptForSession"}` |
| Always allow (rule) | Same with `"destination":"localSettings"`, which writes the machine's `<project>/.claude/settings.local.json`. Prefer echoing an entry from the request's `permission_suggestions`, as the docs allow. | `{"decision":{"acceptWithExecpolicyAmendment":{"execpolicy_amendment":["npm","test"]}}}`. Tokens come from `proposedExecpolicyAmendment`; Codex adds an execpolicy `prefix_rule(..., decision="allow")`. |
| Allow network host | Not applicable. Claude does not run `PermissionRequest` for sandboxed network requests; it uses the `permission_prompt` notification instead. | `{"decision":{"applyNetworkPolicyAmendment":{"network_policy_amendment":{"host":"registry.npmjs.org","action":"allow"}}}}` |
| Deny | `{"behavior":"deny","message":"<user text or default>"}` | `{"decision":"decline"}` |
| Deny & stop agent | `{"behavior":"deny","message":"…","interrupt":true}` | `{"decision":"cancel"}` |
| Answer question | `{"behavior":"allow","updatedInput":{"questions":[…echo…],"answers":{"<question text>":"<label>"}}}`. Multi-select joins labels with commas. | Result to `item/tool/requestUserInput`: `{"answers":{"<questionId>":{"answers":["<label or free text>"]}}}` |
| Approve plan (+ mode) | `{"behavior":"allow","updatedInput":{…echo…},"updatedPermissions":[{"type":"setMode","mode":"acceptEdits","destination":"session"}]}` | Not applicable (Codex plans arrive via `turn/plan/updated`; the user replies normally) |

File edits: Codex `FileChangeApprovalDecision = "accept" | "acceptForSession" | "decline" | "cancel"`. Codex permission escalations need `{permissions, scope, strictAutoReview?}`, so show a dedicated "Grant access" card.

**Request card data the bridge must provide:**
- `requestId`, `sessionId`, `machineId`, `agent`, `kind`, `createdAtMs` (Codex `startedAtMs`)
- `title`
- `command` + `cwd` + `commandActions[]` (Codex parsed `read | listFiles | search | unknown`)
- `diff` / `files[]`
- `reason`
- `suggestions[]` (Claude `permission_suggestions`; Codex `proposedExecpolicyAmendment`, `proposedNetworkPolicyAmendments`)
- `risk {level, reasons[]}`
- `agentRisk?` (Codex auto-review `GuardianRiskLevel "low"|"medium"|"high"|"critical"`, marked [UNSTABLE] in the schema)
- `status: pending | resolved {by: phone|desktop|auto|timeout, decision}`

**Risk labelling.** Bridge-side heuristic, shown on the phone. Advisory only: the agent's sandbox and permission system stays the enforcement layer.

| Level | Badge (shape + color) | Typical triggers | Phone requirement |
|---|---|---|---|
| L0 Read-only | Circle, secondaryContainer | `ls`, `cat`, `head`, `rg`/`grep`, `find` without `-exec`/`-delete`, `git status/log/diff/show`, `pwd`; Codex `commandActions` all `read`/`listFiles`/`search` | Tap Allow. Notification Allow if the user opted in. Batch-approve allowed. |
| L1 Low | Pill, primaryContainer | Build, test, lint and format inside the workspace: `npm test`, `pnpm lint`, `./gradlew test`, `pytest`, `cargo build`, `go test`, `tsc` | Swipe to allow. Notification action allowed if the user opted in. |
| L2 Medium | Diamond, tertiaryContainer | Writes, moves or renames in the workspace; package installs (`npm i`, `pip install`, `brew install`); `git commit/checkout/stash`; `curl`/`wget` GET; starting servers; `docker run` | Swipe to allow. Notification shows "Review" only. |
| L3 High | Burst, errorContainer | `rm` / `rm -r` in the workspace, `git reset --hard`, `git clean -fdx`, `git push` (non-force), `chmod`/`chown`, edits outside the workspace, `.env` / secret-looking files, DB migrations, `kubectl apply` | Hold 600 ms. Opens the app (no notification approve). |
| L4 Critical | Boom, error | `sudo`/`su`/`doas`; `rm -rf` targeting `/`, `~`, `$HOME`, `..` or a bare `*`; `git push --force/-f`; `curl … \| sh`; `dd`, `mkfs`, `diskutil erase*`; `chmod -R 777`; `~/.ssh`, `~/.aws`, keychain (`security find-*`); `kubectl delete`, `terraform apply/destroy`; SQL `DROP`/`TRUNCATE`; edits to shell rc files, `crontab`, `launchctl` | Hold 1000 ms + `BiometricPrompt` (`BIOMETRIC_STRONG or DEVICE_CREDENTIAL`). |

Escalation and override rules:
- Escalate one level for:
  - pipes into an interpreter;
  - `eval`;
  - `$(…)` or backticks;
  - base64 decoding;
  - one-liners over 200 characters;
  - paths outside the session's cwd/worktree.
- Take `max(bridgeLevel, codexGuardianLevel)` when Codex auto-review reports a level.

Reason chips:
- "Deletes files"
- "Outside project"
- "Network"
- "Privileged"
- "Force push"
- "Pipes to shell"
- "Secrets"
- "Complex command"

**Rules:**
- **Never auto-approve.** Auto-deny on timeout is optional and off by default. If enabled, it uses Claude `deny` with message "Timed out waiting for approval on phone" or Codex `decline`.
- **"Always allow" shows the exact rule and destination** before confirming. Examples: `Bash(npm test)` → `.claude/settings.local.json` in `~/code/app`; or Codex prefix `npm test`.
- **Notification approvals:** Allow from a notification is available for L0 and L1 only, and only for kinds `command` and `fileChange`. It always uses `setAuthenticationRequired(true)`, so the device must be unlocked.
- **Typing a message while an approval is pending never cancels it.** happy#1735 is the anti-pattern. Show "1 approval pending above" on the composer.
- **Questions with `isSecret: true`** (Codex) show a warning ("This answer is sent to the agent on MacBook") and a masked field.

### 2.8 Notification and delivery strategy

**Channels.** Create once. Vibration is only modifiable before `createNotificationChannel`, so version the IDs, for example `approvals_v2`.

| Channel ID | Name | Importance | Sound / vibration | Lock screen | Used for |
|---|---|---|---|---|---|
| `approvals_v1` | Approvals & questions | HIGH | Default sound. Custom "knock-knock" waveform via `setVibrationEffect` (API 35+) or `setVibrationPattern` (API 26). | `VISIBILITY_PRIVATE` with public version "Agent needs your approval" | Approval, question and plan requests |
| `live_v1` | Live progress | DEFAULT, silent (`setSound(null, null)`, no vibration) plus `setOnlyAlertOnce(true)` | none | public | Live Updates for started or followed sessions |
| `finished_v1` | Finished & failed | DEFAULT | Short single pulse | private | Turn completed or failed (suppressed while at desk) |
| `connection_v1` | Connection | LOW | none | public | "MacBook went offline while 2 sessions were running" |
| `service_v1` | Background connection | MIN | none | public | Only if a foreground service is used (see delivery below) |

**Rules:**
- Group per machine with `setGroup("machine:<id>")` and a summary. Approvals sort first via `setSortKey`. Approvals carry `setWhen(createdAt)` and `setShowWhen(true)`.
- Approvals use `setTimeoutAfter` only when auto-deny is on.
- Use `setOnlyAlertOnce(true)` for updates to the same request.
- One escalation re-alert after 10 min pending while away: repost with alerting.
- Android 16 "notification cooldown" quiets bursts of repeated alerts from one app for up to about 2 minutes. That behavior is reported by the press; Google's developer docs say nothing about it (UNVERIFIED). So **coalesce**: one notification per request, updated in place, plus a per-machine summary.
- Cancel instantly when resolved elsewhere.
- Tapping a notification deep-links to `baton://approval/{requestId}` (section 4.1). The activity is `singleTop`, and Navigation 3 back-stack dedupe avoids happy#1901.

**Delivery architecture options.** This is a cross-team open question that changes UX:
1. **Foreground socket only** (MVP-simple). Live while the app is visible or a session is followed through an ongoing Live Update notification. Background coverage is limited.
2. **Foreground service** holding the WebSocket. Visible `service_v1` notification. Watch Android 15+ FGS limits: the `dataSync` type is capped at about 6 hours per 24 hours for apps targeting 35+ (Android 15 behavior change; not re-verified this session). The best FGS type is UNVERIFIED; `connectedDevice` and `remoteMessaging` each have prerequisites.
3. **Content-free wake-up push** (FCM or UnifiedPush) relayed through a minimal service. The phone then connects directly to fetch details, like Signal's model. This is best for reliability and privacy, but adds a cloud dependency.

Recommendation: ship 1 + 2 (opt-in "Stay connected") for the MVP. Evaluate 3 for P1.

### 2.9 Connectivity and security UX

**QR payload (proposal; owned by the protocol doc).**

`baton://pair?v=1&n=<machineName>&id=<bridgeId>&fp=<sha256-spki-b64url>&c=<oneTimeCode>&e=<expiresAtEpochSec>&h=<host1,host2,...>&p=<port>`

Host candidates come in this order:
1. LAN IPs;
2. mDNS name;
3. Tailscale MagicDNS name or 100.x address.

The code has a short TTL; 5 minutes is suggested. It is also shown as a 6-digit manual code.

**Trust:**
- Pin the bridge's TLS public key (SPKI) from the QR.
- Issue a per-phone token stored with Android Keystore-backed encryption.
- The bridge keeps a client list with revoke. Copy Codex's `remoteControl/client/list|revoke` model.
- The phone shows "This phone" and other paired phones per machine.

**Fingerprint changed:** a full-screen red stop. "Re-pair" is the only action; there is no "ignore".

**Android 17 local network permission** (`ACCESS_LOCAL_NETWORK`, NEARBY_DEVICES group). **VERIFIED** in the API 37 jar.
- With targetSdk 37, LAN TCP/UDP and mDNS are blocked without it.
- The `NsdManager` system picker (`DiscoveryRequest.FLAG_SHOW_PICKER`, API 37) lets the user pick a service, and the app can then connect to it without the permission.
- With targetSdk 36 or lower, access is implicit and the app must not request it.
- MVP: target 36. When moving to 37:
  - show a rationale screen before the runtime request ("Baton connects straight to your computer on this Wi-Fi. Nothing goes through the cloud.");
  - offer the NSD picker as the permission-free path;
  - treat failures as "LAN blocked" (TCP timeouts, UDP `EPERM`), not "computer offline".
- **Open question:** whether Tailscale's CGNAT range (100.64.0.0/10) counts as "local network" under the Android 17 rules (UNVERIFIED).

**Biometric:** `androidx.biometric:biometric:1.4.0` (minCompileSdk 36.1, **VERIFIED** AAR metadata). Use `BIOMETRIC_STRONG or DEVICE_CREDENTIAL` for Critical approvals and the optional app lock.

### 2.10 Away mode (presence-aware alerting)

Precedent: Claude Code skips pushes while you type in the terminal. Its `CLAUDE_CLIENT_PRESENCE_FILE` marker suppresses pushes while you are at the machine (docs suggest a screen-lock listener). Happy users ask for the same (happy#1918).

**Bridge presence signals:**

| OS | Signal | Status |
|---|---|---|
| macOS | `ioreg -c IOHIDSystem` → `HIDIdleTime` (ns) | **VERIFIED**: both keys exist on this machine |
| macOS | `ioreg -n Root -d1` → `IOConsoleUsers` → `CGSSessionScreenIsLocked` | **VERIFIED** |
| Linux | `loginctl show-session -p IdleHint -p LockedHint` | UNVERIFIED |
| Windows | `GetLastInputInfo` + session lock events | UNVERIFIED |

**Policy:**
- **Present** = unlocked and idle under 2 min. Approvals go silent on the phone: they appear in the app and the tile, with no heads-up or sound. Exception: the user forced Away.
- **Away** = locked, or idle over 5 min. Full alerting.
- The thresholds are user-configurable.
- Manual override: the QS tile "Away mode" toggles between Auto and Force away. Force desk lives in Settings.
- Avoid double alerts. If the user also runs Claude Remote Control pushes, suggest turning off the Claude app's "Push when actions required" for machines Baton manages. For bridge-launched Claude sessions, the bridge can set `CLAUDE_CLIENT_PRESENCE_FILE` to keep Claude's own pushes quiet; this only applies outside Claude's server mode.

---

## 3. Material 3 Expressive guidance for Baton

### 3.1 Library facts that constrain design (VERIFIED from Google Maven and AAR metadata)

| Artifact | Version | `minCompileSdk` | Notes |
|---|---|---|---|
| Compose BOM | **2026.12.00** (latest) | n/a | Maps to material3 **1.5.0** and ui/foundation/animation/runtime **1.13.1**. 2026.06.00 maps to m3 1.4.0 and ui 1.11.3. |
| `androidx.compose.material3:material3` | **1.5.0** (stable, Nov 2026) | **37** (AGP ≥ 9.1.0) | Expressive APIs mostly stable. `MaterialShapes`, `LoadingIndicator` and `RoundedPolygon.toShape` are still `@ExperimentalMaterial3ExpressiveApi`. |
| material3 | 1.5.0-alpha18 | 35 (AGP 8.6.0) | Last version compiling on SDK 36.1. Has all expressive components, mostly experimental, with older signatures (for example `ToggleButton` without `buttonSize`/`icon`). |
| compose ui/foundation | 1.11.3 / 1.12.1 / 1.13.1 | 35 / 37 / 37 | |
| `androidx.core:core` | 1.17.0 / 1.18.0 / 1.19.1 | 36 / 36 / 37 | `NotificationCompat.ProgressStyle` (+`Segment`/`Point`), `setRequestPromotedOngoing`, `setShortCriticalText`, `NotificationManagerCompat.canPostPromotedNotifications` (1.17+). 1.19.1 adds MetricStyle compat. |
| `material3-adaptive` (adaptive-layout) | 1.3.0 / 1.2.0 | 37 / 35 | `ListDetailPaneScaffold` for Fold and Tablet |
| `material3-adaptive-navigation-suite` | 1.5.0 | (same train as m3) | `NavigationSuiteScaffold` |
| `navigation3-runtime/ui` | 1.2.2 | 36 | Back-stack-as-state; deep-link dedupe |
| `glance-appwidget` | 1.2.0 | 35 | Widgets |
| `biometric` | 1.4.0 | 36 (minor 1) | Step-up auth |

Recommendation: put `@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)` in UI files that use shapes or loading indicators. Under Path A it is needed almost everywhere.

### 3.2 Theme setup

`MaterialExpressiveTheme(colorScheme: ColorScheme? = null, motionScheme: MotionScheme? = null, shapes: Shapes? = null, typography: Typography? = null, content)` (**VERIFIED**, 1.5.0). Defaults are `expressiveLightColorScheme()`, `MotionScheme.expressive()`, `Shapes()` and `Typography()`. `LocalMotionScheme` is deprecated in favor of `MaterialTheme.motionScheme`.

```kotlin
@Composable
fun BatonTheme(
    themeMode: ThemeMode = ThemeMode.System,      // System | Dark | Light
    amoled: Boolean = false,
    wallpaperColors: Boolean = false,             // Material You dynamic color
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) { ThemeMode.System -> isSystemInDarkTheme(); ThemeMode.Dark -> true; ThemeMode.Light -> false }
    val ctx = LocalContext.current
    val scheme = when {
        wallpaperColors && Build.VERSION.SDK_INT >= 31 ->
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> if (amoled) BatonDarkScheme.toAmoled() else BatonDarkScheme
        else -> BatonLightScheme
    }
    val extended = if (dark) BatonExtendedDark else BatonExtendedLight   // success/claude/codex/info/diff/syntax
    CompositionLocalProvider(LocalBatonColors provides extended) {
        MaterialExpressiveTheme(
            colorScheme = scheme,
            motionScheme = MotionScheme.expressive(),
            shapes = Shapes(),                        // M3 defaults, see 3.5
            typography = BatonTypography,             // see 3.4
            content = content,
        )
    }
}
```

Extended colors (agent, success, diff, syntax) stay the same under wallpaper colors, so agent identity is stable.

### 3.3 Color

**Method (VERIFIED run).**
- Tool: `@material/material-color-utilities@0.4.0` with a custom `DynamicScheme`, variant TonalSpot, **spec 2021** (classic tone mapping, predictable 30/90 containers).
- Script: `/private/tmp/claude-501/s/053240523383/scratchpad/ux/scripts/gen_custom.mjs`.
- Swatch: `/private/tmp/claude-501/s/053240523383/scratchpad/ux/palette_2021.png`.
- Palettes, as hue/chroma:

| Palette | Hue | Chroma | Meaning |
|---|---|---|---|
| primary | 285 | 64 | periwinkle |
| secondary | 285 | 18 | |
| tertiary | 75 | 60 | amber: attention and approvals |
| neutral | 285 | 4 | graphite |
| neutralVariant | 285 | 8 | |
| error | 22 | 80 | |

- Customs, using M3 custom-color tones (dark 80/20/30/90, light 40/100/90/10):

| Custom | Hue | Chroma |
|---|---|---|
| success | 145 | 48 |
| claude | 38 | 46 |
| codex | 205 | 40 |
| info | 255 | 40 |

- The 2025-spec Vibrant and TonalSpot variants were rejected. They produce very bright containers (for example a dark primaryContainer of `#9496FF`, and a tertiaryContainer of `#FDAB00` in both modes) that fight a code-heavy UI.

**Brand scheme (static).**

| Role | Dark | Light |
|---|---|---|
| primary / onPrimary | `#C1C1FF` / `#170E9F` | `#4C4DCC` / `#FFFFFF` |
| primaryContainer / onPrimaryContainer | `#3332B4` / `#E1DFFF` | `#E1DFFF` / `#3332B4` |
| inversePrimary | `#4C4DCC` | `#C1C1FF` |
| secondary / onSecondary | `#C5C4E0` / `#2E2E44` | `#5C5C74` / `#FFFFFF` |
| secondaryContainer / onSecondaryContainer | `#45455C` / `#E2E0FD` | `#E2E0FD` / `#45455C` |
| tertiary / onTertiary | `#FFB94E` / `#452B00` | `#825500` / `#FFFFFF` |
| tertiaryContainer / onTertiaryContainer | `#624000` / `#FFDDB2` | `#FFDDB2` / `#624000` |
| error / onError | `#FFB3AE` / `#68000C` | `#B81F27` / `#FFFFFF` |
| errorContainer / onErrorContainer | `#930015` / `#FFDAD7` | `#FFDAD7` / `#930015` |
| background = surface / onSurface | `#131316` / `#E5E1E6` | `#FCF8FD` / `#1C1B1F` |
| surfaceVariant / onSurfaceVariant | `#47464F` / `#C8C5D0` | `#E4E1EC` / `#47464F` |
| inverseSurface / inverseOnSurface | `#E5E1E6` / `#313034` | `#313034` / `#F3EFF4` |
| outline / outlineVariant | `#918F9A` / `#47464F` | `#777680` / `#C8C5D0` |
| surfaceDim / surfaceBright | `#131316` / `#39393C` | `#DCD9DE` / `#FCF8FD` |
| surfaceContainerLowest / Low / (default) / High / Highest | `#0E0E11` / `#1C1B1F` / `#201F23` / `#2A292D` / `#353438` | `#FFFFFF` / `#F6F2F7` / `#F0EDF1` / `#EBE7EC` / `#E5E1E6` |
| primaryFixed / primaryFixedDim / onPrimaryFixed / onPrimaryFixedVariant | `#E1DFFF` / `#C1C1FF` / `#08006C` / `#3332B4` | same |
| secondaryFixed / Dim / on / onVariant | `#E2E0FD` / `#C5C4E0` / `#191A2E` / `#45455C` | same |
| tertiaryFixed / Dim / on / onVariant | `#FFDDB2` / `#FFB94E` / `#291800` / `#624000` | same |
| scrim | `#000000` | `#000000` |

`darkColorScheme(...)` and `lightColorScheme(...)` in 1.5.0 accept all roles, including the `*Fixed*` roles (**VERIFIED**).

**Extended tokens (`LocalBatonColors`).**

| Token | Dark (color / on / container / onContainer) | Light |
|---|---|---|
| success | `#91D888` / `#003908` / `#0B5314` / `#ACF4A2` | `#296B2A` / `#FFFFFF` / `#ACF4A2` / `#002203` |
| claude | `#FFB59B` / `#5C1A00` / `#7A2F11` / `#FFDBCF` | `#994627` / `#FFFFFF` / `#FFDBCF` / `#380D00` |
| codex | `#73D5DF` / `#00363B` / `#004F55` / `#90F2FC` | `#006970` / `#FFFFFF` / `#90F2FC` / `#002022` |
| info | `#A0C9FF` / `#003259` / `#0B497C` / `#D2E4FF` | `#2E6195` / `#FFFFFF` / `#D2E4FF` / `#001C37` |
| diff add line / add word / gutter + | `#023006` / `#194419` / `#91D888` | `#D5FFCB` / `#AFE1A6` / `#296B2A` |
| diff del line / del word / gutter − | `#530A0D` / `#6E1F1F` / `#FFB3AE` | `#FFE9E7` / `#FFC7C3` / `#B81F27` |
| diff hunk header bg / fg | `#242544` / `#C1C1FF` | `#EEECFF` / `#4C4DCC` |
| syntax keyword / string / number / comment / type / function / tag / punctuation | `#C1C1FF` / `#91D888` / `#FFB94E` / `#918F9A` / `#73D5DF` / `#A0C9FF` / `#FFB59B` / `#C8C5D0` | `#4C4DCC` / `#296B2A` / `#825500` / `#47464F` (italic) / `#006970` / `#2E6195` / `#994627` / `#47464F` |

Diff tones were computed with MCU HCT: add hue 145 chroma 36, del hue 22 chroma 48, tones 16/25 (dark) and 96/85 (light).

**Contrast (computed, WCAG 2.x):**

| Pair | Dark | Light |
|---|---|---|
| onSurface / surface | 14.3:1 | 16.3:1 |
| onSurfaceVariant / surfaceContainer | 9.6:1 | 8.0:1 |
| primary / surface | 10.9:1 | 6.2:1 |
| tertiary / surface | 10.9:1 | 6.2:1 |
| on-container pairs | about 7.2:1 | about 7.2:1 |
| code text / surfaceContainerLowest | 14.9:1 | n/a |
| comment (outline) / code well | 6.1:1 | outline is 4.48:1, below AA, so light comments use onSurfaceVariant instead |
| text on diff lines | 8.6 to 11.5:1 | 14.7 to 15.5:1 |

**Role usage map:**

| UI element | Role |
|---|---|
| App background | surface |
| Session cards | surfaceContainer; pressed/selected: surfaceContainerHigh |
| "Needs you" hero card | tertiaryContainer / onTertiaryContainer, with a tertiary status pill |
| Code wells (commands, outputs, diffs) | surfaceContainerLowest, a darker well that reads as "terminal" |
| Primary CTA (Start, Send) | primary / onPrimary |
| FAB | primaryContainer |
| Approve slider | Low/Med: track primaryContainer. High: track errorContainer. Critical: error. Deny: outlined, neutral. |
| Running indicator | primary in the agent's polygon set; the agent tint appears only in the avatar container |
| Agent avatars | Container colors (claude `#7A2F11`, codex `#004F55` dark). In dark mode, claude coral `#FFB59B` and error `#FFB3AE` are nearly identical, so never use the agent accent as a fill next to error UI. Always pair with a label. |

**Options:**
- **AMOLED black** (dark only): shift every surface down one neutral tone step.

| Role | AMOLED value |
|---|---|
| surface, surfaceDim, surfaceContainerLowest | `#000000` |
| surfaceContainerLow | `#0E0E11` |
| surfaceContainer | `#131316` |
| surfaceContainerHigh | `#1C1B1F` |
| surfaceContainerHighest | `#2A292D` |
| surfaceBright | `#353438` |

- **Use wallpaper colors**: `dynamicDarkColorScheme` / `dynamicLightColorScheme`, API 31+. Off by default, because brand consistency matters for a status tool.
- **Contrast**: regenerate medium and high contrast variants with MCU `contrastLevel = 0.5 / 1.0`. Follow Android 14+ `UiModeManager.getContrast()`, API 34.

### 3.4 Typography

**Faces (VERIFIED license):**
- **Google Sans Flex**: SIL OFL 1.1, released 2025-11-18. Axes from the [googlefonts/googlesans-flex](https://github.com/googlefonts/googlesans-flex) design space:

| Axis | Range | Default |
|---|---|---|
| `wght` | 1–1000 | 400 |
| `wdth` | 25–151 | 100 |
| `opsz` | 1–144 | 18 |
| `slnt` | −10–0 | 0 |
| `GRAD` | 0–100 | 0 |
| `ROND` | 0–100 | 0 |

- **Google Sans Code**: SIL OFL 1.1, variable `wght` 300–800 ([googlefonts/googlesans-code](https://github.com/googlefonts/googlesans-code)).
- Fallbacks: Roboto Flex and JetBrains Mono (both OFL).
- Claims not checked:
  - that Pixel's own system UI uses Google Sans Flex (UNVERIFIED);
  - that Google Sans Flex is served by the Downloadable Fonts provider (UNVERIFIED).
- Recommendation: bundle the variable TTFs in `res/font/`. The APK size cost is UNVERIFIED (likely about 1–2 MB for both).

```kotlin
val GoogleSansFlex = FontFamily(
    Font(R.font.google_sans_flex, FontWeight.Normal,  variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.google_sans_flex, FontWeight.Medium,  variationSettings = FontVariation.Settings(FontVariation.weight(500))),
    Font(R.font.google_sans_flex, FontWeight.Bold,    variationSettings = FontVariation.Settings(FontVariation.weight(700))),
)
// Expressive "hero" variant: chunky, rounded numerals for counts ("2 need you")
val GoogleSansFlexHero = FontFamily(
    Font(R.font.google_sans_flex, FontWeight.Bold, variationSettings = FontVariation.Settings(
        FontVariation.weight(720), FontVariation.width(118f), FontVariation.Setting("ROND", 100f)))
)
val GoogleSansCode = FontFamily(
    Font(R.font.google_sans_code, FontWeight.Normal, variationSettings = FontVariation.Settings(FontVariation.weight(400))),
    Font(R.font.google_sans_code, FontWeight.Medium, variationSettings = FontVariation.Settings(FontVariation.weight(500))),
)
```

Material3 1.5.0 `Typography` has `defaultFontFamily` constructor overloads (**VERIFIED**). With Path A (alpha18), copy each of the 30 styles with `fontFamily = GoogleSansFlex` instead.

**Type scale.** M3 1.5.0 baseline tokens (**VERIFIED**):

| Style | Size / line height | Tracking |
|---|---|---|
| displayLarge / Medium / Small | 57/64, 45/52, 36/44 | |
| headlineLarge / Medium / Small | 32/40, 28/36, 24/32 | |
| titleLarge | 22/28 | |
| titleMedium | 16/24 Medium | +0.2 (Compose token `TitleMediumTracking = 0.2.sp`) |
| titleSmall | 14/20 Medium | +0.1 |
| bodyLarge / Medium / Small | 16/24, 14/20, 12/16 | +0.5, +0.2, +0.4 |
| labelLarge / Medium / Small | 14/20, 12/16, 11/16, all Medium | +0.1, +0.5, +0.5 |

Emphasized variants exist for all 15 styles. They are Medium weight for display, headline, titleLarge and body, and Bold for titleMedium, titleSmall and the labels.

| Baton usage | Style |
|---|---|
| Large top-bar title "Baton" | displaySmallEmphasized when expanded, titleLarge when collapsed (flexible top bar handles it) |
| Hero count "2 need you" | `GoogleSansFlexHero` 45/52 (displayMedium metrics) |
| Session card title | titleMedium; unread/needs-you: titleMediumEmphasized |
| Card meta (machine · repo · branch) | labelMedium + onSurfaceVariant |
| Status pill | labelMediumEmphasized |
| Agent prose in transcript | bodyLarge (16/24): readability over density |
| User messages | bodyLarge on secondaryContainer bubble |
| Tool card header | titleSmall |
| Tool card meta (exit code, duration) | labelSmall |
| Risk banner | titleMediumEmphasized |
| Buttons | labelLarge (M3E sizes use `ButtonDefaults.textStyleFor(height)`) |
| Code: approval command | `codeLarge` 14/20, Google Sans Code 450 |
| Code: tool output, diffs | `codeMedium` 13/19 |
| Code: dense diff, line numbers | `codeSmall` 12/17, onSurfaceVariant line numbers |

Code text uses `letterSpacing = 0.sp`. Pinch-to-zoom covers 11–18 sp in code views. Everything scales with the system font scale. Test at 200%; Android 14+ non-linear font scaling keeps large text from overgrowing.

### 3.5 Shape

**`Shapes` scale (VERIFIED, 1.5.0):**

| Token | Radius |
|---|---|
| extraSmall | 4 dp |
| small | 8 |
| medium | 12 |
| large | 16 |
| largeIncreased | 20 |
| extraLarge | 28 |
| extraLargeIncreased | 32 |
| extraExtraLarge | 48 |
| full | circle |

Keep the defaults.

| Element | Shape |
|---|---|
| Session card | large (16) |
| "Needs you" hero card and approval sheet top corners | extraLarge (28) |
| Code wells, tool cards | medium (12) |
| Chips | small (8) |
| Status pills, composer field | full |
| Machine cards | largeIncreased (20) |
| Settings groups | `SegmentedListItem` + `ListItemDefaults.segmentedShapes(index, count)` (1.5.0) for the Android 16-style grouped list |
| Buttons | `ButtonDefaults.shapes()` gives round at rest and morphs to a squarer shape when pressed. M3E sizes: XSmall 32 dp, Small 40, Medium 56, Large 96, XLarge 136. Icons: 20/20/24/32/40 dp. Pressed corners: small/small/medium/large/large (**VERIFIED** tokens). |

**`MaterialShapes` as a semantic glyph system.** 35 shapes (**VERIFIED** list): Circle, Square, Slanted, Arch, Fan, Arrow, SemiCircle, Oval, Pill, Triangle, Diamond, ClamShell, Pentagon, Gem, Sunny, VerySunny, Cookie4/6/7/9/12Sided, Ghostish, Clover4Leaf, Clover8Leaf, Burst, SoftBurst, Boom, SoftBoom, Flower, Puffy, PuffyDiamond, PixelCircle, PixelTriangle, Bun, Heart.

| Meaning | Shape | Notes |
|---|---|---|
| Claude agent | `Sunny` | Abstract spark; don't use vendor logos without permission. Container fill `claude.container`. |
| Codex agent | `Cookie6Sided` | Hex-like; container fill `codex.container` |
| Machine avatar | User picks from a curated 12: Pill, Gem, Clover4Leaf, Pentagon, Arch, Fan, Bun, Ghostish, Puffy, Heart, Diamond, ClamShell | Color from a hostname hash over 4 tonal accents |
| Running | `LoadingIndicator(polygons = …)`. Claude set: `Sunny → SoftBurst → Cookie12Sided → Flower`. Codex set: `Cookie6Sided → Pentagon → Gem → Clover4Leaf`. | Default set is SoftBurst, Cookie9Sided, Pentagon, Pill, Sunny, Cookie4Sided, Oval (**VERIFIED**) |
| Needs approval | `Burst` + shield icon, slow 1.00↔1.06 scale pulse (stops after 3 cycles) | |
| Needs reply | `Puffy` + question icon | |
| Done | `Cookie9Sided` + check | |
| Failed | `Triangle` + "!" | |
| Stopped | `Square` | |
| Idle | `Circle` outline | |
| Offline | `PixelCircle` | Pixelated reads as "signal lost" |
| Risk badges | L0 Circle, L1 Pill, L2 Diamond, L3 Burst, L4 Boom | |

**Morphing.** Status changes morph old to new glyph. Use `androidx.graphics.shapes.Morph(start, end)` with a custom `Shape` that renders the morph at the current progress, scaled to bounds. Use `RoundedPolygon.toShape()` for static glyphs. Morph on state change only, never continuously, except the loading indicator.

```kotlin
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
class MorphShape(private val morph: Morph, private val progress: Float) : Shape {
    private val path = Path()
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        morph.toPath(progress, path)          // M3 1.5.0 helper: rewinds and fills a Compose Path
        path.transform(Matrix().apply { scale(size.width, size.height) })   // MaterialShapes are normalized to [0,1]
        return Outline.Generic(path)
    }
}
// usage: val morph = remember(prev, next) { Morph(prev, next) }   // e.g. MaterialShapes.PixelCircle -> MaterialShapes.Gem
//        val t = remember(morph) { Animatable(0f) }
//        val spec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
//        LaunchedEffect(morph) { t.animateTo(1f, spec) }    // then Modifier.clip(MorphShape(morph, t.value))
```

**VERIFIED** in the 1.5.0 sources:
- `Morph.toPath(progress: Float, path: Path = Path(), startAngle: Int = 0): Path` and `RoundedPolygon.toShape(startAngle)` are `@ExperimentalMaterial3ExpressiveApi` helpers in `MaterialShapes.kt`.
- Every `MaterialShapes` polygon is built with `.normalized()`.

### 3.6 Motion

**`MotionScheme` springs (VERIFIED, 1.5.0 tokens; damping ratio / stiffness):**

| Token | Expressive | Standard | Use in Baton |
|---|---|---|---|
| fastSpatial | 0.6 / 800 | 0.9 / 1400 | Button and icon shape morphs, status glyph morphs, swipe-thumb spring-back, chip selection |
| defaultSpatial | 0.8 / 380 | 0.9 / 700 | Bottom sheets (approval, new session), card expand/collapse, list reorder (`Modifier.animateItem(placementSpec = …)`) |
| slowSpatial | 0.8 / 200 | 0.9 / 300 | Full-screen transitions, pairing success celebration |
| fastEffects | 1.0 / 3800 | 1.0 / 3800 | Color, alpha and icon swaps on small components |
| defaultEffects | 1.0 / 1600 | 1.0 / 1600 | Card container color changes when a session changes state |
| slowEffects | 1.0 / 800 | 1.0 / 800 | Theme switch, screen-level fades, the approval pulse |

The MDC-Android motion docs agree:
- Pick speed by component size or travel distance.
- Use spatial springs for position and shape.
- Use effects springs (no overshoot) for color and opacity.

**Baton motion rules:**
1. **Don't bounce bad news.** Failed and Critical-risk surfaces use `MotionScheme.standard()` specs (damping 0.9). Celebratory and neutral moments use expressive.
2. **One hero motion per screen.** Home: the "Needs you" card entering. Session: the approval sheet. Pairing: the success morph.
3. **Streaming text fades in per chunk** with fastEffects. No typewriter animation; it hurts readability and battery.
4. **Reduce motion.** If "Remove animations" is on (animator duration scale 0):
   - swap to `MotionScheme.standard()`;
   - stop pulses and morph loops;
   - replace the `LoadingIndicator` with a static glyph plus a "Running" label.
   
   Whether Compose's own springs honor the system scale is UNVERIFIED, so check explicitly.
5. **Predictive back.** Navigation 3 scenes plus the system back preview (Android 16 adds predictive back to 3-button navigation). The approval sheet dismisses with a back gesture that counts as "Decide later", never as deny.

### 3.7 Component map (M3E, 1.5.0 signatures VERIFIED unless noted)

| Baton surface | Component | Key params and notes |
|---|---|---|
| Home top bar | `LargeFlexibleTopAppBar(title, modifier, subtitle, navigationIcon, actions, titleHorizontalAlignment, collapsedHeight, expandedHeight, windowInsets, colors, scrollBehavior)` | Title "Baton", subtitle "2 need you · 3 running", `exitUntilCollapsedScrollBehavior` |
| Session top bar | `MediumFlexibleTopAppBar(...)` | Title = session name; subtitle = "MacBook Pro · app · feat/haptics" |
| Primary nav (phone) | `ShortNavigationBar` + `ShortNavigationBarItem(selected, onClick, icon, label, …, iconPosition = NavigationItemIconPosition.Top)` | Home · Machines · Activity |
| Primary nav (Fold, Tablet) | `NavigationSuiteScaffold` → `WideNavigationRail`; `ListDetailPaneScaffold` | List = Home; detail = Session; extra pane = Diff |
| New session entry | `FloatingActionButtonMenu(expanded, button = { ToggleFloatingActionButton(…) }, …) { FloatingActionButtonMenuItem(onClick, text, icon) }` | Items: Claude session, Codex session, Pair a computer |
| Filters | `FilterChip` row (machines); `ButtonGroup` with `toggleableItem` (All / Claude / Codex) | `ButtonGroup(overflowIndicator, modifier, expandedRatio, horizontalArrangement, verticalAlignment, content: ButtonGroupScope.() -> Unit)` |
| Running indicator | `LoadingIndicator(modifier, color, polygons)`; `ContainedLoadingIndicator` for whole-screen waits under 5 s | Use a progress indicator when the wait becomes determinate (MDC guidance) |
| Pull to refresh | `PullToRefreshBox` + `PullToRefreshDefaults.LoadingIndicator(state, isRefreshing)` | Threshold haptic (4.12) |
| Plan progress | `LinearWavyProgressIndicator(progress = { done / total })` | Amplitude 0 when idle; wave only while running |
| Hold-to-approve ring | `CircularWavyProgressIndicator(progress = { holdFraction })` around a 72 dp button | |
| Transcript navigation | `HorizontalFloatingToolbar(expanded, floatingActionButton = { FloatingToolbarDefaults.VibrantFloatingActionButton(…) }, scrollBehavior = FloatingToolbarDefaults.exitAlwaysScrollBehavior(FloatingToolbarExitDirection.Bottom), …)` | Actions: Jump to latest (badge N), Previous approval, Changes, Find. Shown only when not at the bottom. Hide-on-scroll is disabled under TalkBack (MDC guidance). |
| Composer send/stop | `FilledIconButton(onClick, shapes = IconButtonDefaults.shapes())` | Icon morphs send → stop while running |
| Approval scope | `ButtonGroup` with `toggleableItem` [Once · Session · Always] | Connected shapes: `ButtonGroupDefaults.connectedLeading/Middle/TrailingButtonShapes()` |
| Allow with options | `SplitButtonLayout(leadingButton = { SplitButtonDefaults.LeadingButton(…) }, trailingButton = { SplitButtonDefaults.TrailingButton(…) })` | For L0/L1 when the slider is turned off in settings |
| Agent picker (new session) | `ToggleButton(checked, onCheckedChange, …, shapes = ToggleButtonDefaults.shapesFor(buttonSize))` in a connected `ButtonGroup` | Avatar shape as icon |
| Start session | `SplitButtonLayout`: "Start" + menu (Start & follow, Start quietly, Start in plan mode) | |
| Settings lists | `SegmentedListItem(shapes = ListItemDefaults.segmentedShapes(index, count), …)` | Android 16 Settings look |
| Sheets | `ModalBottomSheet` | Approval, new session, filters |
| Snackbar | `SnackbarHost` | "Archived · Undo", "Stopped" |
| Slider (haptic strength, zoom) | 1.5.0 stateful `Slider(state, …)` | Breaking change from 1.4: use `SliderState` |

### 3.8 Haptics design guidance (applies to section 4.12)

From developer.android.com haptics design principles and the custom-effects guide (**VERIFIED**):
- Prefer `HapticFeedbackConstants` for UI feedback; they follow user settings and device tuning.
- Prefer clear, rich haptics over buzzy ones. Don't use legacy one-shot `vibrate(ms)` for UI.
- Correlate strength with importance and rarity.
- Primitives and presets: keep at least 50 ms between them. Use scales differing by a ratio of 1.4 or more; 0.5, 0.7 and 1.0 for low, medium and high. No more than 3 levels of the same effect.
- Envelopes (`BasicEnvelopeBuilder`, API 36):
  - intensity and sharpness are in [0, 1];
  - durations are per segment;
  - **the effect must end with a zero-intensity control point**, or it throws `IllegalStateException`;
  - no framework fallback before 37.2. Check `areEnvelopeEffectsSupported()` and `getEnvelopeEffectInfo()` limits (`getMaxSize`, `getMaxDurationMillis`, min/max control-point duration).
- `VibrationEffect.Builder` (API 37.2):
  - automatic framework fallback for presets and basic envelopes;
  - no fallback for `WaveformEnvelopeBuilder`;
  - start times must be non-decreasing;
  - existing compositions convert via `VibrationEffect.Builder(composition).build()`.
- Compositions (API 30+) have no fallback. If one primitive is unsupported, the whole effect fails, so check `arePrimitivesSupported`.
- Use `VibrationAttributes.createForUsage(USAGE_TOUCH)` (API 33) for interaction feedback, so the user's touch-feedback intensity applies. Use `USAGE_NOTIFICATION` for in-app alerts like "approval arrived". `Vibrator.vibrate(VibrationEffect, VibrationAttributes)` is API 33.
- Notification channels: `setVibrationEffect` (API 35). Unplayable effects fall back to the default vibration. The docs **recommend avoiding primitives** in channel effects, so use amplitude waveforms (`createWaveform(long[], int[], -1)`).
- Never haptics for streaming output or typing indicators. Throttle any one effect to at most 1 per 250 ms, and alert-class effects to at most 1 per 5 s.

### 3.9 Pixel-native dev-tool aesthetic checklist

- Dark first. Graphite tonal surfaces, not shadows. Code lives in deeper wells (`surfaceContainerLowest`), which reads like a terminal without being one.
- Expressive but restrained:
  - one hero color block (amber "Needs you") at a time;
  - big emphasized numerals;
  - shapes carry meaning (agent, state, risk);
  - mono only for commands, paths and code.
- Edge-to-edge is mandatory when targeting 35+. Handle IME insets for the composer with `imePadding` and `WindowInsets.ime` animation.
- Provide a **monochrome adaptive-icon layer**. Android 16 QPR2 auto-themes icons that lack one.
- Splash: `SplashScreen` API with an animated vector morphing Circle → Cookie9Sided → baton glyph, under 1 s.
- Respect system font, contrast, bold-text and color-correction settings. Every state carries text and shape.
- Status bar and navigation bar: transparent, with contrast enforced by the system.
- Haptics are part of the brand. See 4.12, and offer the Haptics Lab as a showcase.

---

## 4. Information architecture and screen-by-screen UX

### 4.1 Information architecture

```
Baton
├─ Home (triage)                                  [nav 1]  baton://home
│  ├─ Needs you   (approvals, questions, plans; hero stack)
│  ├─ Running
│  ├─ Finished    (unread first, then failed)
│  ├─ Idle        (collapsed group)
│  └─ Session detail                              baton://session/{machineId}/{sessionId}
│     ├─ Transcript (messages, tool cards, plan card, inline approvals)
│     ├─ Changes (per-turn diff, file list)       baton://session/{m}/{s}/changes
│     ├─ Info (machine, cwd, branch/worktree, model, effort, mode, tokens, limits, resume command)
│     └─ Approval sheet (modal)                   baton://approval/{requestId}
├─ Machines                                       [nav 2]  baton://machines
│  ├─ Machine detail (agents + versions, route, latency, sessions, paired phones, revoke)
│  └─ Pair a computer (QR · nearby · manual code) baton://pair?...
├─ Activity                                       [nav 3]  baton://activity
│  └─ Audit log (decisions, starts, stops, pairings; filter by machine/agent/decision)
├─ New session (FAB menu or sheet, from Home, Machine detail, widget, tile)  baton://new?machine=&cwd=&agent=
└─ Settings (top-bar action)
   ├─ Appearance · Notifications · Approvals & safety · Haptics (+ Haptics Lab) · Voice
   └─ Security & privacy · Machines & connection · About & diagnostics
```

**Navigation.**
- Navigation 3 (1.2.2) back stack held as state.
- `NavigationSuiteScaffold`:
  - `ShortNavigationBar` on phones;
  - `WideNavigationRail` on medium and expanded widths;
  - `ListDetailPaneScaffold` (Home | Session) on Fold and Tablet, with Changes as an extra pane on expanded width.

**Deep links.**
- The activity uses `singleTop`.
- `onNewIntent` maps the URI to a key. If that key is already on top, it updates in place instead of pushing. This fixes the happy#1901 pattern.

### 4.2 Home (triage)

**Layout, top to bottom:**
1. `LargeFlexibleTopAppBar`:
   - title "Baton";
   - subtitle with a live summary ("2 need you · 3 running · 1 offline");
   - actions: Search (P1) and Settings.
2. **Connection banner**, only when relevant. Examples: "Offline — showing cached sessions", "Reconnecting to Studio… (3)". A thin `LinearWavyProgressIndicator` sits under the bar while reconnecting.
3. **Filter row**:
   - machine `FilterChip`s, each with a presence dot (green LAN, blue Tailnet, gray offline);
   - an agent `ButtonGroup` (All · Claude · Codex).
4. **"Needs you" hero stack.** A tertiaryContainer card showing the oldest, highest-risk request.
   - It peeks the next cards as offset layers ("+2 more").
   - The card shows:
     - risk badge;
     - one-line action ("Allow `git push origin main`?");
     - session and machine;
     - waiting timer;
     - an inline primary action: **Review** opens the approval sheet. L0 items also show **Allow**.
   - Approval is never performed by swiping the card.
5. **Sections**: Running, Finished (unread), Idle (collapsed by default), each with a count header. Offline machines' sessions appear dimmed at the end of each section, with a `PixelCircle` machine avatar.
6. **FAB menu** (bottom end): New Claude session · New Codex session · Pair a computer.

**Session card anatomy (min 72 dp, large shape):**
- **Leading:** a 40 dp agent avatar (MaterialShapes container) with a status glyph overlay (16 dp) at bottom-end.
- **Title**: session name (Claude title or Codex thread name, else the first prompt, truncated to 1 line).
- **Meta line**: machine · repo · branch, with a worktree icon if applicable.
- **Preview line**: the last meaningful event. Examples: "Editing `src/auth.ts`", "Tests passed (42)", "Asked: Which DB?". Never raw tool JSON.
- **Trailing**:
  - status pill ("Running · 4m");
  - for Running: a small `LoadingIndicator` (24 dp) using the agent's polygons;
  - optional plan progress "3/7".
- **Badges**: unread dot; "View only" for observed sessions; a rate-limit hourglass.

**Interactions:**

| Gesture | Action |
|---|---|
| Tap | Open session |
| Long-press (`LONG_PRESS` haptic) | Context menu: Follow (Live Update), Mute notifications, Rename, Archive, Copy resume command (`claude --resume <id>` / `codex resume <id>`) |
| Swipe right | Follow / unfollow |
| Swipe left | Archive, with an Undo snackbar. Both swipes use the `GESTURE_THRESHOLD_ACTIVATE` haptic at 40%. |
| Pull to refresh | Forces a resync of all bridges |

**Sorting and grouping.** Default "By urgency" uses the triage order in section 2.6. "By machine" is an alternative for users with 3 or more machines; it groups with sticky headers showing machine health.

### 4.3 Session detail

**Top bar.** `MediumFlexibleTopAppBar`:
- title = session name;
- subtitle = "MacBook Pro · app · feat/haptics";
- actions:
  - **Follow** (bell; toggles the Live Update);
  - **Changes** (badge with changed-file count);
  - overflow: Info, Rename, Archive, Fork (Codex `thread/fork`), Copy resume command.

**Pinned plan card**, collapsible, under the top bar while running:
- From Codex `turn/plan/updated` `{explanation, plan: [{step, status: pending|inProgress|completed}]}` or Claude TodoWrite / task events.
- Shows "Step 3 of 7: Run tests" with a `LinearWavyProgressIndicator`.
- Tapping expands the full checklist.

**Transcript items:**

| Item | Rendering |
|---|---|
| User message | Right-aligned secondaryContainer bubble, bodyLarge. Shows "Sent from phone" or "from terminal" provenance. |
| Agent message | Full-width prose, Markdown (headings, lists, code fences with copy, tables scroll horizontally), bodyLarge |
| Reasoning | Collapsed "Thought for 12 s" row; expands to the summary only (Codex `reasoning.summary`) |
| Command (Claude `Bash`; Codex `commandExecution`) | Tool card: header (command in codeMedium, 2 lines max, tap to expand), cwd chip, status (spinner / exit code badge green 0 / red ≠0), duration. Output collapsed to the last 8 lines; "Show all (1.2k lines)" opens a full-screen log with search. ANSI colors mapped to the syntax palette. |
| File change (Claude `Edit`/`Write`; Codex `fileChange`) | Card with file path and +/− counts per file (A/M/D/R). Tap opens an inline diff preview (first hunk); "Open in Changes" for the full view. |
| Read/search tools (Read, Grep, Glob, WebSearch, WebFetch; Codex `commandActions` read/search) | **Grouped**: consecutive low-signal calls collapse into "Explored 7 files · 3 searches" with an expandable list |
| MCP tool | `server · tool` header, args collapsed (JSON pretty), result preview |
| Subagent / collab | Nested, indented thread with its own status glyph; collapsed when done |
| Plan / todo update | Rendered in the pinned card; the transcript shows only "Updated plan" |
| Context compaction | Divider: "Context compacted · 182k → 41k tokens" |
| Approval request (inline) | Same card as the sheet header, with Review and Allow buttons. After resolution it collapses to a chip: "Allowed by you · 14:02 · from phone" or "Resolved on MacBook". |
| Error | errorContainer card with message and actions (Retry turn / Copy details) |
| Turn end | Hairline divider with "Done in 4m 12s · 3 files changed · View changes" |

**Scrolling behavior:**
- **Follow-tail** only when the user is at the bottom. Otherwise show the floating toolbar's "↓ 12 new" button.
- `LazyColumn` with stable keys (item IDs).
- Large outputs are truncated bridge-side (for example 64 KB per item), with on-demand fetch.
- Text selection: wrap prose in `SelectionContainer`. Long-press a code block to "Copy", "Copy as Markdown", or "Share".

**Composer (bottom, docked, IME-aware):**
- **Field**: full-shape surfaceContainerHigh pill, multi-line up to 6 lines, then it scrolls.
- **Leading "+"** opens a menu:
  - slash commands (fetched from the bridge per agent);
  - `@` file mention (fuzzy search via the bridge; Codex has `fuzzyFileSearch`);
  - attach image (P1);
  - quick-reply editor.
- **Mode chip** above the field:
  - Claude: Default, Accept edits, Plan, Auto. Bypass is never offered from the phone.
  - Codex: the approval and sandbox profile (from `permissionProfile/list`).
  - Model and effort chips sit in the same row, collapsible.
- **Quick replies** (contextual `SuggestionChip` row):
  - after a turn: "Continue", "Run the tests", "Explain the changes", "Commit this";
  - after a failure: "Try again", "Show the error";
  - user-defined snippets from Settings.
- **Send while running:**
  - Codex: `turn/steer` is labelled **"Steer"**.
  - Claude: messages are labelled **"Queue"**; they are delivered at the next safe point. Exact Claude mid-turn semantics are UNVERIFIED; label honestly.
- **Stop**: while running, the send button morphs into a stop square (shape morph, fastSpatial).
  - Tap sends Codex `turn/interrupt {threadId, turnId}` or a Claude interrupt.
  - Status shows "Stopping…" then "Stopped". If the bridge does not confirm within 5 s: "Force stop?".
  - Long-press opens "Stop & clear queue".
- **Pending-approval guard**: if an approval is pending, a slim tertiary bar above the composer reads "1 approval waiting · Review". Sending a message never auto-cancels the approval.
- **Voice**:
  - MVP: Gboard voice typing.
  - P1: push-to-talk mic button using `SpeechRecognizer.createOnDeviceSpeechRecognizer` (API 31) with `EXTRA_PREFER_OFFLINE` (23), `EXTRA_PARTIAL_RESULTS`, `EXTRA_ENABLE_FORMATTING` (33), and **`EXTRA_BIASING_STRINGS` (33)** seeded with repo, branch, file and symbol names from the session (**VERIFIED** API levels).
  - Live partial text streams into the field.
  - `TOGGLE_ON` / `TOGGLE_OFF` haptics.

**Changes (diff viewer).**
- Data sources:
  - Codex `turn/diff/updated {diff}` (aggregate unified diff) and `FileUpdateChange {path, kind: add|delete|update(move_path), diff}`;
  - Claude: computed by the bridge (git diff of the session cwd, or reconstructed from Edit inputs).
- File list, as a sheet or extra pane: path, status letter, +/− counts, and a filter ("only this turn" vs "since session start").
- Unified diff with gutter (+/−), syntax colors, word-level highlights, and sticky file headers.
  - "Wrap lines" toggle; when off, each hunk scrolls horizontally.
  - Unchanged context collapses to "⋯ 24 unchanged lines".
- Floating toolbar: Prev change · Next change · Files · Wrap. Pinch zooms 11–18 sp.
- P1: long-press a line to add a comment. A composer prefilled with `Re: src/auth.ts:42 —` sends the comment to the agent.

**Info sheet:**
- machine and route;
- cwd, branch, worktree;
- agent version;
- model and effort;
- permission mode;
- token usage (Codex `thread/tokenUsage/updated`) and rate limits;
- session ID;
- resume command (copy);
- "Open on computer": the bridge brings the terminal or app to front (P2, needs a bridge capability).

### 4.4 Approval UX

**Surfaces:**
1. In-app **approval sheet** (`ModalBottomSheet`, fully expanded, extraLarge top corners).
2. **Inline transcript card.**
3. **Heads-up notification** with actions.
4. **Approvals queue**: Home hero stack → "Review all", a pager of sheets.

**Sheet anatomy:**

```
┌──────────────────────────────────────────────┐
│ [Burst] HIGH RISK · Deletes files · Outside project      (errorContainer banner)
│ Claude · MacBook Pro · app (feat/haptics)            waiting 2m
│ Wants to run:
│ ┌──────────────────────────────────────────┐
│ │ rm -rf ./build ../cache-tmp               │  codeLarge on surfaceContainerLowest
│ └──────────────────────────────────────────┘  (wrap toggle · copy)
│ in ~/code/app                                  cwd chip
│ "Clean stale build output before rebuilding"   agent's description/reason
│ ▸ Context (last 3 steps)                       collapsible
│ Scope:  [ Once | This session | Always… ]      ButtonGroup (Always shows rule + file)
│ [ Deny ▾ ]                 ( ◉ Hold to allow )  ← High/Critical
│ [ Deny ▾ ]   [ ═════ Slide to allow ════▶ ]      ← Low/Medium
│ Reply instead…                                  sends guidance, keeps request pending
└──────────────────────────────────────────────┘
```

- **Deny ▾** options:
  - Deny;
  - Deny with message… (text field; the message reaches the agent);
  - Deny & stop agent (Claude `interrupt: true`; Codex `"cancel"`).
- **File-change requests** show the diff preview (first 40 lines) with "View full diff".
- **Codex permission escalation** shows the requested profile, "Grant for this turn" vs "this session", and the `strictAutoReview` option.
- **Questions** (Claude `AskUserQuestion` 1–4; Codex `request_user_input`): each question is a card with header and option buttons, using the option `description` as supporting text.
  - Multi-select uses toggle buttons.
  - "Other…" opens a free-text field (Codex `isOther`).
  - Secret questions (`isSecret`) use a masked field plus a warning.
  - A single "Send answers" button.
- **Plan approval** (Claude `ExitPlanMode`): the plan Markdown, rendered from the injected `plan`. Actions:
  - "Approve & choose mode" (Default / Accept edits / Auto, sent via `setMode`);
  - "Keep planning" (deny with message).

**Swipe-to-allow spec (Low and Medium):**

| Part | Spec |
|---|---|
| Track | 56 dp high (M3E Medium button height), full shape. Fill grows behind the thumb, primaryContainer (Low) or tertiaryContainer (Medium). Label "Slide to allow" fades out over 0–40% travel. |
| Thumb | 48 dp `MaterialShapes.Circle` with chevron |
| Input guard | The control ignores input until the sheet has been fully expanded and visible for **400 ms**. This prevents tap-through from the touch that opened it. |
| Drag start | `GESTURE_START` (API 30) |
| Armed | Fraction ≥ **0.85**: thumb morphs Circle → `Cookie9Sided` (fastSpatial), icon chevron → check, `GESTURE_THRESHOLD_ACTIVATE` (34) |
| Disarmed | Back below **0.80** (hysteresis): morph back, `GESTURE_THRESHOLD_DEACTIVATE` (34) |
| Commit | Release while armed. Thumb travels to the end, track flashes, the sheet collapses into the transcript chip, `CONFIRM` (30). The request is sent with an idempotency key. The UI shows "Sending…" until the bridge acks, typically under 300 ms on LAN. On failure it reverts with `REJECT` and a snackbar "Couldn't reach MacBook". |
| Cancel | Release before armed: spring back (expressive fastSpatial), no haptic |
| Fling | **Ignored.** Velocity never commits; only position does. |
| Accessibility | A semantics custom action "Allow once". With TalkBack on, the slider becomes a standard button plus a confirmation dialog. |

**Hold-to-allow spec (High: 600 ms, Critical: 1000 ms):**
- A 72 dp round button with a `CircularWavyProgressIndicator` ring filling linearly. Label: "Hold to allow".
- Haptic: a rising "charge" envelope over the hold duration (4.12 H11). Early release cancels it (`vibrator.cancel()`) and springs the ring back.
- On completion:
  - High: commit with `CONFIRM`.
  - Critical: open `BiometricPrompt` first. Success commits with `CONFIRM`. Failure or cancel uses `REJECT` and the request stays pending.

**Notification approvals** (4.8 has the templates):
- **Allow** appears only for L0 and L1 commands and file changes, and only when the user enabled "Allow low-risk from notifications". It is always `setAuthenticationRequired(true)`, API 31.
- **Deny** is always available.
- **Review** opens the sheet.
- After an action, the notification updates to "Allowed · undo not possible", then auto-cancels after 4 s.

**Queue behavior:**
- Order: highest risk first, then oldest.
- "Allow all read-only (N)" appears only when every item in the group is L0.
- After each decision the next sheet slides in from the right (defaultSpatial). The final one ends with the "All clear" morph (Burst → Circle) and `CONFIRM`.

**Resolved elsewhere and expiry:**
- Codex `serverRequest/resolved {threadId, requestId}`, or a bridge event for Claude, animates the sheet or card to "Resolved on MacBook · Allowed/Denied". The phone auto-closes it after 1.5 s and cancels the notification.
- If the phone's decision arrives after resolution, the bridge returns `already_resolved`. The phone shows the final state, with no error tone.
- No auto-approve, ever. Optional auto-deny after N minutes, off by default; when enabled, the card shows a countdown.

### 4.5 New session sheet

A `ModalBottomSheet`, expanded, with 3 compact steps on one scrolling surface.

1. **Where**
   - Machine selector: a horizontal carousel of machine cards with presence, or a connected `ButtonGroup` when there are 3 or fewer machines. Offline machines are disabled, with a "Wake?" chip (P2 Wake-on-LAN).
   - Project: a searchable list of recent directories reported by the bridge (name, path, current branch, last used), plus "Browse…", which uses the bridge directory picker.
   - Toggle **"New worktree"**, with a branch name field prefilled as `baton/<slug>`.
2. **Who**
   - Agent: a connected `ButtonGroup` of `ToggleButton`s [Claude | Codex] with avatar shapes. Agents not installed on the machine are disabled with "Not installed on Studio".
   - Model, from the bridge (Codex `model/list`; Claude configured aliases), and effort.
   - Mode:
     - Claude: Default / Accept edits / Plan / Auto.
     - Codex: profile from `permissionProfile/list`.
   - Defaults are remembered per machine and project.
3. **What**
   - Prompt field with voice, `@` mentions and templates (P2).
   - Hint line: "Uses your Claude plan on MacBook Pro" / "Uses your ChatGPT plan".

**Primary action:** `SplitButtonLayout`, "Start" with menu items Start & follow (default; creates a Live Update), Start quietly, Start in plan mode. On success the app navigates to the new session, with an expressive slowSpatial container transform from the sheet.

**Errors:** "Folder no longer exists", "Agent not signed in on this machine (run `claude` once there)", "Bridge can't spawn agents (permissions)". Each error offers a copyable fix command.

### 4.6 Machines and pairing

**Machines list.** Cards with largeIncreased shape:
- avatar (user-chosen MaterialShape + color);
- name;
- OS and version;
- **route badge**: LAN · 12 ms, Tailnet · 48 ms, Relay, or Offline;
- agents detected with versions ("Claude Code 2.1.132 · Codex 0.146.0"), plus an "update available" hint when the bridge reports one;
- session counts by state;
- last seen;
- power (on battery 23%; P1, from the bridge).

Machine detail adds:
- paired phones (this phone highlighted), with revoke;
- notification overrides (mute this machine; approvals only);
- presence (Desk/Away indicator when away mode is P1);
- actions: Rename, Re-pair, **Forget** (destructive confirm; revokes the token on the bridge if reachable).

**Pairing flow:**
1. **Intro.** "On your computer, run: `npx baton-bridge pair`". The package name is a placeholder. Copy button, plus share via Quick Share or clipboard.
2. **Scan.** Use the Google Play services code scanner, which needs no camera permission and provides its own UI. The artifact version is UNVERIFIED. Fallback: CameraX 1.7.0 + ML Kit.
   - Alternatives: "Find on this network" (NSD discovery of `_baton._tcp`; on Android 17 with target 37 use the system picker `FLAG_SHOW_PICKER`) and "Enter code" (host + 6-digit code).
3. **Verify.** Show the machine name and a short fingerprint ("7F3A · 19C2 · …"), also printed in the terminal. On scan success play H16 and a shape morph (Sunny → Circle).
4. **Connect.** Probe host candidates in parallel and show per-route results with latency. The fastest healthy route wins and the others become fallbacks.
5. **Personalize.**
   - Name, prefilled with the hostname.
   - Avatar shape and color.
   - Notification defaults ("Alert me for approvals when I'm away"), and an optional "Stay connected in background" (FGS) toggle.
6. **Done.** "Start a session on MacBook Pro" or "Pair another".

**Pairing errors:**

| Situation | Message and action |
|---|---|
| Code expired | "Run `baton-bridge pair` again" (5-min TTL) |
| Wrong network | "Phone and computer must be on the same Wi-Fi, or both on Tailscale". Show the detected networks. |
| LAN blocked (Android 17 permission) | Explain, then offer the permission or the picker |
| Bridge too old | Show the update command |
| Fingerprint mismatch on reconnect | Full-screen error, Re-pair only |

### 4.7 Settings and Haptics Lab

**Settings** (`SegmentedListItem` groups):

| Group | Settings |
|---|---|
| Appearance | Theme (System/Dark/Light); AMOLED black; Use wallpaper colors; Code font size; Transcript density (Comfortable/Compact); Show reasoning summaries |
| Notifications | Per-channel system settings links. Approval alerts: Always / Only when away. Live Updates: Ask / Always for sessions I start / Never; "Promotion is off" state links to `ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` (API 36). Finished alerts. Quiet hours. Escalation re-alert (10 min). |
| Approvals & safety | Swipe vs button for Low/Medium; hold durations (600/1000 ms); require biometric for High (default off) and Critical (default on); allow low-risk from notifications (default off); auto-deny timeout (off/5/15/60 min); show risk reasons |
| Haptics | Strength: Off / Subtle (0.5) / Standard (0.7) / Strong (1.0), applied to presets, primitives and envelopes (system constants follow system settings). Per-moment toggles. **Haptics Lab ›** |
| Voice (P1) | On-device only (default); language; push-to-talk vs toggle; vocabulary biasing on/off |
| Security & privacy | App lock (biometric); hide previews on lock screen; block screenshots in transcripts (`FLAG_SECURE`, off by default); clear cached transcripts |
| Machines & connection | Stay connected in background; preferred route order; away-mode thresholds |
| About & diagnostics | Bridge versions; connection log (local); export diagnostics (redacted) |

**Haptics Lab.** This is where "the new Pixel vibration APIs" become visible.
- **Capabilities card**, read from `Vibrator`:
  - `hasAmplitudeControl()`;
  - `areEnvelopeEffectsSupported()` (36);
  - `getEnvelopeEffectInfo()` → max control points, max duration, min/max control-point duration (36);
  - `getFrequencyProfile()` frequency range and FOAM chart (36);
  - `getResonantFrequency()` and `getQFactor()` (34);
  - `arePrimitivesSupported(...)` and `getPrimitiveDurations(...)` for CLICK, TICK, LOW_TICK, QUICK_RISE, SLOW_RISE, QUICK_FALL, SPIN, THUD (30/31);
  - on 37.2: `isPresetSupported(PRESET_CLICK|TICK|LOW_TICK)` and `getPresetDuration()`.
  
  Each row shows Supported / Fallback / Unavailable, plus which tier Baton will use.
- **Moment gallery**: every moment from 4.12. Each has a Play button, a waveform visual (intensity over time, sharpness as color), the API tier in use, a per-moment toggle, and a "Compare tiers" button that plays the 37.2, 36 and 30 versions back to back where supported.
- **Strength preview**: a slider with live preview (`SegmentFrequentTick` while dragging).
- **P2 editor**:
  - drag control points (intensity, sharpness, duration) on a canvas;
  - the editor enforces the device limits and a zero-intensity final point;
  - save as a custom "approval knock";
  - export/import as XML via `VibrationEffect.parseFromXml(InputStream)` (37.2), with `VibrationParseException` handling.
- **Honesty line**: "Some effects depend on your phone's vibration motor. Baton picks the best available version automatically."

### 4.8 Notifications and the Live Update status-bar chip

**Notification types:**

| Type | Channel | Title / text (examples) | Actions | Behavior |
|---|---|---|---|---|
| Approval needed | `approvals_v1` | "Allow: git push origin main" / "Claude · MacBook Pro · app (main) · High risk" (BigText: full command, cwd, reason) | Review · Deny; Allow only for L0/L1 with opt-in | Heads-up when away. Public version hides the command. Cancelled on resolve. One re-alert at 10 min. |
| Question / plan | `approvals_v1` | "Claude asks: Which database?" / "Postgres · SQLite · Other" | Open; inline reply via `RemoteInput` for free-text answers (P1) | Same as above |
| Finished | `finished_v1` | "Done: refactor auth" / "Codex · Studio · 4 files changed · tests passed" | Open · View changes | Suppressed while at desk. Grouped per machine. |
| Failed | `finished_v1` | "Failed: refactor auth" / "Exit 1 in `npm test`" | Open · Retry (P1) | Not suppressed by desk mode |
| Running (Live Update) | `live_v1` | "Claude · refactor auth" / "Step 3 of 7 · Running tests" | Open · Stop (High-risk confirmation inside app) | Promoted ongoing. See below. |
| Machine offline | `connection_v1` | "Studio went offline" / "2 sessions were running" | Retry | Only if sessions were active. Silent. |
| Background connection | `service_v1` | "Connected to 2 computers" | Pause | Only with the FGS option |

**Live Update rules.** Per Google's Live Updates guidance (**VERIFIED** docs):
- Requirements: Standard, BigText, Call, Progress or Metric style; `POST_PROMOTED_NOTIFICATIONS` permission; `setRequestPromotedOngoing(true)`; ongoing; content title set.
- Prohibited: custom RemoteViews, group summary, colorized, `IMPORTANCE_MIN` channel.
- Appropriate uses: ongoing, user-initiated, time-sensitive activities. Not chat messages, alerts or promotions.
- Avoid empty states such as a bare "Thinking…".
- Status chip: up to 96 dp wide. Text shows in full only if it is under 7 characters; it goes icon-only if less than half fits.
- `setWhen` at least 2 min in the future shows a countdown.
- Don't repost after the user dismisses it (use `setDeleteIntent`).
- OEMs may add criteria.

**Baton's use:**
- Only sessions started from the phone with "Start & follow", or explicitly Followed. Cap: 3 concurrent; the oldest auto-unfollows with a toast.
- **Chip text** (`setShortCriticalText`):

| Situation | Chip text |
|---|---|
| Plan known | `3/7` |
| No plan | elapsed via `setUsesChronometer(true)` and `setWhen(startedAt)` |
| Approval waiting | `Review` (6 characters). `Approve` has 7, which the docs don't guarantee to show in full. |
| Question waiting | `Reply` |
| Stopping | `Stop…` |

- **Content text** always names the latest meaningful activity ("Editing src/auth.ts", "Running npm test"), never a placeholder.
- **ProgressStyle mapping** (core 1.18.0 `NotificationCompat.ProgressStyle`, **VERIFIED**):
  - one `Segment(100)` per plan step, colored primary;
  - `Point(pos)` at the step where each approval occurred, colored tertiary; error-colored for denials;
  - `setStyledByProgress(true)`;
  - `setProgress(done*100 + partial)`;
  - `setProgressTrackerIcon` = agent glyph;
  - `setProgressIndeterminate(true)` when there is no plan.
- **End of turn**: cancel the Live Update and post a normal "Done" or "Failed" notification. Don't leave a finished Live Update lingering.

```kotlin
val style = NotificationCompat.ProgressStyle()
    .setStyledByProgress(true)
    .setProgressSegments(plan.steps.map { NotificationCompat.ProgressStyle.Segment(100).setColor(primary) })
    .setProgressPoints(approvalSteps.map { NotificationCompat.ProgressStyle.Point(it * 100 + 50).setColor(tertiary) })
    .setProgress(doneSteps * 100 + partialPct)
    .setProgressTrackerIcon(IconCompat.createWithResource(ctx, R.drawable.ic_agent_claude))

val live = NotificationCompat.Builder(ctx, "live_v1")
    .setSmallIcon(R.drawable.ic_baton_mono)
    .setContentTitle("Claude · refactor auth")
    .setContentText("Step 3 of 7 · Running npm test")
    .setStyle(style)
    .setOngoing(true)
    .setRequestPromotedOngoing(true)            // core 1.17+ (VERIFIED)
    .setShortCriticalText(if (approvalWaiting) "Review" else "3/7")
    .setOnlyAlertOnce(true)
    .setContentIntent(openSession)              // baton://session/{m}/{s}
    .setDeleteIntent(userDismissed)             // mark unfollowed; never repost
    .addAction(R.drawable.ic_stop, "Stop", confirmStopInApp)
    .build()
if (NotificationManagerCompat.from(ctx).canPostPromotedNotifications()) { /* promoted */ } else { /* show in-app hint */ }
```

**API 37 upgrades (P1):**
- `Notification.MetricStyle` with up to 3 metrics. Example:
  - `Metric(Metric.TimeDifference.forStopwatch(startedAt, Metric.TimeDifference.FORMAT_ADAPTIVE), "Elapsed")`;
  - `Metric(Metric.FixedText("3/7"), "Steps")`;
  - `Metric(Metric.FixedInt(1), "Waiting", SEMANTIC_STYLE_CAUTION)`.
- `setCriticalMetric(index)` to drive the chip.
- `ProgressStyle.Point/Segment.setSemanticStyle(SEMANTIC_STYLE_DANGER|CAUTION|SAFE)` for risk-aware markers.

All class names are **VERIFIED** in the API 37.2 jar (`Notification$Metric$FixedInt`, `$FixedText`, `$TimeDifference`, `Notification$MetricStyle`).

### 4.9 Quick Settings tiles and widgets

**QS tiles (P1)** (`TileService`; `StatusBarManager.requestAddTileService` API 33; `startActivityAndCollapse(PendingIntent)` API 34, all **VERIFIED**):
1. **"Baton" status tile.**
   - Label "Baton"; subtitle "2 need you" / "3 running" / "All quiet".
   - `STATE_ACTIVE` when anything needs the user, otherwise `STATE_INACTIVE`. `STATE_UNAVAILABLE` when there are no paired machines.
   - Tap opens the approvals queue (or Home if nothing is pending).
   - Prompt to add the tile after the first approval decision. Requires the app in the foreground.
2. **"Away mode" toggle tile.**
   - `META_DATA_TOGGLEABLE_TILE`.
   - Active = Force away. Inactive = Auto. Long-press goes to settings via `ACTION_QS_TILE_PREFERENCES`.
   - `TOGGLE_ON` / `TOGGLE_OFF` haptics are provided by the system.

There is no "approve" or "stop all" tile; both are too risky.

**Glance widget (P1)** (`glance-appwidget:1.2.0`, minCompileSdk 35):
- **"Agents" widget**, resizable:
  - 2×1: "2 need you · 3 running", with status glyphs.
  - 4×2: top 3 sessions (status shape, title, machine, elapsed).
  - 4×3: adds a New session button.
- Tap deep-links to the session or approval. Approval actions are never on the widget.
- Updates are pushed from the app on state change, throttled to 1 per minute except for approval-count changes.
- Use vector glyphs only. Android 17 adds a RemoteViews bitmap memory limit.
- Respect widget dynamic color (Glance `GlanceTheme`) with Baton's palette as a fallback.

### 4.10 Activity (audit log)

- A reverse-chronological list grouped by day. Entry example: "Allowed `npm test` · Claude · MacBook Pro · 14:02 · from notification"; "Denied `rm -rf build` · Codex · Studio · 14:05 · from app"; "Started session 'refactor auth' · Claude · MacBook Pro"; "Paired with Studio"; "Revoked Pixel Tablet".
- Filter chips: machine, agent, decision (allowed, denied, answered), source (app, notification, widget).
- Stored locally (Room). The bridge keeps its own authoritative log; reconcile on sync.
- Tapping an entry opens the session at that point.
- Purpose: trust ("what did I approve at 2 a.m.?") and debugging.

### 4.11 Micro-interactions catalog

| Moment | Visual | Motion | Haptic (4.12) |
|---|---|---|---|
| Session changes state | Glyph morph old → new; container color crossfade | fastSpatial (standard spec for Failed) + defaultEffects | none (H10 only for approvals in foreground) |
| Session moves up to "Needs you" | Card animates to hero stack | `animateItem` placement with defaultSpatial | H10 knock (foreground, max 1 per 5 s) |
| Pull to refresh | M3E pull indicator morphs | built-in | H7 threshold |
| Send message | Bubble rises from composer into list | defaultSpatial + fastEffects | H3 (light tick) |
| Agent streaming | Text chunks fade in; small LoadingIndicator | fastEffects | none, ever |
| Tool card expand | Height spring; chevron rotation | defaultSpatial | none |
| Approval sheet arrives | Sheet rises; risk badge pulses once | defaultSpatial (standard for Critical) | H10 knock |
| Slide to allow: arm / disarm | Thumb morph Circle ↔ Cookie9Sided | fastSpatial | H7a / H7b |
| Allow committed | Thumb fills track; check; sheet collapses into chip | fastSpatial, then defaultSpatial | H8 confirm |
| Deny | Sheet closes; chip "Denied" | defaultSpatial | H9 reject |
| Hold to allow | Wavy ring fills | linear progress | H11 charge |
| FAB menu | Toggle FAB morphs + → ×; items stagger | built-in | H5 long-press only if opened by long-press |
| Filter chip toggle | Chip fill | fastEffects | H3 segment tick |
| Long-press card | Context menu | built-in | H5 |
| Machine comes online | Avatar PixelCircle → machine shape | defaultSpatial | H15 (Machines screen visible only) |
| Connection lost during interaction | Banner slides down | defaultEffects | H14 |
| Pairing success | Sunny → Circle with check; confetti-free | slowSpatial | H16 |
| All approvals cleared | Burst → Circle; "All clear" | slowSpatial | H8 |

### 4.12 Haptic vocabulary (moments × API ladder)

Tiers, best first. The app picks the highest tier available at runtime and logs it in the Haptics Lab:
- **T3**: `VibrationEffect.Builder`, API 37.2 (framework fallback).
- **T2**: `BasicEnvelopeBuilder`, API 36, if `areEnvelopeEffectsSupported()`.
- **T1**: `Composition` primitives, API 30/31, if `areAllPrimitivesSupported(...)`.
- **T0**: `View.performHapticFeedback(HapticFeedbackConstants.X)`, or Compose `LocalHapticFeedback.performHapticFeedback(HapticFeedbackType.X)`.

| ID | Moment | Intent | T3 (37.2 Builder) | T2 (36 envelope) | T1 (30/31 primitives) | T0 (constants) | Usage / throttle |
|---|---|---|---|---|---|---|---|
| H1 | Toggle on/off | State flip | n/a | n/a | n/a | `TOGGLE_ON` / `TOGGLE_OFF` (34); Compose `ToggleOn/ToggleOff` | touch |
| H2 | Segmented / filter select | Discrete choice | n/a | n/a | n/a | `SEGMENT_TICK` (34); Compose `SegmentTick` | touch |
| H3 | Send message, light taps | Acknowledge | n/a | n/a | n/a | `VIRTUAL_KEY` (5); Compose `VirtualKey` | touch, max 1 per 250 ms |
| H4 | Scrubbing (sliders, carousel) | Texture | n/a | n/a | n/a | `SEGMENT_FREQUENT_TICK` (34); Compose `SegmentFrequentTick` | touch |
| H5 | Long-press | Menu | n/a | n/a | n/a | `LONG_PRESS` (3); Compose `LongPress` | touch |
| H6 | Drag start (reorder pins) | Pick up | n/a | n/a | n/a | `DRAG_START` (34), View only | touch |
| H7a/b | Gesture threshold arm/disarm | Commit boundary | n/a | n/a | n/a | `GESTURE_THRESHOLD_ACTIVATE` / `_DEACTIVATE` (34); Compose has Activate only | touch |
| H7c | Gesture start | Grip | n/a | n/a | n/a | `GESTURE_START` (30) | touch |
| H8 | Approve committed / all clear | Success | n/a | n/a | n/a | `CONFIRM` (30); Compose `Confirm` | touch |
| H9 | Deny / failure to send | Negative | n/a | n/a | n/a | `REJECT` (30); Compose `Reject` | touch |
| H10 | **Approval arrived** (foreground) | "Knock-knock: you're needed" | `Preset(TICK, 0.5)` @0 + `Preset(CLICK, 1.0)` @140 ms | (not needed) | `TICK 0.5` + `CLICK 1.0` delay 120 | `createPredefined(EFFECT_DOUBLE_CLICK)` (29) | **notification** usage; max 1 per 5 s; coalesce |
| H11 | **Hold-to-allow charge** | Rising tension, then release | `addEnvelope(0, Envelope.create(basic))` + `addPreset(holdMs, Preset(CLICK, 1.0))` | `BasicEnvelopeBuilder().setInitialSharpness(0.2f).addControlPoint(0.35f, 0.4f, holdMs*2/3).addControlPoint(0.8f, 0.85f, holdMs/3).addControlPoint(0f, 0.85f, 40)` (ends at 0 intensity, as required) | `SLOW_RISE 0.7` then `CLICK 1.0` | `CLOCK_TICK` every 120 → 60 ms | touch; `cancel()` on early release |
| H12 | Followed turn finished (foreground) | Gentle success | Envelope rise 0 → 0.6 over 120 ms → 0, + `Preset(CLICK, 0.7)` @160 | Same envelope only | `QUICK_RISE 0.5` + `CLICK 0.7` delay 60 | `CONFIRM` | notification; max 1 per 5 s |
| H13 | Turn failed (foreground) | Heavy, low | `Preset(LOW_TICK, 1.0)` @0 + `Preset(LOW_TICK, 0.7)` @110 | Envelope sharpness 0.1, intensity 0.8 for 60 ms → 0 | `THUD 0.8` (31) | `REJECT` | notification |
| H14 | Connection lost (while interacting) | Soft warning | `Preset(LOW_TICK, 0.5)` | n/a | `LOW_TICK 0.5` (31) | none | touch |
| H15 | Reconnected / machine online | Soft positive | `Preset(TICK, 0.5)` | n/a | `TICK 0.5` | none | touch |
| H16 | Paired / QR scanned | Delight | `Preset(CLICK, 0.7)` @0 + `Preset(CLICK, 1.0)` @120 | n/a | `SPIN 0.6` + `CLICK 1.0` delay 80 (31) | `CONFIRM` | touch |
| H17 | Streaming output, typing indicators | n/a | **none** | **none** | **none** | **none** | never |
| H18 | Approval notification (background) | Distinctive buzz | n/a | n/a | n/a | Channel effect: `createWaveform(longArrayOf(0, 30, 110, 40), intArrayOf(0, 140, 0, 255), -1)` via `setVibrationEffect` (35); else `setVibrationPattern(longArrayOf(0, 30, 110, 40))` (26) | system; avoid primitives (docs) |
| H19 | Finished notification (background) | Subtle | n/a | n/a | n/a | Channel waveform `longArrayOf(0, 25)` amplitude 120 | system |

**Rules:**
- Strength scaling multiplies preset, primitive and envelope intensity by 0.7 (Subtle), 1.0 (Standard) or 1.4 (Strong), clamped to [0, 1], which keeps steps at ratio 1.4 or more. "Off" skips non-system effects; system constants still follow the system touch-feedback setting.
- Interaction effects use `VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)` (API 33); alert-class effects use `USAGE_NOTIFICATION`.
- Envelope segments must respect `getEnvelopeEffectInfo()` min/max control-point durations. Split long holds into multiple points.

```kotlin
class BatonHaptics(private val view: View, ctx: Context, private val strength: () -> Float /* 0, .7, 1, 1.4 */) {
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") ctx.getSystemService(Vibrator::class.java)

    private fun s(base: Float) = (base * strength()).coerceIn(0f, 1f)
    private val isApi37_2 get() = Build.VERSION.SDK_INT >= 37 &&
        Build.VERSION.SDK_INT_FULL >= 3_700_002 /* VERSION_CODES_FULL.CINNAMON_BUN_2 (VERIFIED value) */

    fun knock() {                                            // H10
        if (strength() == 0f) return
        val effect: VibrationEffect = when {
            isApi37_2 -> VibrationEffect.Builder()          // compile against 37.2 (or isolate via reflection)
                .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, s(0.5f)))
                .addPreset(140L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, s(1.0f)))
                .build()
            Build.VERSION.SDK_INT >= 30 && vibrator.areAllPrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK, VibrationEffect.Composition.PRIMITIVE_CLICK) ->
                VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, s(0.5f))
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, s(1.0f), /* delayMs = */ 120)
                    .compose()
            else -> VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
        }
        if (Build.VERSION.SDK_INT >= 33)
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION))
        else vibrator.vibrate(effect)
    }

    fun confirm() = view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)                        // H8
    fun thresholdOn() = view.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE)  // H7a (API 34+)
    fun cancelOngoing() = vibrator.cancel()
}
```

Compile notes:
- `VibrationEffect.Builder` / `Preset` exist only in the **37.2** SDK. Compile with `compileSdk { version = release(37) { minorApiLevel = 2 } }`; the AGP 9 DSL form is **VERIFIED** in the template, which uses `release(36) { minorApiLevel = 1 }`.
- Alternatively, keep T3 in a reflection shim until then.
- `HapticFeedbackConstants` added in API 34 need `SDK_INT >= 34` guards; fall back to `CONFIRM` or `CLOCK_TICK`. Compose's `HapticFeedbackType` handles this mapping internally.

### 4.13 Empty, error and offline states

| State | Where | Copy (draft) | Visual | Actions |
|---|---|---|---|---|
| First run, no machines | Home | "Control your coding agents from your Pixel. Pair a computer to begin." | MaterialShapes cluster (Sunny, Cookie6Sided, Pill) drifting slowly (static if reduce-motion) | Pair a computer · How it works |
| Paired, no sessions | Home | "No sessions on MacBook Pro yet." | Machine avatar | New session · "Sessions you start in a terminal show up here" (if bridge discovery is on) |
| All quiet | Home top | "All caught up" | Small Cookie9Sided + check; no confetti | none |
| Machine offline | Card / machine | "Offline since 14:02 · showing last known state" | PixelCircle; desaturated card | Retry · Troubleshoot (same network? bridge running? Tailscale up?) |
| Phone offline | Global banner | "You're offline. Drafts will send when you reconnect." | Banner (inverseSurface) | none; the composer still works and queues |
| Reconnecting | Under top bar | "Reconnecting to Studio… (attempt 3)" | `LinearWavyProgressIndicator` | Retry now |
| LAN blocked (A17) | Pairing / banner | "Android is blocking local network access for Baton." | Shield glyph | Allow · Use network picker · Use Tailscale |
| Bridge outdated | Machine | "Update the bridge on MacBook Pro to use this feature." | Info color | Copy update command |
| Token revoked | Global | "MacBook Pro removed this phone." | errorContainer | Re-pair · Forget |
| Fingerprint changed | Full screen | "This computer's identity changed. Don't continue unless you reinstalled Baton bridge." | Error, Boom glyph | Re-pair only |
| Session ended unexpectedly | Transcript end | "Session ended (exit 1)" | Error divider | Resume · Copy log |
| Approval resolved elsewhere | Sheet / card | "Resolved on MacBook · Allowed" | Neutral chip | auto-close |
| Notifications off | Home card | "Turn on notifications to get approval alerts." | Bell | Turn on (`POST_NOTIFICATIONS`, API 33) |
| Live Updates not promoted | Settings / card | "Live progress in the status bar is off for Baton." | Status-chip illustration | Open settings (`ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`) |
| Agent not installed or not signed in | New session | "Codex isn't installed on Studio." / "Run `claude` once on MacBook to sign in." | Disabled toggle | Copy command |
| Rate limited | Card / session | "Waiting for your Claude limit to reset · 1h12m" | Hourglass, secondary | Notify me when resumed |

### 4.14 Accessibility

- Every state is expressed with text, an icon and a shape, never color alone. Glyph `contentDescription`s use the status label.
- Custom accessibility actions on session cards (Open, Follow, Archive) and on approvals (Allow once, Deny). TalkBack mode replaces gestures with buttons and confirmation.
- Hide-on-scroll toolbars stay visible under TalkBack (MDC guidance).
- Touch targets at least 48 dp. The slider thumb is 48 dp; the hold button is 72 dp.
- Font scale up to 200%: cards grow vertically and meta lines wrap. Code views keep horizontal scroll.
- Live regions: approval arrival uses a polite live region on the hero card. Android 16 deprecates `announceForAccessibility`; use `Modifier.semantics { liveRegion = LiveRegionMode.Polite }` and pane titles.
- Reduce motion: see 3.6. Haptics are never the only signal.
- Contrast: all text pairs meet at least 4.5:1 (3.3). Support Android contrast levels.

### 4.15 Large screens and Wear

- **Pixel Fold / Tablet**:
  - `ListDetailPaneScaffold` with Home list and Session detail; Changes is the third pane on expanded width.
  - The approval sheet becomes a side sheet or dialog on expanded width.
  - Keyboard shortcuts on tablet: `A` allow (L0/L1 only, still with confirmation), `D` deny, `J`/`K` next/prev session.
- **Pixel Watch**:
  - Approval notifications bridge automatically with actions. Whether `setAuthenticationRequired` is honored on Wear is UNVERIFIED. So Baton gives the watch a reduced action set, Review and Deny only, through `NotificationCompat.WearableExtender().addAction(...)`; when wearable-specific actions are set, the watch shows those instead of the phone's. Allow stays phone-only.
  - P2: a Wear app with hold-to-approve, watch haptics, and a tile showing counts.

---

## 5. Implementation appendix

### 5.1 Build compatibility (VERIFIED against AAR metadata and the local SDK)

Local SDK has only `platforms;android-36` and `android-36.1`. `sdkmanager` lists `platforms;android-37.0` (r02), `37.1`, `37.2` (r02, ext 24), `37.2-ext25` and `38.0-beta1` as available. The template project uses AGP 9.1.1 and the DSL `compileSdk { version = release(36) { minorApiLevel = 1 } }`.

| | **Path B (recommended)** | **Path A (zero-install fallback)** |
|---|---|---|
| SDK install | `sdkmanager "platforms;android-37.2"` (or 37.0 if T3 haptics stay behind a reflection shim) | none |
| compileSdk | `release(37) { minorApiLevel = 2 }` | `release(36) { minorApiLevel = 1 }` |
| targetSdk | 36 for MVP (no `ACCESS_LOCAL_NETWORK` enforcement); 37 later | 36 |
| Compose | BOM **2026.12.00** → material3 **1.5.0**, ui/foundation **1.13.1** | BOM **2026.06.00** (ui 1.11.3) + pin `material3:1.5.0-alpha18` |
| Adaptive | `adaptive-layout` 1.3.0 | 1.2.0 |
| Core | `core` 1.19.1 (MetricStyle compat) or 1.18.0 | 1.18.0 |
| Other | navigation3 1.2.2, glance-appwidget 1.2.0, biometric 1.4.0 | same |
| Haptics T3 (`VibrationEffect.Builder`) | Direct calls | Reflection shim, or skip T3 (T2/T1/T0 still work) |
| Notification MetricStyle / semantic styles | Direct (API 37 guarded) | Not available |
| Risks | Larger toolchain change | Alpha API differences (experimental annotations on ButtonGroup, FloatingToolbar, SplitButton, FAB menu, ToggleButton, AppBar; `ToggleButton` without `buttonSize`/`icon`); migration later |

**minSdk:** recommend **31**. It gives:
- `VibratorManager`;
- on-device speech;
- `setAuthenticationRequired`;
- dynamic color.

Every currently supported Pixel runs Android 16 or 17. minSdk 26, as in the template, is possible but adds fallback work.

### 5.2 API-level feature matrix (all VERIFIED via `api-versions.xml` 36.1 or the 37.x jars)

| Feature | API | Guard / fallback |
|---|---|---|
| `HapticFeedbackConstants.CONFIRM/REJECT/GESTURE_START/GESTURE_END` | 30 | `CLOCK_TICK` / `LONG_PRESS` |
| `TOGGLE_ON/OFF`, `GESTURE_THRESHOLD_*`, `SEGMENT_*TICK`, `DRAG_START`, `NO_HAPTICS` | 34 | Compose `HapticFeedbackType` maps with fallbacks |
| `VibrationEffect.Composition` primitives CLICK/TICK/QUICK_RISE/SLOW_RISE/QUICK_FALL (30), LOW_TICK/SPIN/THUD (31); `addPrimitive(int, float, int, int)` + delay types | 30/31; 36 | `arePrimitivesSupported` |
| `BasicEnvelopeBuilder`, `WaveformEnvelopeBuilder`, `areEnvelopeEffectsSupported`, `getEnvelopeEffectInfo`, `getFrequencyProfile` | 36 | Composition |
| `getResonantFrequency`, `getQFactor` | 34 | n/a |
| `HapticFeedbackRequest` + `View.performHapticFeedback(HapticFeedbackRequest)` | 36.1 | `performHapticFeedback(int)` |
| `VibrationEffect.Builder`, `Preset`, `Envelope`, `Event`, `parseFromXml`; `Vibrator.isPresetSupported`, `getPresetDuration` | **37.2** (`CINNAMON_BUN_2 = 3700002`) | T2/T1/T0 |
| `VibrationAttributes.createForUsage`, `Vibrator.vibrate(effect, attrs)` | 33 | `vibrate(effect)` |
| `NotificationChannel.setVibrationEffect` | 35 | `setVibrationPattern` (26) |
| `Notification.ProgressStyle`, `setRequestPromotedOngoing`, `setShortCriticalText`, `canPostPromotedNotifications`, `ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS` | 36 (compat via core 1.17+) | Standard ongoing notification |
| `Notification.MetricStyle`, `Metric.*`, `SEMANTIC_STYLE_*` | 37 | ProgressStyle |
| `ACCESS_LOCAL_NETWORK`; `DiscoveryRequest.FLAG_SHOW_PICKER` | 37 | targetSdk 36 implicit grant |
| `Notification.Action.Builder.setAuthenticationRequired` | 31 | Omit the notification Allow action |
| `StatusBarManager.requestAddTileService` | 33 | Manual instructions |
| `TileService.startActivityAndCollapse(PendingIntent)` | 34 | Intent overload (24) |
| `SpeechRecognizer.createOnDeviceSpeechRecognizer` / `isOnDeviceRecognitionAvailable` | 31 | `createSpeechRecognizer` |
| `RecognizerIntent.EXTRA_BIASING_STRINGS`, `EXTRA_ENABLE_FORMATTING`, `EXTRA_SEGMENTED_SESSION` | 33 | Omit |
| `RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION` | 34 | Omit |

### 5.3 What the UX needs from the bridge protocol (hand-off to the protocol doc)

**Machine `hello`:**
- `bridgeVersion`, `os`, `hostname`, `machineId`;
- `agents[] {kind: "claude"|"codex", version, installed, signedIn}`;
- `routes[]`;
- `presence {state: "present"|"away", idleMs, locked}`;
- `capabilities[]`.

**Session upsert:**
- `id`, `agent`, `machineId`, `title`;
- `cwd`, `branch`, `worktree`;
- `state` (2.6) and `activeFlags[]`;
- `lastEvent {kind, summary}`;
- `plan {steps[{step, status}]}`;
- `startedAt`, `updatedAt`, `unread`;
- `capabilities {managed, steer, interrupt, fork, resume}`;
- `usage {tokens, rateLimit?}`.

**Transcript items:** typed (2.6 / 4.3 kinds), stable IDs, incremental deltas, and truncated outputs carrying a `fetchHandle`.

**`approval.requested` / `approval.resolved`:** fields as in 2.7.

**Commands:** every command carries `clientRequestId`, and the bridge answers with an ack or an error code. Error codes:
- `already_resolved`
- `not_found`
- `agent_not_installed`
- `not_signed_in`
- `spawn_failed`
- `unauthorized`
- `version_mismatch`
- `busy`

**`diff.updated`:** `{sessionId, turnId, files[{path, kind, additions, deletions, diff}]}`.

**Codex mapping** (verified methods in Codex 0.146.0 app-server):
- Read and control: `thread/list`, `thread/read`, `thread/resume`, `thread/start`, `turn/start`, `turn/steer`, `turn/interrupt`, `thread/fork`, `thread/name/set`, `model/list`, `permissionProfile/list`, `fuzzyFileSearch`.
- Notifications consumed: `thread/status/changed`, `turn/started`, `turn/completed`, `turn/plan/updated`, `turn/diff/updated`, `item/*`, `serverRequest/resolved`, `account/rateLimits/updated`, `thread/tokenUsage/updated`.
- Server requests answered: `item/commandExecution/requestApproval`, `item/fileChange/requestApproval`, `item/permissions/requestApproval`, `item/tool/requestUserInput`, `mcpServer/elicitation/request`.

**Claude mapping:** hooks (`PermissionRequest`, `PreToolUse`, `PostToolUse`, `Notification`, `Stop`, `StopFailure`, `SessionStart`, `SessionEnd`, `UserPromptSubmit`) or the Agent SDK (`canUseTool`, streaming messages). Which one to use is decided in the bridge doc.

### 5.4 Sources

Official docs and specs:
- Claude Code Remote Control: https://code.claude.com/docs/en/remote-control
- Claude Code mobile: https://code.claude.com/docs/en/mobile
- Claude Code hooks reference: https://code.claude.com/docs/en/hooks
- OpenAI, Work with Codex from anywhere: https://openai.com/index/work-with-codex-from-anywhere/
- ChatGPT remote connections: https://learn.chatgpt.com/docs/remote-connections
- Android custom haptic effects: https://developer.android.com/develop/ui/views/haptics/custom-haptic-effects
- Android haptics design principles: https://developer.android.com/develop/ui/views/haptics/haptics-principles
- NotificationChannel reference: https://developer.android.com/reference/android/app/NotificationChannel
- Live Updates: https://developer.android.com/develop/ui/views/notifications/live-update
- Android 16 behavior changes: https://developer.android.com/about/versions/16/behavior-changes-all
- Android 17 local network permission: https://developer.android.com/privacy-and-security/local-network-permission
- MDC-Android Motion: https://github.com/material-components/material-components-android/blob/master/docs/theming/Motion.md
- MDC-Android LoadingIndicator: https://github.com/material-components/material-components-android/blob/master/docs/components/LoadingIndicator.md
- MDC-Android FloatingToolbar: https://github.com/material-components/material-components-android/blob/master/docs/components/FloatingToolbar.md
- M3 Expressive research: https://design.google/library/expressive-material-design-google-research
- Google Sans Flex: https://design.google/library/google-sans-flex-font and https://github.com/googlefonts/googlesans-flex
- Google Sans Code: https://github.com/googlefonts/googlesans-code

Artifacts and local tools:
- Google Maven `androidx.compose.material3:material3:1.5.0` and `1.5.0-alpha18` (sources jars, `aar-metadata.properties`); `androidx.core:core` 1.17.0/1.18.0/1.19.1; adaptive-layout, navigation3, glance, biometric metadata.
- Android SDK `android-36.1/data/api-versions.xml`; `platform-37.0_r02` and `platform-37.2_r02` `android.jar` (javap).
- `codex app-server generate-ts [--experimental]` (Codex CLI 0.146.0); `claude remote-control` (Claude Code 2.1.132 version gate).
- `@material/material-color-utilities@0.4.0` (palette generation).

Competitors and community:
- Happy: https://github.com/slopus/happy and https://happy.engineering/; issues cited inline as https://github.com/slopus/happy/issues/N
- Omnara: https://github.com/omnara-ai/omnara; HN https://news.ycombinator.com/item?id=44878650
- VibeTunnel: https://github.com/amantus-ai/vibetunnel; https://steipete.me/posts/2025/vibetunnel-turn-any-browser-into-your-mac-terminal
- claudecodeui: https://github.com/siteboon/claudecodeui
- Sozoro: https://apps.apple.com/us/app/id6759188790
- Remodex: https://github.com/Emanuele-web04/remodex; https://apps.apple.com/us/app/6760243963; https://codex.danielvaughan.com/2026/06/06/codex-cli-remote-control-mobile-pairing-app-server-v2-remodex/
- Paseo: https://github.com/getpaseo/paseo; HN https://news.ycombinator.com/item?id=47530027
- Litter: https://github.com/dnakov/litter (UNVERIFIED canonical); https://apps.apple.com/app/id6759521788
- Punk Code: https://apps.apple.com/be/app/punk-code/id6759588982
- Kibbler: https://apps.apple.com/mx/app/kibbler/id6756947351
- Moshi: https://apps.apple.com/us/app/6757859949
- MT – Mosh Terminal: https://www.producthunt.com/products/mt-mosh-terminal
- Conductor: https://www.conductor.build/docs
- Nimbalyst: https://www.nimbalyst.com/
- Claude Remote Control HN: https://news.ycombinator.com/item?id=47148454
- Simon Willison: https://simonwillison.net/2026/Feb/25/claude-code-remote-control/
- Builder.io: https://www.builder.io/blog/claude-code-mobile-phone
- dev.to (shimo4228): https://dev.to/shimo4228/claude-code-from-iphone-plugging-3-holes-in-remote-control-17cf
- openai/codex#22773: https://github.com/openai/codex/issues/22773
- OpenAI forum: https://community.openai.com/t/codex-approval-requests-should-trigger-mobile-push-notifications/1381134
- 9to5Mac: https://9to5mac.com/2026/05/14/openai-brings-codex-control-to-chatgpt-for-iphone-and-android/

---

## 6. Open questions

1. **SDK and toolchain:** OK to install `platforms;android-37.2` (Path B), or must the MVP build with only 36.1 installed (Path A)?
2. **targetSdk:** 36 for MVP (implicit LAN access) vs 37 (`ACCESS_LOCAL_NETWORK` + NSD picker). Does Android 17 treat Tailscale's 100.64.0.0/10 range as "local network"?
3. **Background delivery:** foreground-only, FGS-held socket (which FGS type, within Android 15+ limits?), or a content-free wake-up push relay (FCM or UnifiedPush)? This decides how reliable approval alerts are when away.
4. **Claude integration surface:** Agent SDK sessions only (full control), hooks for existing terminal sessions (partial), or both with capability badges? This determines the "View only" UX.
5. **Notification approvals:** should Allow from a notification exist at all in v1, even for L0/L1 with unlock? Currently opt-in and off by default.
6. **Auto-deny policy:** keep it off by default, or default to deny after N minutes when away?
7. **Brand vs dynamic color:** ship the static brand palette by default with wallpaper colors as an option (current proposal), or the reverse?
8. **Fonts:** bundle Google Sans Flex and Google Sans Code (OFL, APK size TBD) vs Roboto Flex and JetBrains Mono vs system defaults?
9. **Voice:** on-device only (current proposal), or add a cloud voice agent later? That would conflict with the local-first promise.
10. **minSdk:** 31 (proposal) vs 26 (template) vs 33.
11. **Risk heuristics ownership:** bridge-side (proposal: one implementation, OS-aware paths) vs phone-side. Also whether to surface Codex Guardian auto-review, which is marked [UNSTABLE].
12. **Multiple phones per machine:** should approvals go to all paired phones (first answer wins), or to a primary device?
13. **Package and command naming:** `npx baton-bridge pair` is a placeholder. Confirm the bridge package name and the pairing URI scheme (`baton://`) with the protocol doc.
