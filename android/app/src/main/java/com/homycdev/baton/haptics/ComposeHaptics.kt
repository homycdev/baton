package com.homycdev.baton.haptics

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.flow.Flow
import kotlin.math.abs

/** Wraps [onClick] so it plays [signature] first. Use for buttons, chips and segmented buttons. */
@Composable
fun rememberHapticClick(signature: HapticSignature = HapticSignature.Press, onClick: () -> Unit): () -> Unit {
    val haptics = LocalHaptics.current
    val latest by rememberUpdatedState(onClick)
    return remember(haptics, signature) {
        {
            haptics.play(signature)
            latest()
        }
    }
}

/**
 * Swipe-to-decide haptics with hysteresis (DESIGN.md section 5): Detent when the drag crosses
 * [detentAt], Armed when it crosses [armAt], Tick when it falls back below [armAt] (disarmed).
 * Feed it the signed drag fraction (-1..1) from the card's draggable/anchored state; call
 * [reset] when the card settles. The release haptic (Approve / Deny) comes from respondToApproval.
 */
class SwipeHaptics(
    private val haptics: HapticEngine,
    private val detentAt: Float = 0.35f,
    private val armAt: Float = 0.55f,
    private val hysteresis: Float = 0.04f,
) {
    private var pastDetent = false

    var armed: Boolean = false
        private set

    fun onDrag(fraction: Float) {
        val f = abs(fraction)
        if (!pastDetent && f >= detentAt) {
            pastDetent = true
            haptics.play(HapticSignature.Detent)
        } else if (pastDetent && f < detentAt - hysteresis) {
            pastDetent = false
        }
        if (!armed && f >= armAt) {
            armed = true
            haptics.play(HapticSignature.Armed)
        } else if (armed && f < armAt - hysteresis) {
            armed = false
            haptics.play(HapticSignature.Tick)
        }
    }

    fun reset() {
        pastDetent = false
        armed = false
    }
}

@Composable
fun rememberSwipeHaptics(detentAt: Float = 0.35f, armAt: Float = 0.55f): SwipeHaptics {
    val haptics = LocalHaptics.current
    return remember(haptics, detentAt, armAt) { SwipeHaptics(haptics, detentAt, armAt) }
}

/**
 * Feed one text delta (its length in chars) of the session that is on screen. HapticsEngineImpl's
 * governor turns the stream into a sparse texture; through the bare contract it degrades to
 * play(Texture), which the same governor rate-limits.
 */
fun HapticEngine.streamDelta(chars: Int) {
    if (this is HapticsEngineImpl) textureDelta(chars) else play(HapticSignature.Texture)
}

/** Plays the streaming texture for [deltas] (chars per delta) while this composable is on screen. */
@Composable
fun StreamingTexture(deltas: Flow<Int>) {
    val haptics = LocalHaptics.current
    LaunchedEffect(deltas, haptics) {
        deltas.collect { haptics.streamDelta(it) }
    }
}
