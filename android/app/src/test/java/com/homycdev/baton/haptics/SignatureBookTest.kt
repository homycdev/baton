package com.homycdev.baton.haptics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM checks that every recipe satisfies the platform's rules before it reaches a device. */
class SignatureBookTest {

    private val specs = Effect.entries.map { SignatureBook.spec(it) }

    @Test
    fun everySignatureHasARecipe() {
        HapticSignature.entries.forEach { assertEquals(it, it.toEffect().signature) }
        specs.forEach { spec ->
            assertTrue("${spec.effect} has no tier order", spec.order.isNotEmpty())
            spec.order.forEach { tier ->
                val has = when (tier) {
                    Tier.Timeline -> spec.timeline != null
                    Tier.Envelope -> spec.envelope != null
                    Tier.Primitives -> spec.primitives.isNotEmpty()
                    Tier.Waveform -> spec.wave != null
                    Tier.Predefined -> spec.predefined != null
                    Tier.Basic -> spec.legacy != null
                    Tier.None -> false
                }
                assertTrue("${spec.effect} lists $tier without a recipe", has)
            }
        }
    }

    @Test
    fun envelopesAreValid() {
        val envelopes = specs.flatMap { spec ->
            listOfNotNull(spec.envelope, spec.channel?.envelope) +
                spec.timeline.orEmpty().filterIsInstance<EnvelopeAt>().map { it.envelope }
        }
        envelopes.forEach { e ->
            // The same rules the Haptics Lab playground enforces (EnvelopeRules).
            assertEquals("$e", emptyList<String>(), EnvelopeRules.problems(e))
            assertTrue("more than 16 control points", e.points.size <= 16)
            assertEquals("must end at intensity 0", 0f, e.points.last().intensity)
            e.points.forEach { p -> assertTrue("control point shorter than 20 ms: $p", p.ms >= 20) }
        }
    }

    @Test
    fun envelopeRulesCatchEveryViolation() {
        val ok = listOf(EnvPoint(1f, 0.5f, 20), EnvPoint(0f, 0.5f, 30))
        assertTrue(EnvelopeRules.problems(0.5f, ok).isEmpty())
        assertEquals(1, EnvelopeRules.problems(0.5f, listOf(EnvPoint(1f, 0.5f, 20))).size) // does not end at 0
        assertEquals(1, EnvelopeRules.problems(0.5f, listOf(EnvPoint(1f, 0.5f, 19), EnvPoint(0f, 0.5f, 30))).size)
        assertEquals(1, EnvelopeRules.problems(1.5f, ok).size)
        assertEquals(1, EnvelopeRules.problems(0.5f, listOf(EnvPoint(1.2f, 0.5f, 20), EnvPoint(0f, 0.5f, 30))).size)
        assertEquals(1, EnvelopeRules.problems(0.5f, List(17) { EnvPoint(0f, 0.5f, 20) }).size)
        assertEquals(1, EnvelopeRules.problems(0.5f, ok, maxTotalMs = 40).size)
        assertEquals(1, EnvelopeRules.problems(0.5f, ok, maxPointMs = 25).size)
        assertEquals(1, EnvelopeRules.problems(0.5f, emptyList()).size)
    }

    @Test
    fun messageIsInTheContract() {
        assertEquals(Effect.Message, HapticSignature.Message.toEffect())
        assertEquals(Usage.Notification, SignatureBook.spec(Effect.Message).usage)
        assertEquals(HapticSignature.entries.size, Effect.entries.size)
    }

    @Test
    fun timelinesDoNotOverlap() {
        specs.forEach { spec ->
            val events = spec.timeline ?: return@forEach
            assertEquals("${spec.effect}: events must be in start order", events.sortedBy { it.startMs }, events)
            events.zipWithNext().forEach { (a, b) ->
                // Builder.build() counts presets as 1 ms; real presets last ~5-12 ms, so leave that much room.
                val end = a.startMs + when (a) {
                    is PresetAt -> PrimitiveId.estimateMs(a.presetId).toLong()
                    is EnvelopeAt -> a.envelope.points.sumOf { it.ms }
                }
                assertTrue("${spec.effect}: ${b.startMs} starts before $end", b.startMs >= end)
            }
            events.filterIsInstance<PresetAt>().forEach { assertTrue(it.scale in 0f..1f) }
        }
    }

    @Test
    fun primitivesWaveformsAndPatternsAreValid() {
        specs.forEach { spec ->
            (spec.primitives + listOfNotNull(spec.channel?.primitives)).flatten().forEach {
                assertTrue("${spec.effect}: bad primitive $it", it.id in 1..8 && it.scale in 0f..1f && it.delayMs >= 0)
            }
            listOfNotNull(spec.wave, spec.channel?.wave).forEach { w ->
                assertTrue(w.amplitudes.all { it in 0..255 } && w.timings.all { it >= 0 } && w.timings.sum() > 0)
            }
            listOfNotNull(spec.legacy, spec.channel?.pattern).forEach { p ->
                assertTrue(p.all { it >= 0 } && p.sum() > 0)
            }
        }
    }

    @Test
    fun durationsFitTheirRole() {
        specs.forEach { spec ->
            val envelopeMs = spec.envelope?.points?.sumOf { it.ms } ?: 0L
            val limit = when (spec.effect) {
                Effect.Tick, Effect.Press, Effect.Detent, Effect.Armed, Effect.Texture -> 60L
                else -> 500L
            }
            assertTrue("${spec.effect} envelope lasts $envelopeMs ms", envelopeMs <= limit)
            val channelMs = spec.channel?.envelope?.points?.sumOf { it.ms } ?: 0L
            assertTrue("${spec.effect} channel lasts $channelMs ms", channelMs <= 1_000L)
        }
    }

    @Test
    fun signaturesAreDistinct() {
        val compositions = specs.filter { it.effect != Effect.Texture }.map { it.primitives.first() }
        assertEquals("two signatures share a composition", compositions.size, compositions.toSet().size)
        val envelopes = specs.mapNotNull { it.envelope }
        assertEquals("two signatures share an envelope", envelopes.size, envelopes.toSet().size)
    }

    @Test
    fun onOffPatternFromWaveform() {
        val w = WaveRecipe(longArrayOf(0, 30, 110, 30), intArrayOf(0, 255, 0, 255))
        assertEquals(listOf(0L, 30L, 110L, 30L), w.toOnOffPattern().toList())
        val merged = WaveRecipe(longArrayOf(0, 20, 20, 40), intArrayOf(0, 50, 90, 0))
        assertEquals(listOf(0L, 40L, 40L), merged.toOnOffPattern().toList())
    }

    @Test
    fun textureGovernorThinsAFirehose() {
        var now = 0L
        val grains = ArrayList<Float>()
        val governor = TextureGovernor(emit = { grains += it }, clock = { now })
        repeat(1_000) { // 10 s of deltas every 10 ms
            now += 10
            governor.onDelta(4)
        }
        assertTrue("too many grains: ${grains.size}", grains.size in 70..115)
        assertTrue(grains.all { it in 0.05f..0.4f })
    }
}
