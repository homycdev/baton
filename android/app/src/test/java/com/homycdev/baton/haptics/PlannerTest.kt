package com.homycdev.baton.haptics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tier planning and the Haptics Lab's explanations, on synthetic devices. */
class PlannerTest {

    @Test
    fun richestSupportedTierWinsInSpecOrder() {
        val pixel = Planner(device(api = 36, envelopes = true))
        assertEquals(Tier.Envelope, pixel.candidates(Effect.Chime).first().tier) // continuous: envelope first
        assertEquals(Tier.Primitives, pixel.candidates(Effect.Tick).first().tier) // transient: primitives first
        assertEquals(Tier.Primitives, pixel.candidates(Effect.Knock).first().tier) // crisp first, no timeline

        val timeline = Planner(device(api = 36, envelopes = true, timeline = true))
        assertEquals(Tier.Timeline, timeline.candidates(Effect.Knock).first().tier)

        val old = Planner(device(api = 26, envelopes = false, primitives = emptySet(), amplitude = false))
        assertEquals(Tier.Basic, old.candidates(Effect.Knock).first().tier)
        assertTrue("transients stay silent on on/off motors", old.candidates(Effect.Tick).isEmpty())

        assertTrue(Planner(device(vibrator = false)).candidates(Effect.Knock).isEmpty())
    }

    @Test
    fun forcedTierOnlyUsesThatTier() {
        val planner = Planner(device(api = 36, envelopes = true))
        assertEquals(listOf(Tier.Waveform), planner.candidates(Effect.Alarm, Tier.Waveform).map { it.tier })
        assertTrue(planner.candidates(Effect.Alarm, Tier.Timeline).isEmpty())
    }

    @Test
    fun reasonsExplainWhatIsMissing() {
        val api33 = Planner(device(api = 33, envelopes = false))
        val knock = SignatureBook.spec(Effect.Knock)
        assertEquals("Needs Android 16 envelope support", api33.reason(knock, Tier.Envelope))
        assertEquals("Needs the Android 17 QPR2 timeline API", api33.reason(knock, Tier.Timeline))
        assertNull(api33.reason(knock, Tier.Primitives))

        val noEnvelope = Planner(device(api = 36, envelopes = false))
        assertEquals("This vibrator has no envelope support", noEnvelope.reason(knock, Tier.Envelope))

        val tick = SignatureBook.spec(Effect.Tick)
        assertEquals("Too subtle for an on/off motor, so Baton keeps it silent", api33.reason(tick, Tier.Basic))

        val noLowTick = Planner(device(api = 33, primitives = setOf(PrimitiveId.CLICK)))
        assertEquals("This vibrator lacks LOW_TICK", noLowTick.reason(SignatureBook.spec(Effect.Deny), Tier.Primitives))

        val noAmplitude = Planner(device(amplitude = false))
        assertEquals("Needs amplitude control", noAmplitude.reason(knock, Tier.Waveform))

        assertEquals("This device has no vibrator", Planner(device(vibrator = false)).reason(knock, Tier.Basic))
    }

    @Test
    fun designsExistForEveryListedTier() {
        val planner = Planner(device(vibrator = false))
        Effect.entries.forEach { effect ->
            val spec = SignatureBook.spec(effect)
            spec.order.forEach { tier -> assertTrue("$effect/$tier", planner.designFor(spec, tier) != null) }
        }
    }

    @Test
    fun capabilitiesRoundTrip() {
        val d = device(api = 36, envelopes = true, primitives = setOf(PrimitiveId.CLICK, PrimitiveId.TICK))
        val back = d.toCapabilities().toDeviceHaptics()
        assertEquals(Tier.Envelope, back.bestTier)
        assertTrue(back.supportsPrimitive(PrimitiveId.CLICK))
        assertFalse(back.supportsPrimitive(PrimitiveId.THUD))
        assertEquals(12, back.primitiveMs(PrimitiveId.CLICK)) // estimate: the contract carries no durations
    }

    @Test
    fun labFallsBackToTheContract() {
        val lab = HapticsLab.of(FakeEngine(device(api = 36, envelopes = true).toCapabilities()))
        assertFalse(lab.connected)
        assertEquals(Tier.Envelope, lab.bestTier)
        val auto = lab.row(Effect.Chime, null)
        assertTrue(auto.playable)
        assertEquals(Tier.Envelope, auto.tier)
        assertTrue(auto.trace.isNotEmpty())
        val forced = lab.row(Effect.Chime, Tier.Waveform)
        assertFalse(forced.playable)
        assertEquals("Tier previews need Baton's haptics engine", forced.reason)
        assertEquals("Needs Baton's haptics engine", lab.modeReason(DesignMode.Envelope))
        assertTrue(lab.notes().contains(StatusNote.EngineMissing))
        lab.forcedTier = Tier.Basic // ignored without the real engine
        assertNull(lab.forcedTier)
    }

    @Test
    fun adbCommandPlaysThePlaygroundDesign() {
        val envelope = HapticsLab.of(FakeEngine(device(api = 36, envelopes = true).toCapabilities()))
        val cmd = envelope.adbCommand(DesignPreset.Heartbeat.points)
        assertTrue(cmd, cmd.startsWith("adb shell cmd vibrator_manager xml -d playground '<vibration-effect>"))
        assertTrue(cmd, cmd.contains("<basic-envelope-effect initialSharpness=\"0.30\">"))
        assertEquals(4, Regex("<control-point ").findAll(cmd).count())
        assertTrue(cmd, cmd.contains("<control-point intensity=\"1.00\" sharpness=\"0.30\" durationMs=\"25\"/>"))
        assertTrue(cmd.endsWith("</basic-envelope-effect></vibration-effect>'"))

        val waveform = HapticsLab.of(FakeEngine(device(api = 33, envelopes = false).toCapabilities()))
        val wave = waveform.adbCommand(DesignPreset.Heartbeat.points)
        assertTrue(wave, wave.contains("<waveform-effect><waveform-entry durationMs=\""))
        assertFalse(wave.contains("envelope"))
    }

    private class FakeEngine(override val capabilities: HapticCapabilities) : HapticEngine {
        override var enabled: Boolean = true
        override var intensity: Float = 1f
        override fun play(signature: HapticSignature) = Unit
        override fun curve(signature: HapticSignature): List<Pair<Long, Float>> = emptyList()
    }

    private fun device(
        api: Int = 36,
        vibrator: Boolean = true,
        envelopes: Boolean = false,
        amplitude: Boolean = true,
        timeline: Boolean = false,
        primitives: Set<Int> = PrimitiveId.ALL.toSet(),
    ) = DeviceHaptics(
        apiLevel = api, sdkFull = api * 100_000, hasVibrator = vibrator, amplitudeControl = amplitude,
        primitives = if (api >= 31) PrimitiveId.ALL.associateWith { it in primitives } else emptyMap(),
        primitiveDurationsMs = emptyMap(), predefinedSupport = emptyMap(), envelopes = envelopes,
        envelopeMaxControlPoints = if (envelopes) 16 else 0, envelopeMinControlPointMs = if (envelopes) 20 else 0,
        envelopeMaxControlPointMs = if (envelopes) 1_000 else 0, envelopeMaxDurationMs = if (envelopes) 16_000 else 0,
        resonantFrequencyHz = null, qFactor = null, minFrequencyHz = null, maxFrequencyHz = null,
        maxOutputAccelerationGs = null, foam = emptyList(), usableRangeHz = null, timeline = timeline,
        presetSupport = emptyMap(), presetDurationsMs = emptyMap(), multisensory = false,
    )
}
