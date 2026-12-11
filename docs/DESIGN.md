# Baton — design

**Concept: a concert hall at night.** A calm, near-black stage; every agent is a player with its own
shape and colour; you are the conductor. Information is dense but quiet until something needs you —
then it gets loud in colour, motion *and* touch. With several agents on one task (a fan-out) or one
agent leading many (Ultracode), Baton shows the ensemble at a glance and lets you pick the best take.

## 1. Principles

1. **Triage first.** Home answers "does anything need me?" in under a second. Requests float to
   the top; everything else is grouped by computer, then by project.
2. **One-thumb control.** Primary actions live in the bottom 40 % of the screen. Approve/deny
   can be done with a swipe, without reading glasses, without looking (haptics confirm).
3. **Feel the work.** Haptics are a language, not decoration: a knock means "needs you", a chime
   means "done", a rumble means "failed". Each is distinct and never buzzy.
4. **Honest control.** Always show what Baton can and can't do with a session (managed /
   observed / history) and offer the next possible step ("Take over", "Resume"). Say who is at
   fault: "This phone is offline" is not "Studio is offline".
5. **Expressive, not noisy.** Material 3 Expressive shapes and springs, used for state changes
   only. Static screens are calm.
6. **Every place, every row: where it runs.** Anything about a session names "Computer › project"
   (the computer quiet, the project prominent), so nothing is ambiguous across computers.

## 2. Colour

Dark theme is the default and the hero. Light theme mirrors it. With "Wallpaper colours" on,
Material You dynamic colour replaces the neutral + primary roles; agent and status colours stay.

### 2.1 Baton dark (default)

| role | hex | | role | hex |
|---|---|---|---|---|
| background / surface | `#0B0B10` | | onSurface | `#ECEAF4` |
| surfaceContainerLowest | `#07070A` | | onSurfaceVariant | `#A6A3B5` |
| surfaceContainerLow | `#111118` | | outline | `#45424F` |
| surfaceContainer | `#16161F` | | outlineVariant | `#2A2833` |
| surfaceContainerHigh | `#1C1C27` | | inverseSurface | `#ECEAF4` |
| surfaceContainerHighest | `#24242F` | | inverseOnSurface | `#16161F` |
| surfaceBright | `#2A2A36` | | scrim | `#000000` |
| primary (Iris) | `#B4A8FF` | | onPrimary | `#22146B` |
| primaryContainer | `#3B2F8F` | | onPrimaryContainer | `#E5E0FF` |
| secondary | `#C9C4DD` | | onSecondary | `#312E42` |
| secondaryContainer | `#2E2B3D` | | onSecondaryContainer | `#E5E0F9` |
| tertiary (Amber) | `#FFC46B` | | onTertiary | `#442B00` |
| tertiaryContainer | `#5C3D00` | | onTertiaryContainer | `#FFDDB0` |
| error | `#FF8A80` | | onError | `#5F0E0B` |
| errorContainer | `#7A1B16` | | onErrorContainer | `#FFDAD5` |

AMOLED option: background/surface `#000000`, containers shifted 1 step darker.

### 2.2 Baton light

background/surface `#FBF9FF`, surfaceContainerLowest `#FFFFFF`, Low `#F5F2FC`, Container `#EFECF7`,
High `#E9E6F2`, Highest `#E3E0EC`; onSurface `#1B1A22`, onSurfaceVariant `#5D5A6B`, outline `#8B8899`,
outlineVariant `#CBC7D6`; primary `#5847D8`, onPrimary `#FFFFFF`, primaryContainer `#E5E0FF`,
onPrimaryContainer `#1B0E66`; secondary `#5E5A72`, secondaryContainer `#E3DEF7`; tertiary `#8A5A00`,
tertiaryContainer `#FFDDB0`; error `#BA1A1A`, errorContainer `#FFDAD6`.

### 2.3 Semantic colours (both themes; dark / light)

| token | dark | light | use |
|---|---|---|---|
| claude | `#F0936B` | `#B8532C` | Claude avatar, chips |
| claudeContainer | `#3D2016` | `#FFE2D6` | |
| codex | `#7AD7FF` | `#0A6F9E` | Codex avatar, chips |
| codexContainer | `#0F2B3A` | `#D6F1FF` | |
| running | = primary | = primary | working |
| waiting | `#FFC46B` | `#8A5A00` | needs you (approval/question) |
| idle | `#7FE0A9` | `#1F7A4B` | ready for input |
| error | `#FF8A80` | `#BA1A1A` | failed turn |
| ended | onSurfaceVariant | onSurfaceVariant | history |
| riskLow / Medium / High | `#7FE0A9` / `#FFC46B` / `#FF8A80` | `#1F7A4B` / `#8A5A00` / `#BA1A1A` | approval risk badge |
| diffAdd bg/fg | `#12301F` / `#9BEBB9` | `#DDF6E6` / `#14532D` | diff lines |
| diffDel bg/fg | `#3A1515` / `#FFB3AB` | `#FDE2E0` / `#7F1D1D` | |
| diffHunk | `#B4A8FF` @ 70 % | primary | `@@` lines |

## 3. Typography

* UI font: **Google Sans Flex** via downloadable Google Fonts when available, else the system
  font (`FontFamily.Default`). Display/headline use weight 600 and letter-spacing −0.5 %…−1.5 %.
* Code font: **JetBrains Mono** (downloadable), fallback `FontFamily.Monospace`; 13 sp / 19 sp
  line height in transcripts, 12 sp in compact cards.
* Scale: M3 defaults, with `headlineLarge` 34/40 w600 for the Home title, `titleLarge` 22/28 w600
  for screen titles, `labelLarge` 14/20 w600 for buttons, `bodyLarge` 16/24 for assistant text.

## 4. Shape

* Corner tokens: extraSmall 6, small 10, medium 16, large 24, extraLarge 32 (dp).
* Cards 24, sheets 32 top, chips 10 (selected: full pill), text field 28 (pill composer).
* Grouped lists: segmented style — first item top corners 24, last item bottom corners 24, inner
  corners 6, 2 dp gaps (M3 Expressive list grouping).
* **Agent avatars use MaterialShapes**: Claude = `MaterialShapes.Sunny`, Codex =
  `MaterialShapes.Cookie6Sided`. 40 dp in lists, 28 dp in chips, 56 dp in headers. Fill =
  agent container colour, glyph/initial or small icon in agent colour.
* Running sessions: the avatar slowly rotates (8 s/turn) and morphs toward `MaterialShapes.Circle`
  and back (spring), i.e. the agent "breathes". Waiting: a 2 dp amber ring pulses (1.2 s).

## 5. Motion

* `MaterialExpressiveTheme(motionScheme = MotionScheme.expressive())`.
* List changes: `Modifier.animateItem()` everywhere, with the scheme's specs; status colour changes
  `animateColorAsState` with the scheme's effects spec.
* Send ↔ Stop button: shape morph (Circle ↔ Square-ish `MaterialShapes.Square`) + icon crossfade.
* Approval card swipe: follows finger with 1:1 until 35 % width (Detent haptic), resistance after;
  past 55 % it is *armed* (Armed haptic, icon scales to 1.2, background saturates). Release armed →
  fly out with spring + Approve/Deny haptic; release unarmed → spring back.
* Screen transitions: shared-axis X on the scheme's springs (forward slides in from the end, back
  slides away and shrinks a little); tabs cross-fade. A predictive back gesture scrubs the same
  transition so the screen below shows while the finger moves.
* Loading: `LoadingIndicator` (morphing shapes) — never a plain circular spinner. Plan progress and
  orchestration phases use wavy progress.
* **"Remove animations"** (animator duration scale 0): screens only cross-fade, infinite loops
  (morphing heroes, breathing avatars, pulses, the orchestration badge) stand still, banners and
  cards appear without animating. Every loop checks `rememberReducedMotion()`.

## 6. Haptic language

| moment | signature |
|---|---|
| chip/tab/toggle/segmented change | Tick |
| button press (primary actions) | Press |
| swipe crosses notch | Detent |
| swipe armed | Armed |
| approval sent: allow / allow always | Approve |
| approval sent: deny | Deny |
| approval requested (app foreground) | Knock |
| turn complete notice (foreground) | Chime |
| error notice / turn failed | Alarm |
| session started from the phone | Spark |
| assistant streaming into the open session (≤ 1 / 90 ms, setting) | Texture |
| machine went offline / back online | Disconnect / Reconnect |

In the background, notification channels carry their own vibration (Knock for approvals, Chime
for completions, Alarm for errors), using Android 16 rich channel effects where available.

## 7. Components

* **AgentAvatar(agent, status, size)** — shape + colour + motion above.
* **StatusPill(status, since)** — dot/indicator + label: "Working 2m", "Needs you", "Ready",
  "Failed", "Ended". Running uses a tiny `LoadingIndicator`.
* **whereText(computer, project)** — "Studio › storefront": computer in onSurfaceVariant, chevron in
  outline, project in primary SemiBold. The project of a fan-out run in a worktree is the repository's
  name; the home folder reads "Home".
* **SessionCard / ChatRow** — a session as a card (Needs you, New results) or a dense row (computer screens and
  dropdowns): avatar, title, `project · model`, status pill, last activity (monospace for a command),
  control badge ("Terminal", "Desktop app", "Baton") and age. Long-press: quick actions (Interrupt,
  Take over, Copy resume command, Rename), also as TalkBack actions.
* **ApprovalCard(entry)** — tonal container tinted by risk; header: avatar + title + Computer ›
  project; body: command in a monospace block or path + `+12 −3` and its diff; reason in italics;
  risk badge (shape + word, never colour alone); actions as a `ButtonGroup`: Deny · Always (only when
  offered) · Allow. High risk: "Hold to allow" plus the device credential. Swipeable on Home. Questions
  render options as selectable rows and a "Send answer" button; plans show a preview with "Approve" /
  "Approve + auto-edit" / "Keep planning".
* **ComputerCard** — Home's card per computer: its own MaterialShape avatar (online / offline /
  problem), name, link line ("Online · 12 ms · LAN", "Offline since 14:02"), live counts as chips
  ("1 working", "2 need you", "3 new"), and a **Recent chats** dropdown (spring-expanded) with the newest chats
  and "Open <computer>". While the dropdown is open its rows keep their places (a chat that starts or finishes
  work doesn't move under a finger); the live order comes back when it opens again or on pull to refresh.
* **FanOutCard** — one fan-out on Home: its task, a dot per run (state glyph in a tinted circle,
  read as one sentence by TalkBack) and the counts ("2 working · 1 done").
* **ToolCard(tool)** — one compact row: kind icon · title (monospace for shell) · status
  (spinner/✓/✗, "Waiting for you" while pending, never a timer then) · duration (hidden under 1 s);
  tap to expand output (monospace, "Show all") or diff. Todo tool renders a checklist. Expanding a
  row keeps its header in place.
* **OrchestrationCard** — a multi-agent run in the transcript (tool kind `workflow`, or a `task`
  with `orchestration`): a soft-burst badge that turns while agents work and settles into ✓ / ✗ /
  stop; one bar per phase (done full, running wavy, pending empty); every agent as a glyph in a grid
  (filled dot = done, four-point star = working, ring = queued, cross = failed, dash = skipped); the
  busiest agents with what they do now. Tap opens a sheet with every agent grouped by phase (status,
  time, tokens, activity). Live: it follows the transcript.
* **DiffView(diff)** — unified diff, line numbers, wrap toggle, colours above.
* **Markdown(text)** — headings, paragraphs, bold/italic, inline code, fenced code blocks (with
  copy), bullet/numbered lists, block quotes, links; selectable.
* **Composer** — pill text field on a floating toolbar: the field with mic and Send/Stop on its line, and
  under it the settings on a line of their own (permission mode, **effort** as rising bars, **Ultracode** as a
  toggle chip, model), every chip whole: they wrap onto a second line rather than hide behind Send. Stop stays reachable
  while you type during a turn. What you send shows at once as your bubble ("Sending…") until the
  transcript has it. In an observed session that accepts notes it becomes **Nudge** ("Nudge Claude…",
  "Send nudge") under a banner that says where the session runs, with Take over.
* **Message bubbles** — your messages on the right in primaryContainer; a note sent as a nudge in
  secondaryContainer labelled "Note via Baton"; a message queued while the agent worked labelled
  "Queued while busy".
* **PhoneOfflineBanner** — app-wide strip under the status bar (secondaryContainer, so status-bar
  icons stay legible): "This phone is offline · Baton reconnects when it's back", then "Back online"
  for a moment. Polite live region.
* **Segmented lists** — Settings, Computer settings and the Inbox group rows with 24 dp outer and 6 dp
  inner corners and 2 dp gaps. A row with a switch is one toggleable node; a switch Android blocks
  shows off and disabled, and its row opens the fix.

## 8. Screens

Three tabs (`ShortNavigationBar`): **Sessions** (Home), **Inbox**, **Computers**. Settings is a
top-bar action. Badges: Sessions = what needs you (below), Inbox = unread notices.

**"Need you" means one thing everywhere** (Home, the Sessions badge, computer cards, project sections, the
shade and the Quick Settings tile): an agent can't go on without you — a pending request, or a session waiting
for an answer the phone can't give ("Waiting in Terminal"). A turn that finished or failed while you weren't
looking, or a fan-out to keep a run of, is **new** ("3 new"): something to read, nothing to answer.

### Home ("Sessions" tab)
Large title "Baton"; subtitle with live counts ("1 working · 3 need you · 2 new · 1 offline"), or "All
quiet". Then:
1. **Needs you** — the most urgent requests as swipeable ApprovalCards (two at most), further requests as
   compact rows that open their session, then sessions waiting without a phone-answerable request
   ("Waiting in Terminal"). Three items, then "Show all · N more", so the computers stay within reach.
2. **New results** — fan-outs whose runs all finished and wait for you to keep one, and unread failed and
   finished turns (failed first); three, then "Show all · N more". Each names "Computer › project".
3. **Fan-outs** — a compact FanOutCard per running fan-out; tap opens the fan-out.
4. **Computers** — a ComputerCard per computer (online first) with its **Recent chats** dropdown;
   the card opens the computer's screen. Long-press a chat for quick actions.
Extended FAB "New session" (collapses on scroll). Pull to refresh = reconnect all. No computers: the
shape cluster, "Pair your first computer" and the setup steps.

### Computer (one computer's screen)
Top bar: back, the computer's name and link line; actions: Rename, Computer settings.
Its chats grouped by **project** (the folder; fan-out worktrees join their repository), each project
a section with counts and its chats newest first, older history behind "Show older". With six or more
chats: search (title, project, last activity) and filter chips (All · Needs you · Working · Claude ·
Codex). "+" on a project starts a new session there. Offline: a banner with "Offline since …" and
the last known chats.

### Computer settings
Rename (1–64 characters; "Use <hostname>'s own name"; saved on the phone and sent when the computer
is back), away mode (Auto / Away / Here, with what each does), "Approve terminal prompts from phone"
(Claude Code hooks, explained before installing), Codex terminal control (with its trade-offs),
versions, and Forget (confirmed; every screen of that computer leaves the back stack).

### Computers tab
A list of computer cards: avatar, name, link, OS · arch · bridge version, agents with versions,
"2 working · 1 needs you · 6 chats" and "Open". Overflow: Rename, Computer settings, Reconnect, Pair
again (when the computer removed this phone; the card says so in errorContainer). When its identity changed
(another certificate) the card says so and leads to Computer settings: Baton never pairs over a paired
computer's certificate, so after a reinstall or reset of the bridge you forget the computer, then pair again. Subtitle "2 online · 1 offline", or "This phone is offline". "Pair another computer"
at the end; pull to reconnect.

### Session
Top bar: back, avatar, title, `Computer › project · model`, **Changes** (with how many files),
overflow (rename, copy resume command, stop session, details). Status strip ("Working · 2m 14s · 18
tools", "Needs you · Approval waiting below", "Question waiting below", "Plan waiting below"). Transcript: your messages right-aligned, assistant
text as markdown, tool cards, orchestration cards, reasoning as "Thought for 12 s", errors in
errorContainer, and after a turn that changed files "Done in 4m 12s · 3 files changed · +40 −12 ·
View changes". Auto-scroll at the bottom; "↓ New activity" otherwise. A pending request docks above
the composer (one at a time, with previous / next when several). The **Changes** sheet groups every
edit by file. Observed sessions: Nudge (above) or view only, with Take over; history sessions:
Resume.

### New session (bottom sheet)
Computer chips (online) → Agent (Claude / Codex) → project (recent, search, "Browse folders…";
untrusted Claude folders say so, with the command that trusts them) → run settings as chips: model,
**effort**, permissions, and the **Ultracode** switch (Claude, where supported) with its one-line
cost note → prompt (multi-line, mic) → "Start" (Spark haptic) → the new session. Choices are
remembered per computer and project (never a "Full auto" mode). **Fan-out** turns the sheet into one
task on several runs (§10).

### Fan-out
One fan-out's runs on every computer, as cards with the same facts in the same places (time, tokens,
cost, steps, branch, latest activity) and a run number that is the same in every view; or "Compare
answers": each run's newest answer in its own column (swiped on a phone, two side by side on wide
screens). Each run can be opened, stopped, have its worktree discarded, or be kept. Runs that didn't
start say why and can be tried again.

### Inbox
What happened, and what waits, in one calm list:
1. **Waiting for you** — one dense row per pending request (avatar, "Claude wants to run a command",
   Computer › project, risk tag, the command in monospace), at most three, then "Review all on Home ·
   N more". A row opens its session, where the request is docked. The full cards live on Home only.
2. **History by day** ("Today", "Yesterday", "Monday", "Fri, Nov 20"): finished and failed turns and
   other notices (the title without the project, which has its own "Computer › project" line), and
   every request answered while Baton runs — "You allowed a command · devbox › infra · From a
   notification", "You allowed an edit to auth.ts for this session" (a rule that ends with the session, in the
   bridge's words), "Denied on Studio", "No answer in time", "Claude withdrew an edit", and "A command was
   settled without Baton · Answered elsewhere, expired or withdrawn" when the phone wasn't connected to see how it
   ended. Today's rows show
   how long ago; earlier days the time of day. A row opens the session, or the computer for notices
   about the computer itself.
Notices are marked read once each unread one has rested on screen (one far down stays new until you
scroll to it); the ones that were new keep their emphasis for the visit. The answered requests come
from `system/DecisionLog` (in memory for now; a persisted log in the repository plugs in as more rows
of the same kind).

### Pair a computer
Intro (scan the QR code; setup steps), Enter code (address, port, `XXXX-XXXX` code, then the
fingerprint dialog), progress, success, failure (what happened, what to do, "Things to check", the
command). A `baton://pair` link from another app, a web page, the system camera or the clipboard
first shows **what it would pair with** — computer, every address with its route (LAN / Tailscale),
port and the fingerprint in two halves of 4-hex blocks, to compare with the terminal — and pairs only
after "Pair with Studio". Only Baton's own scanner pairs at once. The link's name is shown cleaned (no control or
bidirectional characters, 64 at most). When the link names a computer this phone already pairs with, the review
says so: with the same certificate "Pair Studio again" updates it in place (addresses, sign-in; name and history
stay); with another certificate Baton refuses before sending the code, scanned or not, and says to forget the
computer first. The computer that answers must be the one the link names. Demo mode turns off when a pairing
succeeds, never before. Success: "Start a session on <computer>", "Pair another", "Done" (no
auto-close).

### Settings
Appearance (theme, wallpaper colours, pure black), Haptics (on/off, strength, streaming texture,
**Haptics Lab**), Notifications (approval requests, finished turns, errors, Live Updates — each shows
"Blocked in Android settings. Tap to allow." with a disabled switch when Android blocks it; stay
connected in the background and what Pause alerts does; **Quick Settings tile** with "Add" on Android
13+ or a check when it is there; Android notification settings), Security (confirm risky approvals),
Demo, About (version, **Set up a computer** with the README's commands, open-source licences in a
sheet).

### Haptics Lab
Capability card (tier in use, envelope support, resonant frequency, frequency range, primitive
chips). Each signature as a card with a live-drawn intensity curve and a play button; "Render with"
chips preview other tiers. Envelope playground, Android's own haptics next to Baton's, a streaming
texture simulator and adb commands. Section headers scroll away; the collapsed top bar names the
section in view.

### Onboarding
Four pages — one inbox for every agent, approve from anywhere (asks for notifications), feel your
agents work (tap the chips to feel them), check in from Quick Settings ("Add to Quick Settings") —
then "Pair a computer" or "Explore the demo". Heroes shrink to leave room for large text; the
decorative ones keep their designed text size.

### Setup commands (one source of truth)
`ui/screens/machines/MachineText.kt` `BridgeSetup` mirrors README "Set up a computer": Node.js 22,
`git clone https://github.com/homycdev/baton.git`, `cd baton/bridge`,
`npm install && npm run build && npm install -g .`, `baton start` (shows the QR code),
`baton service install`, `baton pair` (a new code), `baton status`. Never `npx baton` (an unrelated
npm package).

## 9. Notifications

* Channels: `approvals` (high, Knock vibration), `completions` (default, Chime), `errors`
  (default, Alarm), `status` (low, silent; the foreground-service / Live Update notification and the
  "Alerts are paused" notice).
* **Requests**: title "Claude wants to run a command", text = summary, BigText with reason, risk
  and folder; subtext "Computer · project"; lock screen shows only "Claude needs your approval".
  Actions **Deny** (no unlock) and **Allow** / **Approve**, which always ask for the phone to be
  unlocked first (`setAuthenticationRequired(true)`; at once when it already is), whatever the
  risk. Single questions with up to three options answer from the notification (unlock too). Before
  Android 12 an action can't require that, so Allow becomes "Review" and opens the session. "Always
  allow" is never offered outside the app. Answered anywhere → cancelled; one re-alert after 10 min;
  silent while the app is in front; never for the session on screen.
* **One count in the shade.** The approvals group summary, the status notification and the Quick
  Settings tile use the same number and words: every pending request plus every session waiting for
  something the phone can't answer — "Claude needs you", "3 requests need you" (tile "3 need you").
* **Live Update** (API 36+, promoted ongoing) **only for running work**: "Claude · baton" with
  "Step 4 of 7 · Wire channels" (segmented ProgressStyle), "Claude is working" with a timer, or "2
  agents working"; chip `3/7`, `40%`, `2 busy` or the timer. Requests are never promoted: with
  nothing running the status notification is a quiet "3 requests need you". **Unpin** demotes the
  Live Update until another session starts working; the Live Updates switch in Settings turns them
  off entirely. Falls back to a normal ongoing notification on older Android.
* **Pause alerts** (status notification): no background connection until Baton is opened again; a
  quiet "Alerts are paused · Until you open Baton" notice says so, with **Resume**.
* **Finished / failed turns**: Reply (inline, unlock required) with quick replies; silent while you
  are at that computer.
* **Computer-level notices** ("Studio went offline" with sessions in progress, "Studio no longer
  accepts this phone", notices without a session) open that computer's screen.
* **Quick Settings tile**: "Baton · 1 needs you / 2 working / All quiet", active while something
  needs you; a tap opens the one waiting session, else the Inbox (Computers when nothing is paired).
  Offered with Android's "Add tile" dialog from Settings and the last onboarding page (Android 13+).

## 10. Many agents: effort, Ultracode, fan-out, orchestration, nudges

* **Effort** — how hard the agent thinks (`AgentInfo.efforts`, default marked). In the new-session
  sheet (also per run in a fan-out) and in the session's settings row: the same chip with rising bars (more bars =
  more effort) that
  opens "How hard should Claude think?", one row per level with what it trades. Applies from the next
  turn (`session.setEffort`).
* **Ultracode** — Claude orchestrates a team of sub-agents for the session's next turns
  (`session.setUltracode`, `AgentInfo.ultracode`). A switch with its cost note in the sheet; a toggle
  chip in the composer that wears the iris-to-amber gradient while on (the composer border carries
  it too). Its runs appear as orchestration cards.
* **Fan-out** — one task on several runs at once (computer × agent × folder), to compare and keep the
  best. In the new-session sheet: a card per computer with how many runs of each agent and its
  folder; run settings shared per agent or set per run; "Separate worktrees" (default when runs share
  a repository) gives each run its own git checkout. Started runs are ordinary sessions grouped by
  `group.id` (PROTOCOL §6). Home shows the fan-out while it runs and moves it to New results when every
  run finished. "Keep this one" names the run, stops the others, can ask the kept run to merge its
  branch (an editable message) and can discard the other worktrees (off by default, confirmed). The
  kept run gets a trophy; the others fade back.
* **Orchestration card** — see §7; the sheet lists every agent by phase, live.
* **Nudges and queued messages** — an observed session that accepts notes (`capabilities.nudge`)
  gets "Nudge Claude…" instead of a message field; the note lands in the transcript as "Note via
  Baton". A message sent while the agent works is labelled "Queued while busy". Everything you send
  shows at once as your bubble, so you always see what you sent from Baton.

## 11. Offline and honesty

* **This phone offline** (no network at all; a Wi-Fi without internet still counts as online, since
  it can reach a computer at home): the app-wide banner (§7) after a 1.5 s grace, the Computers tab
  says "This phone is offline", pairing failures say "This phone is offline" instead of network tips.
  Wrap the app root once in `PhoneOfflineHost { … }` (`ui/screens/offline`).
* **A computer offline**: its avatar turns to a pixel circle, "Offline since 14:02", last known chats
  stay readable; a notification only when sessions were in progress there and the phone itself is
  online.
* **A computer that revoked this phone** (`baton devices revoke`, the link closes with 4001): Baton deletes what
  it kept from it — saved transcripts and chats, its Inbox notices and answered requests — and says so. The pairing
  stays, to pair again or forget. A refusal that could be a reset bridge (401) keeps the history.
* **Answers and decisions** are never silent: the Inbox keeps "You allowed … · From a notification"
  for every answered request while Baton runs, and says "settled without Baton" (never "withdrew") for a request
  that ended while the phone wasn't there to see how.
