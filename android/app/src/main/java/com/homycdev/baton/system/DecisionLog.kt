package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * One answered (or withdrawn) request: what was asked, what was decided, by whom and when. Shown in the Inbox
 * ("You allowed a command · devbox › infra · from a notification").
 */
internal data class DecisionRecord(
    val machineId: String,
    val machineName: String,
    val approvalId: String,
    val sessionId: String,
    val agent: Agent,
    val kind: ApprovalKind,
    /** The request's own title ("Run command", "Use WebFetch"). */
    val title: String,
    val summary: String,
    val risk: Risk,
    /** The session when the request was made (for "Computer › project"); null when unknown. */
    val session: Session?,
    /** allow | allowAlways | deny | cancelled (PROTOCOL §4 `approval.resolved`). */
    val decision: String,
    /** phone | local | timeout | cancelled. */
    val resolvedBy: String,
    /** Answered with a notification action (otherwise in the app, when [resolvedBy] is phone). */
    val viaNotification: Boolean,
    val at: Long,
) {
    val key: String get() = "$machineId/$approvalId"
}

/**
 * The requests answered while Baton runs, newest first, at most [LIMIT]. Kept in memory for the process lifetime,
 * like the repository's notices, and cleared when the repository changes (demo on or off).
 *
 * A stand-in until the repository keeps a persisted decision log: the Inbox only needs a list of [DecisionRecord].
 * Fed by [EventNotifier] from `approval.resolved`; main thread only.
 */
internal object DecisionLog {
    const val LIMIT = 200

    /** How long a "sent from a notification" mark waits for its `approval.resolved`. */
    private const val MARK_TTL_MS = 60_000L

    private val _records = MutableStateFlow<List<DecisionRecord>>(emptyList())
    val records: StateFlow<List<DecisionRecord>> = _records.asStateFlow()

    /** Approval keys answered from a notification, with the time of the answer. */
    private val notificationMarks = HashMap<String, Long>()

    /** Call before answering [key] from a notification, so its record says so. */
    fun markNotificationAnswer(key: String, now: Long = System.currentTimeMillis()) {
        notificationMarks.entries.removeAll { now - it.value > MARK_TTL_MS }
        notificationMarks[key] = now
    }

    /** The notification answer for [key] failed: forget the mark. */
    fun unmarkNotificationAnswer(key: String) {
        notificationMarks.remove(key)
    }

    fun record(entry: ApprovalEntry, decision: String, resolvedBy: String, at: Long = System.currentTimeMillis()) {
        val key = entry.key
        val viaNotification = notificationMarks.remove(key) != null
        val record = decisionRecord(entry, decision, resolvedBy, viaNotification, at)
        _records.update { list -> appendRecord(list, record) }
    }

    fun clear() {
        notificationMarks.clear()
        _records.value = emptyList()
    }
}

internal fun decisionRecord(
    entry: ApprovalEntry,
    decision: String,
    resolvedBy: String,
    viaNotification: Boolean,
    at: Long,
): DecisionRecord {
    val a = entry.approval
    return DecisionRecord(
        machineId = entry.machineId,
        machineName = entry.machineName,
        approvalId = a.id,
        sessionId = a.sessionId,
        agent = a.agent,
        kind = a.kind,
        title = a.title,
        summary = a.summary,
        risk = a.risk,
        session = entry.session,
        decision = decision.ifBlank { Decision.DENY },
        resolvedBy = resolvedBy.ifBlank { "phone" },
        viaNotification = viaNotification && resolvedBy == "phone",
        at = at,
    )
}

/** Newest first, one record per request (a repeated `approval.resolved` replaces the earlier one), capped. */
internal fun appendRecord(list: List<DecisionRecord>, record: DecisionRecord, limit: Int = DecisionLog.LIMIT): List<DecisionRecord> =
    (listOf(record) + list.filterNot { it.key == record.key }).take(limit)
