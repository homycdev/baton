package com.homycdev.baton.ui.screens.inbox

import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.repo.InboxEntry
import com.homycdev.baton.data.repo.RepoEvent
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.system.DecisionRecord
import com.homycdev.baton.ui.screens.computer.projectNameOf
import com.homycdev.baton.ui.screens.session.RuleScope
import com.homycdev.baton.ui.screens.session.SessionText
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/*
 * Pure model of the Inbox (docs/DESIGN.md §8): what happened, grouped by day, plus a compact view of what is
 * waiting. No Android or Compose types, so it is covered by plain JVM unit tests.
 *
 * History comes from two lists, both kept on this phone across restarts: the repository's notices and the answered
 * requests ([DecisionRecord], system/DecisionLog).
 */

/** How a request ended, from the phone's point of view. */
internal enum class DecisionOutcome {
    Allowed, AllowedAlways, AllowedForSession, Denied, Answered, Dismissed, Approved, ApprovedAutoEdit, KeptPlanning,
    AnsweredElsewhere, TimedOut, Withdrawn,

    /** No longer pending, and the phone can't know how it ended (settled while it was away, or `not_found`). */
    Settled,
}

internal sealed interface InboxRow {
    /** Stable list key, unique across kinds. */
    val key: String
    val at: Long
    val machineId: String
    val sessionId: String?

    data class Notice(
        override val key: String,
        val entry: InboxEntry,
        /** The notice title without a trailing " · project" (the project has its own line). */
        val headline: String,
        val project: String?,
        val unread: Boolean,
        override val at: Long,
    ) : InboxRow {
        override val machineId: String get() = entry.machineId
        override val sessionId: String? get() = entry.notice.sessionId
    }

    data class Decision(
        override val key: String,
        val record: DecisionRecord,
        val outcome: DecisionOutcome,
        val headline: String,
        val project: String?,
        override val at: Long,
    ) : InboxRow {
        override val machineId: String get() = record.machineId
        override val sessionId: String? get() = record.sessionId
    }
}

/** One day of history: "Today", "Yesterday", "Tuesday", "Mon, Dec 1". */
internal data class InboxDay(val key: String, val title: String, val rows: List<InboxRow>)

internal fun noticeRowKey(entry: InboxEntry): String = "n:${entry.machineId}/${entry.notice.id}"

internal fun decisionRowKey(record: DecisionRecord): String = "d:${record.key}"

/**
 * Splits a notice title like "Claude finished · landing" into the headline ("Claude finished") and the project,
 * when the project is known ([knownProject], from the session) or the notice belongs to a session and its title
 * ends in " · name". Titles without that ending are kept whole.
 */
internal fun splitNoticeTitle(title: String, knownProject: String?, hasSession: Boolean): Pair<String, String?> {
    val clean = title.trim()
    val cut = clean.lastIndexOf(" · ")
    val suffix = if (cut > 0) clean.substring(cut + 3).trim() else null
    val head = if (cut > 0) clean.substring(0, cut).trim() else clean
    return when {
        knownProject != null && suffix != null && suffix.equals(knownProject, ignoreCase = true) -> head to knownProject
        knownProject != null -> clean to knownProject
        hasSession && !suffix.isNullOrEmpty() && head.isNotEmpty() -> head to suffix
        else -> clean to null
    }
}

/**
 * What a resolved request means for the user, from the decision and who made it. [alwaysLabel] (the bridge's words for
 * an allowAlways rule) tells a rule for this session from one for good.
 */
internal fun decisionOutcome(kind: ApprovalKind, decision: String, resolvedBy: String, alwaysLabel: String? = null): DecisionOutcome = when {
    resolvedBy == RepoEvent.ApprovalResolved.UNKNOWN || decision == RepoEvent.ApprovalResolved.UNKNOWN -> DecisionOutcome.Settled
    resolvedBy == "timeout" -> DecisionOutcome.TimedOut
    resolvedBy == "cancelled" || decision == "cancelled" -> DecisionOutcome.Withdrawn
    resolvedBy == "local" -> DecisionOutcome.AnsweredElsewhere
    kind == ApprovalKind.Question -> if (decision == Decision.DENY) DecisionOutcome.Dismissed else DecisionOutcome.Answered
    kind == ApprovalKind.Plan -> when (decision) {
        Decision.DENY -> DecisionOutcome.KeptPlanning
        Decision.ALLOW_ALWAYS -> DecisionOutcome.ApprovedAutoEdit
        else -> DecisionOutcome.Approved
    }
    decision == Decision.ALLOW_ALWAYS ->
        if (SessionText.ruleScope(alwaysLabel) == RuleScope.Session) DecisionOutcome.AllowedForSession else DecisionOutcome.AllowedAlways
    decision == Decision.DENY -> DecisionOutcome.Denied
    else -> DecisionOutcome.Allowed
}

/** "a command", "an edit to auth.ts", "WebFetch", "more access", "a question", "a plan". */
internal fun requestNoun(kind: ApprovalKind, title: String, summary: String): String = when (kind) {
    ApprovalKind.Command -> "a command"
    ApprovalKind.Edit -> {
        val file = summary.trim().trimEnd('/').substringAfterLast('/')
        if (file.isBlank() || file.contains(' ') || file.length > 40) "an edit" else "an edit to $file"
    }
    ApprovalKind.Tool -> {
        val t = title.trim()
        val name = if (t.startsWith("Use ", ignoreCase = true)) t.substring(4).trim() else ""
        name.takeIf { it.isNotEmpty() && it.length <= 32 && !it.contains(' ') } ?: "a tool"
    }
    ApprovalKind.Permissions -> "more access"
    ApprovalKind.Question -> "a question"
    ApprovalKind.Plan -> "a plan"
}

/** The row title: who decided what ("You allowed a command", "Allowed on Studio", "No answer in time"). */
internal fun decisionHeadline(record: DecisionRecord, outcome: DecisionOutcome = outcomeOf(record)): String {
    val noun = requestNoun(record.kind, record.title, record.summary)
    val machine = record.machineName.ifBlank { "the computer" }
    return when (outcome) {
        DecisionOutcome.Allowed -> "You allowed $noun"
        DecisionOutcome.AllowedAlways -> "You always allowed $noun"
        DecisionOutcome.AllowedForSession -> "You allowed $noun for this session"
        DecisionOutcome.Denied -> "You denied $noun"
        DecisionOutcome.Answered -> "You answered $noun"
        DecisionOutcome.Dismissed -> "You dismissed $noun"
        DecisionOutcome.Approved -> "You approved $noun"
        DecisionOutcome.ApprovedAutoEdit -> "You approved $noun with auto-edit"
        DecisionOutcome.KeptPlanning -> "You sent $noun back"
        DecisionOutcome.AnsweredElsewhere -> when (record.decision) {
            Decision.DENY -> "Denied on $machine"
            "cancelled" -> "Answered on $machine"
            else -> if (record.kind == ApprovalKind.Question || record.kind == ApprovalKind.Plan) "Answered on $machine"
            else "Allowed on $machine"
        }
        DecisionOutcome.TimedOut -> "No answer in time"
        DecisionOutcome.Withdrawn -> "${record.agent.displayName} withdrew $noun"
        DecisionOutcome.Settled -> "${noun.replaceFirstChar { it.uppercase() }} was settled without Baton"
    }
}

/** Where the decision came from, for the row's last line; null when there is nothing to add. */
internal fun decisionSource(record: DecisionRecord, outcome: DecisionOutcome = outcomeOf(record)): String? = when (outcome) {
    DecisionOutcome.AnsweredElsewhere, DecisionOutcome.TimedOut, DecisionOutcome.Withdrawn -> null
    // The phone wasn't there to see it: say what it may have been, without guessing.
    DecisionOutcome.Settled -> "Answered elsewhere, expired or withdrawn"
    else -> if (record.viaNotification) "From a notification" else "In Baton"
}

internal fun outcomeOf(record: DecisionRecord): DecisionOutcome =
    decisionOutcome(record.kind, record.decision, record.resolvedBy, record.alwaysLabel)

/**
 * All history rows, newest first: notices (with their project from the live session list when it is known) and
 * answered requests.
 */
internal fun buildInboxRows(
    notices: List<InboxEntry>,
    decisions: List<DecisionRecord>,
    sessions: List<SessionEntry>,
    freshKeys: Set<String> = emptySet(),
): List<InboxRow> {
    val byKey = sessions.associateBy { it.key }
    val noticeRows = notices.map { e ->
        val sid = e.notice.sessionId
        val session = sid?.let { byKey["${e.machineId}/$it"]?.session }
        val (headline, project) = splitNoticeTitle(
            title = e.notice.title,
            knownProject = session?.let(::projectNameOf),
            hasSession = sid != null,
        )
        val key = noticeRowKey(e)
        InboxRow.Notice(
            key = key,
            entry = e,
            headline = headline,
            project = project,
            unread = !e.read || key in freshKeys,
            at = e.notice.ts,
        )
    }
    val decisionRows = decisions.map { r ->
        val outcome = outcomeOf(r)
        val session: Session? = byKey["${r.machineId}/${r.sessionId}"]?.session ?: r.session
        InboxRow.Decision(
            key = decisionRowKey(r),
            record = r,
            outcome = outcome,
            headline = decisionHeadline(r, outcome),
            project = session?.let(::projectNameOf),
            at = r.at,
        )
    }
    return (noticeRows + decisionRows)
        .distinctBy { it.key }
        .sortedWith(compareByDescending<InboxRow> { it.at }.thenBy { it.key })
}

/** Groups rows (newest first) into days, newest day first. */
internal fun groupByDay(
    rows: List<InboxRow>,
    now: Long,
    zone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
): List<InboxDay> {
    if (rows.isEmpty()) return emptyList()
    val today = startOfDay(now, zone)
    return rows
        .groupBy { startOfDay(it.at.coerceAtLeast(0), zone) }
        .toSortedMap(compareByDescending { it })
        .map { (day, list) -> InboxDay(key = "day:$day", title = dayTitle(day, today, zone, locale), rows = list) }
}

/** "Today", "Yesterday", a weekday within the last week, "Mon, Dec 1" this year, "Dec 1, 2025" before. */
internal fun dayTitle(dayStart: Long, todayStart: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String {
    val days = daysBetween(dayStart, todayStart, zone)
    fun format(pattern: String) = SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(Date(dayStart))
    return when {
        days == 0 -> "Today"
        days == 1 -> "Yesterday"
        days in 2..6 -> format("EEEE")
        days < 0 -> format("EEE, MMM d")
        sameYear(dayStart, todayStart, zone) -> format("EEE, MMM d")
        else -> format("MMM d, yyyy")
    }
}

internal fun startOfDay(at: Long, zone: TimeZone = TimeZone.getDefault()): Long = Calendar.getInstance(zone).apply {
    timeInMillis = at
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** Whole calendar days from [from] to [to] (both day starts); daylight saving changes don't skew it. */
private fun daysBetween(from: Long, to: Long, zone: TimeZone): Int {
    val a = Calendar.getInstance(zone).apply { timeInMillis = from }
    val b = Calendar.getInstance(zone).apply { timeInMillis = to }
    if (a.after(b)) return -1
    var days = 0
    while (a.get(Calendar.YEAR) != b.get(Calendar.YEAR) || a.get(Calendar.DAY_OF_YEAR) != b.get(Calendar.DAY_OF_YEAR)) {
        a.add(Calendar.DAY_OF_YEAR, 1)
        days++
        if (days > 7) return days // only "within a week" matters
    }
    return days
}

private fun sameYear(a: Long, b: Long, zone: TimeZone): Boolean =
    Calendar.getInstance(zone).apply { timeInMillis = a }.get(Calendar.YEAR) ==
        Calendar.getInstance(zone).apply { timeInMillis = b }.get(Calendar.YEAR)

/** The Inbox subtitle: "3 waiting · 2 new", "1 request waiting", "2 new", "Up to date", "Nothing yet". */
internal fun inboxSubtitle(waiting: Int, fresh: Int, hasHistory: Boolean): String = when {
    waiting > 0 && fresh > 0 -> "$waiting waiting · $fresh new"
    waiting > 0 -> if (waiting == 1) "1 request waiting" else "$waiting requests waiting"
    fresh > 0 -> "$fresh new"
    !hasHistory -> "Nothing yet"
    else -> "Up to date"
}

/**
 * Every unread notice has been on screen. (The Inbox marks each notice read as it is seen; notices further down stay
 * unread until the user scrolls to them.)
 */
internal fun allUnreadSeen(unreadKeys: Set<String>, seenKeys: Set<String>): Boolean =
    unreadKeys.isNotEmpty() && seenKeys.containsAll(unreadKeys)

/** At least half of an item (or all of it, if it is taller than the list) is inside the viewport: it counts as seen. */
internal fun mostlyVisible(offset: Int, size: Int, viewportStart: Int, viewportEnd: Int): Boolean {
    if (size <= 0) return false
    val shown = minOf(offset + size, viewportEnd) - maxOf(offset, viewportStart)
    val needed = minOf(size, viewportEnd - viewportStart) / 2
    return shown > 0 && shown >= needed
}

/** The waiting requests the Inbox lists before "+N more", oldest first like Home. */
internal const val WaitingPreviewLimit = 3

internal fun waitingPreview(approvals: List<ApprovalEntry>, limit: Int = WaitingPreviewLimit): Pair<List<ApprovalEntry>, Int> {
    val sorted = approvals.sortedWith(compareBy<ApprovalEntry> { it.approval.createdAt }.thenBy { it.key })
    return sorted.take(limit) to (sorted.size - limit).coerceAtLeast(0)
}
