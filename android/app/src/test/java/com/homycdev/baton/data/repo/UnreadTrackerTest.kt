package com.homycdev.baton.data.repo

import com.homycdev.baton.data.protocol.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnreadTrackerTest {

    private val key = "mac/claude:1"

    @Test
    fun finishedTurnWhileAwayIsUnread() {
        val tracker = UnreadTracker()
        assertTrue(tracker.onStatus(key, SessionStatus.Running, SessionStatus.Idle, watching = false))
        assertTrue(tracker.isUnread(key))
    }

    @Test
    fun failedTurnAfterWaitingIsUnread() {
        val tracker = UnreadTracker()
        tracker.onStatus(key, SessionStatus.Waiting, SessionStatus.Error, watching = false)
        assertTrue(tracker.isUnread(key))
    }

    @Test
    fun finishedTurnWhileWatchingStaysRead() {
        val tracker = UnreadTracker()
        assertFalse(tracker.onStatus(key, SessionStatus.Running, SessionStatus.Idle, watching = true))
        assertFalse(tracker.isUnread(key))
        // Watching also clears an older unread mark.
        tracker.restore("mac", listOf("claude:1"))
        assertTrue(tracker.onStatus(key, SessionStatus.Running, SessionStatus.Idle, watching = true))
        assertFalse(tracker.isUnread(key))
    }

    @Test
    fun newTurnClearsUnread() {
        val tracker = UnreadTracker()
        tracker.onStatus(key, SessionStatus.Running, SessionStatus.Idle, watching = false)
        assertTrue(tracker.onStatus(key, SessionStatus.Idle, SessionStatus.Running, watching = false))
        assertFalse(tracker.isUnread(key))
    }

    @Test
    fun otherTransitionsDoNotChangeAnything() {
        val tracker = UnreadTracker()
        assertFalse(tracker.onStatus(key, null, SessionStatus.Idle, watching = false)) // first sighting
        assertFalse(tracker.onStatus(key, SessionStatus.Idle, SessionStatus.Idle, watching = false))
        assertFalse(tracker.onStatus(key, SessionStatus.Idle, SessionStatus.Ended, watching = false))
        assertFalse(tracker.onStatus(key, SessionStatus.Running, SessionStatus.Waiting, watching = false))
        assertFalse(tracker.onStatus(key, SessionStatus.Running, SessionStatus.Ended, watching = false))
        assertFalse(tracker.isUnread(key))
    }

    @Test
    fun markSeenClearsOnlyOnce() {
        val tracker = UnreadTracker()
        tracker.onStatus(key, SessionStatus.Running, SessionStatus.Idle, watching = false)
        assertTrue(tracker.markSeen(key))
        assertFalse(tracker.markSeen(key))
        assertFalse(tracker.isUnread(key))
    }

    @Test
    fun machineScopedPersistence() {
        val tracker = UnreadTracker()
        tracker.onStatus("mac/s1", SessionStatus.Running, SessionStatus.Idle, watching = false)
        tracker.onStatus("mac/s2", SessionStatus.Running, SessionStatus.Error, watching = false)
        tracker.onStatus("pc/s1", SessionStatus.Running, SessionStatus.Idle, watching = false)
        assertEquals(setOf("s1", "s2"), tracker.sessionIdsFor("mac").toSet())

        tracker.forgetMachine("mac")
        assertFalse(tracker.isUnread("mac/s1"))
        assertTrue(tracker.isUnread("pc/s1"))

        tracker.restore("mac", listOf("s9"))
        assertTrue(tracker.isUnread("mac/s9"))
        assertTrue(tracker.forget("mac/s9"))
        assertFalse(tracker.isUnread("mac/s9"))
    }

    @Test
    fun turnFinishedDefinition() {
        assertTrue(UnreadTracker.turnFinished(SessionStatus.Running, SessionStatus.Idle))
        assertTrue(UnreadTracker.turnFinished(SessionStatus.Waiting, SessionStatus.Idle))
        assertTrue(UnreadTracker.turnFinished(SessionStatus.Running, SessionStatus.Error))
        assertFalse(UnreadTracker.turnFinished(SessionStatus.Idle, SessionStatus.Error))
        assertFalse(UnreadTracker.turnFinished(SessionStatus.Running, SessionStatus.Ended))
    }
}
