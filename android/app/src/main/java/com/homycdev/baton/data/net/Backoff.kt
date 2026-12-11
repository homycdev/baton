package com.homycdev.baton.data.net

import kotlin.math.min

/**
 * Reconnect delays: exponential from 1 s to 30 s with ±25 % jitter (so phones and bridges that
 * restart together don't retry in lockstep). Pure, for unit tests.
 */
internal object Backoff {
    const val BASE_MS = 1_000L
    const val MAX_MS = 30_000L
    private const val JITTER = 0.25

    /**
     * Delay before reconnect attempt [attempt] (0 = first retry). [random] is uniform in [0, 1).
     * Always within [BASE_MS, MAX_MS].
     */
    fun delayMs(attempt: Int, random: Double): Long {
        val exponent = attempt.coerceIn(0, 16)
        val raw = min(MAX_MS, BASE_MS shl exponent)
        val factor = 1.0 - JITTER + 2 * JITTER * random.coerceIn(0.0, 1.0)
        return (raw * factor).toLong().coerceIn(BASE_MS, MAX_MS)
    }
}
