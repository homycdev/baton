package com.homycdev.baton.ui.screens.lab

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.homycdev.baton.haptics.TracePoint
import kotlinx.coroutines.channels.Channel
import kotlin.math.exp
import kotlin.math.max

/**
 * Drives every playback visual in the Haptics Lab from the traced curve of what is playing: one
 * playhead at a time (a gallery card or the playground) plus an envelope follower ([energy],
 * [sharpness], [spin]) that makes the hero shape pulse in sync. Runs on frames only while
 * something moves, then sleeps until the next [play] or [kick]; frames stop when the screen does.
 */
@Stable
internal class LabPlayer {
    /** What is playing (an Effect, or [PLAYGROUND]); null when idle. */
    var activeKey: Any? by mutableStateOf(null)
        private set

    /** Playhead position in ms since the active playback started. Read it in draw code. */
    var positionMs by mutableFloatStateOf(0f)
        private set

    /** 0..1: instant attack, ~110 ms release. */
    var energy by mutableFloatStateOf(0f)
        private set

    /** 0..1 sharpness at the latest peak (round -> crisp). */
    var sharpness by mutableFloatStateOf(0.7f)
        private set

    /** Degrees; advances only while something plays. */
    var spin by mutableFloatStateOf(0f)
        private set

    private var trace: List<TracePoint> = emptyList()
    private var durationMs = 0f
    private var startNanos = -1L
    private var lastNanos = -1L
    private var pendingKick = 0f
    private var kickSharpness = 0.7f
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Starts the playhead for [key] over [trace] (what the phone actually plays). */
    fun play(key: Any, trace: List<TracePoint>) {
        if (trace.isEmpty()) {
            kick(0.6f, 0.7f)
            return
        }
        this.trace = trace
        durationMs = trace.last().tMs.toFloat()
        positionMs = 0f
        startNanos = -1L
        activeKey = key
        wake.trySend(Unit)
    }

    /** A pulse without a playhead (system haptics, texture grains, primitive chips). */
    fun kick(level: Float, sharpness: Float) {
        pendingKick = max(pendingKick, level.coerceIn(0f, 1f))
        kickSharpness = sharpness.coerceIn(0f, 1f)
        wake.trySend(Unit)
    }

    /** True while [key]'s playhead is running (reads state: recomposes or redraws when it changes). */
    fun isPlaying(key: Any): Boolean = activeKey == key

    /** Call from one long-lived coroutine (LaunchedEffect); it suspends while idle. */
    suspend fun run() {
        while (true) {
            if (activeKey == null && energy == 0f && pendingKick == 0f) {
                lastNanos = -1L
                wake.receive()
            }
            withFrameNanos { now -> step(now) }
        }
    }

    private fun step(now: Long) {
        val dt = if (lastNanos < 0L) 16f else ((now - lastNanos) / 1e6f).coerceIn(0f, 100f)
        lastNanos = now
        var target = 0f
        var targetSharpness = sharpness
        if (activeKey != null) {
            if (startNanos < 0L) startNanos = now
            val from = positionMs
            val to = (now - startNanos) / 1e6f
            positionMs = to
            // Peak over the frame interval, so a 5 ms TICK between two frames still registers.
            var peak = intensityAt(from)
            var peakSharpness = sharpnessAt(from)
            val atTo = intensityAt(to)
            if (atTo > peak) {
                peak = atTo
                peakSharpness = sharpnessAt(to)
            }
            for (p in trace) {
                if (p.tMs > from && p.tMs <= to && p.intensity > peak) {
                    peak = p.intensity
                    peakSharpness = p.sharpness
                }
            }
            target = peak
            targetSharpness = peakSharpness
            if (to > durationMs + TAIL_MS) activeKey = null
        }
        if (pendingKick > 0f) {
            if (pendingKick >= target) {
                target = pendingKick
                targetSharpness = kickSharpness
            }
            pendingKick = 0f
        }
        val decayed = energy * exp(-dt / RELEASE_MS)
        energy = max(target, decayed).let { if (it < 0.002f) 0f else it }
        if (target > 0.05f) sharpness += (targetSharpness - sharpness) * (1f - exp(-dt / 60f))
        spin = (spin + dt * energy * 0.12f) % 360f
    }

    private fun intensityAt(t: Float): Float = interpolate(t) { it.intensity }

    private fun sharpnessAt(t: Float): Float = interpolate(t) { it.sharpness }

    private inline fun interpolate(t: Float, value: (TracePoint) -> Float): Float {
        val tr = trace
        if (tr.isEmpty() || t < tr.first().tMs || t > tr.last().tMs) return 0f
        for (i in 1 until tr.size) {
            val b = tr[i]
            if (t <= b.tMs) {
                val a = tr[i - 1]
                val span = (b.tMs - a.tMs).toFloat()
                return if (span <= 0f) value(b) else value(a) + (value(b) - value(a)) * ((t - a.tMs) / span)
            }
        }
        return value(tr.last())
    }

    companion object {
        /** Key of the envelope playground's playback. */
        val PLAYGROUND = Any()
        private const val TAIL_MS = 80f
        private const val RELEASE_MS = 110f
    }
}
