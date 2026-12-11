package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Agent
import com.homycdev.baton.data.protocol.ApprovalKind
import com.homycdev.baton.data.protocol.Decision
import com.homycdev.baton.data.protocol.Risk
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.repo.ApprovalEntry
import com.homycdev.baton.data.store.HistoryLimits
import com.homycdev.baton.data.store.PersistedHistory
import com.homycdev.baton.data.store.prunedHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.logging.Level
import java.util.logging.Logger

/**
 * One answered (or withdrawn) request: what was asked, what was decided, by whom and when. Shown in the Inbox
 * ("You allowed a command · devbox › infra · from a notification"). Stored on this phone, so defaults keep older
 * files readable.
 */
@Serializable
internal data class DecisionRecord(
    val machineId: String,
    val machineName: String = "",
    val approvalId: String,
    val sessionId: String = "",
    val agent: Agent = Agent.Claude,
    val kind: ApprovalKind = ApprovalKind.Tool,
    /** The request's own title ("Run command", "Use WebFetch"). */
    val title: String = "",
    val summary: String = "",
    val risk: Risk = Risk.Medium,
    /** The session when the request was made (for "Computer › project"), reduced to what names it; null when unknown. */
    val session: Session? = null,
    /**
     * allow | allowAlways | deny | cancelled (PROTOCOL §4 `approval.resolved`), or unknown (client-side: settled while
     * the phone was away, see [com.homycdev.baton.data.repo.RepoEvent.ApprovalResolved.UNKNOWN]).
     */
    val decision: String = Decision.DENY,
    /** phone | local | timeout | cancelled | unknown. */
    val resolvedBy: String = "phone",
    /**
     * For allowAlways: the bridge's words for the rule ("Allow edits for this session"), which say whether it lasts for
     * the session or for good. Null in older records (read as "always").
     */
    val alwaysLabel: String? = null,
    /** Answered with a notification action (otherwise in the app, when [resolvedBy] is phone). */
    val viaNotification: Boolean = false,
    val at: Long = 0,
) {
    val key: String get() = "$machineId/$approvalId"
}

/**
 * The answered requests, newest first: the newest [LIMIT], none older than 30 days. The real computers' log is kept on
 * this phone ([attach]: loaded once off the main thread, every change written back off the main thread); demo mode
 * shows a log of its own that is never stored ([setDemo]). A forgotten computer's records go with it.
 *
 * Fed by [EventNotifier] from `approval.resolved`. Notification marks are main-thread only; everything else is
 * thread-safe (the file is read on an I/O thread).
 */
internal object DecisionLog {
    const val LIMIT = 1_000
    const val MAX_AGE_MS = 30 * HistoryLimits.DAY_MS
    val LIMITS = HistoryLimits(LIMIT, MAX_AGE_MS)

    /** How long a "sent from a notification" mark waits for its `approval.resolved`. */
    private const val MARK_TTL_MS = 60_000L

    private val log = Logger.getLogger("BatonDecisions")
    private val lock = Any()

    /** The real computers' records (persisted). */
    private var real: List<DecisionRecord> = emptyList()

    /** Non-null while demo mode is on: its own records, never stored. */
    private var demo: List<DecisionRecord>? = null
    private var history: PersistedHistory<DecisionRecord>? = null

    /** The stored log has been read and merged: from now on every change of the real log is saved. */
    private var loaded = false

    /** Computers forgotten before the stored log was read: their stored records are dropped too. */
    private val forgottenEarly = HashSet<String>()

    /** Current computer names ([renameMachine]), also applied to the stored log when it is read. */
    private val knownNames = HashMap<String, String>()

    private val _records = MutableStateFlow<List<DecisionRecord>>(emptyList())
    val records: StateFlow<List<DecisionRecord>> = _records.asStateFlow()

    /** Approval keys answered from a notification, with the time of the answer. */
    private val notificationMarks = HashMap<String, Long>()

    /**
     * Keeps the real log in [store]: reads it on [scope] (an I/O dispatcher), merges what was recorded meanwhile and
     * saves every change from then on. Returns the loading job.
     */
    fun attach(store: PersistedHistory<DecisionRecord>, scope: CoroutineScope, now: () -> Long = System::currentTimeMillis): Job {
        synchronized(lock) {
            history = store
            loaded = false
        }
        return scope.launch {
            val stored = try {
                store.load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.log(Level.WARNING, "Couldn't read the answered requests", e)
                return@launch
            }
            synchronized(lock) {
                if (history !== store) return@launch
                val kept = stored.filterNot { it.machineId in forgottenEarly }.map { r ->
                    knownNames[r.machineId]?.takeIf { it != r.machineName }?.let { r.copy(machineName = it) } ?: r
                }
                forgottenEarly.clear()
                val merged = (real + kept).distinctBy { it.key }.prunedHistory(now(), LIMITS) { it.at }
                real = merged
                loaded = true
                if (merged != stored) store.save(merged)
                publishLocked()
            }
        }
    }

    /** Demo mode on: show a fresh, unsaved log; off: the real one again (the demo's is dropped). */
    fun setDemo(on: Boolean) {
        synchronized(lock) {
            if (on == (demo != null)) return
            demo = if (on) emptyList() else null
            publishLocked()
        }
    }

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
        val viaNotification = notificationMarks.remove(entry.key) != null
        val record = decisionRecord(entry, decision, resolvedBy, viaNotification, at)
        change { list -> appendRecord(list, record) }
    }

    /** The computer was forgotten: its records go. */
    fun forgetMachine(machineId: String) {
        synchronized(lock) {
            if (demo == null && !loaded) forgottenEarly += machineId
        }
        change { list -> if (list.none { it.machineId == machineId }) list else list.filterNot { it.machineId == machineId } }
    }

    /** The computer's current name: records show it (also those read from disk later). */
    fun renameMachine(machineId: String, name: String) {
        if (name.isBlank()) return
        synchronized(lock) { knownNames[machineId] = name }
        change { list ->
            if (list.none { it.machineId == machineId && it.machineName != name }) list
            else list.map { if (it.machineId == machineId) it.copy(machineName = name) else it }
        }
    }

    /** Empties the log shown now (and its file, for the real one). */
    fun clear() {
        notificationMarks.clear()
        change { emptyList() }
    }

    /** Back to a detached, empty log (tests). */
    internal fun resetForTest() {
        synchronized(lock) {
            notificationMarks.clear()
            history = null
            loaded = false
            real = emptyList()
            demo = null
            forgottenEarly.clear()
            knownNames.clear()
            publishLocked()
        }
    }

    /** Applies [transform] to the log shown now; a changed real log is saved (once its file was read). */
    private inline fun change(transform: (List<DecisionRecord>) -> List<DecisionRecord>) {
        synchronized(lock) {
            val d = demo
            if (d != null) {
                val updated = transform(d)
                if (updated === d) return
                demo = updated
            } else {
                val updated = transform(real)
                if (updated === real) return
                real = updated
                if (loaded) history?.save(updated)
            }
            publishLocked()
        }
    }

    private fun publishLocked() {
        _records.value = demo ?: real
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
        session = entry.session?.let(::namingPart),
        decision = decision.ifBlank { Decision.DENY },
        resolvedBy = resolvedBy.ifBlank { "phone" },
        alwaysLabel = a.alwaysLabel?.takeIf { decision == Decision.ALLOW_ALWAYS && it.isNotBlank() },
        viaNotification = viaNotification && resolvedBy == "phone",
        at = at,
    )
}

/** What a record needs of its session to name it ("Computer › project"); the rest would only bloat the stored log. */
private fun namingPart(s: Session): Session = Session(
    id = s.id,
    agent = s.agent,
    title = s.title,
    cwd = s.cwd,
    projectName = s.projectName,
    group = s.group,
    worktree = s.worktree,
)

/**
 * Newest first, one record per request (a repeated `approval.resolved` replaces the earlier one), at most [limit],
 * none older than [maxAgeMs] before the new record.
 */
internal fun appendRecord(
    list: List<DecisionRecord>,
    record: DecisionRecord,
    limit: Int = DecisionLog.LIMIT,
    maxAgeMs: Long = DecisionLog.MAX_AGE_MS,
): List<DecisionRecord> =
    (listOf(record) + list.filterNot { it.key == record.key })
        .filter { record.at - it.at <= maxAgeMs }
        .take(limit)
