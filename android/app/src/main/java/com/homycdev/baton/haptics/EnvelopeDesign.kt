package com.homycdev.baton.haptics

import kotlin.math.roundToInt

/** A control point drawn in the Haptics Lab playground: time from the start, intensity and sharpness 0..1. */
internal data class DesignPoint(val timeMs: Long, val intensity: Float, val sharpness: Float)

/** What the playground may draw on this device. Build it with [DesignLimits.of]. */
internal data class DesignLimits(
    val maxPoints: Int = EnvelopeRules.MAX_POINTS,
    /** Shortest step between two points (and from the start to the first point). */
    val minStepMs: Long = EnvelopeRules.MIN_POINT_MS,
    /** Longest step (VibratorEnvelopeEffectInfo.getMaxControlPointDurationMillis). */
    val maxStepMs: Long = Long.MAX_VALUE,
    /** Width of the canvas; also the longest design. */
    val windowMs: Long = EnvelopeDesign.WINDOW_MS,
) {
    init {
        require(maxPoints >= 2) { "maxPoints must be at least 2" }
        require(minStepMs > 0 && maxStepMs >= minStepMs) { "bad step range $minStepMs..$maxStepMs" }
        require(windowMs >= 2 * minStepMs) { "the window must hold at least two steps" }
    }

    /** How many points fit: [maxPoints], and never more than the window holds at [minStepMs] spacing. */
    val capacity: Int get() = minOf(maxPoints.toLong(), windowMs / minStepMs).toInt()

    companion object {
        /** The platform minimums merged with what this vibrator reports (0 = not reported). */
        fun of(device: DeviceHaptics): DesignLimits {
            val minStep = maxOf(EnvelopeRules.MIN_POINT_MS, device.envelopeMinControlPointMs)
            val maxStep = device.envelopeMaxControlPointMs.takeIf { it >= minStep } ?: Long.MAX_VALUE
            val maxPoints = device.envelopeMaxControlPoints.takeIf { it > 0 }
                ?.coerceAtMost(EnvelopeRules.MAX_POINTS) ?: EnvelopeRules.MAX_POINTS
            val window = device.envelopeMaxDurationMs.takeIf { it >= 2 * minStep }
                ?.coerceAtMost(EnvelopeDesign.WINDOW_MS) ?: EnvelopeDesign.WINDOW_MS
            return DesignLimits(maxPoints.coerceAtLeast(2), minStep, maxStep, maxOf(window, 2 * minStep))
        }
    }
}

/** Result of [EnvelopeDesign.insert]: the new design and the index of the added point. */
internal data class Insertion(val points: List<DesignPoint>, val index: Int)

/** Ready-made designs for the playground. */
internal enum class DesignPreset(val label: String) {
    Heartbeat("Heartbeat"),
    Rise("Rise"),
    Rain("Rain"),
    Purr("Purr"),
    Knock("Knock");

    val points: List<DesignPoint>
        get() = when (this) {
            Heartbeat -> listOf(p(25, 1f, 0.3f), p(85, 0f, 0.25f), p(125, 0.7f, 0.3f), p(215, 0f, 0.2f))
            Rise -> listOf(p(300, 0.35f, 0.2f), p(550, 0.8f, 0.6f), p(650, 1f, 0.9f), p(690, 0f, 0.9f))
            Rain -> listOf(
                p(20, 0.5f, 0.9f), p(45, 0f, 0.9f), p(85, 0.3f, 0.95f), p(110, 0f, 0.95f),
                p(150, 0.7f, 0.85f), p(175, 0f, 0.85f), p(230, 0.25f, 1f), p(255, 0f, 1f),
                p(290, 0.45f, 0.9f), p(315, 0f, 0.9f), p(370, 0.35f, 0.95f), p(395, 0f, 0.95f),
            )
            Purr -> listOf(
                p(40, 0.5f, 0.1f), p(80, 0.25f, 0.05f), p(120, 0.6f, 0.12f), p(160, 0.25f, 0.05f),
                p(200, 0.6f, 0.12f), p(240, 0.25f, 0.05f), p(280, 0.55f, 0.1f), p(320, 0.2f, 0.05f),
                p(360, 0.45f, 0.1f), p(400, 0.15f, 0.05f), p(440, 0.3f, 0.08f), p(500, 0f, 0f),
            )
            Knock -> SignatureBook.spec(Effect.Knock).envelope?.let(EnvelopeDesign::fromRecipe).orEmpty()
        }

    private companion object {
        fun p(t: Long, intensity: Float, sharpness: Float) = DesignPoint(t, intensity, sharpness)
    }
}

/**
 * Pure editing, validation and approximation logic for the envelope playground. Every function
 * returns a new list; a design is "normalised" when it is sorted, its values are inside 0..1, its
 * steps respect [DesignLimits], it fits the window and its last point has intensity 0.
 */
internal object EnvelopeDesign {
    /** Width of the playground canvas. */
    const val WINDOW_MS = 1_000L

    /** Length of the decay added after a point placed beyond the end. */
    private const val TAIL_MS = 40L

    /** Intensities at or below this are treated as silence by the approximations. */
    private const val SILENT = 0.01f

    fun durationMs(points: List<DesignPoint>): Long = points.lastOrNull()?.timeMs ?: 0L

    fun isSilent(points: List<DesignPoint>): Boolean = points.none { it.intensity > SILENT }

    /** Sorts, clamps values and spacing to [limits], keeps at most `limits.capacity` points and ends at 0. */
    fun normalize(points: List<DesignPoint>, limits: DesignLimits): List<DesignPoint> {
        val sorted = points.map { it.cleaned() }.sortedBy { it.timeMs }.take(limits.capacity)
        if (sorted.isEmpty()) return emptyList()
        val times = LongArray(sorted.size)
        var prev = 0L
        for (i in sorted.indices) { // forward: minimum and maximum step
            times[i] = sorted[i].timeMs.coerceIn(prev + limits.minStepMs, satAdd(prev, limits.maxStepMs))
            prev = times[i]
        }
        var next = limits.windowMs + limits.minStepMs
        for (i in sorted.indices.reversed()) { // backward: fit the window (capacity guarantees room)
            times[i] = minOf(times[i], next - limits.minStepMs)
            next = times[i]
        }
        return sorted.mapIndexed { i, p ->
            p.copy(timeMs = times[i], intensity = if (i == sorted.lastIndex) 0f else p.intensity)
        }
    }

    /** Moves point [index] as close to ([timeMs], [intensity]) as the limits allow. The end point stays at 0. */
    fun move(points: List<DesignPoint>, index: Int, timeMs: Long, intensity: Float, limits: DesignLimits): List<DesignPoint> {
        if (index !in points.indices) return points
        val (lo, hi) = timeBounds(points, index, limits)
        val t = if (lo <= hi) timeMs.coerceIn(lo, hi) else points[index].timeMs
        val i = if (index == points.lastIndex) 0f else clamp01(intensity)
        return points.toMutableList().also { it[index] = points[index].copy(timeMs = t, intensity = i) }
    }

    /** The time range point [index] may occupy without breaking a limit. */
    fun timeBounds(points: List<DesignPoint>, index: Int, limits: DesignLimits): Pair<Long, Long> {
        val prev = if (index <= 0) 0L else points[index - 1].timeMs
        var lo = prev + limits.minStepMs
        var hi = satAdd(prev, limits.maxStepMs)
        if (index < points.lastIndex) {
            val next = points[index + 1].timeMs
            lo = maxOf(lo, next - limits.maxStepMs)
            hi = minOf(hi, next - limits.minStepMs)
        } else {
            hi = minOf(hi, limits.windowMs)
        }
        return lo to hi
    }

    fun setSharpness(points: List<DesignPoint>, index: Int, sharpness: Float): List<DesignPoint> {
        if (index !in points.indices) return points
        return points.toMutableList().also { it[index] = points[index].copy(sharpness = clamp01(sharpness)) }
    }

    /**
     * Adds a point near ([timeMs], [intensity]). Beyond the end it adds the point plus a new end
     * (two slots). Returns null when there is no room (point count or spacing).
     */
    fun insert(points: List<DesignPoint>, timeMs: Long, intensity: Float, limits: DesignLimits): Insertion? {
        val level = clamp01(intensity)
        val min = limits.minStepMs
        val end = points.lastOrNull()
        val lastTime = end?.timeMs ?: 0L
        if (end == null || timeMs >= lastTime) {
            if (points.size + 2 > limits.capacity) return null
            val lo = lastTime + min
            val hi = minOf(satAdd(lastTime, limits.maxStepMs), limits.windowMs - min)
            if (lo > hi) return null
            val t = timeMs.coerceIn(lo, hi)
            val tail = minOf(t + maxOf(min, TAIL_MS), limits.windowMs, satAdd(t, limits.maxStepMs))
            if (tail - t < min) return null
            val sharpness = end?.sharpness ?: 0.5f
            return Insertion(points + DesignPoint(t, level, sharpness) + DesignPoint(tail, 0f, sharpness), points.size)
        }
        if (points.size + 1 > limits.capacity) return null
        val k = points.indexOfFirst { it.timeMs > timeMs }
        val prevTime = if (k == 0) 0L else points[k - 1].timeMs
        val lo = prevTime + min
        val hi = points[k].timeMs - min
        if (lo > hi) return null
        val t = timeMs.coerceIn(lo, hi)
        val sharpness = sharpnessAt(points, t.toFloat())
        return Insertion(points.take(k) + DesignPoint(t, level, sharpness) + points.drop(k), k)
    }

    /** Removes point [index]; null when it is the end point, the design would drop below two points, or a step would get too long. */
    fun remove(points: List<DesignPoint>, index: Int, limits: DesignLimits): List<DesignPoint>? {
        if (points.size <= 2 || index !in 0 until points.lastIndex) return null
        val prev = if (index == 0) 0L else points[index - 1].timeMs
        if (points[index + 1].timeMs - prev > limits.maxStepMs) return null
        return points.filterIndexed { i, _ -> i != index }
    }

    /** Envelope control points (relative durations). The ramp to the first point starts at 0 ms. */
    fun toEnvPoints(points: List<DesignPoint>): List<EnvPoint> {
        var prev = 0L
        return points.map { p -> EnvPoint(p.intensity, p.sharpness, p.timeMs - prev).also { prev = p.timeMs } }
    }

    fun initialSharpness(points: List<DesignPoint>): Float = points.firstOrNull()?.sharpness ?: 0.5f

    /** The BasicEnvelopeBuilder recipe, or null when the design is invalid (see [validate]). */
    fun toRecipe(points: List<DesignPoint>, limits: DesignLimits): EnvelopeRecipe? {
        if (validate(points, limits).isNotEmpty()) return null
        return EnvelopeRecipe(initialSharpness(points), toEnvPoints(points))
    }

    /** The same rules SignatureBook's envelopes must pass ([EnvelopeRules]), with this device's limits. */
    fun validate(points: List<DesignPoint>, limits: DesignLimits): List<String> = EnvelopeRules.problems(
        initialSharpness = initialSharpness(points),
        points = toEnvPoints(points),
        maxPoints = limits.maxPoints,
        minPointMs = limits.minStepMs,
        maxPointMs = limits.maxStepMs,
        maxTotalMs = limits.windowMs,
    )

    /** Cumulative design points of an envelope recipe (for presets). */
    fun fromRecipe(recipe: EnvelopeRecipe): List<DesignPoint> {
        var t = 0L
        return recipe.points.map { p ->
            t += p.ms
            DesignPoint(t, p.intensity, p.sharpness)
        }
    }

    /** Linear intensity at [tMs]; the design starts at intensity 0 at 0 ms and is silent after its end. */
    fun intensityAt(points: List<DesignPoint>, tMs: Float): Float =
        if (tMs > durationMs(points)) 0f else interpolate(points, tMs) { it.intensity }

    fun sharpnessAt(points: List<DesignPoint>, tMs: Float): Float =
        if (points.isEmpty()) 0.5f else interpolate(points, tMs, startValue = points.first().sharpness) { it.sharpness }

    /** The curve the playground draws (same shape EffectFactory traces for the envelope). */
    fun trace(points: List<DesignPoint>): List<TracePoint> {
        if (points.isEmpty()) return emptyList()
        return listOf(TracePoint(0L, 0f, points.first().sharpness)) +
            points.map { TracePoint(it.timeMs, it.intensity, it.sharpness) }
    }

    /** Amplitude-waveform approximation (sharpness is lost). Null when the design is silent. */
    fun toWaveform(points: List<DesignPoint>, stepMs: Long = 10L): WaveRecipe? {
        val total = durationMs(points)
        if (total <= 0L || isSilent(points)) return null
        val timings = ArrayList<Long>()
        val amplitudes = ArrayList<Int>()
        var t = 0L
        while (t < total) {
            val d = minOf(stepMs, total - t)
            val a = amplitude(intensityAt(points, t + d / 2f))
            if (amplitudes.isNotEmpty() && amplitudes.last() == a) {
                timings[timings.lastIndex] = timings.last() + d
            } else {
                timings += d
                amplitudes += a
            }
            t += d
        }
        return WaveRecipe(timings.toLongArray(), amplitudes.toIntArray())
    }

    /** createWaveform amplitude for an envelope intensity: 0 stays off, anything else is at least 16. */
    fun amplitude(intensity: Float): Int =
        if (intensity <= SILENT) 0 else (16f + 239f * clamp01(intensity)).roundToInt().coerceIn(1, 255)

    /**
     * Primitive approximation: one transient per peak (TICK when crisp, LOW_TICK when round, CLICK
     * otherwise), a QUICK_RISE / SLOW_RISE before long swells and a QUICK_FALL after long decays,
     * when supported. Empty when CLICK is unsupported or the design is silent.
     */
    fun toPrimitives(
        points: List<DesignPoint>,
        supported: (Int) -> Boolean,
        durationMs: (Int) -> Int,
    ): List<PrimitiveStep> {
        if (!supported(PrimitiveId.CLICK) || isSilent(points)) return emptyList()
        val full = listOf(DesignPoint(0L, 0f, points.first().sharpness)) + points
        val steps = ArrayList<PrimitiveStep>()
        var cursor = 0L // when the previous primitive ends
        for (k in 1 until full.size) {
            val peak = full[k]
            val nextLevel = if (k == full.lastIndex) 0f else full[k + 1].intensity
            if (peak.intensity < 0.05f || peak.intensity <= full[k - 1].intensity || peak.intensity < nextLevel) continue
            var v = k
            while (v > 0 && full[v - 1].intensity < full[v].intensity) v--
            var m = k
            while (m < full.lastIndex && full[m + 1].intensity < full[m].intensity) m++
            val riseMs = peak.timeMs - full[v].timeMs
            val fallMs = full[m].timeMs - peak.timeMs

            val rise = when {
                riseMs >= 400 && supported(PrimitiveId.SLOW_RISE) -> PrimitiveId.SLOW_RISE
                riseMs >= 150 && supported(PrimitiveId.QUICK_RISE) -> PrimitiveId.QUICK_RISE
                else -> null
            }
            if (rise != null) {
                val d = durationMs(rise).toLong().coerceAtLeast(1L)
                val start = maxOf(cursor, peak.timeMs - d)
                steps += PrimitiveStep(rise, clamp01(peak.intensity * 0.8f), (start - cursor).toInt())
                cursor = start + d
            }
            val transient = when {
                peak.sharpness >= 0.6f && supported(PrimitiveId.TICK) -> PrimitiveId.TICK
                peak.sharpness < 0.3f && supported(PrimitiveId.LOW_TICK) -> PrimitiveId.LOW_TICK
                else -> PrimitiveId.CLICK
            }
            val start = maxOf(cursor, peak.timeMs)
            steps += PrimitiveStep(transient, clamp01(peak.intensity), (start - cursor).toInt())
            cursor = start + durationMs(transient).toLong().coerceAtLeast(1L)
            if (fallMs >= 150 && supported(PrimitiveId.QUICK_FALL)) {
                steps += PrimitiveStep(PrimitiveId.QUICK_FALL, clamp01(peak.intensity * 0.6f), 0)
                cursor += durationMs(PrimitiveId.QUICK_FALL).toLong().coerceAtLeast(1L)
            }
        }
        return steps
    }

    /** On/off approximation (off, on, off, ...) for motors without amplitude control. Null when silent. */
    fun toOnOff(points: List<DesignPoint>, stepMs: Long = 5L): LongArray? {
        val total = durationMs(points)
        if (total <= 0L || isSilent(points)) return null
        val threshold = maxOf(0.05f, points.maxOf { it.intensity } * 0.5f)
        val segments = ArrayList<Long>() // alternating off, on, off, ...
        var on = false
        var acc = 0L
        var t = 0L
        while (t < total) {
            val d = minOf(stepMs, total - t)
            val segmentOn = intensityAt(points, t + d / 2f) >= threshold
            if (segmentOn == on) {
                acc += d
            } else {
                segments += acc
                acc = d
                on = segmentOn
            }
            t += d
        }
        segments += acc
        if (segments.size % 2 == 1) segments.removeAt(segments.lastIndex) // drop the trailing off period
        for (i in 1 until segments.size step 2) segments[i] = segments[i].coerceAtLeast(10L)
        return if (segments.size >= 2) segments.toLongArray() else null
    }

    private inline fun interpolate(
        points: List<DesignPoint>,
        tMs: Float,
        startValue: Float = 0f,
        value: (DesignPoint) -> Float,
    ): Float {
        if (points.isEmpty() || tMs < 0f) return startValue
        var t0 = 0f
        var v0 = startValue
        for (p in points) {
            val t1 = p.timeMs.toFloat()
            val v1 = value(p)
            if (tMs <= t1) {
                val span = t1 - t0
                return if (span <= 0f) v1 else v0 + (v1 - v0) * ((tMs - t0) / span)
            }
            t0 = t1
            v0 = v1
        }
        return v0
    }

    private fun DesignPoint.cleaned() = DesignPoint(timeMs.coerceAtLeast(0L), clamp01(intensity), clamp01(sharpness))

    private fun clamp01(v: Float): Float = if (v.isNaN()) 0f else v.coerceIn(0f, 1f)

    private fun satAdd(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b
}
