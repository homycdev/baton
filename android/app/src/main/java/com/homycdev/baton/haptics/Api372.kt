package com.homycdev.baton.haptics

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.multisensory.MultisensoryManager
import androidx.annotation.RequiresApi

/*
 * Android 17 QPR2 (SDK 37.2) haptics, called directly now that compileSdk is
 * `release(37) { minorApiLevel = 2 }`: VibrationEffect.Builder timelines (presets and basic
 * envelopes on one timeline, with framework fallback), Vibrator.isPresetSupported /
 * getPresetDuration and MultisensoryManager system tokens.
 *
 * androidx @RequiresApi cannot express a minor SDK level, so the classes below are
 * @RequiresApi(37) and every 37.2 call also sits behind an inline
 * `SDK_INT_FULL >= CINNAMON_BUN_2` check that lint can see. Instances exist only on 37.2 and
 * later ([Timeline372.createOrNull], [Multisensory372.createOrNull]); everywhere else the engine
 * holds null and renders exactly as before (Envelope, Primitives, ... tiers).
 */

/** SDK 37.2 VibrationEffect.Builder / Preset / Envelope and Vibrator preset queries. */
@RequiresApi(37)
internal class Timeline372 private constructor() {

    /**
     * Builds one timeline effect. Events are anchored at absolute start times, must be added in
     * increasing order and must not overlap (presets count as 1 ms when Builder.build() checks;
     * it throws IllegalArgumentException otherwise). Null only below 37.2.
     */
    fun build(events: List<TimelineEvent>, gain: Float, minPointMs: Long, maxPointMs: Long): VibrationEffect? =
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            var builder = VibrationEffect.Builder()
            for (event in events.sortedBy { it.startMs }) {
                builder = when (event) {
                    is PresetAt -> builder.addPreset(
                        event.startMs,
                        VibrationEffect.Preset.create(event.presetId, (event.scale * gain).coerceIn(0f, 1f)),
                    )
                    is EnvelopeAt -> builder.addEnvelope(
                        event.startMs,
                        VibrationEffect.Envelope.create(EnvelopeBuilders.basic(event.envelope, gain, minPointMs, maxPointMs)),
                    )
                }
            }
            builder.build()
        } else {
            null
        }

    /**
     * Vibrator.isPresetSupported, keyed by [PresetId] (same values as VibrationEffect.Preset.PRESET_*).
     * Constants are passed inline so lint can check them against the platform @IntDef.
     */
    fun presetSupport(v: Vibrator): Map<Int, Boolean> =
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            mapOf(
                PresetId.CLICK to runCatching { v.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK) }.getOrDefault(false),
                PresetId.TICK to runCatching { v.isPresetSupported(VibrationEffect.Preset.PRESET_TICK) }.getOrDefault(false),
                PresetId.LOW_TICK to runCatching { v.isPresetSupported(VibrationEffect.Preset.PRESET_LOW_TICK) }.getOrDefault(false),
            )
        } else {
            emptyMap()
        }

    /** Vibrator.getPresetDuration in ms, keyed by [PresetId]; 0 where it throws (unsupported preset). */
    fun presetDurationsMs(v: Vibrator): Map<Int, Long> =
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            mapOf(
                PresetId.CLICK to runCatching { v.getPresetDuration(VibrationEffect.Preset.PRESET_CLICK).toMillis() }.getOrDefault(0L),
                PresetId.TICK to runCatching { v.getPresetDuration(VibrationEffect.Preset.PRESET_TICK).toMillis() }.getOrDefault(0L),
                PresetId.LOW_TICK to runCatching { v.getPresetDuration(VibrationEffect.Preset.PRESET_LOW_TICK).toMillis() }.getOrDefault(0L),
            )
        } else {
            emptyMap()
        }

    companion object {
        /** Non-null only on SDK_INT_FULL >= 37.2 (Android 17 QPR2). */
        fun createOrNull(): Timeline372? =
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) Timeline372() else null
    }
}

/**
 * SDK 37.2 android.os.multisensory.MultisensoryManager: system audio-haptic "tokens" (SUCCESS,
 * FAILURE, START, ...). A token may also play a sound, so the engine keeps it opt-in.
 */
@RequiresApi(37)
internal class Multisensory372 private constructor(private val manager: MultisensoryManager) {

    /** Plays [token] (MultisensoryManager.TOKEN_*, see [Token]). False when it fails or below 37.2. */
    fun play(token: Int): Boolean =
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
            runCatching { manager.playToken(token) }.isSuccess
        } else {
            false
        }

    companion object {
        /** Non-null only on SDK_INT_FULL >= 37.2 when the system service exists. */
        fun createOrNull(context: Context): Multisensory372? =
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2) {
                runCatching { context.getSystemService(MultisensoryManager::class.java) }.getOrNull()
                    ?.let { Multisensory372(it) }
            } else {
                null
            }
    }
}
