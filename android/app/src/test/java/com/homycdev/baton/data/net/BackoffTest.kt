package com.homycdev.baton.data.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {

    @Test
    fun withoutJitterTheDelayDoublesFromOneSecondUpToThirtySeconds() {
        val middle = 0.5 // factor 1.0
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            (0..6).map { Backoff.delayMs(it, middle) })
    }

    @Test
    fun jitterStaysWithinTwentyFivePercent() {
        assertEquals(6_000L, Backoff.delayMs(3, 0.0)) // 8 s − 25 %
        assertEquals(9_999L, Backoff.delayMs(3, 0.99999999)) // just under 8 s + 25 %
        assertEquals(14_000L, Backoff.delayMs(4, 0.25)) // 16 s × 0.875 (−12.5 %)
    }

    @Test
    fun delaysAreAlwaysWithinBounds() {
        val randoms = listOf(0.0, 0.1, 0.5, 0.9, 0.999999, 1.0, -3.0, 7.0)
        for (attempt in listOf(-5, 0, 1, 2, 5, 10, 31, 62, 1_000, Int.MAX_VALUE)) {
            for (r in randoms) {
                val delay = Backoff.delayMs(attempt, r)
                assertTrue("attempt $attempt random $r gave $delay", delay in Backoff.BASE_MS..Backoff.MAX_MS)
            }
        }
    }

    @Test
    fun theFirstRetryIsNeverShorterThanTheBase() {
        assertEquals(Backoff.BASE_MS, Backoff.delayMs(0, 0.0)) // 750 ms clamped to the 1 s floor
    }

    @Test
    fun hugeAttemptCountsDoNotOverflow() {
        assertEquals(Backoff.MAX_MS, Backoff.delayMs(Int.MAX_VALUE, 0.5))
        assertTrue(Backoff.delayMs(Int.MAX_VALUE, 0.0) >= 22_500L)
    }
}
