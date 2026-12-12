# Baton

Control every Claude Code and Codex session on all your computers from your Android phone.

- **Every agent on every computer, organised:** Home shows what needs you, then one card per computer with its
  recent chats; each computer has its own screen with chats grouped by project. Terminal, desktop app, IDE and
  phone-started sessions, with live transcripts, plan progress, diffs and a Changes view. Rename computers from the
  app. The last chats you opened stay readable offline.
- **Approve from anywhere:** swipe to allow or deny, answer questions, approve plans. Risky actions and
  "Always allow" ask for your fingerprint or screen lock.
- **Drive sessions:** start new ones, steer a running turn, interrupt, take over a terminal session, switch mode,
  model and effort, and turn on Ultracode (multi-agent orchestration; for Codex the "ultra" effort). Notes you send
  to a session from Baton show in its chat.
- **Orchestrate agents:** watch multi-agent runs live (phases, every agent and what it is doing), and fan out one
  task to several agents and computers at once: each run gets its own git worktree, you compare the runs and their
  answers side by side and keep the best one.
- **Stay informed without opening the app:** notifications with actions, Live Updates in the status bar, and a
  Quick Settings tile.
- **Feel your agents work:** a haptic language built on Android 16 envelope effects and Android 17 QPR2
  vibration timelines, with a Haptics Lab where you can design your own vibrations.
- **Private by design:** the phone talks directly to each computer over your Wi-Fi or Tailscale. There is no
  cloud service, and the connection is TLS pinned to each computer's own certificate.

## How it works

```
Pixel (Baton app)  ⇄  pinned-TLS WebSocket  ⇄  bridge on each computer  ⇄  Claude Code (Agent SDK, hooks, transcripts)
                                                                         ⇄  Codex (app-server)
```

Each computer runs a small background program, the **bridge** (`baton`). It discovers sessions, streams them to
paired phones and relays approvals.

## Set up a computer (macOS or Linux)

Requirements: Node 22 or newer, and Claude Code and/or Codex installed and signed in.

```bash
git clone https://github.com/homycdev/baton.git
cd baton/bridge
npm install && npm run build && npm install -g .
baton start
```

`baton start` shows a pairing QR code. In the app, open **Computers → Pair a computer → Scan QR code**. When it
works, stop it with Ctrl+C and let it start at every login:

```bash
baton service install
```

To update later: `git pull`, then `npm install && npm run build` in `bridge/`, then `baton service install`.

Outside your home network (mobile data), install Tailscale on the computer and the phone and sign both in to the
same account; the bridge advertises its Tailscale address automatically, also to phones paired before Tailscale was
on. More in [bridge/README.md](bridge/README.md#remote-access-with-tailscale).

### Optional, per computer

- **Approve terminal prompts from your phone (Claude Code):** in the app, open the computer's card and turn on
  "Approve terminal prompts from phone" (or run `baton hooks install`). Baton backs up `~/.claude/settings.json`,
  adds only its own hook entries, and removes exactly those again when you turn it off.
- **Codex terminal control:** the computer's card has a switch that lets new `codex` terminal sessions attach to
  the bridge so the phone can steer and approve them.

## Install the app

Android 8 or newer; best on a Pixel with Android 16 or 17. You need JDK 17, the Android SDK (platform 37.2; set
`ANDROID_HOME` or put `sdk.dir=...` in `android/local.properties`) and the phone connected over adb (USB or
wireless debugging):

```bash
cd android
./gradlew :app:installDebug
```

Try it without a computer first: on the welcome screen, tap **Explore the demo**.

## Repository

| Folder | What |
|---|---|
| `android/` | the app: Kotlin, Jetpack Compose, Material 3 Expressive |
| `bridge/` | the computer-side daemon and `baton` CLI: Node, TypeScript |
| `docs/` | [DESIGN.md](docs/DESIGN.md), [PROTOCOL.md](docs/PROTOCOL.md), [ARCHITECTURE.md](docs/ARCHITECTURE.md) and research notes |

## Development

```bash
cd bridge && npm test
cd android && ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

## Security notes

- Pairing uses one-time codes that expire after 10 minutes. The phone pins the computer's self-signed
  certificate by its SHA-256 fingerprint, and never replaces the certificate of a computer it already pairs with:
  after reinstalling or resetting a bridge, forget the computer in the app, then pair again.
- The computer stores only hashes of device tokens; the phone keeps its tokens encrypted with an Android Keystore
  key. Unpair a phone with `baton devices revoke <id>`; a phone connected at that moment also deletes the chats,
  notices and history it kept from that computer.
- The bridge never changes your Claude Code or Codex configuration unless you turn on terminal approvals.

Baton is an independent project. It is not affiliated with Anthropic or OpenAI.
