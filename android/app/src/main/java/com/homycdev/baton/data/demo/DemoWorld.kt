package com.homycdev.baton.data.demo

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.AgentInfo
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.ApprovalQuestion
import com.homycdev.baton.data.protocol.AwayMode
import com.homycdev.baton.data.protocol.BridgeSettings
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.FsEntry
import com.homycdev.baton.data.protocol.ItemKind
import com.homycdev.baton.data.protocol.MachineAgents
import com.homycdev.baton.data.protocol.MachineInfo
import com.homycdev.baton.data.protocol.MessageVia
import com.homycdev.baton.data.protocol.ModeOption
import com.homycdev.baton.data.protocol.ModelOption
import com.homycdev.baton.data.protocol.Notice
import com.homycdev.baton.data.protocol.NoticeKind
import com.homycdev.baton.data.protocol.NoticeLevel
import com.homycdev.baton.data.protocol.Orchestration
import com.homycdev.baton.data.protocol.Origin
import com.homycdev.baton.data.protocol.OsKind
import com.homycdev.baton.data.protocol.QuestionOption
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionCapabilities
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionProgress
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.protocol.ToolCall
import com.homycdev.baton.data.protocol.ToolStatus
import com.homycdev.baton.data.protocol.TranscriptItem
import com.homycdev.baton.data.protocol.Usage
import com.homycdev.baton.data.protocol.Worktree
import com.homycdev.baton.data.repo.DiffStats
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.PairedMachine
import kotlin.random.Random

/*
 * The demo's starting world: three computers, sessions in every state with transcripts that exercise
 * every item and tool kind (an Ultracode workflow mid-run, a nudge and a queued message, a finished
 * fan-out group of three runs), three pending approvals and a few inbox notices.
 * Content is fictional (user "alex"); ids derive from the seed so the world is reproducible.
 */

/** Story slots: which live continuation belongs to which seeded session. */
internal enum class Slot {
    Haptics, Auth, Checkout, Release, Onboarding, Roadmap, Temporal, Staging, Cache, CiCache, WatchFace, Offline,
    Ultracode, SearchDeep, SearchQuick, SearchFailed,
}

internal data class SessionSeed(
    val slot: Slot,
    val machineId: String,
    val session: Session,
    val items: List<TranscriptItem>,
    /** Older items revealed by loadOlder. */
    val older: List<TranscriptItem> = emptyList(),
    val unread: Boolean = false,
    /** A request already waiting when the demo starts; the tool (if any) is the last item. */
    val pending: AskSpec? = null,
    /** The guarded tool with its eventual output (the transcript copy is still pending). */
    val pendingTool: ToolCall? = null,
    val pendingToolItemId: String? = null,
    val pendingCreatedAt: Long = 0,
    /** A workflow the transcript shows mid-run (continued live). */
    val workflow: SeededWorkflow? = null,
)

internal data class InboxSeed(val machineId: String, val notice: Notice, val read: Boolean)

internal object DemoIds {
    const val STUDIO = "m_studio_7f3a"
    const val DEVBOX = "m_devbox_21c9"
    const val AIR = "m_air_0b51"

    const val STUDIO_HOME = "/Users/alex"
    const val DEVBOX_HOME = "/home/alex"
}

internal object DemoAgents {
    val claudeModels = listOf(
        ModelOption("opus-5.5", "Opus 5.5", "Most capable for complex work", isDefault = true),
        ModelOption("sonnet-5.5", "Sonnet 5.5", "Fast and smart for everyday tasks"),
        ModelOption("haiku-5", "Haiku 5", "Quickest for simple tasks"),
    )
    val claudeModes = listOf(
        ModeOption("default", "Ask", "Ask before edits and commands", isDefault = true),
        ModeOption("acceptEdits", "Auto-edit", "Edit files freely, ask before commands"),
        ModeOption("plan", "Plan", "Read and plan only, no changes"),
        ModeOption("bypassPermissions", "Full auto", "Never ask. Use with care"),
    )
    val codexModels = listOf(
        ModelOption("gpt-5.5-codex", "GPT-5.5 Codex", "Tuned for agentic coding", isDefault = true),
        ModelOption("gpt-5.5", "GPT-5.5", "General reasoning"),
        ModelOption("gpt-5.5-mini", "GPT-5.5 mini", "Faster, lighter tasks"),
    )
    val codexModes = listOf(
        ModeOption("untrusted", "Ask", "Ask before anything but safe reads"),
        ModeOption("on-request", "Auto", "Work in the project, ask to go beyond it", isDefault = true),
        ModeOption("never", "Full auto", "Never ask. Full access"),
    )

    val claudeEfforts = listOf("low", "medium", "high", "xhigh", "max")
    val codexEfforts = listOf("low", "medium", "high", "xhigh")

    fun claude(version: String) = AgentInfo(
        available = true,
        version = version,
        models = claudeModels,
        modes = claudeModes,
        efforts = claudeEfforts,
        defaultEffort = "high",
        ultracode = true,
    )

    fun codex(version: String) = AgentInfo(
        available = true,
        version = version,
        models = codexModels,
        modes = codexModes,
        efforts = codexEfforts,
        defaultEffort = "medium",
    )

    fun defaultModel(agent: Agent): String = if (agent == Agent.Claude) "opus-5.5" else "gpt-5.5-codex"
    fun defaultMode(agent: Agent): String = if (agent == Agent.Claude) "default" else "on-request"
    fun defaultEffort(agent: Agent): String = if (agent == Agent.Claude) "high" else "medium"
    fun models(agent: Agent) = if (agent == Agent.Claude) claudeModels else codexModels
    fun modes(agent: Agent) = if (agent == Agent.Claude) claudeModes else codexModes
    fun efforts(agent: Agent) = if (agent == Agent.Claude) claudeEfforts else codexEfforts

    /** "xhigh" → "Extra high". */
    fun effortLabel(effort: String): String = when (effort) {
        "xhigh" -> "Extra high"
        else -> effort.replaceFirstChar { it.uppercase() }
    }
}

private val MANAGED_BASE_CAPS = SessionCapabilities(
    send = true, interrupt = true, setMode = true, setModel = true, takeover = false, rename = true, stop = true, nudge = false,
    setEffort = true,
)

/** Sessions Baton runs: effort for both agents, Ultracode for Claude, discard for fan-out runs with a worktree. */
internal fun managedCaps(agent: Agent, worktree: Boolean = false): SessionCapabilities =
    MANAGED_BASE_CAPS.copy(ultracode = agent == Agent.Claude, discardWorktree = worktree)

internal val OBSERVED_CLI_CAPS = SessionCapabilities(send = true, takeover = true, rename = true, nudge = true)
internal val VIEW_ONLY_CAPS = SessionCapabilities()
internal val HISTORY_CAPS = SessionCapabilities(takeover = true, rename = true)

internal fun historyCaps(worktree: Boolean = false): SessionCapabilities = HISTORY_CAPS.copy(discardWorktree = worktree)

/** A fan-out run whose worktree was discarded: its folder is gone, so it can't be resumed. */
internal val DISCARDED_CAPS = SessionCapabilities(rename = true)

internal fun resumeCommand(agent: Agent, nativeId: String): String =
    if (agent == Agent.Claude) "claude --resume $nativeId" else "codex resume $nativeId"

/** Deterministic UUID-shaped ids. */
internal class IdSource(seed: Long) {
    private val rng = Random(seed)
    private var counter = 0

    fun uuid(): String {
        fun hex(n: Int) = (1..n).joinToString("") { rng.nextInt(16).toString(16) }
        return "${hex(8)}-${hex(4)}-4${hex(3)}-${listOf("8", "9", "a", "b")[rng.nextInt(4)]}${hex(3)}-${hex(12)}"
    }

    /** Codex thread ids are time-ordered UUIDs (v7-like). */
    fun thread(): String {
        fun hex(n: Int) = (1..n).joinToString("") { rng.nextInt(16).toString(16) }
        return "0199${hex(4)}-${hex(4)}-7${hex(3)}-${listOf("8", "9", "a", "b")[rng.nextInt(4)]}${hex(3)}-${hex(12)}"
    }

    fun next(prefix: String): String = "${prefix}_${(++counter).toString(36)}${rng.nextInt(36 * 36).toString(36).padStart(2, '0')}"
}

/** Builds transcript items with steadily advancing timestamps. */
internal class TranscriptBuilder(private val prefix: String, private val agent: Agent, start: Long) {
    private val tools = Tools(agent)
    private var ts = start
    private var n = 0
    private var turn = 0
    val items = mutableListOf<TranscriptItem>()

    private fun id() = "$prefix-${(++n).toString().padStart(3, '0')}"
    private fun add(
        kind: ItemKind,
        text: String? = null,
        tool: ToolCall? = null,
        gapMs: Long,
        via: MessageVia? = null,
        from: String? = null,
    ): TranscriptItem {
        ts += gapMs
        return TranscriptItem(id = id(), kind = kind, ts = ts, text = text, tool = tool, turnId = "$prefix-t$turn", via = via, from = from)
            .also(items::add)
    }

    fun user(text: String, gapMs: Long = 40_000) { turn++; add(ItemKind.User, text = text, gapMs = gapMs) }

    /** A note sent from Baton into a session running elsewhere (a nudge); it starts a turn like a prompt. */
    fun nudge(text: String, from: String = "Baton", gapMs: Long = 30_000) {
        turn++
        add(ItemKind.User, text = text, gapMs = gapMs, via = MessageVia.Nudge, from = from)
    }

    /** A message sent while the agent was busy; it reaches the agent mid-turn. */
    fun queued(text: String, gapMs: Long = 2_000) = add(ItemKind.User, text = text, gapMs = gapMs, via = MessageVia.Queued)
    fun think(text: String) = add(ItemKind.Reasoning, text = text, gapMs = 3_000)
    fun say(text: String) = add(ItemKind.Assistant, text = text.trimIndent(), gapMs = 6_000)
    fun system(text: String) = add(ItemKind.System, text = text, gapMs = 1_000)
    fun error(text: String) = add(ItemKind.Error, text = text, gapMs = 2_000)
    fun tool(call: ToolCall, ms: Long = 1_400) = add(ItemKind.Tool, tool = call.copy(durationMs = call.durationMs ?: ms), gapMs = ms + 1_200)

    fun shell(command: String, output: String, exit: Int = 0, ms: Long = 1_800) = tool(tools.shell(command, output.trimIndent(), exit), ms)
    fun edit(path: String, diff: String) = tool(tools.edit(path, diff.trimIndent()), 600)
    fun write(path: String, content: String) = tool(tools.write(path, content.trimIndent()), 500)
    fun read(path: String, excerpt: String) = tool(tools.read(path, excerpt.trimIndent()), 300)
    fun search(pattern: String, output: String, scope: String = ".") = tool(tools.search(pattern, output.trimIndent(), scope), 400)
    fun web(title: String, input: String, output: String, fetch: Boolean = true) = tool(tools.web(title, input, output.trimIndent(), fetch), 2_600)
    /** A sub-agent that ran for [ms]; [activity] is the last thing it did. */
    fun task(description: String, prompt: String, output: String, activity: String, tokens: Long = 16_000, ms: Long = 24_000): TranscriptItem {
        val end = ts + ms + 1_200
        val run = subAgentRun(description, label = "Explore", activity = activity, tokens = tokens, startedAt = end - ms, endedAt = end)
        return tool(tools.task(description, prompt, output.trimIndent(), run), ms)
    }

    /** A workflow that started at [at] (epoch ms) and is still running, shown as [orchestration]. */
    fun workflow(title: String, orchestration: Orchestration, at: Long): TranscriptItem {
        ts = maxOf(ts, at)
        return TranscriptItem(
            id = id(), kind = ItemKind.Tool, ts = ts,
            tool = tools.workflow(title, orchestration, ToolStatus.Running),
            turnId = "$prefix-t$turn",
        ).also(items::add)
    }
    fun mcp(name: String, title: String, input: String, output: String) = tool(tools.mcp(name, title, input.trimIndent(), output.trimIndent()), 1_900)
    fun plan(title: String, markdown: String) = tool(tools.plan(title, markdown.trimIndent()), 200)
    fun todos(steps: List<String>, done: Int) = tool(tools.todos(checklist(steps, done)), 100)

    /** Time passes without a visible step (the agent thinking, a long build). */
    fun pause(ms: Long) {
        ts += ms
    }

    /** A tool waiting for approval: shown as pending, no output yet. */
    fun pendingTool(call: ToolCall): TranscriptItem = add(
        ItemKind.Tool,
        tool = call.copy(status = ToolStatus.Pending, output = null, exitCode = null, durationMs = null),
        gapMs = 1_500,
    )

    val lastTs: Long get() = ts
}

internal class DemoWorld(private val now: Long, seed: Long) {
    private val ids = IdSource(seed)
    private fun ago(minutes: Double): Long = now - (minutes * 60_000).toLong()

    val machines: List<MachineState> = listOf(
        MachineState(
            machine = PairedMachine(
                id = DemoIds.STUDIO,
                name = "Studio",
                hosts = listOf("192.168.1.20", "alex-studio.tail3c9f.ts.net", "alex-studio.local"),
                port = 22866,
                fingerprint = "9c41d7e2a0b35f86c1e94d2b7a60f3c58e1d29b4f07a6c3e5d81b29f4a6c0e37",
                token = "demo",
                deviceId = "dev_demo01",
                pairedAt = ago(60.0 * 24 * 21),
                lastHost = "192.168.1.20",
                os = OsKind.MacOs,
            ),
            link = LinkState.Online,
            info = MachineInfo(
                id = DemoIds.STUDIO,
                name = "Studio",
                hostname = "alex-studio.local",
                os = OsKind.MacOs,
                arch = "arm64",
                bridgeVersion = "1.0.0",
                agents = MachineAgents(claude = DemoAgents.claude("2.1.345"), codex = DemoAgents.codex("0.146.0")),
                away = true,
                hooksInstalled = true,
            ),
            settings = BridgeSettings(awayMode = AwayMode.Auto, awayIdleSeconds = 120, codexSharedServer = false),
            latencyMs = 7,
            lastSeen = now,
            activeHost = "192.168.1.20",
        ),
        MachineState(
            machine = PairedMachine(
                id = DemoIds.DEVBOX,
                name = "devbox",
                hosts = listOf("devbox.tail3c9f.ts.net", "100.88.14.3"),
                port = 22866,
                fingerprint = "47be02c9d61f3a85e0c7b4d29a16f8e3c5b70d2a9e4f61c83b5d07a2e9f14c6b",
                token = "demo",
                deviceId = "dev_demo02",
                pairedAt = ago(60.0 * 24 * 9),
                lastHost = "devbox.tail3c9f.ts.net",
                os = OsKind.Linux,
            ),
            link = LinkState.Online,
            info = MachineInfo(
                id = DemoIds.DEVBOX,
                name = "devbox",
                hostname = "devbox",
                os = OsKind.Linux,
                arch = "x86_64",
                bridgeVersion = "1.0.0",
                agents = MachineAgents(claude = DemoAgents.claude("2.1.345"), codex = DemoAgents.codex("0.146.0")),
                away = true,
                hooksInstalled = false,
            ),
            settings = BridgeSettings(awayMode = AwayMode.Auto, awayIdleSeconds = 120, codexSharedServer = true),
            latencyMs = 41,
            lastSeen = now,
            activeHost = "devbox.tail3c9f.ts.net",
        ),
        MachineState(
            machine = PairedMachine(
                id = DemoIds.AIR,
                name = "Air",
                hosts = listOf("192.168.1.42", "alex-air.tail3c9f.ts.net", "alex-air.local"),
                port = 22866,
                fingerprint = "e03a5c71b9d24f68a1c0e7b35d92f4a6c8e1b07d3f5a29c6e4b81d0f7a3c5e92",
                token = "demo",
                deviceId = "dev_demo03",
                pairedAt = ago(60.0 * 24 * 30),
                lastHost = "192.168.1.42",
                os = OsKind.MacOs,
            ),
            link = LinkState.Offline,
            info = MachineInfo(
                id = DemoIds.AIR,
                name = "Air",
                hostname = "alex-air.local",
                os = OsKind.MacOs,
                arch = "arm64",
                bridgeVersion = "0.9.2",
                agents = MachineAgents(claude = DemoAgents.claude("2.1.300"), codex = DemoAgents.codex("0.140.0")),
                away = true,
                hooksInstalled = false,
            ),
            settings = BridgeSettings(),
            lastSeen = ago(184.0),
            error = "Not reachable. Asleep or off the network?",
        ),
    )

    val sessions: List<SessionSeed> = listOf(
        haptics(), auth(), checkout(), release(), onboarding(), roadmap(),
        temporal(), staging(), cache(), ciCache(), watchFace(), offline(),
        ultracode(),
    ) + searchRuns()

    val inbox: List<InboxSeed> by lazy {
        fun find(slot: Slot) = sessions.first { it.slot == slot }
        val release = find(Slot.Release)
        val checkout = find(Slot.Checkout)
        val ci = find(Slot.CiCache)
        val haptics = find(Slot.Haptics)
        listOf(
            InboxSeed(
                DemoIds.STUDIO,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.TurnComplete, level = NoticeLevel.Success,
                    title = "Claude finished · baton",
                    body = "Release notes are ready in CHANGELOG.md: 14 changes, 3 highlights.",
                    sessionId = release.session.id, ts = ago(14.0),
                ),
                read = false,
            ),
            InboxSeed(
                DemoIds.STUDIO,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.Error, level = NoticeLevel.Error,
                    title = "Codex failed · storefront",
                    body = "stream disconnected before completion: request timed out",
                    sessionId = checkout.session.id, ts = ago(52.0),
                ),
                read = false,
            ),
            InboxSeed(
                DemoIds.STUDIO,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.SessionStarted, level = NoticeLevel.Info,
                    title = "Claude started · baton",
                    body = "Wire haptics into notifications",
                    sessionId = haptics.session.id, ts = ago(26.0),
                ),
                read = true,
            ),
            InboxSeed(
                DemoIds.AIR,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.Info, level = NoticeLevel.Warning,
                    title = "Air went offline",
                    body = "Baton will reconnect when it's back on the network.",
                    ts = ago(184.0),
                ),
                read = true,
            ),
            InboxSeed(
                DemoIds.DEVBOX,
                Notice(
                    id = ids.next("n"), kind = NoticeKind.TurnComplete, level = NoticeLevel.Success,
                    title = "Codex finished · ci-templates",
                    body = "CI cache hit rate is now 92% on the sample pipeline.",
                    sessionId = ci.session.id, ts = ago(60.0 * 26),
                ),
                read = true,
            ),
        ).sortedByDescending { it.notice.ts }
    }

    // ------------------------------------------------------------------------------- sessions

    private fun sessionId(agent: Agent, native: String) = "${agent.wire}:$native"

    private fun haptics(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(26.0)
        val b = TranscriptBuilder("hap", Agent.Claude, start)
        b.user(
            "Plan how notifications should vibrate with the new haptic signatures. Approvals should feel different from finished turns, and errors shouldn't feel like either.",
            gapMs = 0,
        )
        b.think("Reading the design notes on the haptic language, then checking where channels are created.")
        b.read(
            "docs/DESIGN.md",
            """
            ## 6. Haptic language
            | moment | signature |
            | approval requested (app foreground) | Knock |
            | turn complete notice (foreground) | Chime |
            | error notice / turn failed | Alarm |
            In the background, notification channels carry their own vibration (Knock for
            approvals, Chime for completions, Alarm for errors), using Android 16 rich channel
            effects where available.
            """,
        )
        b.search(
            "HapticSignature",
            """
            app/src/main/java/com/homycdev/baton/haptics/HapticEngine.kt:12:enum class HapticSignature {
            app/src/main/java/com/homycdev/baton/ui/BatonAppRoot.kt:61:    is RepoEvent.ApprovalRequested -> haptics.play(HapticSignature.Knock)
            app/src/main/java/com/homycdev/baton/ui/components/ApprovalActions.kt:48:    haptics.play(if (allow) HapticSignature.Approve else HapticSignature.Deny)
            """,
            scope = "app/src",
        )
        val planMd = """
            # Notification haptics

            1. **Map moments to signatures**: approvals → Knock, finished turns → Chime, errors → Alarm.
            2. **Build channel effects once** in `NotificationVibrations`, with a waveform fallback below API 35.
            3. **Give each channel its haptic signature** before `createNotificationChannel` (vibration is frozen after that).
            4. **Silence duplicates**: when Baton is on screen, the app plays the haptic and the notification lands silently.
            5. **Re-alert once** after 10 minutes for approvals that are still waiting.
            6. **Haptics Lab row** per channel so the patterns can be felt and compared.
            7. **Tests**: channel setup on API 26, 31 and 35 emulators.
        """
        b.say(
            """
            Here's the plan. The short version: **one signature per channel**, created once, and never two vibrations for the same moment.

            - Approvals get **Knock**: two firm taps, easy to tell apart in a pocket.
            - Finished turns get **Chime**: a soft rising pair.
            - Errors get **Alarm**: three quick, rough pulses.

            Channel vibration can't change after creation, so the effects have to be set up before `createNotificationChannel`.
            """,
        )
        b.plan("Plan: notification haptics", planMd)
        b.system("Plan approved · Auto-edit is on for this session")
        val older = b.items.toList()
        b.items.clear()
        val steps = listOf(
            "Map moments to signatures",
            "Build channel effects in NotificationVibrations",
            "Give each channel its haptic signature",
            "Land silently when Baton is on screen",
            "Re-alert waiting approvals once after 10 min",
            "Add Haptics Lab rows per channel",
            "Test channel setup on API 26, 31 and 35",
        )
        b.todos(steps, 1)
        b.edit(
            "app/src/main/java/com/homycdev/baton/haptics/NotificationVibrations.kt",
            """
            --- a/app/src/main/java/com/homycdev/baton/haptics/NotificationVibrations.kt
            +++ b/app/src/main/java/com/homycdev/baton/haptics/NotificationVibrations.kt
            @@ -9,8 +9,22 @@ object NotificationVibrations {
                 fun apply(channel: NotificationChannel, signature: HapticSignature) {
                     channel.enableVibration(true)
            +        if (Build.VERSION.SDK_INT >= 35) {
            +            channel.setVibrationEffect(effectFor(signature))
            +        } else {
            +            channel.vibrationPattern = waveformFor(signature)
            +        }
                 }
            +
            +    private fun waveformFor(signature: HapticSignature): LongArray = when (signature) {
            +        HapticSignature.Knock -> longArrayOf(0, 40, 90, 40)
            +        HapticSignature.Chime -> longArrayOf(0, 25, 70, 60)
            +        HapticSignature.Alarm -> longArrayOf(0, 60, 50, 60, 50, 60)
            +        else -> longArrayOf(0, 30)
            +    }
             }
            """,
        )
        b.shell(
            "./gradlew :app:compileDebugKotlin",
            """
            > Task :app:preBuild UP-TO-DATE
            > Task :app:generateDebugResources
            > Task :app:compileDebugKotlin

            BUILD SUCCESSFUL in 38s
            12 actionable tasks: 4 executed, 8 up-to-date
            """,
            ms = 38_000,
        )
        b.queued("Also keep the status channel silent, it shouldn't buzz for Live Updates.")
        b.todos(steps, 2)
        b.say("Effects build on every API level now: rich effects on Android 15+, waveforms below. Next, each channel picks its signature when it's created, and the status channel stays silent as you asked.")
        b.read(
            "app/src/main/java/com/homycdev/baton/system/Notifications.kt",
            """
            fun createChannels(context: Context) {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                val approvals = NotificationChannel("approvals", ..., IMPORTANCE_HIGH)
                val completions = NotificationChannel("completions", ..., IMPORTANCE_DEFAULT)
                val errors = NotificationChannel("errors", ..., IMPORTANCE_DEFAULT)
                val status = NotificationChannel("status", ..., IMPORTANCE_LOW)
                nm.createNotificationChannels(listOf(approvals, completions, errors, status))
            }
            """,
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Wire haptics into notifications",
            cwd = "${DemoIds.STUDIO_HOME}/code/baton", projectName = "baton", gitBranch = "feat/live-haptics",
            status = SessionStatus.Running, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "acceptEdits", effort = "high",
            createdAt = start, updatedAt = ago(0.4), turnStartedAt = ago(4.2),
            lastActivity = "Read app/src/main/java/com/homycdev/baton/system/Notifications.kt",
            usage = Usage(inputTokens = 182_400, outputTokens = 9_850, costUsd = 1.84, contextPercent = 38.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
            progress = SessionProgress(done = 2, total = 7, current = "Give each channel its haptic signature"),
        )
        return SessionSeed(Slot.Haptics, DemoIds.STUDIO, session, b.items.toList(), older = older)
    }

    private fun auth(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(48.0)
        val b = TranscriptBuilder("auth", Agent.Claude, start)
        b.user("The auth middleware lets expired tokens through when the clock is skewed. Fix it and add tests.", gapMs = 0)
        b.think("Checking how tokens are verified and what tolerance is applied to the expiry.")
        b.read(
            "src/middleware/auth.ts",
            """
             1  import type { NextFunction, Request, Response } from "express";
             2  import { verifyToken } from "../lib/jwt";
             3
             4  export function requireSession(req: Request, res: Response, next: NextFunction) {
             5    const token = req.headers.authorization?.split(" ")[1];
             6    if (!token) return res.status(401).end();
             7    try {
             8      req.user = verifyToken(token, { clockTolerance: 300 });
             9      next();
            10    } catch (err) {
            11      res.status(401).json({ error: String(err) });
            12    }
            13  }
            """,
        )
        b.search(
            "verifyToken",
            """
            src/lib/jwt.ts:14:export function verifyToken(token: string, opts: VerifyOptions = {}) {
            src/middleware/auth.ts:8:    req.user = verifyToken(token, { clockTolerance: 300 });
            src/routes/webhooks.ts:22:  const claims = verifyToken(sig, { audience: "webhooks" });
            test/middleware/auth.test.ts:9:  it("accepts a fresh token", async () => {
            """,
            scope = "src test",
        )
        b.read(
            "src/lib/jwt.ts",
            """
            14  export function verifyToken(token: string, opts: VerifyOptions = {}) {
            15    return jwt.verify(token, PUBLIC_KEY, {
            16      algorithms: ["ES256"],
            17      clockTolerance: opts.clockTolerance ?? 0,
            18      audience: opts.audience ?? "storefront",
            19    }) as Claims;
            20  }
            """,
        )
        b.say(
            """
            Found it. The middleware passes `clockTolerance: 300`, so a token stays valid for **five minutes after it expires**. That's the skew window you're seeing.

            Two more problems in the same function:

            1. Any `Authorization` header is accepted, not just `Bearer`.
            2. The verification error is sent back to the client, which leaks why a token failed:

            ```ts
            } catch (err) {
              res.status(401).json({ error: String(err) }); // "TokenExpiredError: jwt expired"
            }
            ```

            I'll cap the tolerance at 30 seconds, require the Bearer scheme and return a generic error code.
            """,
        )
        val diff = """
            --- a/src/middleware/auth.ts
            +++ b/src/middleware/auth.ts
            @@ -1,13 +1,18 @@
             import type { NextFunction, Request, Response } from "express";
             import { verifyToken } from "../lib/jwt";
            +
            +const CLOCK_TOLERANCE_S = 30;

             export function requireSession(req: Request, res: Response, next: NextFunction) {
            -  const token = req.headers.authorization?.split(" ")[1];
            -  if (!token) return res.status(401).end();
            +  const [scheme, token] = (req.headers.authorization ?? "").split(" ");
            +  if (scheme !== "Bearer" || !token) {
            +    return res.status(401).json({ error: "missing_token" });
            +  }
               try {
            -    req.user = verifyToken(token, { clockTolerance: 300 });
            +    req.user = verifyToken(token, { clockTolerance: CLOCK_TOLERANCE_S });
                 next();
            -  } catch (err) {
            -    res.status(401).json({ error: String(err) });
            +  } catch {
            +    res.status(401).json({ error: "invalid_token" });
               }
             }
        """.trimIndent()
        val tool = Tools(Agent.Claude).edit("src/middleware/auth.ts", diff)
        val pendingItem = b.pendingTool(tool)
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Harden auth middleware",
            cwd = "${DemoIds.STUDIO_HOME}/code/storefront", projectName = "storefront", gitBranch = "refactor/auth",
            status = SessionStatus.Waiting, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "default", effort = "high",
            createdAt = start, updatedAt = ago(3.0), turnStartedAt = ago(6.5),
            lastActivity = "Edit src/middleware/auth.ts",
            pendingApprovals = 1,
            usage = Usage(inputTokens = 64_200, outputTokens = 3_120, costUsd = 0.71, contextPercent = 22.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
            waitingFor = "approval to edit auth.ts",
        )
        val spec = askFor(tool, Agent.Claude, "storefront", Risk.Medium, "Caps the expiry tolerance at 30 s, requires the Bearer scheme and stops sending verification errors to clients.")
        return SessionSeed(
            Slot.Auth, DemoIds.STUDIO, session, b.items.toList(),
            pending = spec, pendingTool = tool, pendingToolItemId = pendingItem.id, pendingCreatedAt = ago(3.0),
        )
    }

    private fun checkout(): SessionSeed {
        val native = ids.thread()
        val id = sessionId(Agent.Codex, native)
        val start = ago(100.0)
        val b = TranscriptBuilder("chk", Agent.Codex, start)
        b.user("checkout.spec.ts fails about 1 in 5 runs on CI. Find out why and make it deterministic.", gapMs = 0)
        b.think("Looking for timing assumptions in the checkout e2e test.")
        b.shell(
            "rg -n \"waitForTimeout|setTimeout\" test/e2e",
            """
            test/e2e/checkout.spec.ts:41:    await page.waitForTimeout(500);
            test/e2e/search.spec.ts:18:    await page.waitForTimeout(200);
            """,
            ms = 300,
        )
        b.shell(
            "sed -n '30,52p' test/e2e/checkout.spec.ts",
            """
            30  test("pays with a saved card", async ({ page }) => {
            31    await page.goto("/cart");
            32    await page.getByRole("button", { name: "Checkout" }).click();
            33    await page.getByLabel("Saved card").check();
            34    await page.getByRole("button", { name: "Pay now" }).click();
            41    await page.waitForTimeout(500);
            42    await expect(page.getByTestId("order-status")).toHaveText("Paid");
            43  });
            """,
            ms = 200,
        )
        b.say(
            """
            The test sleeps a fixed **500 ms** after "Pay now" and then expects `Paid`. On CI the payment webhook sometimes takes longer, so the status still reads `Processing…`.

            I'll wait for the status to settle instead of sleeping.
            """,
        )
        b.edit(
            "test/e2e/checkout.spec.ts",
            """
            --- a/test/e2e/checkout.spec.ts
            +++ b/test/e2e/checkout.spec.ts
            @@ -38,6 +38,5 @@ test("pays with a saved card", async ({ page }) => {
                 await page.getByRole("button", { name: "Pay now" }).click();
            -    await page.waitForTimeout(500);
            -    await expect(page.getByTestId("order-status")).toHaveText("Paid");
            +    await expect(page.getByTestId("order-status")).toHaveText("Paid", { timeout: 15_000 });
               });
            """,
        )
        b.shell(
            "npx playwright test test/e2e/checkout.spec.ts --repeat-each=20",
            """
            Running 20 tests using 4 workers
              19 passed
              1 failed
                [chromium] › checkout.spec.ts:30:3 › pays with a saved card (repeat 14)
                Error: expect(locator).toHaveText(expected)
                Expected: "Paid"
                Received: "Payment failed: card_declined"
            """,
            exit = 1,
            ms = 48_000,
        )
        b.think("A different failure now: the fixture card gets declined once in twenty runs. The Stripe test clock may be reusing a card that hit its velocity limit.")
        b.error("stream disconnected before completion: request timed out (retried 5 times)")
        val session = Session(
            id = id, agent = Agent.Codex, nativeId = native,
            title = "Fix flaky checkout test",
            cwd = "${DemoIds.STUDIO_HOME}/code/storefront", projectName = "storefront", gitBranch = "fix/checkout-flake",
            status = SessionStatus.Error, control = Control.Managed, origin = Origin.Baton,
            model = "gpt-5.5-codex", mode = "on-request", effort = "medium",
            createdAt = start, updatedAt = ago(52.0),
            lastActivity = "stream disconnected before completion: request timed out",
            usage = Usage(inputTokens = 241_000, outputTokens = 12_400, contextPercent = 61.0),
            capabilities = managedCaps(Agent.Codex),
            resumeCommand = resumeCommand(Agent.Codex, native),
        )
        return SessionSeed(Slot.Checkout, DemoIds.STUDIO, session, b.items.toList(), unread = true)
    }

    private fun release(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(125.0)
        val b = TranscriptBuilder("rel", Agent.Claude, start)
        b.user("Draft release notes for 0.9 from everything merged since v0.8.0. Group by feature and keep it short.", gapMs = 0)
        b.shell(
            "git log v0.8.0..HEAD --oneline --no-merges",
            """
            a41f9c2 Live Update for running agents (Android 16)
            9b07d1e Approve from notification with device unlock for risky commands
            51c3e88 Haptic signatures per notification channel
            e2d6f40 Pair with QR or code; pin certificate fingerprint
            7fa1c09 Reconnect on network change
            c83b2d5 Codex: attach terminal sessions to shared server
            0d9e6a1 Fix: transcript jumps when loading older items
            3b5f7c8 Fix: approval card stuck after answering on computer
            f6a20d4 Inbox groups Today / Earlier
            88c1e97 Away mode: Auto / Away / Here
            2e7d3b0 Speed up session list on large histories
            b19f4a6 Bump compileSdk to 36
            6c0e82d Docs: pairing troubleshooting
            d4a7f15 Fix: wrong project name for nested git repos
            """,
            ms = 400,
        )
        b.mcp(
            "mcp__github__list_pull_requests",
            "github · list merged pull requests",
            """
            {
              "owner": "alex",
              "repo": "baton",
              "state": "closed",
              "base": "main",
              "per_page": 30
            }
            """,
            """
            #142 Live Update for running agents (merged 2 days ago)
            #139 Approve from notification (merged 4 days ago)
            #137 Haptic signatures per channel (merged 5 days ago)
            #131 QR pairing + fingerprint pinning (merged 9 days ago)
            ... 10 more
            """,
        )
        b.think("Three user-facing highlights stand out: Live Updates, approving from notifications, and haptics. Fixes go in a short list.")
        b.write(
            "CHANGELOG.md",
            """
            ## 0.9.0

            ### Highlights
            - **Live Updates**: running agents show up in the status bar on Android 16.
            - **Approve from notifications**, with device unlock for risky commands.
            - **Haptic signatures**: approvals, finished turns and errors each feel different.

            ### Also new
            - Pair with a QR code or a short code; the certificate is pinned.
            - Away mode: Auto, Away or Here.
            - Codex terminal sessions can attach to a shared server for full control.

            ### Fixes
            - Transcript no longer jumps when loading older items.
            - Approval cards clear when answered on the computer.
            - Correct project names for nested git repositories.
            """,
        )
        b.say(
            """
            Release notes are ready in `CHANGELOG.md`: 14 changes, 3 highlights.

            ### Highlights
            - **Live Updates**: running agents show up in the status bar on Android 16 ([#142](https://github.com/alex/baton/pull/142)).
            - **Approve from notifications**, with device unlock for risky commands ([#139](https://github.com/alex/baton/pull/139)).
            - **Haptic signatures**: approvals, finished turns and errors each feel different ([#137](https://github.com/alex/baton/pull/137)).

            I left out the compileSdk bump and the docs change since users won't notice them. Want me to tag `v0.9.0` and open the release PR?
            """,
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Release notes for 0.9",
            cwd = "${DemoIds.STUDIO_HOME}/code/baton", projectName = "baton", gitBranch = "main",
            status = SessionStatus.Idle, control = Control.Managed, origin = Origin.Baton,
            model = "sonnet-5.5", mode = "default", effort = "medium",
            createdAt = start, updatedAt = ago(14.0),
            lastActivity = "Release notes are ready in CHANGELOG.md: 14 changes, 3 highlights.",
            usage = Usage(inputTokens = 38_900, outputTokens = 2_240, costUsd = 0.19, contextPercent = 12.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
        )
        return SessionSeed(Slot.Release, DemoIds.STUDIO, session, b.items.toList(), unread = true)
    }

    private fun onboarding(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(35.0)
        val b = TranscriptBuilder("onb", Agent.Claude, start)
        b.user("make the onboarding steps sound less robotic, keep each under 12 words", gapMs = 0)
        b.read(
            "src/content/onboarding.mdx",
            """
            1. Install the CLI utility on your workstation.
            2. Execute the pairing command to generate a QR code.
            3. Utilize the mobile application to scan the code.
            4. Authorization is complete. Sessions will now be displayed.
            """,
        )
        b.edit(
            "src/content/onboarding.mdx",
            """
            --- a/src/content/onboarding.mdx
            +++ b/src/content/onboarding.mdx
            @@ -1,4 +1,4 @@
            -1. Install the CLI utility on your workstation.
            -2. Execute the pairing command to generate a QR code.
            -3. Utilize the mobile application to scan the code.
            -4. Authorization is complete. Sessions will now be displayed.
            +1. Install Baton on your computer.
            +2. Run `baton pair` to show a QR code.
            +3. Scan it with your phone.
            +4. That's it. Your sessions are on your phone now.
            """,
        )
        b.say("Shorter and friendlier, all under 12 words. Step 4 now says what you get rather than what happened.")
        b.nudge("Keep the tone warm but not cute: no exclamation marks anywhere on the site.", gapMs = 90_000)
        b.say("Noted: warm, plain, no exclamation marks. The onboarding steps already have none; I'll keep it that way on the other pages.")
        b.user("nice. now the FAQ on the pricing page, same tone", gapMs = 150_000)
        b.read(
            "src/content/pricing-faq.mdx",
            """
            ### Is my source code transmitted to third-party servers?
            Baton does not transmit source code to any servers operated by Baton.
            ### What happens if connectivity is lost?
            The application will attempt reconnection automatically.
            """,
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Polish onboarding copy",
            cwd = "${DemoIds.STUDIO_HOME}/code/landing", projectName = "landing", gitBranch = "copy/onboarding",
            status = SessionStatus.Running, control = Control.Observed, origin = Origin.Cli,
            model = "sonnet-5.5", mode = "acceptEdits", effort = "high",
            createdAt = start, updatedAt = ago(1.0), turnStartedAt = ago(1.6),
            lastActivity = "Read src/content/pricing-faq.mdx",
            usage = Usage(inputTokens = 21_300, outputTokens = 1_480, costUsd = 0.11, contextPercent = 9.0),
            capabilities = OBSERVED_CLI_CAPS,
            resumeCommand = resumeCommand(Agent.Claude, native),
        )
        return SessionSeed(Slot.Onboarding, DemoIds.STUDIO, session, b.items.toList())
    }

    private fun roadmap(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(22.0)
        val b = TranscriptBuilder("rdm", Agent.Claude, start)
        b.user("Summarize the roadmap docs into a one-page Q1 brief for the team", gapMs = 0)
        b.read(
            "roadmap/2027.md",
            """
            # 2027 roadmap
            ## Themes
            - Phone-first control of coding agents
            - Team workspaces (shared approvals)
            - Enterprise: SSO, audit log
            """,
        )
        b.read(
            "roadmap/okrs.md",
            """
            # OKRs (fiscal year starts in February)
            ## FQ1 (Feb to Apr)
            - O1: 1,000 weekly active pairs
            - O2: Approve in under 5 seconds from the lock screen
            """,
        )
        b.say(
            """
            Quick check before I write it: **calendar Q1** (Jan to Mar) or **fiscal Q1** (Feb to Apr)? The OKR doc uses fiscal quarters, the roadmap uses calendar ones.
            """,
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Q1 roadmap summary",
            cwd = "${DemoIds.STUDIO_HOME}/notes", projectName = "notes",
            status = SessionStatus.Waiting, control = Control.Observed, origin = Origin.Desktop,
            model = "opus-5.5", mode = "default", effort = "high",
            createdAt = start, updatedAt = ago(2.0),
            lastActivity = "Quick check before I write it: calendar Q1 or fiscal Q1?",
            usage = Usage(inputTokens = 18_200, outputTokens = 610, costUsd = 0.21, contextPercent = 7.0),
            capabilities = VIEW_ONLY_CAPS,
            waitingFor = "your reply in Claude Desktop",
        )
        return SessionSeed(Slot.Roadmap, DemoIds.STUDIO, session, b.items.toList())
    }

    private fun temporal(): SessionSeed {
        val native = ids.thread()
        val id = sessionId(Agent.Codex, native)
        val start = ago(55.0)
        val b = TranscriptBuilder("tmp", Agent.Codex, start)
        b.user(
            "Move the cron-based billing jobs to Temporal workflows. Start with invoice reminders; keep the old cron path behind a flag until we cut over.",
            gapMs = 0,
        )
        val steps = TEMPORAL_STEPS
        b.todos(steps, 0)
        b.shell(
            "rg -n \"cron.schedule\" src",
            """
            src/jobs/index.ts:12:cron.schedule("0 9 * * *", sendInvoiceReminders);
            src/jobs/index.ts:13:cron.schedule("*/15 * * * *", retryFailedCharges);
            src/jobs/index.ts:14:cron.schedule("0 2 * * 1", closeStaleTrials);
            """,
            ms = 250,
        )
        b.shell(
            "sed -n '1,40p' src/jobs/invoiceReminders.ts",
            """
            export async function sendInvoiceReminders() {
              const due = await db.invoice.findMany({ where: { status: "open", dueAt: { lte: inDays(3) } } });
              for (const invoice of due) {
                await mailer.send("invoice-reminder", invoice.customerEmail, { invoice });
                await db.invoice.update({ where: { id: invoice.id }, data: { remindedAt: new Date() } });
              }
            }
            """,
            ms = 200,
        )
        b.todos(steps, 1)
        b.tool(
            Tools(Agent.Codex).write(
                "src/workflows/invoiceReminders.ts",
                """
                import { proxyActivities, sleep } from "@temporalio/workflow";
                import type * as activities from "../activities/invoices";

                const { findDueInvoices, sendReminder } = proxyActivities<typeof activities>({
                  startToCloseTimeout: "1 minute",
                  retry: { maximumAttempts: 5 },
                });

                export async function invoiceReminders(): Promise<void> {
                  for (const invoice of await findDueInvoices({ withinDays: 3 })) {
                    await sendReminder(invoice.id);
                    await sleep("200 ms"); // stay under the mailer's rate limit
                  }
                }
                """.trimIndent(),
            ),
            ms = 500,
        )
        b.edit(
            "src/jobs/index.ts",
            """
            --- a/src/jobs/index.ts
            +++ b/src/jobs/index.ts
            @@ -10,5 +10,7 @@ import { flags } from "../flags";

            -cron.schedule("0 9 * * *", sendInvoiceReminders);
            +if (!flags.temporalInvoiceReminders) {
            +  cron.schedule("0 9 * * *", sendInvoiceReminders);
            +}
             cron.schedule("*/15 * * * *", retryFailedCharges);
            """,
        )
        val session = Session(
            id = id, agent = Agent.Codex, nativeId = native,
            title = "Migrate billing jobs to Temporal",
            cwd = "${DemoIds.DEVBOX_HOME}/billing-svc", projectName = "billing-svc", gitBranch = "feat/temporal",
            status = SessionStatus.Running, control = Control.Managed, origin = Origin.Cli,
            model = "gpt-5.5-codex", mode = "on-request", effort = "high",
            createdAt = start, updatedAt = ago(0.8), turnStartedAt = ago(7.0),
            lastActivity = "Edit src/jobs/index.ts",
            usage = Usage(inputTokens = 133_000, outputTokens = 7_900, contextPercent = 44.0),
            capabilities = managedCaps(Agent.Codex),
            resumeCommand = resumeCommand(Agent.Codex, native),
            progress = SessionProgress(done = 1, total = steps.size, current = steps[1]),
        )
        return SessionSeed(Slot.Temporal, DemoIds.DEVBOX, session, b.items.toList())
    }

    private fun staging(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(18.0)
        val b = TranscriptBuilder("stg", Agent.Claude, start)
        b.user("Staging returns 502 on about a third of requests since this morning. Find out why.", gapMs = 0)
        b.shell(
            "kubectl get pods -n staging -l app=api",
            """
            NAME                   READY   STATUS    RESTARTS   AGE
            api-7c9f8d6b5-x2kqp    1/1     Running   0          26h
            api-7c9f8d6b5-wq8zl    1/1     Running   0          26h
            api-7c9f8d6b5-m4t9n    1/1     Running   0          41m
            """,
            ms = 900,
        )
        b.shell(
            "kubectl logs api-7c9f8d6b5-x2kqp -n staging --tail=6",
            """
            12:04:11 GET /v1/plans 200 18ms
            12:04:12 error: getaddrinfo EAI_AGAIN postgres.staging.svc.cluster.local
            12:04:12 GET /v1/cart 502 5003ms
            12:04:14 error: getaddrinfo EAI_AGAIN postgres.staging.svc.cluster.local
            12:04:14 GET /v1/checkout 502 5001ms
            12:04:15 GET /v1/plans 200 21ms
            """,
            ms = 700,
        )
        b.web(
            "Search \"EAI_AGAIN after CoreDNS upgrade\"",
            "EAI_AGAIN after CoreDNS upgrade kubernetes node",
            """
            CoreDNS 1.12 changed the default cache plugin settings; pods started before the
            rollout can keep resolving through the removed upstream until they restart.
            Source: github.com/coredns/coredns/issues (3 matching reports)
            """,
            fetch = false,
        )
        b.task(
            "Check CoreDNS rollout history",
            "Look at the kube-system CoreDNS deployment history and tell me when it last changed.",
            """
            coredns rolled out 1.12.0 today at 09:12 (revision 7). The two api pods that fail are
            26 h old, so they predate it; the healthy pod (m4t9n) started at 11:30.
            """,
            activity = "Run kubectl rollout history deployment/coredns -n kube-system",
            tokens = 11_800,
        )
        b.think("Only the two old pods fail DNS lookups. Restarting them is enough; the deployment will replace them with fresh resolvers.")
        b.say(
            """
            **Root cause:** CoreDNS was upgraded at 09:12. The two api pods started yesterday still resolve through the old upstream, so about a third of lookups fail with `EAI_AGAIN` and the request times out as a 502.

            The pod started at 11:30 is fine. Deleting the two older pods lets the Deployment recreate them:

            ```sh
            kubectl delete pod -l app=api -n staging
            ```

            It's staging, but it is a delete, so I'll ask first.
            """,
        )
        val tool = Tools(Agent.Claude).shell(
            "kubectl delete pod -l app=api -n staging",
            """
            pod "api-7c9f8d6b5-x2kqp" deleted
            pod "api-7c9f8d6b5-wq8zl" deleted
            pod "api-7c9f8d6b5-m4t9n" deleted
            """.trimIndent(),
        )
        val pendingItem = b.pendingTool(tool)
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Investigate 502s on staging",
            cwd = "${DemoIds.DEVBOX_HOME}/infra", projectName = "infra", gitBranch = "main",
            status = SessionStatus.Waiting, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "default", effort = "xhigh",
            createdAt = start, updatedAt = ago(1.5), turnStartedAt = ago(9.0),
            lastActivity = "kubectl delete pod -l app=api -n staging",
            pendingApprovals = 1,
            usage = Usage(inputTokens = 57_800, outputTokens = 2_950, costUsd = 0.66, contextPercent = 19.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
            waitingFor = "approval to run kubectl",
        )
        val spec = AskSpec(
            kind = ApprovalKind.Command,
            title = "Run command",
            summary = "kubectl delete pod -l app=api -n staging",
            detail = "kubectl delete pod -l app=api -n staging\n\n# matches 3 pods in staging: api-7c9f8d6b5-x2kqp, -wq8zl, -m4t9n",
            reason = "The api pods started before today's CoreDNS upgrade keep failing DNS lookups. Deleting them lets the Deployment recreate them with working resolvers.",
            risk = Risk.High,
            decisions = listOf(Decision.ALLOW, Decision.DENY),
            waitingFor = "approval to run kubectl",
        )
        return SessionSeed(
            Slot.Staging, DemoIds.DEVBOX, session, b.items.toList(),
            pending = spec, pendingTool = tool, pendingToolItemId = pendingItem.id, pendingCreatedAt = ago(1.5),
        )
    }

    private fun cache(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(12.0)
        val b = TranscriptBuilder("cch", Agent.Claude, start)
        b.user("We keep hitting the pricing API for the same plans. Design a cache layer, and ask me anything you need first.", gapMs = 0)
        b.read(
            "src/pricing/client.ts",
            """
            export async function getPlan(planId: string): Promise<Plan> {
              const res = await fetch(PRICING_URL + "/plans/" + planId, { headers: auth() });
              if (!res.ok) throw new PricingError(res.status);
              return res.json();
            }
            """,
        )
        b.search(
            "getPlan\\(",
            """
            src/billing/invoice.ts:31:  const plan = await getPlan(sub.planId);
            src/billing/renewal.ts:18:  const plan = await getPlan(sub.planId);
            src/api/routes/plans.ts:9:  res.json(await getPlan(req.params.id));
            src/jobs/retryFailedCharges.ts:22:    const plan = await getPlan(charge.planId);
            """,
            scope = "src",
        )
        b.think("Plans change rarely, but prices must be correct at renewal. The store choice and rollout scope decide most of the design.")
        b.say(
            """
            `getPlan` is called from four places, about **38k times a day** for roughly 40 distinct plans. A cache with a short TTL and event-based invalidation will remove almost all of those calls.

            Two decisions shape the design, so I'm asking before I write it up.
            """,
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Cache layer design",
            cwd = "${DemoIds.DEVBOX_HOME}/billing-svc", projectName = "billing-svc", gitBranch = "design/cache",
            status = SessionStatus.Waiting, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "default", effort = "max",
            createdAt = start, updatedAt = ago(5.0), turnStartedAt = ago(7.5),
            lastActivity = "Two decisions shape the design, so I'm asking before I write it up.",
            pendingApprovals = 1,
            usage = Usage(inputTokens = 29_600, outputTokens = 1_340, costUsd = 0.33, contextPercent = 10.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
            waitingFor = "your answers to 2 questions",
        )
        val spec = AskSpec(
            kind = ApprovalKind.Question,
            title = "Claude has a question",
            summary = "Which store should back the cache, and where should it go first?",
            risk = Risk.Low,
            questions = listOf(
                ApprovalQuestion(
                    id = "store",
                    header = "Cache store",
                    question = "Which store should back the cache layer?",
                    multiSelect = false,
                    options = listOf(
                        QuestionOption("Redis", "Shared across instances; already running for sessions"),
                        QuestionOption("Postgres unlogged table", "No new infrastructure; slower under load"),
                        QuestionOption("In-process LRU", "Fastest, but per instance and lost on deploy"),
                    ),
                ),
                ApprovalQuestion(
                    id = "envs",
                    header = "Rollout",
                    question = "Where should it be enabled first?",
                    multiSelect = true,
                    options = listOf(
                        QuestionOption("dev", "Local and preview environments"),
                        QuestionOption("staging", "Shared staging cluster"),
                        QuestionOption("prod", "Behind a flag, 10% of traffic"),
                    ),
                ),
            ),
            decisions = listOf(Decision.ALLOW, Decision.DENY),
            waitingFor = "your answers to 2 questions",
        )
        return SessionSeed(Slot.Cache, DemoIds.DEVBOX, session, b.items.toList(), pending = spec, pendingCreatedAt = ago(5.0))
    }

    private fun ciCache(): SessionSeed {
        val native = ids.thread()
        val id = sessionId(Agent.Codex, native)
        val start = ago(60.0 * 27)
        val b = TranscriptBuilder("ci", Agent.Codex, start)
        b.user("add dependency caching to the node pipeline template", gapMs = 0)
        b.shell(
            "sed -n '1,30p' templates/node.yml",
            """
            jobs:
              test:
                runs-on: ubuntu-latest
                steps:
                  - uses: actions/checkout@v5
                  - uses: actions/setup-node@v5
                    with: { node-version: 22 }
                  - run: npm ci
                  - run: npm test
            """,
            ms = 200,
        )
        b.edit(
            "templates/node.yml",
            """
            --- a/templates/node.yml
            +++ b/templates/node.yml
            @@ -5,6 +5,8 @@ jobs:
                   - uses: actions/checkout@v5
                   - uses: actions/setup-node@v5
            -        with: { node-version: 22 }
            +        with:
            +          node-version: 22
            +          cache: npm
                   - run: npm ci
                   - run: npm test
            """,
        )
        b.shell(
            "act -j test -W templates/node.yml --reuse",
            """
            [test] Cache restored from key: node-cache-Linux-npm-5f2c9a1e
            [test] npm ci: added 812 packages in 6s
            [test] Job succeeded
            """,
            ms = 64_000,
        )
        b.say(
            """
            Added npm caching through `actions/setup-node` (`cache: npm`). It keys on `package-lock.json`, so a lockfile change invalidates it.

            On the sample pipeline `npm ci` went from **41 s to 6 s**, and the cache hit rate over the last 25 runs is **92%**.
            """,
        )
        val session = Session(
            id = id, agent = Agent.Codex, nativeId = native,
            title = "Set up CI cache",
            cwd = "${DemoIds.DEVBOX_HOME}/ci-templates", projectName = "ci-templates", gitBranch = "main",
            status = SessionStatus.Ended, control = Control.History, origin = Origin.Cli,
            model = "gpt-5.5-codex", mode = "on-request", effort = "medium",
            createdAt = start, updatedAt = ago(60.0 * 26),
            lastActivity = "CI cache hit rate is now 92% on the sample pipeline.",
            usage = Usage(inputTokens = 44_100, outputTokens = 2_010, contextPercent = 15.0),
            capabilities = HISTORY_CAPS,
            resumeCommand = resumeCommand(Agent.Codex, native),
        )
        return SessionSeed(Slot.CiCache, DemoIds.DEVBOX, session, b.items.toList())
    }

    private fun watchFace(): SessionSeed {
        val native = ids.thread()
        val id = sessionId(Agent.Codex, native)
        val start = ago(60.0 * 72)
        val b = TranscriptBuilder("wf", Agent.Codex, start)
        b.user("prototype a watch face that shows how many agents are working, as a ring", gapMs = 0)
        b.tool(
            Tools(Agent.Codex).write(
                "app/src/main/java/dev/alex/pulse/RingFace.kt",
                """
                @Composable
                fun RingFace(working: Int, waiting: Int) {
                    Canvas(Modifier.fillMaxSize()) {
                        val sweep = 360f * working / (working + waiting).coerceAtLeast(1)
                        drawArc(Iris, startAngle = -90f, sweepAngle = sweep, useCenter = false, style = Stroke(12.dp.toPx()))
                    }
                }
                """.trimIndent(),
            ),
            ms = 400,
        )
        b.say("Added a first `RingFace`: the ring fills with working agents, and the gap is the ones waiting on you. It's static data for now.")
        val session = Session(
            id = id, agent = Agent.Codex, nativeId = native,
            title = "Watch face prototype",
            cwd = "${DemoIds.STUDIO_HOME}/code/pulse-watch", projectName = "pulse-watch", gitBranch = "proto/face",
            status = SessionStatus.Ended, control = Control.History, origin = Origin.Cli,
            model = "gpt-5.5", mode = "on-request", effort = "low",
            createdAt = start, updatedAt = ago(60.0 * 71.3),
            lastActivity = "Added a first RingFace: the ring fills with working agents.",
            usage = Usage(inputTokens = 12_800, outputTokens = 940, contextPercent = 5.0),
            capabilities = HISTORY_CAPS,
            resumeCommand = resumeCommand(Agent.Codex, native),
        )
        return SessionSeed(Slot.WatchFace, DemoIds.AIR, session, b.items.toList())
    }

    private fun offline(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val start = ago(3.0)
        val b = TranscriptBuilder("off", Agent.Claude, start)
        b.user(
            "Plan offline mode: if the phone loses connection, queue approvals and messages and replay them when we reconnect. Plan only, don't edit yet.",
            gapMs = 0,
        )
        b.think("Starting with how the repository reconnects and what happens to requests sent while a link is down.")
        b.search(
            "reconnect",
            """
            app/src/main/java/com/homycdev/baton/data/repo/MachineLink.kt:88:    private suspend fun reconnect(reason: String) {
            app/src/main/java/com/homycdev/baton/data/repo/MachineLink.kt:131:        backoff.reset() // reconnected
            app/src/main/java/com/homycdev/baton/data/repo/BatonRepositoryImpl.kt:214:    override fun reconnectAll() {
            """,
            scope = "app/src",
        )
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Offline mode plan",
            cwd = "${DemoIds.STUDIO_HOME}/code/baton", projectName = "baton", gitBranch = "feat/offline",
            status = SessionStatus.Running, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "plan", effort = "high",
            createdAt = start, updatedAt = ago(2.4), turnStartedAt = ago(2.6),
            lastActivity = "Search \"reconnect\"",
            usage = Usage(inputTokens = 9_700, outputTokens = 380, costUsd = 0.09, contextPercent = 4.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
        )
        return SessionSeed(Slot.Offline, DemoIds.STUDIO, session, b.items.toList())
    }

    private fun ultracode(): SessionSeed {
        val native = ids.uuid()
        val id = sessionId(Agent.Claude, native)
        val script = DemoWorkflows.designTokens
        val elapsed = DemoWorkflows.DESIGN_TOKENS_SEEDED_MS
        val workflowStart = now - elapsed
        val start = workflowStart - 44_000
        val b = TranscriptBuilder("ult", Agent.Claude, start)
        b.user(
            "Move storefront off hard-coded colors and spacing onto the design tokens in packages/tokens. It touches most of the app, so split the work up.",
            gapMs = 0,
        )
        b.think("About sixty files use literal hex colors or pixel values. Splitting by area lets agents work in parallel without touching the same files.")
        b.task(
            "Map the current theme setup",
            "Find where colors, spacing and type are defined today and how packages/tokens is consumed.",
            """
            packages/tokens defines 23 tokens as CSS variables; only the header uses them so far.
            61 files still hard-code hex colors and 38 places use raw pixel spacing.
            The Playwright "visual" project has 50 baseline screenshots to compare against.
            """,
            activity = "Read packages/tokens/src/index.ts",
            tokens = 14_200,
            ms = 21_000,
        )
        b.say(
            """
            A good fit for a workflow, in three phases:

            1. **Inventory**: two agents list every hard-coded color and spacing value.
            2. **Migrate**: three agents replace them in parallel, one area each (checkout, account, shared components), so no two touch the same file.
            3. **Verify**: one agent builds and compares the visual baselines.
            """,
        )
        val title = "Workflow: ${script.name}"
        val item = b.workflow(title, script.at(elapsed) { offset -> workflowStart + offset }, at = workflowStart)
        val session = Session(
            id = id, agent = Agent.Claude, nativeId = native,
            title = "Move storefront to design tokens",
            cwd = "${DemoIds.STUDIO_HOME}/code/storefront", projectName = "storefront", gitBranch = "chore/design-tokens",
            status = SessionStatus.Running, control = Control.Managed, origin = Origin.Baton,
            model = "opus-5.5", mode = "acceptEdits", effort = "xhigh", ultracode = true,
            createdAt = start, updatedAt = ago(0.3), turnStartedAt = start,
            lastActivity = script.headline(elapsed),
            usage = Usage(inputTokens = 96_400, outputTokens = 4_900, costUsd = 1.12, contextPercent = 17.0),
            capabilities = managedCaps(Agent.Claude),
            resumeCommand = resumeCommand(Agent.Claude, native),
        )
        return SessionSeed(
            Slot.Ultracode, DemoIds.STUDIO, session, b.items.toList(),
            workflow = SeededWorkflow(item.id, title, script, elapsed, workflowStart),
        )
    }

    /** A finished fan-out: one prompt on three agents in their own worktrees, with different results to compare. */
    private fun searchRuns(): List<SessionSeed> {
        val groupId = ids.uuid()
        val repo = "${DemoIds.STUDIO_HOME}/code/storefront"
        val prompt = "Make product search faster\n/api/search takes about 900 ms on a cold cache. Keep the results exactly the same."
        val group = { index: Int -> SessionGroup(id = groupId, label = "Make product search faster", index = index, size = 3) }
        val created = ago(48.0)
        val bench = "npx autocannon -c 10 -d 10 \"http://localhost:3000/api/search?q=running+shoes\""
        val excerpt = """
            12  export async function searchProducts(q: string, page = 1) {
            13    const rows = await db.query(
            14      `SELECT id, name, price FROM products
            15       WHERE name ILIKE '%' || $1 || '%' OR description ILIKE '%' || $1 || '%'
            16       ORDER BY popularity DESC LIMIT 24 OFFSET $2`, [q, (page - 1) * 24]);
            17    const facets = await countFacets(q);
            18    return { rows, facets };
            19  }
            """
        val testsPass = """
             ✓ test/search/query.test.ts (9 tests) 412ms
             ✓ test/search/facets.test.ts (5 tests) 88ms

             Test Files  2 passed (2)
                  Tests  14 passed (14)
            """
        fun run(
            index: Int,
            agent: Agent,
            native: String,
            model: String,
            effort: String,
            b: TranscriptBuilder,
            failed: Boolean,
            usage: Usage,
        ): Session {
            val worktree = demoWorktree(DemoIds.STUDIO, repo, groupId, index)
            val last = b.items.last()
            return Session(
                id = sessionId(agent, native), agent = agent, nativeId = native,
                title = "Make product search faster",
                cwd = worktree.path, projectName = "storefront", gitBranch = worktree.branch,
                status = if (failed) SessionStatus.Error else SessionStatus.Idle,
                control = Control.Managed, origin = Origin.Baton,
                model = model, mode = if (agent == Agent.Claude) "acceptEdits" else DemoAgents.defaultMode(agent),
                effort = effort,
                createdAt = created, updatedAt = b.lastTs,
                lastActivity = DemoRepository.plainLine(last.text.orEmpty()),
                usage = usage,
                capabilities = managedCaps(agent, worktree = true),
                resumeCommand = resumeCommand(agent, native),
                group = group(index),
                worktree = worktree,
            )
        }

        // Run 0: thorough. Indexes, a facet cache and an equivalence test; slowest, biggest change.
        val native0 = ids.uuid()
        val b0 = TranscriptBuilder("sr0", Agent.Claude, created)
        b0.user(prompt, gapMs = 0)
        b0.think("Measuring first, so the result can be compared, then reading the query.")
        b0.shell(bench, "Latency  p50 868 ms  p95 912 ms  p99 1.02 s\n112 requests in 10.02s", ms = 11_000)
        b0.read("src/search/query.ts", excerpt)
        b0.pause(45_000)
        b0.say(
            """
            Two costs add up:

            1. `ILIKE '%…%'` can't use a b-tree index, so every search scans all **48k products**, twice (name and description).
            2. `countFacets` runs the same scan again for the filter counts.

            A trigram index lets `ILIKE` use an index without changing what matches. Facet counts only steer the filters, so a one-minute cache is safe.
            """,
        )
        b0.pause(40_000)
        b0.write(
            "migrations/20261211_search_trgm.sql",
            """
            CREATE EXTENSION IF NOT EXISTS pg_trgm;
            CREATE INDEX CONCURRENTLY products_name_trgm ON products USING gin (name gin_trgm_ops);
            CREATE INDEX CONCURRENTLY products_description_trgm ON products USING gin (description gin_trgm_ops);
            """,
        )
        b0.edit(
            "src/search/facets.ts",
            """
            --- a/src/search/facets.ts
            +++ b/src/search/facets.ts
            @@ -1,6 +1,14 @@
             import { db } from "../db";
            +import { LRUCache } from "lru-cache";
            +
            +// Facet counts only steer the filters; a minute of staleness is fine.
            +const cache = new LRUCache<string, Facets>({ max: 500, ttl: 60_000 });

             export async function countFacets(q: string): Promise<Facets> {
            -  const rows = await db.query(FACETS_SQL, [q]);
            -  return toFacets(rows);
            +  const key = q.trim().toLowerCase();
            +  const hit = cache.get(key);
            +  if (hit) return hit;
            +  const facets = toFacets(await db.query(FACETS_SQL, [q]));
            +  cache.set(key, facets);
            +  return facets;
             }
            """,
        )
        b0.pause(30_000)
        b0.edit(
            "test/search/query.test.ts",
            """
            --- a/test/search/query.test.ts
            +++ b/test/search/query.test.ts
            @@ -40,3 +40,17 @@ describe("searchProducts", () => {
                 expect(res.rows).toHaveLength(24);
               });
            +
            +  it("returns exactly what the old query returned", async () => {
            +    for (const q of sampleQueries(500)) {
            +      const before = await legacySearch(q);
            +      const after = await searchProducts(q);
            +      expect(after.rows.map((r) => r.id)).toEqual(before.rows.map((r) => r.id));
            +    }
            +  });
            +
            +  it("caches facet counts for a minute", async () => {
            +    await countFacets("shoes");
            +    await countFacets("Shoes ");
            +    expect(db.query).toHaveBeenCalledTimes(1);
            +  });
             });
            """,
        )
        b0.shell("npm test -- search", testsPass, ms = 6_000)
        b0.pause(25_000)
        b0.shell(bench, "Latency  p50 96 ms  p95 141 ms  p99 188 ms\n1,032 requests in 10.01s", ms = 11_000)
        val stat0 = DiffStats.of(b0.items)
        b0.pause(60_000)
        b0.say(
            """
            Search is **6.5× faster**: p95 went from 912 ms to 141 ms.

            - Trigram indexes on `name` and `description`, so `ILIKE` uses an index.
            - Facet counts are cached for a minute.
            - A new test runs 500 sampled queries through the old and the new code: identical results.

            ${stat0.describe()}, on `${demoWorktree(DemoIds.STUDIO, repo, groupId, 0).branch}`.
            """,
        )
        val run0 = run(
            0, Agent.Claude, native0, "opus-5.5", "high", b0, failed = false,
            Usage(inputTokens = 142_000, outputTokens = 6_900, costUsd = 1.38, contextPercent = 31.0),
        )

        // Run 1: quick. Indexes only; the fastest, smallest change.
        val native1 = ids.thread()
        val b1 = TranscriptBuilder("sr1", Agent.Codex, created)
        b1.user(prompt, gapMs = 0)
        b1.shell(
            "rg -n \"ILIKE\" src/search",
            """
            src/search/query.ts:15:     WHERE name ILIKE '%' || $1 || '%' OR description ILIKE '%' || $1 || '%'
            src/search/facets.ts:9:     WHERE name ILIKE '%' || $1 || '%'
            """,
            ms = 300,
        )
        b1.pause(25_000)
        b1.write(
            "migrations/20261211_search_trgm.sql",
            """
            -- Trigram indexes let ILIKE '%term%' use an index instead of scanning every product.
            CREATE EXTENSION IF NOT EXISTS pg_trgm;
            CREATE INDEX CONCURRENTLY products_name_trgm ON products USING gin (name gin_trgm_ops);
            CREATE INDEX CONCURRENTLY products_description_trgm ON products USING gin (description gin_trgm_ops);
            """,
        )
        b1.shell("npm test -- search", testsPass, ms = 5_000)
        b1.shell(bench, "Latency  p50 188 ms  p95 236 ms  p99 301 ms\n568 requests in 10.01s", ms = 11_000)
        val stat1 = DiffStats.of(b1.items)
        b1.pause(15_000)
        b1.say(
            "Added trigram indexes on `name` and `description`, so both `ILIKE` filters use an index. p95: **912 ms → 236 ms**. " +
                "One migration and no code changes, so the results can't change. ${stat1.describe()}.",
        )
        val run1 = run(
            1, Agent.Codex, native1, "gpt-5.5-codex", "medium", b1, failed = false,
            Usage(inputTokens = 61_000, outputTokens = 2_100, contextPercent = 14.0),
        )

        // Run 2: fails. Full-text search changes which products match, and the tests catch it.
        val native2 = ids.uuid()
        val b2 = TranscriptBuilder("sr2", Agent.Claude, created)
        b2.user(prompt, gapMs = 0)
        b2.read("src/search/query.ts", excerpt)
        b2.say("Postgres full-text search is much faster than `ILIKE`. I'll add a generated `tsvector` column with a GIN index and query it with `websearch_to_tsquery`.")
        b2.pause(30_000)
        b2.write(
            "migrations/20261211_search_fts.sql",
            """
            ALTER TABLE products ADD COLUMN search tsvector
              GENERATED ALWAYS AS (to_tsvector('english', name || ' ' || coalesce(description, ''))) STORED;
            CREATE INDEX products_search ON products USING gin (search);
            """,
        )
        b2.edit(
            "src/search/query.ts",
            """
            --- a/src/search/query.ts
            +++ b/src/search/query.ts
            @@ -14,3 +14,3 @@ export async function searchProducts(q: string, page = 1) {
                   `SELECT id, name, price FROM products
            -       WHERE name ILIKE '%' || $1 || '%' OR description ILIKE '%' || $1 || '%'
            +       WHERE search @@ websearch_to_tsquery('english', $1)
                    ORDER BY popularity DESC LIMIT 24 OFFSET $2`, [q, (page - 1) * 24]);
            """,
        )
        b2.shell(
            "npm test -- search",
            """
             ✗ test/search/query.test.ts (9 tests | 2 failed) 455ms
               ✗ matches partial words ("sneak" finds "Sneakers")
               ✗ keeps the order of equal-popularity results

             Test Files  1 failed | 1 passed (2)
                  Tests  2 failed | 12 passed (14)
            """,
            exit = 1,
            ms = 6_000,
        )
        b2.think("Full-text search matches whole words, so a partial term like \"sneak\" no longer finds \"Sneakers\". That changes the results, which the task rules out. Prefix matching might bring them back.")
        b2.pause(40_000)
        b2.edit(
            "src/search/query.ts",
            """
            --- a/src/search/query.ts
            +++ b/src/search/query.ts
            @@ -15,2 +15,2 @@ export async function searchProducts(q: string, page = 1) {
            -       WHERE search @@ websearch_to_tsquery('english', $1)
            -       ORDER BY popularity DESC LIMIT 24 OFFSET $2`, [q, (page - 1) * 24]);
            +       WHERE search @@ to_tsquery('english', quote_literal($1) || ':*')
            +       ORDER BY popularity DESC, ts_rank(search, to_tsquery('english', quote_literal($1) || ':*')) DESC LIMIT 24 OFFSET $2`, [q, (page - 1) * 24]);
            """,
        )
        b2.shell(
            "npm test -- search",
            """
             ✗ test/search/query.test.ts (9 tests | 1 failed) 431ms
               ✗ keeps the order of equal-popularity results

             Test Files  1 failed | 1 passed (2)
                  Tests  1 failed | 13 passed (14)
            """,
            exit = 1,
            ms = 6_000,
        )
        b2.pause(60_000)
        b2.error("Reached the turn limit with 1 search test still failing: equal-popularity products come back in a different order.")
        val run2 = run(
            2, Agent.Claude, native2, "sonnet-5.5", "medium", b2, failed = true,
            Usage(inputTokens = 88_500, outputTokens = 4_400, costUsd = 0.52, contextPercent = 22.0),
        )

        return listOf(
            SessionSeed(Slot.SearchDeep, DemoIds.STUDIO, run0, b0.items.toList()),
            SessionSeed(Slot.SearchQuick, DemoIds.STUDIO, run1, b1.items.toList()),
            SessionSeed(Slot.SearchFailed, DemoIds.STUDIO, run2, b2.items.toList()),
        )
    }

    companion object {
        val TEMPORAL_STEPS = listOf(
            "Inventory the cron jobs",
            "Port invoice reminders to a workflow",
            "Add the Temporal worker and client",
            "Keep the cron path behind a flag",
            "Test the workflow with the time-skipping env",
        )
    }
}

/** Projects per computer for the New session sheet. */
internal fun demoProjects(machineId: String): List<Triple<String, String, List<String>>> = when (machineId) {
    DemoIds.STUDIO -> listOf(
        Triple("${DemoIds.STUDIO_HOME}/code/baton", "baton", listOf("claude", "codex")),
        Triple("${DemoIds.STUDIO_HOME}/code/storefront", "storefront", listOf("claude", "codex")),
        Triple("${DemoIds.STUDIO_HOME}/code/landing", "landing", listOf("claude")),
        Triple("${DemoIds.STUDIO_HOME}/notes", "notes", listOf("claude")),
        Triple("${DemoIds.STUDIO_HOME}/code/dotfiles", "dotfiles", listOf("codex")),
    )
    DemoIds.DEVBOX -> listOf(
        Triple("${DemoIds.DEVBOX_HOME}/billing-svc", "billing-svc", listOf("claude", "codex")),
        Triple("${DemoIds.DEVBOX_HOME}/infra", "infra", listOf("claude")),
        Triple("${DemoIds.DEVBOX_HOME}/ci-templates", "ci-templates", listOf("codex")),
    )
    else -> emptyList()
}

/** A small directory tree per computer (directories only, like `fs.list`). */
internal fun demoTree(machineId: String): Map<String, List<FsEntry>> {
    fun dir(parent: String, name: String, project: Boolean = false) = FsEntry(
        name = name,
        path = "$parent/$name",
        isDir = true,
        isProject = project,
        trusted = if (project) demoTrusted("$parent/$name") else null,
    )
    return when (machineId) {
        DemoIds.STUDIO -> {
            val home = DemoIds.STUDIO_HOME
            val code = "$home/code"
            mapOf(
                "/Users" to listOf(dir("/Users", "alex"), dir("/Users", "Shared")),
                home to listOf(dir(home, "code"), dir(home, "Desktop"), dir(home, "Documents"), dir(home, "Downloads"), dir(home, "notes", project = true)),
                code to listOf(
                    dir(code, "baton", project = true), dir(code, "dotfiles", project = true), dir(code, "experiments"),
                    dir(code, "landing", project = true), dir(code, "pulse-watch", project = true), dir(code, "storefront", project = true),
                ),
                "$code/baton" to listOf(dir("$code/baton", "android"), dir("$code/baton", "bridge"), dir("$code/baton", "docs")),
                "$code/experiments" to listOf(dir("$code/experiments", "haptics-playground", project = true), dir("$code/experiments", "wasm-diff", project = true)),
                "$code/storefront" to listOf(dir("$code/storefront", "src"), dir("$code/storefront", "test")),
                "$home/Documents" to listOf(dir("$home/Documents", "Invoices"), dir("$home/Documents", "Talks")),
                "$home/Desktop" to emptyList(),
                "$home/Downloads" to emptyList(),
                "$home/notes" to listOf(dir("$home/notes", "roadmap"), dir("$home/notes", "meetings")),
            )
        }
        DemoIds.DEVBOX -> {
            val home = DemoIds.DEVBOX_HOME
            mapOf(
                "/home" to listOf(dir("/home", "alex")),
                home to listOf(
                    dir(home, "billing-svc", project = true), dir(home, "ci-templates", project = true),
                    dir(home, "infra", project = true), dir(home, "scratch"),
                ),
                "$home/billing-svc" to listOf(dir("$home/billing-svc", "src"), dir("$home/billing-svc", "test")),
                "$home/infra" to listOf(dir("$home/infra", "k8s"), dir("$home/infra", "terraform")),
                "$home/scratch" to listOf(dir("$home/scratch", "load-test", project = true)),
                "$home/ci-templates" to listOf(dir("$home/ci-templates", "templates")),
            )
        }
        else -> emptyMap()
    }
}

internal fun homeOf(machineId: String): String = if (machineId == DemoIds.DEVBOX) DemoIds.DEVBOX_HOME else DemoIds.STUDIO_HOME

/** Folders Claude Code doesn't trust yet: phone-started Claude sessions there run without the folder's own settings. */
internal val UNTRUSTED_FOLDERS = setOf("${DemoIds.STUDIO_HOME}/code/dotfiles")

internal fun demoTrusted(path: String): Boolean = UNTRUSTED_FOLDERS.none { path == it || path.startsWith("$it/") }

/** Project folders that aren't git repositories (fan-out runs can't get a worktree there). */
private val NOT_GIT = setOf("${DemoIds.STUDIO_HOME}/notes")

/** The git repository [cwd] belongs to (a project folder on that computer), or null. */
internal fun demoRepoRoot(machineId: String, cwd: String): String? {
    val folder = cwd.trimEnd('/')
    val roots = demoProjects(machineId).map { it.first } +
        demoTree(machineId).values.flatten().filter { it.isProject }.map { it.path }
    return roots.filter { it !in NOT_GIT && (folder == it || folder.startsWith("$it/")) }.maxByOrNull { it.length }
}

/** A fan-out run's worktree (PROTOCOL §6): `~/.baton/worktrees/<repo>-<group8>-<index>` on branch `baton/<group8>-<index>`. */
internal fun demoWorktree(machineId: String, repoRoot: String, groupId: String, index: Int): Worktree {
    val tag = "${groupId.take(8)}-$index"
    return Worktree(
        path = "${homeOf(machineId)}/.baton/worktrees/${repoRoot.substringAfterLast('/')}-$tag",
        branch = "baton/$tag",
        baseBranch = "main",
        repoPath = repoRoot,
    )
}
