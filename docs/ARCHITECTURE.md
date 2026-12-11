# Baton — architecture

> Conduct your agents from your pocket. Baton lets a Google Pixel see, steer and approve every
> Claude Code and Codex session running on each of your computers.

```
 ┌──────────────── Pixel (Android app) ────────────────┐
 │  Compose UI (M3 Expressive)   Haptics engine        │
 │  BatonRepository ── BridgeConnection × N machines   │
 │  ConnectionService (FGS + Live Update notification) │
 └───────────────▲──────────────────────▲──────────────┘
          wss:// (TLS pinned by        wss://
          cert fingerprint, bearer token)
 ┌───────────────┴───────┐      ┌───────┴───────────────┐
 │ baton bridge (Mac)     │      │ baton bridge (Linux)  │   … one per computer
 │  Hub ── ClaudeAdapter  │      │                       │
 │      └─ CodexAdapter   │      └───────────────────────┘
 └──┬───────────┬─────────┘
    │           │
    │           ├── codex app-server (child process, JSON-RPC over stdio)
    │           │     • thread/list|read  → every Codex thread (TUI, exec, desktop, Baton)
    │           │     • thread/start|resume, turn/start|steer|interrupt → full control
    │           │     • approval requests → phone
    │           └── ~/.codex/sessions rollouts (tail) → live view of TUI threads
    │
    ├── Claude Agent SDK query() per managed session (SDK-bundled Claude Code, the user's own login)
    │     • streaming input, canUseTool → phone approvals, interrupt, setPermissionMode
    ├── ~/.claude/sessions/<pid>.json registry → which Claude sessions are live (CLI + desktop)
    ├── ~/.claude/projects/**/<session>.jsonl  → transcripts (tail for live view)
    └── Claude Code hooks → baton-hook → Unix socket ~/.baton/run/hook.sock
          • PermissionRequest: route terminal permission prompts to the phone when "away"
          • Notification / Stop / UserPromptSubmit / SessionStart / SessionEnd → status + pushes
```

## Session control levels

| control    | meaning                                                         | phone can                                   |
|------------|-----------------------------------------------------------------|---------------------------------------------|
| `managed`  | Baton's bridge owns the agent process (started or taken over from the phone) | read live, send, steer, interrupt, change mode/model, approve, stop |
| `observed` | running elsewhere (terminal, IDE, desktop app)                  | read live, approve (Claude via hooks when away), take over (fork) |
| `history`  | not running anywhere                                            | read, resume as `managed`                   |

## Away mode

Terminal permission prompts show their normal dialog *and* run Baton's `PermissionRequest` hook at
the same time; whichever answers first wins. The bridge decides what the hook does:

* **away** (`awayMode: on`, or `auto` and no keyboard/mouse input for ≥ 2 minutes / screen locked):
  push the prompt to the phone at once and hold the hook until the phone answers (≤ ~59 min).
* **present**: hold silently; escalate to the phone only if Claude Code's own "permission prompt"
  notification fires for that session (no answer locally for a few seconds) or the user becomes away.
  An answer on the computer supersedes the phone card ("Answered on the computer").
* Baton-managed sessions never use the hook (their `canUseTool` answers instead).

## Repository layout

```
baton/
  docs/            ARCHITECTURE.md, PROTOCOL.md, DESIGN.md, research/
  bridge/          Node ≥ 20 TypeScript daemon: `baton` CLI
  android/         Android app (Kotlin, Jetpack Compose, minSdk 26, target/compile 36)
```
