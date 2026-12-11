package com.homycdev.baton.ui.screens.home

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry

/*
 * Pure triage model for the Home screen (docs/research/ux-landscape.md §2.6, docs/DESIGN.md §8).
 * No Android or Compose types, so it is covered by plain JVM unit tests.
 */

internal enum class HomeFilter(val label: String) {
    All("All"),
    NeedsYou("Needs you"),
    Working("Working"),
    Claude("Claude"),
    Codex("Codex"),
}

/** Unified session state; the order is the triage order. */
internal enum class Triage {
    NeedsApproval,
    NeedsInput,
    Failed,
    DoneUnread,
    Running,
    Idle,
    Ended,
    Offline,
}

/** Approvals a tap can answer (as opposed to questions and plans, which need input). */
internal val ApprovalKind.isPermissionKind: Boolean
    get() = this != ApprovalKind.Question && this != ApprovalKind.Plan

internal fun sessionApprovalKey(machineId: String, sessionId: String): String = "$machineId/$sessionId"

internal fun ApprovalEntry.sessionKey(): String = sessionApprovalKey(machineId, approval.sessionId)

/**
 * NEEDS_APPROVAL = pending command/edit/tool/permissions approval; NEEDS_INPUT = pending question
 * or plan, or waiting without an approval the phone can answer; FAILED = error; DONE_UNREAD =
 * unread; RUNNING; IDLE; OFFLINE = machine link down (its state is stale).
 */
internal fun triageOf(entry: SessionEntry, approvals: List<ApprovalEntry>): Triage {
    if (!entry.online) return Triage.Offline
    val key = entry.key
    val mine = approvals.filter { it.sessionKey() == key }
    val status = entry.session.status
    return when {
        mine.any { it.approval.kind.isPermissionKind } -> Triage.NeedsApproval
        mine.isNotEmpty() || status == SessionStatus.Waiting -> Triage.NeedsInput
        status == SessionStatus.Error -> Triage.Failed
        entry.unread -> Triage.DoneUnread
        status == SessionStatus.Running -> Triage.Running
        status == SessionStatus.Idle -> Triage.Idle
        else -> Triage.Ended
    }
}

/** Observed sessions the phone can't even nudge. */
internal val SessionEntry.viewOnly: Boolean
    get() = session.control == Control.Observed && !session.capabilities.nudge

internal data class MachineSection(
    val machine: MachineState,
    /** Running, waiting, idle/failed, then history from the last 24 h. */
    val recent: List<SessionEntry>,
    /** History older than 24 h, behind "Show older". */
    val older: List<SessionEntry>,
    /** Every session on this machine, including those shown under "Needs you". */
    val total: Int,
    val needsYou: Int,
    val working: Int,
)

internal data class HomeModel(
    /** Pending approvals, permission kinds first, then by risk (high first), then oldest first. */
    val approvals: List<ApprovalEntry>,
    /** Waiting sessions without an approval the phone can answer, longest waiting first. */
    val waiting: List<SessionEntry>,
    /** Unread finished turns: failed first, then most recent first. */
    val unread: List<SessionEntry>,
    val sections: List<MachineSection>,
    val working: Int,
    val machineCount: Int,
    val onlineMachines: Int,
    val connectingMachines: Int,
    val offlineMachines: Int,
) {
    val needsYou: Int get() = approvals.size + waiting.size + unread.size
    val hasNeedsYou: Boolean get() = needsYou > 0
    val isEmpty: Boolean get() = !hasNeedsYou && sections.all { it.recent.isEmpty() && it.older.isEmpty() }

    companion object {
        val Empty = HomeModel(emptyList(), emptyList(), emptyList(), emptyList(), 0, 0, 0, 0, 0)
    }
}

internal const val HistoryWindowMs: Long = 24L * 60 * 60 * 1000

private fun linkRank(link: LinkState): Int = when (link) {
    LinkState.Online -> 0
    LinkState.Connecting -> 1
    LinkState.Unauthorized, LinkState.Error -> 2
    LinkState.Offline -> 3
}

private fun statusRank(status: SessionStatus): Int = when (status) {
    SessionStatus.Running -> 0
    SessionStatus.Waiting -> 1
    SessionStatus.Idle, SessionStatus.Error -> 2
    SessionStatus.Ended -> 3
}

private fun SessionEntry.isOldHistory(now: Long): Boolean =
    (session.status == SessionStatus.Ended || session.control == Control.History) &&
        now - session.updatedAt > HistoryWindowMs

internal fun buildHomeModel(
    machines: List<MachineState>,
    sessions: List<SessionEntry>,
    approvals: List<ApprovalEntry>,
    now: Long,
): HomeModel {
    val sortedApprovals = approvals.sortedWith(
        compareBy<ApprovalEntry>(
            { if (it.approval.kind.isPermissionKind) 0 else 1 },
            { -it.approval.risk.ordinal },
            { it.approval.createdAt },
        ),
    )
    val approvalSessions = sortedApprovals.mapTo(HashSet()) { it.sessionKey() }

    val waiting = sessions
        .filter { it.online && it.session.status == SessionStatus.Waiting && it.key !in approvalSessions }
        .sortedBy { it.session.updatedAt }

    val unread = sessions
        .filter {
            it.online && it.unread && it.key !in approvalSessions &&
                it.session.status != SessionStatus.Running && it.session.status != SessionStatus.Waiting
        }
        .sortedWith(
            compareBy<SessionEntry>({ if (it.session.status == SessionStatus.Error) 0 else 1 }, { -it.session.updatedAt }),
        )

    val inNeedsYou = HashSet<String>().apply {
        addAll(approvalSessions)
        waiting.forEach { add(it.key) }
        unread.forEach { add(it.key) }
    }
    val needsYouByMachine = HashMap<String, Int>().apply {
        sortedApprovals.forEach { merge(it.machineId, 1, Int::plus) }
        waiting.forEach { merge(it.machineId, 1, Int::plus) }
        unread.forEach { merge(it.machineId, 1, Int::plus) }
    }
    val byMachine = sessions.groupBy { it.machineId }

    val sections = machines
        .sortedWith(compareBy<MachineState>({ linkRank(it.link) }, { it.displayName.lowercase() }, { it.id }))
        .map { m ->
            val all = byMachine[m.id].orEmpty()
            val rest = all.filter { it.key !in inNeedsYou }
            val (old, recent) = rest.partition { it.isOldHistory(now) }
            MachineSection(
                machine = m,
                recent = recent.sortedWith(
                    compareBy<SessionEntry>({ statusRank(it.session.status) }, { -it.session.updatedAt }),
                ),
                older = old.sortedByDescending { it.session.updatedAt },
                total = all.size,
                needsYou = needsYouByMachine[m.id] ?: 0,
                working = all.count { it.online && it.session.status == SessionStatus.Running },
            )
        }

    return HomeModel(
        approvals = sortedApprovals,
        waiting = waiting,
        unread = unread,
        sections = sections,
        working = sessions.count { it.online && it.session.status == SessionStatus.Running },
        machineCount = machines.size,
        onlineMachines = machines.count { it.link == LinkState.Online },
        connectingMachines = machines.count { it.link == LinkState.Connecting },
        offlineMachines = machines.count { it.link != LinkState.Online && it.link != LinkState.Connecting },
    )
}

/**
 * What a filter shows. Needs you: only the triage stack. Working: only running sessions, per
 * machine. Claude / Codex: everything of that agent. Machines with nothing to show are hidden,
 * except under All.
 */
internal fun HomeModel.filtered(filter: HomeFilter): HomeModel = when (filter) {
    HomeFilter.All -> this
    HomeFilter.NeedsYou -> copy(sections = emptyList())
    HomeFilter.Working -> copy(
        approvals = emptyList(),
        waiting = emptyList(),
        unread = emptyList(),
        sections = sections.mapNotNull { s ->
            val running = s.recent.filter { it.online && it.session.status == SessionStatus.Running }
            if (running.isEmpty()) null else s.copy(recent = running, older = emptyList())
        },
    )
    HomeFilter.Claude, HomeFilter.Codex -> {
        val agent = if (filter == HomeFilter.Claude) Agent.Claude else Agent.Codex
        copy(
            approvals = approvals.filter { it.approval.agent == agent },
            waiting = waiting.filter { it.session.agent == agent },
            unread = unread.filter { it.session.agent == agent },
            sections = sections.mapNotNull { s ->
                val recent = s.recent.filter { it.session.agent == agent }
                val older = s.older.filter { it.session.agent == agent }
                if (recent.isEmpty() && older.isEmpty()) null else s.copy(recent = recent, older = older)
            },
        )
    }
}

/** "2 working · 1 needs you", "All quiet", "All computers offline", ... */
internal fun homeSubtitle(model: HomeModel): String {
    if (model.machineCount == 0) return "No computers yet"
    val parts = buildList {
        if (model.working > 0) add("${model.working} working")
        if (model.needsYou > 0) add(if (model.needsYou == 1) "1 needs you" else "${model.needsYou} need you")
        if (model.offlineMachines > 0 && model.onlineMachines > 0) add("${model.offlineMachines} offline")
    }
    return when {
        parts.isNotEmpty() -> parts.joinToString(" · ")
        model.onlineMachines == 0 && model.connectingMachines > 0 -> "Connecting…"
        model.onlineMachines == 0 -> if (model.machineCount == 1) "Your computer is offline" else "All computers offline"
        else -> "All quiet"
    }
}

/** "claude-opus-4-5-20251101" → "opus-4.5"; other ids pass through without a date suffix. */
internal fun prettyModel(model: String?): String? {
    if (model.isNullOrBlank()) return null
    var m = model.trim().removePrefix("claude-")
    m = m.replace(Regex("-\\d{8}$"), "")
    m = m.replace(Regex("^(opus|sonnet|haiku)-(\\d+)-(\\d+)"), "$1-$2.$3")
    return m
}

private val CommandWords = setOf(
    "npm", "npx", "pnpm", "yarn", "bun", "bunx", "deno", "node", "git", "gh", "ls", "cd", "cat", "grep", "rg",
    "find", "fd", "python", "python3", "pip", "pip3", "uv", "uvx", "poetry", "pytest", "go", "cargo", "rustc",
    "make", "cmake", "docker", "kubectl", "helm", "terraform", "gradle", "./gradlew", "gradlew", "mvn", "bash",
    "sh", "zsh", "curl", "wget", "rm", "mv", "cp", "mkdir", "touch", "chmod", "chown", "sed", "awk", "echo",
    "printf", "swift", "xcodebuild", "xcrun", "tsc", "eslint", "prettier", "jest", "vitest", "brew", "apt",
    "apt-get", "sudo", "ssh", "scp", "rsync", "tail", "head", "ps", "kill", "pkill", "open", "jq", "tar",
    "unzip", "zip", "which", "env", "export", "source", "psql", "sqlite3", "flutter", "dart", "adb", "java",
    "javac", "kotlinc", "ruby", "bundle", "rails", "rake", "php", "composer", "dotnet", "wc", "sort", "diff",
    "du", "df", "lsof", "pwd", "tree", "xargs", "tee", "time", "watch", "codex", "claude",
)

private val EnvAssignment = Regex("^[A-Z_][A-Z0-9_]*=\\S*\\s")

private val MdLinePrefix = Regex("""(?m)^[ \t]{0,3}(?:#{1,6}[ \t]+|>[ \t]?|[-*+][ \t]+(?:\[[ xX]][ \t]+)?|\d{1,3}[.)][ \t]+)""")
private val MdImageOrLink = Regex("""!?\[([^\]]*)]\([^)\s]*(?:\s+"[^"]*")?\)""")
private val MdCode = Regex("""`+([^`]+?)`+""")
private val MdBold = Regex("""(\*\*|__)(?=\S)(.+?)(?<=\S)\1""")
private val MdItalicStar = Regex("""(?<![\w*])\*(?=\S)(.+?)(?<=\S)\*(?![\w*])""")
private val MdItalicUnderscore = Regex("""(?<![\w_])_(?=\S)(.+?)(?<=\S)_(?![\w_])""")
private val MdStrike = Regex("""~~(?=\S)(.+?)(?<=\S)~~""")
private val Whitespace = Regex("""\s+""")

/**
 * One-line plain-text preview of markdown: drops heading/quote/list markers, link targets, code ticks and
 * emphasis markers, then collapses whitespace. snake_case and globs survive (emphasis needs word boundaries).
 */
internal fun plainPreview(text: String): String {
    var t = MdLinePrefix.replace(text, "")
    t = MdImageOrLink.replace(t) { it.groupValues[1] }
    t = MdCode.replace(t) { it.groupValues[1] }
    t = MdBold.replace(t) { it.groupValues[2] }
    t = MdStrike.replace(t) { it.groupValues[1] }
    t = MdItalicStar.replace(t) { it.groupValues[1] }
    t = MdItalicUnderscore.replace(t) { it.groupValues[1] }
    return Whitespace.replace(t, " ").trim()
}

/** Heuristic: does a `lastActivity` line look like a shell command (render it monospace)? */
internal fun looksLikeCommand(text: String?): Boolean {
    val t = text?.trim().orEmpty()
    if (t.isEmpty()) return false
    if (t.startsWith("$ ") || t.startsWith("./") || t.startsWith("~/")) return true
    if (EnvAssignment.containsMatchIn(t)) return true
    return t.substringBefore(' ') in CommandWords
}
