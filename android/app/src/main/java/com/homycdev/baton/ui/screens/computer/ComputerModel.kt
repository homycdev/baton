package com.homycdev.baton.ui.screens.computer

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.LinkState
import com.homycdev.baton.data.repo.MachineState
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.ui.screens.machines.isIdentityError
import com.homycdev.baton.ui.screens.machines.offlineSince
import com.homycdev.baton.ui.screens.machines.onlineText
import com.homycdev.baton.ui.screens.machines.routeLabel

/*
 * Pure model for the computer screen: chats of one computer, filtered, searched and grouped by
 * project (the folder each chat runs in). No Android or Compose types, so it is covered by plain
 * JVM unit tests.
 */

internal enum class ChatFilter(val label: String) {
    All("All"),
    NeedsYou("Needs you"),
    Working("Working"),
    Claude("Claude"),
    Codex("Codex"),
}

/** Key of the bucket for chats that don't belong to a folder. */
internal const val OtherProjectKey = "\u0000other"

/** History older than this sits behind "Show older". */
internal const val RecentWindowMs: Long = 24L * 60 * 60 * 1000

/** The chats of one project (folder) on one computer. */
internal data class ProjectGroup(
    /** Stable key: the normalised folder path, "name:<project>" without a path, or [OtherProjectKey]. */
    val key: String,
    /** "baton", "Home" for the home folder, "Other" for chats without a folder. */
    val name: String,
    /** The folder on the computer (null for "Other" and for chats that only report a project name). */
    val path: String?,
    /** Every matching chat, newest first. */
    val sessions: List<SessionEntry>,
    /** Live chats and chats from the last 24 h, newest first. */
    val recent: List<SessionEntry>,
    /** Ended chats older than 24 h, newest first. */
    val older: List<SessionEntry>,
    /** Newest activity in the group (epoch ms). */
    val lastActivity: Long,
    val working: Int,
    val needsYou: Int,
    /** Chats with a new result (a turn that finished or failed since the user last looked). */
    val fresh: Int = 0,
) {
    val isOther: Boolean get() = key == OtherProjectKey
    val count: Int get() = sessions.size

    /** Sections open by themselves when something happened in the last day. */
    val defaultExpanded: Boolean get() = recent.isNotEmpty()
}

/** Counts shown on the filter chips. */
internal data class ChatCounts(
    val all: Int = 0,
    val needsYou: Int = 0,
    val working: Int = 0,
    val claude: Int = 0,
    val codex: Int = 0,
) {
    operator fun get(filter: ChatFilter): Int = when (filter) {
        ChatFilter.All -> all
        ChatFilter.NeedsYou -> needsYou
        ChatFilter.Working -> working
        ChatFilter.Claude -> claude
        ChatFilter.Codex -> codex
    }
}

private val HomeFolder = Regex("""^(/Users/[^/]+|/home/[^/]+|/root|[A-Za-z]:\\Users\\[^\\]+)$""")

private fun normalisedPath(path: String): String {
    val trimmed = path.trim()
    val stripped = trimmed.trimEnd('/', '\\')
    return when {
        stripped.isEmpty() && trimmed.isNotEmpty() -> trimmed.take(1) // "/" stays "/"
        Regex("^[A-Za-z]:$").matches(stripped) -> "$stripped\\"
        else -> stripped
    }
}

/** True for a user's home folder ("/Users/me", "/home/me", "C:\Users\me"). */
internal fun isHomeFolder(path: String): Boolean = HomeFolder.matches(normalisedPath(path))

/** The repository of an isolated fan-out run (it works in `~/.baton/worktrees/...`), if any. */
private fun worktreeRepo(session: Session): String? =
    session.worktree?.repoPath?.let(::normalisedPath)?.takeIf { it.isNotEmpty() }

private fun lastSegment(path: String): String =
    path.substringAfterLast('/').substringAfterLast('\\').ifEmpty { path }

/**
 * Which project bucket a chat belongs to (see [ProjectGroup.key]): its folder, or for a fan-out
 * run in a git worktree the repository it was made from, so all runs of a project stay together.
 */
internal fun projectKeyOf(session: Session): String {
    worktreeRepo(session)?.let { return it }
    val cwd = normalisedPath(session.cwd)
    if (cwd.isNotEmpty()) return cwd
    val name = session.projectName.trim()
    return if (name.isNotEmpty()) "name:$name" else OtherProjectKey
}

/** The name a chat's project is shown with: the project, "Home" for the home folder, or null. */
internal fun projectNameOf(session: Session): String? {
    worktreeRepo(session)?.let { repo -> return if (isHomeFolder(repo)) "Home" else lastSegment(repo) }
    val cwd = normalisedPath(session.cwd)
    if (cwd.isNotEmpty() && isHomeFolder(cwd)) return "Home"
    session.projectName.trim().takeIf { it.isNotEmpty() }?.let { return it }
    if (cwd.isEmpty()) return null
    return lastSegment(cwd)
}

/** Live on the computer right now (not history, and the computer is reachable). */
internal val SessionEntry.isLive: Boolean
    get() = online && session.status != SessionStatus.Ended && session.control != Control.History

internal val SessionEntry.isWorking: Boolean
    get() = online && session.status == SessionStatus.Running

/**
 * Needs the user for its agent to go on: a pending request, or a session waiting for an answer the phone can't give
 * (a prompt in a terminal). "Need you" means this everywhere: Home, the Sessions badge, computer cards, project
 * sections, the shade and the Quick Settings tile (docs/DESIGN.md §8, §9).
 */
internal fun SessionEntry.needsYou(approvalSessionKeys: Set<String>): Boolean {
    if (key in approvalSessionKeys) return true
    return online && session.status == SessionStatus.Waiting
}

/**
 * A turn that finished (or failed) since the user last looked: something new to read, not to answer ("2 new"). Never
 * counted as "need you".
 */
internal fun SessionEntry.isNewResult(approvalSessionKeys: Set<String>): Boolean =
    online && unread && key !in approvalSessionKeys &&
        session.status != SessionStatus.Running && session.status != SessionStatus.Waiting

/** Worth emphasis in a list: it needs the user, or has a new result. */
internal fun SessionEntry.wantsAttention(approvalSessionKeys: Set<String>): Boolean =
    needsYou(approvalSessionKeys) || isNewResult(approvalSessionKeys)

internal fun SessionEntry.isOlderHistory(now: Long): Boolean =
    (session.status == SessionStatus.Ended || session.control == Control.History) &&
        now - session.updatedAt > RecentWindowMs

internal fun SessionEntry.matches(filter: ChatFilter, approvalSessionKeys: Set<String>): Boolean = when (filter) {
    ChatFilter.All -> true
    ChatFilter.NeedsYou -> needsYou(approvalSessionKeys)
    ChatFilter.Working -> isWorking
    ChatFilter.Claude -> session.agent == Agent.Claude
    ChatFilter.Codex -> session.agent == Agent.Codex
}

/**
 * Every word of [query] must appear in the chat's title, project, folder, branch or last activity
 * (case-insensitive). A blank query matches everything.
 */
internal fun SessionEntry.matchesQuery(query: String): Boolean {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return true
    val s = session
    val haystack = listOfNotNull(
        s.title,
        s.projectName,
        projectNameOf(s),
        s.cwd,
        s.gitBranch,
        s.lastActivity,
    ).joinToString("\n")
    return words.all { haystack.contains(it, ignoreCase = true) }
}

internal fun chatCounts(sessions: List<SessionEntry>, approvalSessionKeys: Set<String>): ChatCounts {
    var needsYou = 0
    var working = 0
    var claude = 0
    var codex = 0
    for (e in sessions) {
        if (e.needsYou(approvalSessionKeys)) needsYou++
        if (e.isWorking) working++
        when (e.session.agent) {
            Agent.Claude -> claude++
            Agent.Codex -> codex++
        }
    }
    return ChatCounts(all = sessions.size, needsYou = needsYou, working = working, claude = claude, codex = codex)
}

private val NewestFirst: Comparator<SessionEntry> =
    compareByDescending<SessionEntry> { it.session.updatedAt }.thenBy { it.session.id }

/**
 * Groups one computer's chats by project. Groups are sorted by their newest activity ("Other"
 * last); chats inside a group newest first. Empty groups (after [filter] and [query]) are left out.
 */
internal fun buildProjectGroups(
    sessions: List<SessionEntry>,
    approvalSessionKeys: Set<String>,
    filter: ChatFilter,
    query: String,
    now: Long,
): List<ProjectGroup> {
    val matching = sessions.filter { it.matches(filter, approvalSessionKeys) && it.matchesQuery(query) }
    val byKey = LinkedHashMap<String, MutableList<SessionEntry>>()
    for (e in matching) byKey.getOrPut(projectKeyOf(e.session)) { mutableListOf() }.add(e)
    return byKey.map { (key, list) ->
        val sorted = list.sortedWith(NewestFirst)
        val (older, recent) = sorted.partition { it.isOlderHistory(now) }
        val newest = sorted.first().session
        ProjectGroup(
            key = key,
            name = if (key == OtherProjectKey) "Other" else projectNameOf(newest) ?: "Other",
            path = if (key == OtherProjectKey || key.startsWith("name:")) null else key,
            sessions = sorted,
            recent = recent,
            older = older,
            lastActivity = newest.updatedAt,
            working = sorted.count { it.isWorking },
            needsYou = sorted.count { it.needsYou(approvalSessionKeys) },
            fresh = sorted.count { it.isNewResult(approvalSessionKeys) },
        )
    }.sortedWith(
        compareBy<ProjectGroup> { if (it.isOther) 1 else 0 }
            .thenByDescending { it.lastActivity }
            .thenBy { it.name.lowercase() }
            .thenBy { it.key },
    )
}

/**
 * The chats a project section shows: recent ones, plus older history when [showOlder]; a section
 * without recent chats shows its history right away. [narrowed] (a filter or search is active)
 * shows every match.
 */
internal fun visibleChats(group: ProjectGroup, showOlder: Boolean, narrowed: Boolean): List<SessionEntry> = when {
    narrowed -> group.sessions
    group.recent.isEmpty() -> group.older
    showOlder -> group.recent + group.older
    else -> group.recent
}

/** Whether a section offers "Show older" (only when it also has recent chats). */
internal fun offersShowOlder(group: ProjectGroup, narrowed: Boolean): Boolean =
    !narrowed && group.recent.isNotEmpty() && group.older.isNotEmpty()

/** "3 chats · 2 working", "1 chat", "4 chats · 1 needs you · 2 new". */
internal fun projectSummary(group: ProjectGroup): String = buildList {
    add(if (group.count == 1) "1 chat" else "${group.count} chats")
    if (group.working > 0) add("${group.working} working")
    if (group.needsYou > 0) add(if (group.needsYou == 1) "1 needs you" else "${group.needsYou} need you")
    if (group.fresh > 0) add("${group.fresh} new")
}.joinToString(" · ")

// ------------------------------------------------------------------------------------ names

internal const val ComputerNameMaxLength = 64

/** What the rename field holds right now. */
internal sealed interface NameCheck {
    /** [name] is ready to send. */
    data class Ok(val name: String) : NameCheck
    data object Empty : NameCheck
    data object Unchanged : NameCheck
    data class TooLong(val length: Int) : NameCheck
}

/**
 * Collapses runs of whitespace (pasted newlines, tabs) into single spaces, drops other control
 * characters and trims, as the bridge does (`machine.rename`, docs/PROTOCOL.md).
 */
internal fun normaliseComputerName(input: String): String =
    input.replace(Regex("\\s+"), " ").filterNot { it.isISOControl() }.trim()

/** Length in characters as people count them (an emoji is one, not two UTF-16 units). */
internal fun nameLength(name: String): Int = name.codePointCount(0, name.length)

/** Validates a new computer name: 1..[ComputerNameMaxLength] characters and different from [current]. */
internal fun checkComputerName(input: String, current: String): NameCheck {
    val name = normaliseComputerName(input)
    val length = nameLength(name)
    return when {
        length == 0 -> NameCheck.Empty
        length > ComputerNameMaxLength -> NameCheck.TooLong(length)
        name == current.trim() -> NameCheck.Unchanged
        else -> NameCheck.Ok(name)
    }
}

/** "Use Studio’s own name": the button that restores the name the computer itself reports. */
internal fun ownNameLabel(current: String): String = "Use ${current.trim().ifEmpty { "the computer" }}’s own name"

// ------------------------------------------------------------------------------------- link

/** The computer screen's subtitle: "Online · 7 ms · LAN", "Offline since 14:02", ... */
internal fun computerSubtitle(state: MachineState, now: Long): String = when (state.link) {
    LinkState.Online -> onlineText(state.latencyMs, routeLabel(state.activeHost))
    LinkState.Connecting -> "Connecting…"
    LinkState.Offline -> offlineSince(state.lastSeen, now)
    LinkState.Unauthorized -> "This phone was removed"
    LinkState.Error -> if (isIdentityError(state.error)) "Identity changed" else "Can't connect"
}
