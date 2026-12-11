package com.homycdev.baton.haptics

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.os.vibrator.VibratorEnvelopeEffectInfo
import androidx.annotation.RequiresApi
import androidx.core.util.size

/** What this phone's vibrator can do. Probed once at startup (a handful of binder calls). */
internal data class DeviceHaptics(
    val apiLevel: Int,
    val sdkFull: Int,
    val hasVibrator: Boolean,
    val amplitudeControl: Boolean,
    /** API 31+: primitive id -> supported. Empty below 31 (Baton skips primitives on API 30). */
    val primitives: Map<Int, Boolean>,
    /** API 31+: primitive id -> duration in ms (0 = unsupported). */
    val primitiveDurationsMs: Map<Int, Int>,
    /** API 30+: predefined effect id -> Vibrator.VIBRATION_EFFECT_SUPPORT_{UNKNOWN,YES,NO}. */
    val predefinedSupport: Map<Int, Int>,
    /** API 36+: Vibrator.areEnvelopeEffectsSupported(). */
    val envelopes: Boolean,
    val envelopeMaxControlPoints: Int,
    val envelopeMinControlPointMs: Long,
    val envelopeMaxControlPointMs: Long,
    val envelopeMaxDurationMs: Long,
    /** API 34+ (NaN -> null). */
    val resonantFrequencyHz: Float?,
    val qFactor: Float?,
    /** API 36+ VibratorFrequencyProfile; null without frequency control. */
    val minFrequencyHz: Float?,
    val maxFrequencyHz: Float?,
    val maxOutputAccelerationGs: Float?,
    /** FOAM samples: (frequency Hz, max output acceleration g). */
    val foam: List<Pair<Float, Float>>,
    /** Frequencies that reach >= 0.1 g. */
    val usableRangeHz: Pair<Float, Float>?,
    /** SDK 37.2 timeline API reachable (VibrationEffect.Builder / Preset / Envelope). */
    val timeline: Boolean,
    /** SDK 37.2 Vibrator.isPresetSupported / getPresetDuration. */
    val presetSupport: Map<Int, Boolean>,
    val presetDurationsMs: Map<Int, Long>,
    /** SDK 37.2 MultisensoryManager present. */
    val multisensory: Boolean,
) {
    fun supportsPrimitive(id: Int): Boolean = primitives[id] == true

    fun primitiveMs(id: Int): Int = primitiveDurationsMs[id]?.takeIf { it > 0 } ?: PrimitiveId.estimateMs(id)

    fun presetMs(id: Int): Long = presetDurationsMs[id]?.takeIf { it > 0 } ?: primitiveMs(id).toLong()

    /** Shortest control point we may emit (VTS guarantees devices accept 20 ms). */
    val minPointMs: Long get() = envelopeMinControlPointMs.takeIf { it > 0 } ?: 20L

    val maxPointMs: Long get() = envelopeMaxControlPointMs.takeIf { it >= minPointMs } ?: Long.MAX_VALUE

    /** The richest tier this device can render (the Haptics Lab headline). */
    val bestTier: Tier
        get() = when {
            !hasVibrator -> Tier.None
            timeline -> Tier.Timeline
            envelopes -> Tier.Envelope
            supportsPrimitive(PrimitiveId.CLICK) && supportsPrimitive(PrimitiveId.TICK) -> Tier.Primitives
            amplitudeControl -> Tier.Waveform
            apiLevel >= 29 -> Tier.Predefined
            else -> Tier.Basic
        }

    fun toCapabilities(): HapticCapabilities = HapticCapabilities(
        hasVibrator = hasVibrator,
        hasAmplitudeControl = amplitudeControl,
        envelopeEffects = envelopes,
        frequencyControl = minFrequencyHz != null,
        resonantFrequencyHz = resonantFrequencyHz,
        qFactor = qFactor,
        minFrequencyHz = minFrequencyHz,
        maxFrequencyHz = maxFrequencyHz,
        primitives = PrimitiveId.ALL.filter { supportsPrimitive(it) }.map { PrimitiveId.name(it) },
        tier = bestTier.label,
        apiLevel = apiLevel,
    )
}

/**
 * A [DeviceHaptics] reconstructed from the public contract. The Haptics Lab uses it to draw curves
 * when LocalHaptics is not a [HapticsEngineImpl] (unknown values fall back to the estimates).
 */
internal fun HapticCapabilities.toDeviceHaptics(): DeviceHaptics {
    val supported = PrimitiveId.ALL.filter { PrimitiveId.name(it) in primitives }.toSet()
    return DeviceHaptics(
        apiLevel = apiLevel,
        sdkFull = apiLevel * 100_000,
        hasVibrator = hasVibrator,
        amplitudeControl = hasAmplitudeControl,
        primitives = if (apiLevel >= 31) PrimitiveId.ALL.associateWith { it in supported } else emptyMap(),
        primitiveDurationsMs = emptyMap(),
        predefinedSupport = emptyMap(),
        envelopes = envelopeEffects,
        envelopeMaxControlPoints = 0,
        envelopeMinControlPointMs = 0L,
        envelopeMaxControlPointMs = 0L,
        envelopeMaxDurationMs = 0L,
        resonantFrequencyHz = resonantFrequencyHz,
        qFactor = qFactor,
        minFrequencyHz = minFrequencyHz,
        maxFrequencyHz = maxFrequencyHz,
        maxOutputAccelerationGs = null,
        foam = emptyList(),
        usableRangeHz = null,
        timeline = tier == Tier.Timeline.label,
        presetSupport = emptyMap(),
        presetDurationsMs = emptyMap(),
        multisensory = false,
    )
}

internal object HapticsProbe {

    /** The default vibrator: VibratorManager on API 31+, the deprecated service before. */
    fun vibrator(context: Context): Vibrator? =
        runCatching { if (Build.VERSION.SDK_INT >= 31) Api31.defaultVibrator(context) else legacyVibrator(context) }
            .getOrNull()

    @Suppress("DEPRECATION")
    private fun legacyVibrator(context: Context): Vibrator? =
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

    fun probe(vibrator: Vibrator?, timeline: TimelineBridge?, multisensory: Boolean): DeviceHaptics {
        val api = Build.VERSION.SDK_INT
        val v = vibrator
        if (v == null || !runCatching { v.hasVibrator() }.getOrDefault(false)) return none(api, multisensory)

        val amplitude = runCatching { v.hasAmplitudeControl() }.getOrDefault(false)
        val predefined = if (Build.VERSION.SDK_INT >= 30) runCatching { Api30.predefined(v) }.getOrNull() else null
        val primitives = if (Build.VERSION.SDK_INT >= 31) runCatching { Api31.primitives(v) }.getOrNull() else null
        val resonance = if (Build.VERSION.SDK_INT >= 34) runCatching { Api34.resonance(v) }.getOrNull() else null
        val envelope = if (Build.VERSION.SDK_INT >= 36) runCatching { Api36.envelope(v) }.getOrNull() else null
        val frequency = if (Build.VERSION.SDK_INT >= 36) runCatching { Api36.frequency(v) }.getOrNull() else null
        val presetIds = intArrayOf(PresetId.CLICK, PresetId.TICK, PresetId.LOW_TICK)
        return DeviceHaptics(
            apiLevel = api,
            sdkFull = Sdk.full,
            hasVibrator = true,
            amplitudeControl = amplitude,
            primitives = primitives?.first.orEmpty(),
            primitiveDurationsMs = primitives?.second.orEmpty(),
            predefinedSupport = predefined.orEmpty(),
            envelopes = envelope?.supported == true,
            envelopeMaxControlPoints = envelope?.maxSize ?: 0,
            envelopeMinControlPointMs = envelope?.minPointMs ?: 0L,
            envelopeMaxControlPointMs = envelope?.maxPointMs ?: 0L,
            envelopeMaxDurationMs = envelope?.maxDurationMs ?: 0L,
            resonantFrequencyHz = resonance?.first,
            qFactor = resonance?.second,
            minFrequencyHz = frequency?.minHz,
            maxFrequencyHz = frequency?.maxHz,
            maxOutputAccelerationGs = frequency?.maxG,
            foam = frequency?.foam.orEmpty(),
            usableRangeHz = frequency?.usable,
            timeline = timeline != null,
            presetSupport = timeline?.let { t -> presetIds.associateWith { t.isPresetSupported(v, it) } }.orEmpty(),
            presetDurationsMs = timeline?.let { t -> presetIds.associateWith { t.presetDurationMs(v, it) ?: 0L } }.orEmpty(),
            multisensory = multisensory,
        )
    }

    private fun none(api: Int, multisensory: Boolean) = DeviceHaptics(
        apiLevel = api, sdkFull = Sdk.full, hasVibrator = false, amplitudeControl = false,
        primitives = emptyMap(), primitiveDurationsMs = emptyMap(), predefinedSupport = emptyMap(),
        envelopes = false, envelopeMaxControlPoints = 0, envelopeMinControlPointMs = 0L,
        envelopeMaxControlPointMs = 0L, envelopeMaxDurationMs = 0L, resonantFrequencyHz = null,
        qFactor = null, minFrequencyHz = null, maxFrequencyHz = null, maxOutputAccelerationGs = null,
        foam = emptyList(), usableRangeHz = null, timeline = false, presetSupport = emptyMap(),
        presetDurationsMs = emptyMap(), multisensory = multisensory,
    )

    @RequiresApi(30)
    private object Api30 {
        fun predefined(v: Vibrator): Map<Int, Int> {
            // Constants inline (not a spread array) so lint can check them against @IntDef.
            val support = v.areEffectsSupported(
                VibrationEffect.EFFECT_CLICK,
                VibrationEffect.EFFECT_DOUBLE_CLICK,
                VibrationEffect.EFFECT_TICK,
                VibrationEffect.EFFECT_HEAVY_CLICK,
            )
            val ids = intArrayOf(PredefinedId.CLICK, PredefinedId.DOUBLE_CLICK, PredefinedId.TICK, PredefinedId.HEAVY_CLICK)
            return ids.indices.associate { ids[it] to support[it] }
        }
    }

    @RequiresApi(31)
    private object Api31 {
        fun defaultVibrator(context: Context): Vibrator? =
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator

        fun primitives(v: Vibrator): Pair<Map<Int, Boolean>, Map<Int, Int>> {
            val supported = v.arePrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_SPIN,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            )
            val durations = v.getPrimitiveDurations(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_SPIN,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE,
                VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
            )
            val ids = PrimitiveId.ALL // same order: CLICK(1) .. LOW_TICK(8)
            return ids.indices.associate { ids[it] to supported[it] } to ids.indices.associate { ids[it] to durations[it] }
        }
    }

    @RequiresApi(34)
    private object Api34 {
        fun resonance(v: Vibrator): Pair<Float?, Float?> =
            v.resonantFrequency.takeUnless { it.isNaN() } to v.qFactor.takeUnless { it.isNaN() }
    }

    @RequiresApi(36)
    internal object Api36 {
        class Envelope(val supported: Boolean, val maxSize: Int, val minPointMs: Long, val maxPointMs: Long, val maxDurationMs: Long)

        class Frequency(
            val minHz: Float,
            val maxHz: Float,
            val maxG: Float,
            val foam: List<Pair<Float, Float>>,
            val usable: Pair<Float, Float>?,
        )

        fun envelope(v: Vibrator): Envelope? {
            if (!v.areEnvelopeEffectsSupported()) return null
            // @NonNull in the 36/36.1 stubs, but the 37.2 reference says "null if not supported".
            val info: VibratorEnvelopeEffectInfo? = v.envelopeEffectInfo
            return Envelope(
                supported = true,
                maxSize = info?.maxSize ?: 0,
                minPointMs = info?.minControlPointDurationMillis ?: 0L,
                maxPointMs = info?.maxControlPointDurationMillis ?: 0L,
                maxDurationMs = info?.maxDurationMillis ?: 0L,
            )
        }

        fun frequency(v: Vibrator): Frequency? {
            val profile = v.frequencyProfile ?: return null
            val samples = profile.frequenciesOutputAcceleration
            val foam = (0 until samples.size).map { i -> samples.keyAt(i).toFloat() to (samples.valueAt(i) ?: 0f) }
            val range = profile.getFrequencyRange(0.1f)
            return Frequency(
                minHz = profile.minFrequencyHz,
                maxHz = profile.maxFrequencyHz,
                maxG = profile.maxOutputAccelerationGs,
                foam = foam,
                usable = range?.let { it.lower to it.upper },
            )
        }
    }
}
