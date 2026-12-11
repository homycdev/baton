package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.repo.fanOutGroups
import com.homycdev.baton.data.store.HistoryLimits
import com.homycdev.baton.data.store.prunedHistory
import kotlinx.serialization.Serializable

/** A fan-out whose "pick the best" notification was handled (posted, or not needed), stored so it happens once. */
@Serializable
internal data class NotifiedFanOut(
    val groupId: String,
    val at: Long = 0,
    /** A notification was actually posted (it was not skipped: on screen, decided, notifications off). */
    val posted: Boolean = false,
)

/** A fan-out (PROTOCOL §6) whose runs have all finished: what its notification says. */
internal data class FinishedFanOut(
    val groupId: String,
    /** The prompt's first line, when the runs carry it. */
    val label: String?,
    /** One session per run (a take-over fork counts once), by run number. */
    val runs: List<SessionEntry>,
) {
    val done: Int get() = runs.count { it.session.status == SessionStatus.Idle }
    val failed: Int get() = runs.count { it.session.status == SessionStatus.Error }

    /** Stopped, or ended without a live process. */
    val stopped: Int get() = runs.size - done - failed
}

/**
 * When a fan-out's "N runs finished · pick the best" notification is due: every run of the group (sessions sharing
 * `group.id`, on any computer) has stopped working — none is running or waiting — after this process saw at least one
 * of them working live. State restored from the cache after a restart never counts as working, so old fan-outs are
 * never announced; a run on an unreachable computer still counts with its last known state. Once per group: the
 * groups handled are kept (and stored by the caller), whether or not a notification was posted.
 *
 * Pure; confined to the caller's thread (main).
 */
internal class FanOutFinishWatch {
    /** Groups seen with a run working live, not finished yet. */
    private val armed = HashSet<String>()
    private val notified = LinkedHashMap<String, NotifiedFanOut>()

    /** Groups handled in an earlier run of the app. */
    fun restore(records: Collection<NotifiedFanOut>) {
        for (r in records) notified.putIfAbsent(r.groupId, r)
        armed.removeAll(notified.keys)
    }

    /** Feed every new session list; returns the fan-outs that have just finished (not yet handled). */
    fun update(sessions: List<SessionEntry>): List<FinishedFanOut> {
        val groups = sessions.fanOutGroups()
        val present = HashSet<String>(groups.size * 2)
        val finished = ArrayList<FinishedFanOut>()
        for (group in groups) {
            present += group.id
            if (group.id in notified) continue
            val runs = oneSessionPerRun(group.runs)
            if (runs.size < MIN_RUNS) continue
            val working = runs.filter { it.session.status.working }
            when {
                working.any { it.online } -> armed += group.id
                working.isEmpty() && armed.remove(group.id) -> finished += FinishedFanOut(group.id, group.label, runs)
            }
        }
        armed.retainAll(present)
        return finished
    }

    /** The fan-out's notification was handled at [at]; [posted] = a notification is in the shade. */
    fun markNotified(groupId: String, at: Long, posted: Boolean) {
        armed -= groupId
        notified.remove(groupId)
        notified[groupId] = NotifiedFanOut(groupId, at, posted)
        if (notified.size > LIMITS.maxCount) notified.remove(notified.keys.first())
    }

    /** The group's notification was posted less than [windowMs] ago: it stands for its runs' own notices. */
    fun postedRecently(groupId: String, now: Long, windowMs: Long = COVER_WINDOW_MS): Boolean {
        val r = notified[groupId] ?: return false
        return r.posted && now - r.at in 0..windowMs
    }

    /** Groups whose notification was posted (it may still be in the shade). */
    fun postedGroups(): List<String> = notified.values.filter { it.posted }.map { it.groupId }

    /** What to store: the newest [LIMITS] records. */
    fun records(now: Long): List<NotifiedFanOut> = notified.values.toList().prunedHistory(now, LIMITS) { it.at }

    companion object {
        /** A "fan-out" of one run has nothing to compare. */
        const val MIN_RUNS = 2

        /** A run's own finished / failed notice arriving this soon after its group's notification is left out. */
        const val COVER_WINDOW_MS = 60_000L

        val LIMITS = HistoryLimits(maxCount = 500, maxAgeMs = 30 * HistoryLimits.DAY_MS)

        private val SessionStatus.working: Boolean
            get() = this == SessionStatus.Running || this == SessionStatus.Waiting

        private val ControlRank = mapOf(Control.Managed to 0, Control.Observed to 1, Control.History to 2)

        /**
         * A take-over fork hands its run to a new session (PROTOCOL §6), so two sessions can claim one run number:
         * managed beats observed beats history, then the newest.
         */
        fun oneSessionPerRun(runs: List<SessionEntry>): List<SessionEntry> =
            runs.groupBy { it.session.group?.index ?: -1 }
                .toSortedMap()
                .values
                .map { claims ->
                    claims.minWith(
                        compareBy<SessionEntry> { ControlRank[it.session.control] ?: 3 }.thenByDescending { it.session.updatedAt },
                    )
                }
    }
}
