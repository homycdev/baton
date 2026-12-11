package com.homycdev.baton.haptics

import android.os.Build
import androidx.annotation.RequiresApi

/** SDK-level helpers that are safe on every API level >= 26 (minSdk). */
internal object Sdk {
    /** Build.VERSION_CODES_FULL encoding is major * 100_000 + minor. BAKLAVA_1 = Android 16 QPR2. */
    const val FULL_36_1: Int = 3_600_001

    /** CINNAMON_BUN_2 = Android 17 QPR2 (SDK 37.2); same value as Build.VERSION_CODES_FULL.CINNAMON_BUN_2. */
    const val FULL_37_2: Int = 3_700_002

    /**
     * Build.VERSION.SDK_INT_FULL. The field only exists on API 36+ (reading it earlier throws
     * NoSuchFieldError), so older releases get a synthesised major * 100_000 value.
     */
    val full: Int by lazy {
        if (Build.VERSION.SDK_INT >= 36) Api36.sdkIntFull() else Build.VERSION.SDK_INT * 100_000
    }

    @RequiresApi(36)
    private object Api36 {
        fun sdkIntFull(): Int = Build.VERSION.SDK_INT_FULL
    }
}

/** VibrationEffect.Composition.PRIMITIVE_* (THUD, SPIN and LOW_TICK need API 31). */
internal object PrimitiveId {
    const val CLICK = 1
    const val THUD = 2
    const val SPIN = 3
    const val QUICK_RISE = 4
    const val SLOW_RISE = 5
    const val QUICK_FALL = 6
    const val TICK = 7
    const val LOW_TICK = 8

    val ALL: IntArray = intArrayOf(CLICK, THUD, SPIN, QUICK_RISE, SLOW_RISE, QUICK_FALL, TICK, LOW_TICK)

    fun name(id: Int): String = when (id) {
        CLICK -> "CLICK"
        THUD -> "THUD"
        SPIN -> "SPIN"
        QUICK_RISE -> "QUICK_RISE"
        SLOW_RISE -> "SLOW_RISE"
        QUICK_FALL -> "QUICK_FALL"
        TICK -> "TICK"
        LOW_TICK -> "LOW_TICK"
        else -> "PRIMITIVE_$id"
    }

    /** Typical durations. Only used when Vibrator.getPrimitiveDurations is unavailable or 0. */
    fun estimateMs(id: Int): Int = when (id) {
        CLICK -> 12
        THUD -> 300
        SPIN -> 150
        QUICK_RISE -> 150
        SLOW_RISE -> 500
        QUICK_FALL -> 100
        TICK -> 5
        LOW_TICK -> 12
        else -> 20
    }

    /** Nominal "brightness" used only to colour Haptics Lab curves. */
    fun nominalSharpness(id: Int): Float = when (id) {
        CLICK -> 0.8f
        TICK -> 0.95f
        LOW_TICK -> 0.3f
        THUD -> 0.15f
        SPIN -> 0.6f
        QUICK_RISE -> 0.6f
        SLOW_RISE -> 0.5f
        QUICK_FALL -> 0.5f
        else -> 0.5f
    }
}

/** VibrationEffect.EFFECT_* (API 29). */
internal object PredefinedId {
    const val CLICK = 0
    const val DOUBLE_CLICK = 1
    const val TICK = 2
    const val HEAVY_CLICK = 5

    fun name(id: Int): String = when (id) {
        CLICK -> "EFFECT_CLICK"
        DOUBLE_CLICK -> "EFFECT_DOUBLE_CLICK"
        TICK -> "EFFECT_TICK"
        HEAVY_CLICK -> "EFFECT_HEAVY_CLICK"
        else -> "EFFECT_$id"
    }
}

/** VibrationEffect.Preset.PRESET_* (SDK 37.2). Same values as the matching primitives. */
internal object PresetId {
    const val CLICK = 1
    const val TICK = 7
    const val LOW_TICK = 8
}

/** android.os.multisensory.MultisensoryManager.TOKEN_* (SDK 37.2). */
internal object Token {
    const val FAILURE_HIGH_EMPHASIS = 0
    const val FAILURE = 1
    const val SUCCESS = 2
    const val START = 3
    const val PAUSE = 4
    const val STOP = 5
    const val CANCEL = 6
    const val SWITCH_ON = 7
    const val SWITCH_OFF = 8
    const val UNLOCK = 9
    const val LOCK = 10
    const val LONG_PRESS = 11
    const val SWIPE_INDICATOR_THRESHOLD_LIMIT = 12
    const val TAP_HIGH_EMPHASIS = 13
    const val TAP_MEDIUM_EMPHASIS = 14
    const val TAP_LOW_EMPHASIS = 15
    const val DRAG_INDICATOR_THRESHOLD_LIMIT = 16
    const val DRAG_INDICATOR_CONTINUOUS = 17
    const val DRAG_INDICATOR_DISCRETE = 18
    const val KEYPRESS_STANDARD = 19
    const val KEYPRESS_SPACEBAR = 20
    const val KEYPRESS_RETURN = 21
    const val KEYPRESS_DELETE = 22
}

/** Rendering tiers, richest first. Labels are what HapticCapabilities.tier shows. */
internal enum class Tier(val label: String) {
    /** SDK 37.2 VibrationEffect.Builder: presets + envelopes on one timeline, framework fallback. */
    Timeline("Timeline"),

    /** API 36 VibrationEffect.BasicEnvelopeBuilder (intensity + sharpness control points). */
    Envelope("Envelope"),

    /** API 31 VibrationEffect.Composition primitives (API 30 lacks THUD/SPIN/LOW_TICK). */
    Primitives("Primitives"),

    /** API 26 VibrationEffect.createWaveform(timings, amplitudes, -1); needs amplitude control. */
    Waveform("Waveform"),

    /** API 29 VibrationEffect.createPredefined (EFFECT_CLICK, ...). */
    Predefined("Predefined"),

    /** API 26 on/off VibrationEffect.createWaveform(timings, -1). */
    Basic("Basic"),

    None("None"),
}

/** Which user setting / platform policy a vibration falls under. */
internal enum class Usage {
    /** VibrationAttributes.USAGE_TOUCH: a direct response to the user's own touch. */
    Touch,

    /** VibrationAttributes.USAGE_MEDIA: an accompaniment to on-screen motion (streaming texture). */
    Media,

    /** VibrationAttributes.USAGE_NOTIFICATION: a spontaneous event that seeks attention. */
    Notification,
}

/**
 * The engine's vocabulary, one entry per [HapticSignature]. Kept separate from the contract so
 * engine-only effects can be added later without touching callers.
 */
internal enum class Effect(val signature: HapticSignature) {
    Tick(HapticSignature.Tick),
    Press(HapticSignature.Press),
    Detent(HapticSignature.Detent),
    Armed(HapticSignature.Armed),
    Approve(HapticSignature.Approve),
    Deny(HapticSignature.Deny),
    Knock(HapticSignature.Knock),
    Chime(HapticSignature.Chime),
    Alarm(HapticSignature.Alarm),
    Spark(HapticSignature.Spark),
    Texture(HapticSignature.Texture),
    Disconnect(HapticSignature.Disconnect),
    Reconnect(HapticSignature.Reconnect),

    /** Bloop: a soft click with a tiny echo. */
    Message(HapticSignature.Message);

    val title: String get() = signature.label
    val blurb: String get() = signature.description
}

/** Exhaustive on purpose: adding a HapticSignature without a recipe fails compilation. */
internal fun HapticSignature.toEffect(): Effect = when (this) {
    HapticSignature.Tick -> Effect.Tick
    HapticSignature.Press -> Effect.Press
    HapticSignature.Detent -> Effect.Detent
    HapticSignature.Armed -> Effect.Armed
    HapticSignature.Approve -> Effect.Approve
    HapticSignature.Deny -> Effect.Deny
    HapticSignature.Knock -> Effect.Knock
    HapticSignature.Chime -> Effect.Chime
    HapticSignature.Alarm -> Effect.Alarm
    HapticSignature.Spark -> Effect.Spark
    HapticSignature.Texture -> Effect.Texture
    HapticSignature.Disconnect -> Effect.Disconnect
    HapticSignature.Reconnect -> Effect.Reconnect
    HapticSignature.Message -> Effect.Message
}

/** Envelope control point: ramp to [intensity] / [sharpness] (both 0..1) over [ms]. */
internal data class EnvPoint(val intensity: Float, val sharpness: Float, val ms: Long)

/** A BasicEnvelopeBuilder recipe. Starts at intensity 0 and must end at intensity 0. */
internal data class EnvelopeRecipe(val initialSharpness: Float, val points: List<EnvPoint>) {
    init {
        require(points.isNotEmpty() && points.last().intensity == 0f) {
            "A basic envelope must end at intensity 0"
        }
    }

    val durationMs: Long get() = points.sumOf { it.ms }
}

/**
 * The rules a BasicEnvelopeBuilder effect must satisfy before it reaches a device. One function so
 * SignatureBook's tests and the Haptics Lab's envelope playground enforce exactly the same rules.
 */
internal object EnvelopeRules {
    /** Baton never emits more control points, even where VibratorEnvelopeEffectInfo allows more. */
    const val MAX_POINTS = 16

    /** Every envelope-capable device must accept control points of this length. */
    const val MIN_POINT_MS = 20L

    /** Problems with an envelope (empty = valid). Limits default to the platform guarantees. */
    fun problems(
        initialSharpness: Float,
        points: List<EnvPoint>,
        maxPoints: Int = MAX_POINTS,
        minPointMs: Long = MIN_POINT_MS,
        maxPointMs: Long = Long.MAX_VALUE,
        maxTotalMs: Long = Long.MAX_VALUE,
    ): List<String> = buildList {
        if (points.isEmpty()) {
            add("An envelope needs at least one control point")
            return@buildList
        }
        if (points.size > maxPoints) add("${points.size} control points; the limit is $maxPoints")
        if (points.last().intensity != 0f) add("The last control point must reach intensity 0")
        if (initialSharpness !in 0f..1f) add("Initial sharpness $initialSharpness is outside 0..1")
        points.forEachIndexed { i, p ->
            val n = i + 1
            if (p.intensity !in 0f..1f) add("Point $n: intensity ${p.intensity} is outside 0..1")
            if (p.sharpness !in 0f..1f) add("Point $n: sharpness ${p.sharpness} is outside 0..1")
            if (p.ms < minPointMs) add("Point $n lasts ${p.ms} ms; the minimum is $minPointMs ms")
            if (p.ms > maxPointMs) add("Point $n lasts ${p.ms} ms; the maximum is $maxPointMs ms")
        }
        val total = points.sumOf { it.ms }
        if (total > maxTotalMs) add("The envelope lasts $total ms; the maximum is $maxTotalMs ms")
    }

    fun problems(recipe: EnvelopeRecipe): List<String> = problems(recipe.initialSharpness, recipe.points)
}

/** One composition primitive; [delayMs] is the pause before it (DELAY_TYPE_PAUSE). */
internal data class PrimitiveStep(val id: Int, val scale: Float, val delayMs: Int = 0)

/** createWaveform(timings, amplitudes, -1). Index 0 is the initial delay (amplitude 0). */
internal class WaveRecipe(val timings: LongArray, val amplitudes: IntArray) {
    init {
        require(timings.size == amplitudes.size) { "timings and amplitudes differ in length" }
    }

    /** On/off pattern (off, on, off, ...) for NotificationChannel.setVibrationPattern. */
    fun toOnOffPattern(): LongArray {
        val out = ArrayList<Long>()
        var on = false
        var acc = 0L
        for (i in timings.indices) {
            val segmentOn = amplitudes[i] > 0
            if (segmentOn == on) {
                acc += timings[i]
            } else {
                out += acc
                acc = timings[i]
                on = segmentOn
            }
        }
        out += acc
        return out.toLongArray()
    }
}

/** An element of an SDK 37.2 timeline, anchored at an absolute start time. */
internal sealed interface TimelineEvent {
    val startMs: Long
}

internal data class PresetAt(override val startMs: Long, val presetId: Int, val scale: Float) : TimelineEvent

internal data class EnvelopeAt(override val startMs: Long, val envelope: EnvelopeRecipe) : TimelineEvent

/** Richer, longer version of a signature for a notification channel (felt in a pocket). */
internal class ChannelVariant(
    val envelope: EnvelopeRecipe?,
    val primitives: List<PrimitiveStep>?,
    val wave: WaveRecipe?,
    val pattern: LongArray,
) {
    companion object {
        fun of(spec: Spec): ChannelVariant = ChannelVariant(
            envelope = spec.envelope,
            primitives = spec.primitives.firstOrNull(),
            wave = spec.wave,
            pattern = spec.legacy ?: spec.wave?.toOnOffPattern() ?: longArrayOf(0, 40),
        )
    }
}

/** Everything the engine needs to render one signature on any device. */
internal class Spec(
    val effect: Effect,
    val usage: Usage,
    /** Higher wins while another Baton vibration is still playing. */
    val priority: Int,
    /** Re-triggers closer than this are dropped (debounce / anti-buzz). */
    val minIntervalMs: Long,
    /** Tiers to try, in order; the first one this device supports wins. */
    val order: List<Tier>,
    val timeline: List<TimelineEvent>? = null,
    val envelope: EnvelopeRecipe? = null,
    /** Candidate compositions; the first whose primitives are all supported wins. */
    val primitives: List<List<PrimitiveStep>> = emptyList(),
    val wave: WaveRecipe? = null,
    val predefined: Int? = null,
    /** On/off timings starting with an off period; null = stay silent on such devices. */
    val legacy: LongArray? = null,
    val channel: ChannelVariant? = null,
    /** Optional SDK 37.2 MultisensoryManager token for the "system feel" experiment. */
    val token: Int? = null,
)

/** One concrete way to render a signature. */
internal sealed interface Plan {
    val tier: Tier
}

internal class TimelinePlan(val events: List<TimelineEvent>) : Plan {
    override val tier: Tier get() = Tier.Timeline
}

internal class EnvelopePlan(val recipe: EnvelopeRecipe) : Plan {
    override val tier: Tier get() = Tier.Envelope
}

internal class PrimitivePlan(val steps: List<PrimitiveStep>) : Plan {
    override val tier: Tier get() = Tier.Primitives
}

internal class WaveformPlan(val recipe: WaveRecipe) : Plan {
    override val tier: Tier get() = Tier.Waveform
}

internal class PredefinedPlan(val id: Int) : Plan {
    override val tier: Tier get() = Tier.Predefined
}

internal class LegacyPlan(val timings: LongArray) : Plan {
    override val tier: Tier get() = Tier.Basic
}

/** A sample of a signature's intensity curve for the Haptics Lab (sharpness colours it). */
internal data class TracePoint(val tMs: Long, val intensity: Float, val sharpness: Float)
