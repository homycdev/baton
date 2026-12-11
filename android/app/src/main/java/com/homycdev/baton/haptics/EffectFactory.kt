package com.homycdev.baton.haptics

import android.os.Build
import android.os.VibrationEffect
import androidx.annotation.RequiresApi
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** API 36 envelope construction shared by the Envelope tier, the timeline and channels. */
@RequiresApi(36)
internal object EnvelopeBuilders {
    fun basic(
        recipe: EnvelopeRecipe,
        gain: Float,
        minPointMs: Long,
        maxPointMs: Long = Long.MAX_VALUE,
    ): VibrationEffect.BasicEnvelopeBuilder {
        val builder = VibrationEffect.BasicEnvelopeBuilder()
            .setInitialSharpness(recipe.initialSharpness.coerceIn(0f, 1f))
        for (p in recipe.points) {
            builder.addControlPoint(
                (p.intensity * gain).coerceIn(0f, 1f),
                p.sharpness.coerceIn(0f, 1f),
                p.ms.coerceIn(minPointMs, maxPointMs),
            )
        }
        return builder
    }
}

/** API 31 compositions (Baton does not use primitives on API 30). */
@RequiresApi(31)
internal object Compositions {
    fun build(steps: List<PrimitiveStep>, gain: Float): VibrationEffect {
        val composition = VibrationEffect.startComposition()
        for (s in steps) composition.addPrimitive(s.id, (s.scale * gain).coerceIn(0f, 1f), s.delayMs)
        return composition.compose()
    }
}

/** Turns plans into VibrationEffects and into curves for the Haptics Lab. */
internal class EffectFactory(private val device: DeviceHaptics, private val timeline: TimelineBridge?) {

    /** [gain] is the user's intensity (0..1). Returns null when this API level cannot render [plan]. */
    fun build(plan: Plan, gain: Float): VibrationEffect? = when (plan) {
        is TimelinePlan ->
            if (Build.VERSION.SDK_INT >= 36 && timeline != null) {
                timeline.build(plan.events, gain, device.minPointMs, device.maxPointMs)
            } else {
                null
            }
        is EnvelopePlan ->
            if (Build.VERSION.SDK_INT >= 36) {
                EnvelopeBuilders.basic(plan.recipe, gain, device.minPointMs, device.maxPointMs).build()
            } else {
                null
            }
        is PrimitivePlan -> if (Build.VERSION.SDK_INT >= 31) Compositions.build(plan.steps, gain) else null
        is WaveformPlan -> VibrationEffect.createWaveform(plan.recipe.timings, amplitudes(plan.recipe.amplitudes, gain), -1)
        is PredefinedPlan -> if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(plan.id) else null
        is LegacyPlan -> VibrationEffect.createWaveform(plan.timings, -1)
    }

    /** One streaming-texture grain at [level] (0..1, already multiplied by the user's intensity). */
    fun grain(plan: Plan, level: Float): VibrationEffect? = when (plan) {
        is PrimitivePlan -> build(PrimitivePlan(plan.steps.map { it.copy(scale = level) }), 1f)
        is TimelinePlan -> build(TimelinePlan(plan.events.map { if (it is PresetAt) it.copy(scale = level) else it }), 1f)
        is EnvelopePlan -> {
            val r = plan.recipe
            val points = r.points.mapIndexed { i, p -> if (i == 0) p.copy(intensity = level) else p }
            build(EnvelopePlan(EnvelopeRecipe(r.initialSharpness, points)), 1f)
        }
        is WaveformPlan -> VibrationEffect.createOneShot(12, (level * 400f).roundToInt().coerceIn(30, 160))
        else -> null
    }

    /** Raw amplitudes are linear drive; perceived strength is roughly logarithmic, hence sqrt. */
    private fun amplitudes(source: IntArray, gain: Float): IntArray {
        val k = sqrt(gain.coerceIn(0f, 1f))
        return IntArray(source.size) { i ->
            val a = source[i]
            if (a <= 0) 0 else (a * k).roundToInt().coerceIn(1, 255)
        }
    }

    fun durationMs(plan: Plan): Long = trace(plan).lastOrNull()?.tMs ?: 0L

    /** Approximate intensity curve of what [plan] plays, for drawing and for arbitration. */
    fun trace(plan: Plan): List<TracePoint> {
        val out = ArrayList<TracePoint>()
        fun add(t: Long, intensity: Float, sharpness: Float) {
            out += TracePoint(t, intensity.coerceIn(0f, 1f), sharpness.coerceIn(0f, 1f))
        }
        fun envelope(start: Long, r: EnvelopeRecipe) {
            var t = start
            add(t, 0f, r.initialSharpness)
            for (p in r.points) {
                t += p.ms.coerceIn(device.minPointMs, device.maxPointMs)
                add(t, p.intensity, p.sharpness)
            }
        }
        fun pulse(start: Long, id: Int, scale: Float, durationMs: Long) {
            val d = durationMs.coerceAtLeast(2L)
            val s = PrimitiveId.nominalSharpness(id)
            when (id) {
                PrimitiveId.QUICK_RISE, PrimitiveId.SLOW_RISE -> {
                    add(start, 0f, s); add(start + d, scale, s); add(start + d + 1, 0f, s)
                }
                PrimitiveId.SPIN -> {
                    add(start, 0f, s); add(start + d / 2, scale, s); add(start + d, 0f, s)
                }
                PrimitiveId.THUD -> {
                    add(start, 0f, s); add(start + d / 10 + 1, scale, s); add(start + d, 0f, s)
                }
                else -> {
                    add(start, 0f, s); add(start + 1, scale, s); add(start + d, 0f, s)
                }
            }
        }
        when (plan) {
            is TimelinePlan -> for (e in plan.events.sortedBy { it.startMs }) {
                when (e) {
                    // Preset ids equal the primitive ids they correspond to.
                    is PresetAt -> pulse(e.startMs, e.presetId, e.scale, device.presetMs(e.presetId))
                    is EnvelopeAt -> envelope(e.startMs, e.envelope)
                }
            }
            is EnvelopePlan -> envelope(0L, plan.recipe)
            is PrimitivePlan -> {
                var t = 0L
                for (step in plan.steps) {
                    t += step.delayMs
                    val d = device.primitiveMs(step.id).toLong()
                    pulse(t, step.id, step.scale, d)
                    t += d
                }
            }
            is WaveformPlan -> {
                var t = 0L
                plan.recipe.timings.forEachIndexed { i, ms ->
                    val a = plan.recipe.amplitudes[i] / 255f
                    add(t, a, 0.5f)
                    t += ms
                    add(t, a, 0.5f)
                }
            }
            is PredefinedPlan -> when (plan.id) {
                PredefinedId.DOUBLE_CLICK -> {
                    pulse(0L, PrimitiveId.CLICK, 1f, 20L); pulse(100L, PrimitiveId.CLICK, 1f, 20L)
                }
                PredefinedId.HEAVY_CLICK -> pulse(0L, PrimitiveId.CLICK, 1f, 30L)
                PredefinedId.TICK -> pulse(0L, PrimitiveId.TICK, 0.6f, 10L)
                else -> pulse(0L, PrimitiveId.CLICK, 0.9f, 20L)
            }
            is LegacyPlan -> {
                var t = 0L
                plan.timings.forEachIndexed { i, ms ->
                    val a = if (i % 2 == 1) 1f else 0f
                    add(t, a, 0.5f)
                    t += ms
                    add(t, a, 0.5f)
                }
            }
        }
        return out
    }
}
