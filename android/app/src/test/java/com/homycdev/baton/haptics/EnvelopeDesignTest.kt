package com.homycdev.baton.haptics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM checks of the Haptics Lab envelope playground: validation, clamping and approximations. */
class EnvelopeDesignTest {

    private val limits = DesignLimits()

    private fun pt(t: Long, intensity: Float, sharpness: Float = 0.5f) = DesignPoint(t, intensity, sharpness)

    private fun <T : Any> nn(value: T?, message: String = "unexpected null"): T {
        assertNotNull(message, value)
        return value!!
    }

    /** The invariants every normalised design must keep. */
    private fun assertNormalised(points: List<DesignPoint>, l: DesignLimits = limits) {
        assertTrue("empty design", points.isNotEmpty())
        assertTrue("${points.size} points > ${l.capacity}", points.size <= l.capacity)
        assertEquals("must end at intensity 0", 0f, points.last().intensity)
        assertTrue("longer than the window: $points", points.last().timeMs <= l.windowMs)
        var prev = 0L
        points.forEach { p ->
            assertTrue("step shorter than ${l.minStepMs} ms at $p in $points", p.timeMs - prev >= l.minStepMs)
            assertTrue("step longer than ${l.maxStepMs} ms at $p in $points", p.timeMs - prev <= l.maxStepMs)
            assertTrue("intensity outside 0..1 at $p", p.intensity in 0f..1f)
            assertTrue("sharpness outside 0..1 at $p", p.sharpness in 0f..1f)
            prev = p.timeMs
        }
        assertEquals("not valid by EnvelopeRules: $points", emptyList<String>(), EnvelopeDesign.validate(points, l))
    }

    @Test
    fun presetsAreValidEnvelopes() {
        DesignPreset.entries.forEach { preset ->
            val points = preset.points
            assertNormalised(points)
            assertEquals("$preset changes when normalised", points, EnvelopeDesign.normalize(points, limits))
            val recipe = nn(EnvelopeDesign.toRecipe(points, limits), "$preset has no recipe")
            assertEquals(emptyList<String>(), EnvelopeRules.problems(recipe))
            assertEquals(EnvelopeDesign.durationMs(points), recipe.durationMs)
        }
        val knock = SignatureBook.spec(Effect.Knock).envelope!!
        assertEquals(knock.points, EnvelopeDesign.toEnvPoints(DesignPreset.Knock.points))
        assertEquals(250L, EnvelopeDesign.durationMs(DesignPreset.Knock.points))
    }

    @Test
    fun normaliseClampsValuesOrderAndSpacing() {
        val messy = listOf(
            pt(300, 0.4f), pt(-50, 2f, -1f), pt(5, Float.NaN, Float.NaN), pt(15, 0.9f, 3f), pt(310, 0.7f), pt(310, 0.2f),
        )
        val clean = EnvelopeDesign.normalize(messy, limits)
        assertNormalised(clean)
        assertEquals(messy.size, clean.size)
        assertEquals(20L, clean.first().timeMs)
        assertTrue(clean.zipWithNext().all { (a, b) -> a.timeMs < b.timeMs })
    }

    @Test
    fun normaliseKeepsAtMostSixteenPointsAndFitsTheWindow() {
        val many = List(30) { pt(it * 10L, 0.5f) }
        val clean = EnvelopeDesign.normalize(many, limits)
        assertEquals(16, clean.size)
        assertNormalised(clean)

        val late = listOf(pt(900, 1f), pt(990, 0.5f), pt(1_200, 0.8f), pt(5_000, 0f))
        val fitted = EnvelopeDesign.normalize(late, limits)
        assertNormalised(fitted)
        assertEquals(1_000L, fitted.last().timeMs)
        assertEquals(listOf(900L, 960L, 980L, 1_000L), fitted.map { it.timeMs })
    }

    @Test
    fun normaliseRespectsDeviceLimits() {
        val device = device(minPointMs = 30, maxPointMs = 200, maxPoints = 8, maxDurationMs = 3_000)
        val l = DesignLimits.of(device)
        assertEquals(DesignLimits(maxPoints = 8, minStepMs = 30, maxStepMs = 200, windowMs = 1_000), l)
        val clean = EnvelopeDesign.normalize(List(12) { pt(it * 400L + 10, 0.6f) }, l)
        assertEquals(8, clean.size)
        assertNormalised(clean, l)
    }

    @Test
    fun limitsFallBackToPlatformMinimums() {
        assertEquals(DesignLimits(), DesignLimits.of(device()))
        val odd = DesignLimits.of(device(minPointMs = 700))
        assertEquals(700L, odd.minStepMs)
        assertEquals(2, odd.capacity)
        assertTrue(odd.windowMs >= 2 * odd.minStepMs)
        assertEquals(2, DesignLimits.of(device(maxPoints = 1)).maxPoints)
    }

    @Test
    fun moveStaysBetweenNeighboursAndKeepsTheEndAtZero() {
        val design = DesignPreset.Heartbeat.points // 25, 85, 125, 215
        val pastNext = EnvelopeDesign.move(design, 1, timeMs = 500, intensity = 3f, limits = limits)
        assertEquals(105L, pastNext[1].timeMs) // next point (125) - 20
        assertEquals(1f, pastNext[1].intensity)
        assertNormalised(pastNext)

        val beforeStart = EnvelopeDesign.move(design, 0, timeMs = -100, intensity = -1f, limits = limits)
        assertEquals(20L, beforeStart[0].timeMs)
        assertEquals(0f, beforeStart[0].intensity)

        val end = EnvelopeDesign.move(design, design.lastIndex, timeMs = 5_000, intensity = 1f, limits = limits)
        assertEquals(1_000L, end.last().timeMs)
        assertEquals(0f, end.last().intensity)
        assertNormalised(end)

        assertEquals(design, EnvelopeDesign.move(design, 9, 100, 1f, limits))
        assertEquals(20L to 65L, EnvelopeDesign.timeBounds(design, 0, limits))
    }

    @Test
    fun moveHonoursTheLongestStep() {
        val l = DesignLimits(maxStepMs = 100)
        val design = listOf(pt(50, 1f), pt(120, 0.5f), pt(200, 0f))
        val moved = EnvelopeDesign.move(design, 1, timeMs = 190, intensity = 0.5f, limits = l)
        assertEquals(150L, moved[1].timeMs) // at most 100 ms after the previous point
        val back = EnvelopeDesign.move(design, 1, timeMs = 60, intensity = 0.5f, limits = l)
        assertEquals(100L, back[1].timeMs) // at most 100 ms before the next point
        assertNormalised(moved, l)
        assertNormalised(back, l)
    }

    @Test
    fun insertFindsRoomOrRefuses() {
        val design = listOf(pt(40, 1f), pt(100, 0.2f), pt(130, 0f))
        val inGap = nn(EnvelopeDesign.insert(design, 70, 0.6f, limits))
        assertEquals(1, inGap.index)
        assertEquals(pt(70, 0.6f), inGap.points[1])
        assertNormalised(inGap.points)

        assertNull("a 30 ms gap has no room for a 20 ms step on each side", EnvelopeDesign.insert(design, 115, 0.5f, limits))

        val clamped = nn(EnvelopeDesign.insert(design, 5, 0.5f, limits))
        assertEquals(20L, clamped.points[0].timeMs)
        assertNormalised(clamped.points)

        val beyond = nn(EnvelopeDesign.insert(design, 400, 0.8f, limits))
        assertEquals(3, beyond.index)
        assertEquals(5, beyond.points.size)
        assertEquals(400L, beyond.points[3].timeMs)
        assertEquals(440L, beyond.points[4].timeMs)
        assertNormalised(beyond.points)

        val atWindowEdge = nn(EnvelopeDesign.insert(design, 2_000, 0.8f, limits))
        assertNormalised(atWindowEdge.points)

        val full = DesignPreset.Rain.points + listOf(pt(450, 0.4f), pt(480, 0.1f), pt(520, 0.3f), pt(560, 0f))
        val sixteen = EnvelopeDesign.normalize(full, limits)
        assertEquals(16, sixteen.size)
        assertNull(EnvelopeDesign.insert(sixteen, 50, 0.5f, limits))
        assertNull(EnvelopeDesign.insert(sixteen, 800, 0.5f, limits))

        val fromNothing = nn(EnvelopeDesign.insert(emptyList(), 100, 0.7f, limits))
        assertNormalised(fromNothing.points)
    }

    @Test
    fun removeNeverDropsTheEndOrBreaksALimit() {
        val design = DesignPreset.Heartbeat.points
        assertNull(EnvelopeDesign.remove(design, design.lastIndex, limits))
        assertNull(EnvelopeDesign.remove(design.takeLast(2), 0, limits))
        val removed = nn(EnvelopeDesign.remove(design, 1, limits))
        assertEquals(3, removed.size)
        assertNormalised(removed)
        val tight = DesignLimits(maxStepMs = 100)
        assertNull("merging 25..125 into one step is fine, 85..215 is not", EnvelopeDesign.remove(design, 2, tight))
        assertNotNull(EnvelopeDesign.remove(design, 0, tight))
    }

    @Test
    fun validationUsesTheSignatureBookRules() {
        val tooTight = listOf(pt(10, 1f), pt(30, 0f))
        assertTrue(EnvelopeDesign.validate(tooTight, limits).isNotEmpty())
        assertNull(EnvelopeDesign.toRecipe(tooTight, limits))
        val notClosed = listOf(pt(20, 1f), pt(60, 0.5f))
        assertTrue(EnvelopeDesign.validate(notClosed, limits).any { "intensity 0" in it })
        assertNull(EnvelopeDesign.toRecipe(notClosed, limits))
        val tooMany = List(17) { pt(20L * (it + 1), if (it == 16) 0f else 0.5f) }
        assertTrue(EnvelopeDesign.validate(tooMany, limits).isNotEmpty())
        assertEquals(1f, EnvelopeDesign.toRecipe(DesignPreset.Heartbeat.points, limits)!!.points.first().intensity)
        assertEquals(0.3f, EnvelopeDesign.toRecipe(DesignPreset.Heartbeat.points, limits)!!.initialSharpness)
    }

    @Test
    fun interpolationAndTrace() {
        val design = listOf(pt(20, 1f, 0.2f), pt(60, 0f, 0.8f))
        assertEquals(0f, EnvelopeDesign.intensityAt(design, 0f))
        assertEquals(0.5f, EnvelopeDesign.intensityAt(design, 10f), 1e-6f)
        assertEquals(1f, EnvelopeDesign.intensityAt(design, 20f))
        assertEquals(0.5f, EnvelopeDesign.intensityAt(design, 40f), 1e-6f)
        assertEquals(0f, EnvelopeDesign.intensityAt(design, 500f))
        assertEquals(0.5f, EnvelopeDesign.sharpnessAt(design, 40f), 1e-6f)
        val trace = EnvelopeDesign.trace(design)
        assertEquals(listOf(0L, 20L, 60L), trace.map { it.tMs })
        assertEquals(0.2f, trace.first().sharpness)
    }

    @Test
    fun approximationsAreValidForEveryPreset() {
        DesignPreset.entries.forEach { preset ->
            val points = preset.points
            val duration = EnvelopeDesign.durationMs(points)

            val wave = nn(EnvelopeDesign.toWaveform(points), "$preset waveform")
            assertEquals(duration, wave.timings.sum())
            assertTrue(wave.amplitudes.all { it in 0..255 } && wave.timings.all { it > 0 })
            assertTrue(wave.amplitudes.any { it > 0 })

            val steps = EnvelopeDesign.toPrimitives(points, { true }, PrimitiveId::estimateMs)
            assertTrue("$preset has no primitives", steps.isNotEmpty())
            steps.forEach { assertTrue("$preset: bad step $it", it.id in 1..8 && it.scale in 0f..1f && it.delayMs >= 0) }

            val onOff = nn(EnvelopeDesign.toOnOff(points), "$preset on/off")
            assertTrue(onOff.size % 2 == 0 && onOff.all { it >= 0 })
            for (i in 1 until onOff.size step 2) assertTrue("$preset: on segment ${onOff[i]} ms", onOff[i] >= 10)
            assertTrue(onOff.sum() <= duration + 10L * onOff.size)
        }
    }

    @Test
    fun primitivesFollowTheShape() {
        val heartbeat = EnvelopeDesign.toPrimitives(DesignPreset.Heartbeat.points, { true }, PrimitiveId::estimateMs)
        assertEquals(listOf(PrimitiveId.CLICK, PrimitiveId.CLICK), heartbeat.map { it.id })
        assertEquals(listOf(1f, 0.7f), heartbeat.map { it.scale })
        assertEquals(listOf(25, 88), heartbeat.map { it.delayMs }) // 125 ms - (25 + 12 ms CLICK)

        val rise = EnvelopeDesign.toPrimitives(DesignPreset.Rise.points, { true }, PrimitiveId::estimateMs)
        assertEquals(listOf(PrimitiveId.SLOW_RISE, PrimitiveId.TICK), rise.map { it.id })
        assertEquals(150, rise.first().delayMs) // the 500 ms rise ends at the 650 ms peak

        val purr = EnvelopeDesign.toPrimitives(DesignPreset.Purr.points, { true }, PrimitiveId::estimateMs)
        assertTrue(purr.all { it.id == PrimitiveId.LOW_TICK })
        assertEquals(6, purr.size)

        val rain = EnvelopeDesign.toPrimitives(DesignPreset.Rain.points, { true }, PrimitiveId::estimateMs)
        assertTrue(rain.all { it.id == PrimitiveId.TICK })
        assertEquals(6, rain.size)

        val clickOnly = EnvelopeDesign.toPrimitives(DesignPreset.Rise.points, { it == PrimitiveId.CLICK }, PrimitiveId::estimateMs)
        assertEquals(listOf(PrimitiveId.CLICK), clickOnly.map { it.id })
        assertTrue(EnvelopeDesign.toPrimitives(DesignPreset.Rise.points, { it != PrimitiveId.CLICK }, PrimitiveId::estimateMs).isEmpty())
    }

    @Test
    fun silentDesignsHaveNoApproximation() {
        val silent = listOf(pt(40, 0f), pt(80, 0f))
        assertTrue(EnvelopeDesign.isSilent(silent))
        assertNull(EnvelopeDesign.toWaveform(silent))
        assertNull(EnvelopeDesign.toOnOff(silent))
        assertTrue(EnvelopeDesign.toPrimitives(silent, { true }, PrimitiveId::estimateMs).isEmpty())
        assertEquals(emptyList<String>(), EnvelopeDesign.validate(silent, limits)) // valid, just nothing to feel
    }

    @Test
    fun amplitudeMapping() {
        assertEquals(0, EnvelopeDesign.amplitude(0f))
        assertEquals(0, EnvelopeDesign.amplitude(0.005f))
        assertEquals(255, EnvelopeDesign.amplitude(1f))
        assertEquals(255, EnvelopeDesign.amplitude(4f))
        assertTrue(EnvelopeDesign.amplitude(0.02f) >= 16)
    }

    private fun device(
        minPointMs: Long = 0,
        maxPointMs: Long = 0,
        maxPoints: Int = 0,
        maxDurationMs: Long = 0,
    ) = DeviceHaptics(
        apiLevel = 36, sdkFull = 3_600_000, hasVibrator = true, amplitudeControl = true,
        primitives = PrimitiveId.ALL.associateWith { true }, primitiveDurationsMs = emptyMap(),
        predefinedSupport = emptyMap(), envelopes = true, envelopeMaxControlPoints = maxPoints,
        envelopeMinControlPointMs = minPointMs, envelopeMaxControlPointMs = maxPointMs,
        envelopeMaxDurationMs = maxDurationMs, resonantFrequencyHz = null, qFactor = null,
        minFrequencyHz = null, maxFrequencyHz = null, maxOutputAccelerationGs = null, foam = emptyList(),
        usableRangeHz = null, timeline = false, presetSupport = emptyMap(), presetDurationsMs = emptyMap(),
        multisensory = false,
    )
}
