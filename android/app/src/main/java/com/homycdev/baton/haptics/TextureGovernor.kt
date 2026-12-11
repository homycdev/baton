package com.homycdev.baton.haptics

import android.os.SystemClock
import kotlin.random.Random

/**
 * Turns a firehose of streaming text deltas into a sparse, organic "someone is typing" texture.
 *
 *  - at most one grain per [minIntervalMs] (~90 ms), jittered x0.85-x1.25 so it never feels mechanical
 *    (taps closer than ~50 ms fuse into a buzz; ~10 Hz is the ceiling for "discrete")
 *  - grain strength follows the typing rate (EMA of chars/s) inside a feather-light band
 *  - fatigue guard: after 20 s of continuous streaming, thin out to one grain per 600 ms
 *  - hard budget: 240 grains per rolling minute (~12 ms each on Pixels: at most ~3 s of actuator time
 *    per minute, ~1.2 s per minute once the fatigue guard kicks in)
 *  - a pause longer than 1.5 s starts a new burst (fresh fatigue clock)
 */
internal class TextureGovernor(
    private val emit: (level: Float) -> Unit,
    private val clock: () -> Long = { SystemClock.uptimeMillis() },
    private val random: Random = Random.Default,
) {
    var minIntervalMs: Long = 90L
    var fatigueAfterMs: Long = 20_000L
    var fatigueIntervalMs: Long = 600L
    var maxPerMinute: Int = 240
    var minLevel: Float = 0.10f
    var maxLevel: Float = 0.32f

    private var lastEmit = 0L
    private var nextGap = minIntervalMs
    private var burstStart = 0L
    private var lastDelta = 0L
    private var rateCps = 0f
    private val recent = ArrayDeque<Long>()

    /** Feeds one text delta of [chars] characters; returns the grain level when a grain was emitted. */
    @Synchronized
    fun onDelta(chars: Int): Float? {
        val now = clock()
        if (lastDelta == 0L || now - lastDelta > 1_500L) {
            burstStart = now
            rateCps = 0f
        }
        val dt = (now - lastDelta).coerceAtLeast(16L)
        val instant = chars.coerceAtLeast(1) * 1000f / dt
        rateCps = if (rateCps == 0f) instant else rateCps * 0.8f + instant * 0.2f
        lastDelta = now

        val gap = if (now - burstStart > fatigueAfterMs) fatigueIntervalMs else nextGap
        if (now - lastEmit < gap) return null
        while (recent.isNotEmpty() && now - recent.first() > 60_000L) recent.removeFirst()
        if (recent.size >= maxPerMinute) return null

        val speed = (rateCps / 400f).coerceIn(0f, 1f) // ~400 chars/s = a fast code dump
        val jitter = 0.9f + random.nextFloat() * 0.2f // +-10 % strength
        val level = ((minLevel + (maxLevel - minLevel) * speed) * jitter).coerceIn(0f, 1f)
        lastEmit = now
        recent.addLast(now)
        nextGap = (minIntervalMs * (0.85f + random.nextFloat() * 0.4f)).toLong()
        emit(level)
        return level
    }

    /** True once the current burst has streamed long enough for the fatigue guard to thin it out. */
    @Synchronized
    fun fatigued(): Boolean {
        val now = clock()
        return lastDelta != 0L && now - lastDelta <= 1_500L && now - burstStart > fatigueAfterMs
    }

    @Synchronized
    fun reset() {
        lastDelta = 0L
        rateCps = 0f
        recent.clear()
    }
}
