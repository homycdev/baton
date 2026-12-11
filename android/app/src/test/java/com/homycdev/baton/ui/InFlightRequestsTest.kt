package com.homycdev.baton.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A start from the new-session sheet (and Take over) runs outside the screen: rotating the phone mid-start recreates
 * the screen, which must still see "Starting…", then get the outcome once, and never offer Start again meanwhile.
 */
class InFlightRequestsTest {

    @Test
    fun aRecreatedScreenSeesTheRequestRunningThenItsOutcomeOnce() {
        val starts = InFlightRequests<String>()
        val key = "sheet-1" // kept with rememberSaveable, so the recreated sheet has the same key

        assertTrue(starts.begin(key))
        // The recreated sheet: still starting, and a second tap on Start doesn't start again.
        assertTrue(starts.isRunning(key))
        assertFalse("no second start while one runs", starts.begin(key))
        assertNull(starts.claim(key))

        starts.finish(key, "opened m1/s1")
        assertFalse(starts.isRunning(key))
        assertEquals("opened m1/s1", starts.outcome(key))
        assertEquals("opened m1/s1", starts.claim(key))
        assertNull("delivered once", starts.claim(key))
        // Still known as finished (the sheet slides away showing "Started"), until the sheet is gone for good.
        assertEquals("opened m1/s1", starts.outcome(key))
        starts.clear(key)
        assertNull(starts.outcome(key))
    }

    @Test
    fun anOutcomeClaimedByAScreenBeingRecreatedGoesToTheNewOne() {
        val starts = InFlightRequests<String>()
        starts.begin("k")
        starts.finish("k", "done")
        assertEquals("done", starts.claim("k"))
        starts.unclaim("k") // the old screen was disposed before it could open it
        assertEquals("done", starts.claim("k"))
    }

    @Test
    fun anOutcomeForAScreenThatLeftForGoodIsDropped() {
        val starts = InFlightRequests<String>()
        starts.begin("k")
        starts.clear("k") // the sheet was dismissed for good while the request ran
        starts.finish("k", "late")
        assertNull(starts.outcome("k"))
        assertFalse(starts.isRunning("k"))
        // A new request under the key starts fresh.
        assertTrue(starts.begin("k"))
    }

    @Test
    fun keysAreIndependent() {
        val starts = InFlightRequests<Int>()
        starts.begin("a")
        starts.begin("b")
        starts.finish("b", 2)
        assertTrue(starts.isRunning("a"))
        assertEquals(2, starts.claim("b"))
        assertNull(starts.claim("a"))
    }
}
