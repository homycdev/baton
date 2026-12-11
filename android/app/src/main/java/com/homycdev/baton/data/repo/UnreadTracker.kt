package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.SessionStatus

/**
 * "Done · unread" bookkeeping: a session becomes unread when a turn finishes (status running or
 * waiting → idle/error) while the user isn't looking at it, and is cleared by markSeen or when a
 * new turn starts. Keys are `machineId/sessionId`. Pure; confined to the repository's dispatcher.
 */
internal class UnreadTracker {
    private val unread = HashSet<String>()

    fun isUnread(key: String): Boolean = key in unread

    /**
     * Track a status transition. [watching] = the session is on screen right now (then the result
     * is seen as it happens). Returns true if the unread state changed.
     */
    fun onStatus(key: String, previous: SessionStatus?, current: SessionStatus, watching: Boolean): Boolean {
        if (previous == null || previous == current) return false
        return when {
            turnFinished(previous, current) -> if (watching) unread.remove(key) else unread.add(key)
            current == SessionStatus.Running -> unread.remove(key)
            else -> false
        }
    }

    /** The user opened / is looking at the session. Returns true if it was unread. */
    fun markSeen(key: String): Boolean = unread.remove(key)

    fun forget(key: String): Boolean = unread.remove(key)

    fun forgetMachine(machineId: String) {
        val prefix = "$machineId/"
        unread.removeAll { it.startsWith(prefix) }
    }

    /** Session ids (not keys) of a machine's unread sessions, for persistence. */
    fun sessionIdsFor(machineId: String): List<String> {
        val prefix = "$machineId/"
        return unread.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
    }

    fun restore(machineId: String, sessionIds: Collection<String>) {
        sessionIds.forEach { unread.add("$machineId/$it") }
    }

    companion object {
        fun turnFinished(previous: SessionStatus, current: SessionStatus): Boolean =
            (previous == SessionStatus.Running || previous == SessionStatus.Waiting) &&
                (current == SessionStatus.Idle || current == SessionStatus.Error)
    }
}
