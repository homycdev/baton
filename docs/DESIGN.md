# Baton — design

**Concept: a concert hall at night.** A calm, near-black stage; every agent is a player with its own
shape and colour; you are the conductor. Information is dense but quiet until something needs you —
then it gets loud in colour, motion *and* touch.

## 1. Principles

1. **Triage first.** Home answers "does anything need me?" in under a second. Approvals float to
   the top; everything else is grouped by computer.
2. **One-thumb control.** Primary actions live in the bottom 40 % of the screen. Approve/deny
   can be done with a swipe, without reading glasses, without looking (haptics confirm).
3. **Feel the work.** Haptics are a language, not decoration: a knock means "needs you", a chime
   means "done", a rumble means "failed". Each is distinct and never buzzy.
4. **Honest control.** Always show what Baton can and can't do with a session (managed /
   observed / history) and offer the next possible step ("Take over", "Resume").
5. **Expressive, not noisy.** Material 3 Expressive shapes and springs, used for state changes
   only. Static screens are calm.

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
* List changes: `Modifier.animateItem()` everywhere; status colour changes `animateColorAsState`
  with the scheme's fast spatial spec.
* Send ↔ Stop button: shape morph (Circle ↔ Square-ish `MaterialShapes.Square`) + icon crossfade.
* Approval card swipe: follows finger with 1:1 until 35 % width (Detent haptic), resistance after;
  past 55 % it is *armed* (Armed haptic, icon scales to 1.2, background saturates). Release armed →
  fly out with spring + Approve/Deny haptic; release unarmed → spring back.
* Screen transitions: shared-axis X (forward/back) with predictive back support.
* Loading: `LoadingIndicator` (morphing shapes) — never a plain circular spinner.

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
* **SessionCard(entry)** — avatar · title (1 line) · `project · model` (1 line, variant colour) ·
  status pill top-right · last activity (2 lines, monospace if it is a command) · footer:
  control badge ("Terminal", "Desktop app", "Baton") + relative time. Long-press: quick actions
  (Interrupt, Take over, Copy resume command).
* **ApprovalCard(entry)** — tonal container tinted by risk; header: avatar + title + machine ›
  project; body: summary in a monospace block (commands) or path + `+12 −3` (edits); reason in
  italics; risk badge; actions as a `ButtonGroup`: Deny (outlined) · Always (tonal, only when
  offered) · Allow (filled). Swipeable on Home. Questions render options as selectable chips and a
  "Send answer" button.
* **ToolCard(tool)** — one compact row: kind icon · title (monospace for shell) · status
  (spinner/✓/✗) · duration; tap to expand output (monospace, max 12 lines + "Show all") or
  diff. Todo tool renders a checklist.
* **DiffView(diff)** — unified diff, line numbers optional, horizontal scroll, colours above.
* **Markdown(text)** — headings, paragraphs, bold/italic, inline code, fenced code blocks (with
  copy), bullet/numbered lists, block quotes, links; selectable.
* **Composer** — pill text field on a floating toolbar: mode chip (left), field, mic, Send/Stop.
  Quick-reply chips above when idle ("Continue", "Run the tests", "Commit this", "Explain").
* **MachineHeader** — computer name, OS glyph, link dot (online/connecting/offline), session
  counts, overflow menu.

## 8. Screens

### Home ("Sessions" tab)
Large title "Baton"; subtitle with live counts ("2 working · 1 needs you"), or "All quiet" when
idle. Filter chips: All · Needs you · Working · Claude · Codex. Then:
1. **Needs you** — swipeable ApprovalCards (newest last), plus sessions in `waiting` without a
   phone-answerable approval ("Waiting in Terminal").
2. One section per computer (online first): MachineHeader + grouped SessionCards (running, then
   waiting/idle, then recent history ≤ 24 h, "Show older" expander).
Extended FAB "New session" (collapses to icon on scroll). Pull to refresh = reconnect all.
Empty state (no machines): illustration of a baton + "Pair your first computer" → Pair flow.

### Session
Top bar: back, title, subtitle `MacBook Pro › baton · opus-5.5`, overflow (rename, stop, copy
resume command, open on computer). Status strip under the bar ("Working · 2m 14s · 18 tools").
Transcript: user messages right-aligned in primaryContainer bubbles; assistant text full-width
markdown; tool cards; reasoning as a collapsed "Thought for 12 s" row; errors in errorContainer.
Auto-scroll when at bottom; "↓ New activity" pill otherwise. Pending approval docks above the
composer. Observed sessions replace the composer with an info bar ("Running in Terminal on
MacBook Pro" + Take over). History sessions show "Resume" instead.

### New session (bottom sheet)
Computer chips (online) → Agent `ButtonGroup` (Claude / Codex, with avatars) → Project list
(recent, with search + "Browse folders…" that opens a folder picker using `fs.list`) → Model and
Mode menus (defaults preselected) → prompt field (multi-line, mic) → "Start" (Spark haptic) then
navigate into the new session.

### Inbox
Notices + resolved approvals, grouped Today / Earlier; tap → session. Unread badge on the tab.

### Machines
Card per computer: name, OS, link + latency, agents available with versions, Away mode
segmented control (Auto / Away / Here) with explanation, terminal-approvals hook status, rename,
forget. "Pair a computer" → explains `npx baton pair` / `baton pair`, then *Scan QR* (Google code
scanner, no camera permission) or *Enter code* (host, port, code, fingerprint confirmation).

### Settings
Appearance (theme, wallpaper colours, AMOLED), Haptics (on/off, intensity, streaming texture,
**Haptics Lab**), Notifications (approvals, completions, errors, Live Updates, background
connection), Security (confirm high-risk approvals with device credential), About.

### Haptics Lab
Capability card (tier in use, envelope support, resonant frequency, frequency range, primitive
chips). Each signature as a row with a live-drawn intensity curve (Canvas) and a play button; the
curve animates a playhead while it plays.

## 9. Notifications

* Channels: `approvals` (high, Knock vibration), `completions` (default, Chime), `errors`
  (default, Alarm), `status` (low, silent; the foreground-service / Live Update notification).
* Approval notification: title "Claude wants to run a command", text = summary, BigText with
  reason; actions **Allow** / **Deny** (and **Always** when offered). High-risk Allow requires
  device unlock (`setAuthenticationRequired(true)`, API 31+). Tap opens the session.
* Live Update (API 36+, promoted ongoing): "2 agents working" with the most recent activity;
  short critical text for the status-bar chip: "2 working" or "1 needs you". Falls back to a
  normal ongoing notification on older Android.
