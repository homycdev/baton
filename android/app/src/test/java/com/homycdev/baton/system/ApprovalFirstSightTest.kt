package com.homycdev.baton.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A restarted Baton process (or one started by an answer from a notification) sees every pending request "for the
 * first time"; a request whose notification is still in the shade must not alert again (DESIGN §9: alert once, one
 * re-alert after 10 minutes).
 */
class ApprovalFirstSightTest {

    private val now = 1_700_000_000_000L

    @Test
    fun aNewRequestAlertsFromNow() {
        val first = firstSight(null, now)
        assertEquals(FirstSight(now, posted = false, alerted = false, reAlerted = false), first)
    }

    @Test
    fun aRequestStillInTheShadeIsAdoptedNotAlertedAgain() {
        val shown = ShadeApproval(firstSeenAt = now - 4 * 60_000L, reAlerted = false)
        val first = firstSight(shown, now)
        assertTrue("already shown", first.posted)
        assertTrue("already alerted: no second Knock", first.alerted)
        assertFalse(first.reAlerted)
        // The one re-alert stays due 10 minutes after Baton first showed it, not 10 minutes after the restart.
        assertEquals(now - 4 * 60_000L, first.firstSeenAt)
    }

    @Test
    fun aRequestAlreadyReAlertedIsNotReAlertedAgain() {
        val first = firstSight(ShadeApproval(firstSeenAt = now - 30 * 60_000L, reAlerted = true), now)
        assertTrue(first.reAlerted)
    }

    @Test
    fun notificationsWithoutTheirScheduleUseThePostTime() {
        // "Allowing…" posted by a notification answer, or a notification from an older version.
        assertEquals(ShadeApproval(now - 5_000L, reAlerted = false), ShadeApproval.of(now - 5_000L, firstSeenAt = 0L, reAlerted = false))
        assertEquals(ShadeApproval(now - 90_000L, reAlerted = true), ShadeApproval.of(now - 5_000L, firstSeenAt = now - 90_000L, reAlerted = true))
        // A clock that went backwards never schedules the re-alert in the future.
        assertEquals(now, firstSight(ShadeApproval(now + 60_000L, reAlerted = false), now).firstSeenAt)
    }
}
