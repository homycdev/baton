package com.homycdev.baton.system

import com.homycdev.baton.data.protocol.Control
import com.homycdev.baton.data.protocol.Session
import com.homycdev.baton.data.protocol.SessionGroup
import com.homycdev.baton.data.protocol.SessionStatus
import com.homycdev.baton.data.repo.SessionEntry
import com.homycdev.baton.data.store.HistoryLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FanOutFinishWatchTest {

    private val running = SessionStatus.Running
    private val idle = SessionStatus.Idle

    private fun run(
        index: Int,
        status: SessionStatus,
        group: String = "g1",
        machine: String = "m1",
        online: Boolean = true,
        id: String = "claude:$group-$index",
        control: Control = Control.Managed,
        updatedAt: Long = 0,
        size: Int = 3,
    ) = SessionEntry(
        machineId = machine,
        machineName = if (machine == "m1") "Studio" else "devbox",
        session = Session(
            id = id, status = status, control = control, updatedAt = updatedAt,
            group = SessionGroup(id = group, label = "Make search faster", index = index, size = size),
        ),
        online = online,
    )

    private fun lone(status: SessionStatus) = SessionEntry("m1", "Studio", Session(id = "claude:solo", status = status), online = true)

    @Test
    fun aFanOutIsAnnouncedOnceWhenItsLastRunFinishes() {
        val watch = FanOutFinishWatch()
        assertTrue(watch.update(listOf(run(0, running), run(1, running), run(2, running, machine = "m2"), lone(running))).isEmpty())
        assertTrue(watch.update(listOf(run(0, idle), run(1, running), run(2, SessionStatus.Error, machine = "m2"))).isEmpty())
        val finished = watch.update(listOf(run(0, idle), run(1, SessionStatus.Ended), run(2, SessionStatus.Error, machine = "m2"), lone(idle)))
        val f = finished.single()
        assertEquals("g1", f.groupId)
        assertEquals("Make search faster", f.label)
        assertEquals(3, f.runs.size)
        assertEquals(1, f.done)
        assertEquals(1, f.failed)
        assertEquals(1, f.stopped)
        watch.markNotified("g1", at = 1_000, posted = true)
        assertTrue(watch.update(listOf(run(0, idle), run(1, idle), run(2, idle))).isEmpty())
    }

    @Test
    fun onceMeansOnceEvenWhenARunWorksAgain() {
        val watch = FanOutFinishWatch()
        watch.update(listOf(run(0, running), run(1, running)))
        assertEquals(1, watch.update(listOf(run(0, idle), run(1, idle))).size)
        watch.markNotified("g1", at = 1, posted = false)
        // The kept run is asked to merge its branch, and finishes again: no second "pick the best".
        assertTrue(watch.update(listOf(run(0, running), run(1, idle))).isEmpty())
        assertTrue(watch.update(listOf(run(0, idle), run(1, idle))).isEmpty())
    }

    @Test
    fun waitingCountsAsWorking() {
        val watch = FanOutFinishWatch()
        watch.update(listOf(run(0, running), run(1, running)))
        assertTrue(watch.update(listOf(run(0, idle), run(1, SessionStatus.Waiting))).isEmpty())
        assertEquals(1, watch.update(listOf(run(0, idle), run(1, idle))).size)
    }

    @Test
    fun stateRestoredFromTheCacheIsNeverAnnounced() {
        val watch = FanOutFinishWatch()
        // After a restart: the cache says running (stale, offline), then the computer says they finished long ago.
        assertTrue(watch.update(listOf(run(0, running, online = false), run(1, running, online = false))).isEmpty())
        assertTrue(watch.update(listOf(run(0, idle), run(1, idle))).isEmpty())
        // Seen working live, then finished: announced.
        watch.update(listOf(run(0, running), run(1, idle)))
        assertEquals(1, watch.update(listOf(run(0, idle), run(1, idle))).size)
    }

    @Test
    fun aRunOnAnUnreachableComputerCountsWithItsLastKnownState() {
        val watch = FanOutFinishWatch()
        watch.update(listOf(run(0, running), run(1, running, machine = "m2")))
        // devbox drops off while its run still works: not finished.
        assertTrue(watch.update(listOf(run(0, idle), run(1, running, machine = "m2", online = false))).isEmpty())
        // It's back, done.
        assertEquals(1, watch.update(listOf(run(0, idle), run(1, idle, machine = "m2"))).size)
        // A run that had finished before its computer dropped off counts as finished.
        val other = FanOutFinishWatch()
        other.update(listOf(run(0, running, group = "g2"), run(1, idle, group = "g2", online = false)))
        assertEquals(1, other.update(listOf(run(0, idle, group = "g2"), run(1, idle, group = "g2", online = false))).size)
    }

    @Test
    fun aGroupOfOneRunIsNoFanOut() {
        val watch = FanOutFinishWatch()
        watch.update(listOf(run(0, running, size = 1)))
        assertTrue(watch.update(listOf(run(0, idle, size = 1))).isEmpty())
    }

    @Test
    fun aTakeOverForkCountsAsOneRun() {
        val watch = FanOutFinishWatch()
        val forkedAway = run(1, SessionStatus.Ended, id = "claude:old", control = Control.History, updatedAt = 1)
        watch.update(listOf(run(0, running), forkedAway, run(1, running, id = "claude:fork", updatedAt = 2)))
        val f = watch.update(listOf(run(0, idle), forkedAway, run(1, idle, id = "claude:fork", updatedAt = 3))).single()
        assertEquals(listOf("claude:g1-0", "claude:fork"), f.runs.map { it.session.id })
        assertEquals(2, f.done)
    }

    @Test
    fun groupsHandledBeforeARestartStayHandled() {
        val watch = FanOutFinishWatch()
        watch.restore(listOf(NotifiedFanOut("g1", at = 5, posted = true)))
        watch.update(listOf(run(0, running), run(1, running)))
        assertTrue(watch.update(listOf(run(0, idle), run(1, idle))).isEmpty())
        // Other groups are unaffected.
        watch.update(listOf(run(0, running, group = "g2"), run(1, running, group = "g2")))
        assertEquals(listOf("g2"), watch.update(listOf(run(0, idle, group = "g2"), run(1, idle, group = "g2"))).map { it.groupId })
    }

    @Test
    fun aGroupThatVanishesIsForgotten() {
        val watch = FanOutFinishWatch()
        watch.update(listOf(run(0, running), run(1, running)))
        watch.update(listOf(lone(idle))) // the runs were removed
        // They come back already finished (say, after a resync): nothing was seen working since.
        assertTrue(watch.update(listOf(run(0, idle), run(1, idle))).isEmpty())
    }

    @Test
    fun aPostedNotificationStandsForItsRunsNoticesForAMinute() {
        val watch = FanOutFinishWatch()
        watch.markNotified("g1", at = 10_000, posted = true)
        watch.markNotified("g2", at = 10_000, posted = false)
        assertTrue(watch.postedRecently("g1", now = 12_000))
        assertFalse(watch.postedRecently("g1", now = 10_000 + FanOutFinishWatch.COVER_WINDOW_MS + 1))
        assertFalse(watch.postedRecently("g2", now = 12_000)) // nothing was posted: the run's own notice must show
        assertFalse(watch.postedRecently("g3", now = 12_000))
        assertEquals(listOf("g1"), watch.postedGroups())
    }

    @Test
    fun theStoredRecordsAreCapped() {
        val day = HistoryLimits.DAY_MS
        val now = 100 * day
        val watch = FanOutFinishWatch()
        watch.markNotified("old", at = now - 31 * day, posted = true)
        for (i in 1..600) watch.markNotified("g$i", at = now - 600 + i, posted = false)
        val records = watch.records(now)
        assertEquals(FanOutFinishWatch.LIMITS.maxCount, records.size)
        assertEquals("g600", records.first().groupId)
        assertFalse(records.any { it.groupId == "old" })
    }
}
