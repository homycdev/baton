package com.homycdev.baton.ui.screens.home

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.screens.computer.isNewResult
import com.homycdev.baton.ui.screens.computer.needsYou

/*
 * Pure triage model for the Home screen (docs/research/ux-landscape.md §2.6, docs/DESIGN.md §8).
 * No Android or Compose types, so it is covered by plain JVM unit tests.
 */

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

/** How many chats a computer card lists when it is open. */
internal const val RecentChatsLimit = 5

/** One computer on Home: identity, live counts and the chats its dropdown lists. */
internal data class ComputerSummary(
    val machine: MachineState,
    /** Every chat on this computer (including those under "Needs you"). */
    val total: Int,
    val working: Int,
    /** Chats with a pending request or waiting for an answer: an agent can't go on without the user. */
    val needsYou: Int,
    /** Chats with a new result: a turn that finished or failed since the user last looked. */
    val fresh: Int = 0,
    /** Up to [RecentChatsLimit] chats: working and waiting first, then the most recently active. */
    val recent: List<SessionEntry>,
    /** Newest activity on this computer (epoch ms), null without chats. */
    val lastActivity: Long?,
    /** Agents that have chats on this computer, Claude first. */
    val agentsInUse: List<Agent>,
) {
    val id: String get() = machine.id

    /** Cards open by themselves while something runs or waits there. */
    val defaultExpanded: Boolean
        get() = machine.online && recent.any {
            it.session.status == SessionStatus.Running || it.session.status == SessionStatus.Waiting
        }
}

internal data class HomeModel(
    /** Pending approvals, permission kinds first, then by risk (high first), then oldest first. */
    val approvals: List<ApprovalEntry>,
    /** Waiting sessions without an approval the phone can answer, longest waiting first. */
    val waiting: List<SessionEntry>,
    /** Unread finished turns: failed first, then most recent first. */
    val unread: List<SessionEntry>,
    /** One card per computer: online first, then by name. */
    val computers: List<ComputerSummary>,
    val working: Int,
    val machineCount: Int,
    val onlineMachines: Int,
    val connectingMachines: Int,
    val offlineMachines: Int,
    /** Finished fan-outs waiting for the user to keep a run (cards in "New results"). */
    val fanOutsAwaiting: Int = 0,
) {
    /**
     * What needs the user for an agent to go on: every pending request plus every session waiting for an answer the
     * phone can't give. The same number as the Sessions badge, the shade and the Quick Settings tile.
     */
    val needsYou: Int get() = approvals.size + waiting.size
    val hasNeedsYou: Boolean get() = needsYou > 0

    /** New results to look at, nothing to answer: unread finished or failed turns and finished fan-outs. */
    val fresh: Int get() = unread.size + fanOutsAwaiting

    companion object {
        val Empty = HomeModel(emptyList(), emptyList(), emptyList(), emptyList(), 0, 0, 0, 0, 0)
    }
}

private fun linkRank(link: LinkState): Int = when (link) {
    LinkState.Online -> 0
    LinkState.Connecting -> 1
    LinkState.Unauthorized, LinkState.Error -> 2
    LinkState.Offline -> 3
}

private fun SessionEntry.isActiveNow(): Boolean =
    online && (session.status == SessionStatus.Running || session.status == SessionStatus.Waiting)

/**
 * The chats a computer card lists: what is working or waiting first (most recent first), then
 * the most recently active ones. Statuses of an unreachable computer are stale, so its chats are
 * ordered by recency alone.
 */
internal fun recentChats(sessions: List<SessionEntry>, limit: Int = RecentChatsLimit): List<SessionEntry> =
    sessions
        .sortedWith(
            compareByDescending<SessionEntry> { it.isActiveNow() }
                .thenByDescending { it.session.updatedAt }
                .thenBy { it.session.id },
        )
        .take(limit)

/**
 * The rows a computer card's dropdown shows, in a stable order: rows already on screen ([shown], their keys in order)
 * keep their places while their chats work, wait or finish, so a row never moves under a finger; chats new to the list
 * ([fresh] is the live order) join at the end, and chats that left it go. The full order comes back when the card is
 * shown again (it starts with an empty [shown]).
 */
internal fun stableRecentChats(shown: List<String>, fresh: List<SessionEntry>): List<SessionEntry> {
    if (shown.isEmpty()) return fresh
    val byKey = fresh.associateBy { it.key }
    val kept = shown.mapNotNull { byKey[it] }
    val keptKeys = kept.mapTo(HashSet()) { it.key }
    return kept + fresh.filter { it.key !in keptKeys }
}

/** One item of Home's "Needs you": a request (as a full card or a compact row) or a session waiting elsewhere. */
internal sealed interface NeedsItem {
    val key: String

    data class Request(val entry: ApprovalEntry, val full: Boolean) : NeedsItem {
        override val key: String get() = "a:" + entry.key
    }

    data class Waiting(val entry: SessionEntry) : NeedsItem {
        override val key: String get() = "s:" + entry.key
    }
}

/** How many requests "Needs you" shows as full, answerable cards; the others are compact rows that open the session. */
internal const val HomeFullRequests = 2

/** How many items Home's "Needs you" and "New results" show before "Show all · N more". */
internal const val HomeSectionPreview = 3

/** The first [limit] of [items] unless [showAll], and how many are left out. */
internal fun <T> sectionPreview(items: List<T>, showAll: Boolean, limit: Int = HomeSectionPreview): Pair<List<T>, Int> =
    if (showAll || items.size <= limit) items to 0 else items.take(limit) to items.size - limit

/** "Show all · 4 more", or "Show fewer" once everything is shown. */
internal fun showAllLabel(hidden: Int): String = if (hidden > 0) "Show all · $hidden more" else "Show fewer"

/**
 * What Home's "Needs you" shows: requests (the [fullCards] most urgent as full cards, the rest as rows), then the
 * sessions waiting elsewhere; at most [limit] items unless [showAll]. The second value is how many are left out, so the
 * computers and their recent chats stay within reach however much waits.
 */
internal fun needsYouItems(
    model: HomeModel,
    showAll: Boolean,
    fullCards: Int = HomeFullRequests,
    limit: Int = HomeSectionPreview,
): Pair<List<NeedsItem>, Int> {
    val all = model.approvals.mapIndexed { i, e -> NeedsItem.Request(e, full = i < fullCards) } +
        model.waiting.map { NeedsItem.Waiting(it) }
    return sectionPreview(all, showAll, limit)
}

/**
 * [fanOutsAwaiting] finished fan-outs wait for a choice. Runs of fan-outs shown on Home ([fanOutSessionKeys]) stay out
 * of the unread list, because the fan-out's own card stands for them (approvals and waiting runs still show).
 */
internal fun buildHomeModel(
    machines: List<MachineState>,
    sessions: List<SessionEntry>,
    approvals: List<ApprovalEntry>,
    now: Long,
    fanOutsAwaiting: Int = 0,
    fanOutSessionKeys: Set<String> = emptySet(),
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
            it.online && it.unread && it.key !in approvalSessions && it.key !in fanOutSessionKeys &&
                it.session.status != SessionStatus.Running && it.session.status != SessionStatus.Waiting
        }
        .sortedWith(
            compareBy<SessionEntry>({ if (it.session.status == SessionStatus.Error) 0 else 1 }, { -it.session.updatedAt }),
        )

    val byMachine = sessions.groupBy { it.machineId }

    val computers = machines
        .sortedWith(compareBy<MachineState>({ linkRank(it.link) }, { it.displayName.lowercase() }, { it.id }))
        .map { m ->
            val all = byMachine[m.id].orEmpty()
            ComputerSummary(
                machine = m,
                total = all.size,
                working = all.count { it.online && it.session.status == SessionStatus.Running },
                // Chats that need the user, by the same rule as the computer screen's "Needs you" chip.
                needsYou = all.count { it.needsYou(approvalSessions) },
                fresh = all.count { it.isNewResult(approvalSessions) },
                recent = recentChats(all),
                lastActivity = all.maxOfOrNull { it.session.updatedAt },
                agentsInUse = Agent.entries.filter { agent -> all.any { it.session.agent == agent } },
            )
        }

    return HomeModel(
        approvals = sortedApprovals,
        waiting = waiting,
        unread = unread,
        computers = computers,
        working = sessions.count { it.online && it.session.status == SessionStatus.Running },
        machineCount = machines.size,
        onlineMachines = machines.count { it.link == LinkState.Online },
        connectingMachines = machines.count { it.link == LinkState.Connecting },
        offlineMachines = machines.count { it.link != LinkState.Online && it.link != LinkState.Connecting },
        fanOutsAwaiting = fanOutsAwaiting,
    )
}

/** "2 working · 1 needs you · 3 new", "All quiet", "All computers offline", ... */
internal fun homeSubtitle(model: HomeModel): String {
    if (model.machineCount == 0) return "No computers yet"
    val parts = buildList {
        if (model.working > 0) add("${model.working} working")
        if (model.needsYou > 0) add(if (model.needsYou == 1) "1 needs you" else "${model.needsYou} need you")
        if (model.fresh > 0) add("${model.fresh} new")
        if (model.offlineMachines > 0 && model.onlineMachines > 0) add("${model.offlineMachines} offline")
    }
    return when {
        parts.isNotEmpty() -> parts.joinToString(" · ")
        model.onlineMachines == 0 && model.connectingMachines > 0 -> "Connecting…"
        model.onlineMachines == 0 -> if (model.machineCount == 1) "Your computer is offline" else "All computers offline"
        else -> "All quiet"
    }
}

/**
 * The live line of a computer card: "2 working · 1 needs you", or when nothing is going on
 * "12 chats · last active 3h" (with [lastActive] the relative time of the newest activity).
 */
internal fun computerActivity(summary: ComputerSummary, lastActive: String?): String {
    val live = buildList {
        if (summary.working > 0) add("${summary.working} working")
        if (summary.needsYou > 0) add(if (summary.needsYou == 1) "1 needs you" else "${summary.needsYou} need you")
        if (summary.fresh > 0) add("${summary.fresh} new")
    }
    if (live.isNotEmpty() && summary.machine.online) return live.joinToString(" · ")
    return buildList {
        add(
            when (summary.total) {
                0 -> "No chats yet"
                1 -> "1 chat"
                else -> "${summary.total} chats"
            },
        )
        if (summary.total > 0 && !lastActive.isNullOrEmpty()) {
            add(if (lastActive == "now") "active now" else "last active $lastActive")
        }
    }.joinToString(" · ")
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
