package com.homycdev.baton.haptics

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.annotation.RequiresApi
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Reflection bridge to the Android 17 QPR2 (SDK 37.2) timeline API:
 * VibrationEffect.Builder, VibrationEffect.Preset, VibrationEffect.Envelope and
 * Vibrator.isPresetSupported / getPresetDuration.
 *
 * These are public SDK members, so reflection is not subject to hidden-API restrictions.
 * It exists only because the project compiles against 36.1; once compileSdk is
 * `release(37) { minorApiLevel = 2 }`, replace it with direct calls (see the doc's upgrade path).
 */
internal class TimelineBridge private constructor(
    private val newBuilder: Constructor<*>,
    private val addPreset: Method,
    private val addEnvelope: Method,
    private val build: Method,
    private val createPreset: Method,
    private val createEnvelope: Method,
    private val isPresetSupported: Method,
    private val getPresetDuration: Method,
) {
    /**
     * Builds one timeline effect. Events are anchored at absolute start times, must be added in
     * increasing order and must not overlap (presets count as 1 ms when Builder.build() checks).
     */
    @RequiresApi(36)
    fun build(events: List<TimelineEvent>, gain: Float, minPointMs: Long, maxPointMs: Long): VibrationEffect {
        var builder: Any = newBuilder.newInstance()
        for (event in events.sortedBy { it.startMs }) {
            builder = when (event) {
                is PresetAt -> {
                    val preset = createPreset.invoke(null, event.presetId, (event.scale * gain).coerceIn(0f, 1f))
                    addPreset.invoke(builder, event.startMs, preset)
                }
                is EnvelopeAt -> {
                    val basic = EnvelopeBuilders.basic(event.envelope, gain, minPointMs, maxPointMs)
                    addEnvelope.invoke(builder, event.startMs, createEnvelope.invoke(null, basic))
                }
            } ?: builder
        }
        return build.invoke(builder) as VibrationEffect
    }

    fun isPresetSupported(vibrator: Vibrator, presetId: Int): Boolean =
        runCatching { isPresetSupported.invoke(vibrator, presetId) as Boolean }.getOrDefault(false)

    /** Vibrator.getPresetDuration returns java.time.Duration and throws for unsupported presets. */
    fun presetDurationMs(vibrator: Vibrator, presetId: Int): Long? =
        runCatching { (getPresetDuration.invoke(vibrator, presetId) as java.time.Duration).toMillis() }.getOrNull()

    companion object {
        /** Non-null only on SDK_INT_FULL >= 37.2 when every member resolves. */
        fun createOrNull(): TimelineBridge? {
            if (Build.VERSION.SDK_INT < 36 || Sdk.full < Sdk.FULL_37_2) return null
            return runCatching { create() }.getOrNull()
        }

        // Public in SDK 37.2; lint only knows the 36.1 API surface and calls it private.
        @SuppressLint("PrivateApi")
        @RequiresApi(36)
        private fun create(): TimelineBridge {
            val builder = Class.forName("android.os.VibrationEffect\$Builder")
            val preset = Class.forName("android.os.VibrationEffect\$Preset")
            val envelope = Class.forName("android.os.VibrationEffect\$Envelope")
            val long = java.lang.Long.TYPE
            val int = Integer.TYPE
            val float = java.lang.Float.TYPE
            return TimelineBridge(
                newBuilder = builder.getConstructor(),
                addPreset = builder.getMethod("addPreset", long, preset),
                addEnvelope = builder.getMethod("addEnvelope", long, envelope),
                build = builder.getMethod("build"),
                createPreset = preset.getMethod("create", int, float),
                createEnvelope = envelope.getMethod("create", VibrationEffect.BasicEnvelopeBuilder::class.java),
                isPresetSupported = Vibrator::class.java.getMethod("isPresetSupported", int),
                getPresetDuration = Vibrator::class.java.getMethod("getPresetDuration", int),
            )
        }
    }
}

/**
 * Reflection bridge to android.os.multisensory.MultisensoryManager (SDK 37.2): system
 * audio-haptic "tokens" (SUCCESS, FAILURE, START, ...). A token may also play a sound.
 */
internal class MultisensoryBridge private constructor(
    private val manager: Any,
    private val playToken: Method,
) {
    fun play(token: Int): Boolean = runCatching { playToken.invoke(manager, token); true }.getOrDefault(false)

    companion object {
        @SuppressLint("PrivateApi") // public in SDK 37.2
        fun createOrNull(context: Context): MultisensoryBridge? {
            if (Build.VERSION.SDK_INT < 36 || Sdk.full < Sdk.FULL_37_2) return null
            return runCatching {
                @Suppress("UNCHECKED_CAST")
                val type = Class.forName("android.os.multisensory.MultisensoryManager") as Class<Any>
                val manager: Any = context.getSystemService(type) ?: return null
                MultisensoryBridge(manager, type.getMethod("playToken", Integer.TYPE))
            }.getOrNull()
        }
    }
}
