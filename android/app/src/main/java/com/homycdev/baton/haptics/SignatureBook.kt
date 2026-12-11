package com.homycdev.baton.haptics

/**
 * Baton's haptic language (DESIGN.md section 6), one recipe per rendering tier.
 *
 * Vocabulary:
 *  - rising contour = positive / coming alive; falling contour = negative / going away
 *  - high sharpness = crisp, precise, light; low sharpness = round, heavy, serious
 *  - rhythm is the identity: knock-knock (2 even), ti-ti-DING (3 rising), uh-uh (2 falling)
 *  - in-app feedback stays short (Tick 5 ms ... Chime 440 ms); channel variants are longer so
 *    they are felt in a pocket.
 *
 * Envelope points: (intensity 0..1, sharpness 0..1, ms to ramp there). Every point is >= 20 ms,
 * the minimum control-point duration every envelope-capable device must accept.
 * Primitive steps: (primitive, scale 0..1, pause before it in ms). Waveforms: (ms, amplitude 0..255).
 */
internal object SignatureBook {

    fun spec(effect: Effect): Spec = specs.getValue(effect)

    private val specs: Map<Effect, Spec> by lazy { Effect.entries.associateWith { build(it) } }

    /** Transients: OEM-tuned primitives beat 20 ms envelope ramps. Never on/off motors. */
    private val TRANSIENT = listOf(Tier.Primitives, Tier.Timeline, Tier.Predefined, Tier.Waveform, Tier.Envelope)

    /** Swell-plus-snap signatures: the timeline mixes both; otherwise crisp primitives first. */
    private val CRISP_FIRST = listOf(Tier.Timeline, Tier.Primitives, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic)

    /** Continuous signatures (rumbles, sweeps, bell tails): envelopes express them best. */
    private val ENVELOPE_FIRST = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined, Tier.Basic)

    private fun build(effect: Effect): Spec = when (effect) {
        // Lightest crisp detent of a mechanical selector; must not tire during rapid changes.
        Effect.Tick -> Spec(
            effect, Usage.Touch, priority = 10, minIntervalMs = 30, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.TICK, 0.5f)),
            envelope = env(0.9f, pt(0.35f, 0.9f, 20), pt(0f, 0.9f, 20)),
            primitives = listOf(listOf(tick(0.5f)), listOf(click(0.3f))),
            wave = wave(0L to 0, 10L to 140),
            predefined = PredefinedId.TICK,
            token = Token.TAP_LOW_EMPHASIS,
        )

        // A firm, satisfying physical-button click; stronger than Tick, still under 20 ms.
        Effect.Press -> Spec(
            effect, Usage.Touch, priority = 20, minIntervalMs = 50, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.CLICK, 0.7f)),
            envelope = env(0.8f, pt(0.7f, 0.85f, 20), pt(0f, 0.8f, 25)),
            primitives = listOf(listOf(click(0.7f)), listOf(tick(1f))),
            wave = wave(0L to 0, 14L to 200),
            predefined = PredefinedId.CLICK,
            token = Token.TAP_MEDIUM_EMPHASIS,
        )

        // A precise notch under the finger at 35 % of the swipe: crisp, medium.
        Effect.Detent -> Spec(
            effect, Usage.Touch, priority = 25, minIntervalMs = 60, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.TICK, 0.8f)),
            envelope = env(1f, pt(0.5f, 1f, 20), pt(0f, 1f, 20)),
            primitives = listOf(listOf(tick(0.8f)), listOf(click(0.45f))),
            wave = wave(0L to 0, 12L to 170),
            predefined = PredefinedId.TICK,
            token = Token.DRAG_INDICATOR_DISCRETE,
        )

        // "Release now": the strongest single transient Baton plays. Scale 1.0 vs Press 0.7 (ratio > 1.4).
        Effect.Armed -> Spec(
            effect, Usage.Touch, priority = 30, minIntervalMs = 120, order = TRANSIENT,
            timeline = listOf(preset(0, PresetId.CLICK, 1f)),
            envelope = env(0.6f, pt(1f, 0.7f, 20), pt(0f, 0.6f, 30)),
            primitives = listOf(listOf(click(1f))),
            wave = wave(0L to 0, 18L to 255),
            predefined = PredefinedId.HEAVY_CLICK,
            token = Token.SWIPE_INDICATOR_THRESHOLD_LIMIT,
        )

        // Rising confirmation: a quick upward swell that snaps into a bright click. Optimistic, done.
        Effect.Approve -> Spec(
            effect, Usage.Touch, priority = 60, minIntervalMs = 300, order = CRISP_FIRST,
            timeline = listOf(
                envelopeAt(0, env(0.25f, pt(0.45f, 0.55f, 70), pt(0f, 0.6f, 20))),
                preset(95, PresetId.CLICK, 1f),
            ),
            envelope = env(0.25f, pt(0.45f, 0.55f, 70), pt(1f, 0.95f, 20), pt(0f, 1f, 30)),
            primitives = listOf(
                listOf(quickRise(0.45f), click(1f)),
                listOf(tick(0.6f), click(1f, after = 60)),
            ),
            wave = wave(0L to 0, 20L to 50, 20L to 90, 20L to 140, 15L to 255),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 35),
            token = Token.SUCCESS,
        )

        // "Uh-uh": two dull, low taps, the second weaker. Unmistakably no, never harsh.
        Effect.Deny -> Spec(
            effect, Usage.Touch, priority = 60, minIntervalMs = 300,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic),
            timeline = listOf(preset(0, PresetId.LOW_TICK, 1f), preset(100, PresetId.LOW_TICK, 0.7f)),
            envelope = env(
                0.15f,
                pt(0.8f, 0.15f, 20), pt(0f, 0.1f, 50), pt(0f, 0.1f, 40),
                pt(0.55f, 0.05f, 20), pt(0f, 0f, 60),
            ),
            primitives = listOf(
                listOf(lowTick(1f), lowTick(0.7f, after = 90)),
                listOf(tick(0.9f), tick(0.6f, after = 90)),
            ),
            wave = wave(0L to 0, 35L to 150, 75L to 0, 30L to 90),
            predefined = PredefinedId.HEAVY_CLICK,
            legacy = longArrayOf(0, 30, 80, 30),
            token = Token.CANCEL,
        )

        // Knock-knock: two firm, evenly weighted knocks, each with a short wooden "body".
        // The most salient in-app signature; nothing else uses two equal strong transients.
        Effect.Knock -> Spec(
            effect, Usage.Notification, priority = 80, minIntervalMs = 1_500, order = CRISP_FIRST,
            timeline = listOf(
                preset(0, PresetId.CLICK, 1f),
                envelopeAt(12, env(0.3f, pt(0.4f, 0.3f, 20), pt(0f, 0.2f, 50))),
                preset(140, PresetId.CLICK, 1f),
                envelopeAt(152, env(0.3f, pt(0.45f, 0.3f, 20), pt(0f, 0.2f, 70))),
            ),
            envelope = env(
                0.5f,
                pt(1f, 0.55f, 20), pt(0.25f, 0.35f, 30), pt(0f, 0.3f, 40), pt(0f, 0.3f, 50),
                pt(1f, 0.55f, 20), pt(0.25f, 0.35f, 30), pt(0f, 0.3f, 60),
            ),
            primitives = listOf(listOf(click(1f), click(1f, after = 130))),
            wave = wave(0L to 0, 30L to 255, 110L to 0, 30L to 255),
            predefined = PredefinedId.DOUBLE_CLICK,
            legacy = longArrayOf(0, 40, 110, 40),
            channel = ChannelVariant(
                // knock-knock ... knock-knock, rounder (lower sharpness = closer to resonance = more energy)
                envelope = env(
                    0.4f,
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 50), pt(0f, 0.3f, 60),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 80),
                    pt(0f, 0.3f, 250),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 50), pt(0f, 0.3f, 60),
                    pt(1f, 0.45f, 20), pt(0.3f, 0.35f, 30), pt(0f, 0.3f, 80),
                ),
                primitives = listOf(click(1f), click(1f, after = 130), click(1f, after = 350), click(1f, after = 130)),
                wave = wave(0L to 0, 40L to 255, 100L to 0, 40L to 255, 350L to 0, 40L to 255, 100L to 0, 40L to 255),
                pattern = longArrayOf(0, 50, 100, 50, 350, 50, 100, 50),
            ),
        )

        // Ti-ti-DING: three rising notes, the last one settles like a small bell ("swell and settle").
        Effect.Chime -> Spec(
            effect, Usage.Notification, priority = 70, minIntervalMs = 1_500, order = ENVELOPE_FIRST,
            timeline = listOf(
                preset(0, PresetId.TICK, 0.5f),
                preset(70, PresetId.TICK, 0.7f),
                preset(140, PresetId.CLICK, 1f),
                envelopeAt(155, env(0.7f, pt(0.4f, 0.6f, 20), pt(0f, 0.4f, 200))),
            ),
            envelope = CHIME_ENVELOPE,
            primitives = listOf(
                listOf(tick(0.5f), tick(0.7f, after = 70), click(1f, after = 70), quickFall(0.3f, after = 20)),
                listOf(tick(0.5f), tick(0.7f, after = 70), click(1f, after = 70)),
            ),
            wave = wave(0L to 0, 15L to 100, 55L to 0, 18L to 160, 55L to 0, 25L to 255, 40L to 110, 60L to 50),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 20, 60, 20, 60, 40),
            channel = ChannelVariant(
                envelope = CHIME_ENVELOPE,
                primitives = listOf(tick(0.6f), tick(0.8f, after = 70), click(1f, after = 70), quickFall(0.4f, after = 20)),
                wave = wave(0L to 0, 25L to 140, 60L to 0, 30L to 200, 60L to 0, 45L to 255, 50L to 120, 70L to 60),
                pattern = longArrayOf(0, 30, 70, 30, 70, 60),
            ),
        )

        // Low rumble: a heavy hit, then a rough decaying "grrr" (intensity wobbling every 30-40 ms
        // at low sharpness). Serious, not panicky; clearly different from Deny by weight and length.
        Effect.Alarm -> Spec(
            effect, Usage.Notification, priority = 90, minIntervalMs = 1_500, order = ENVELOPE_FIRST,
            timeline = listOf(
                preset(0, PresetId.LOW_TICK, 1f),
                envelopeAt(15, ALARM_ENVELOPE),
            ),
            envelope = ALARM_ENVELOPE,
            primitives = listOf(
                listOf(thud(1f), lowTick(0.8f, after = 40), lowTick(0.6f, after = 40)),
                listOf(lowTick(1f), lowTick(1f, after = 45), lowTick(0.8f, after = 45), lowTick(0.6f, after = 45)),
                listOf(click(1f), click(0.7f, after = 50), click(0.5f, after = 50)),
            ),
            wave = wave(0L to 0, 60L to 255, 25L to 60, 45L to 200, 25L to 50, 45L to 150, 25L to 40, 60L to 90),
            predefined = PredefinedId.HEAVY_CLICK,
            legacy = longArrayOf(0, 80, 60, 120),
            channel = ChannelVariant(
                envelope = env(
                    0.1f,
                    pt(1f, 0.15f, 20), pt(0.45f, 0.05f, 40), pt(0.85f, 0.1f, 30), pt(0.35f, 0.05f, 40),
                    pt(0.7f, 0.1f, 30), pt(0.3f, 0.05f, 40), pt(0.5f, 0.1f, 30), pt(0.15f, 0f, 40),
                    pt(0f, 0f, 160),
                ),
                primitives = listOf(thud(1f), lowTick(0.8f, after = 40), lowTick(0.6f, after = 40)),
                wave = wave(0L to 0, 80L to 255, 30L to 60, 60L to 210, 30L to 50, 60L to 170, 30L to 40, 90L to 110),
                pattern = longArrayOf(0, 100, 60, 150),
            ),
            token = Token.FAILURE,
        )

        // Ignition: a fast crackle (gaps < 50 ms fuse into a "burr") that kicks into a bright pop.
        Effect.Spark -> Spec(
            effect, Usage.Touch, priority = 50, minIntervalMs = 500, order = CRISP_FIRST,
            timeline = listOf(
                preset(0, PresetId.TICK, 0.35f),
                preset(30, PresetId.TICK, 0.5f),
                preset(60, PresetId.TICK, 0.7f),
                preset(100, PresetId.CLICK, 1f),
                envelopeAt(115, env(0.9f, pt(0.3f, 0.9f, 20), pt(0f, 0.7f, 80))),
            ),
            envelope = env(
                0.9f,
                pt(0.3f, 0.9f, 20), pt(0.1f, 0.9f, 20), pt(0.45f, 0.95f, 20), pt(0.1f, 0.95f, 20),
                pt(1f, 1f, 20), pt(0f, 0.8f, 60),
            ),
            primitives = listOf(listOf(tick(0.35f), tick(0.5f, after = 25), tick(0.7f, after = 25), click(1f, after = 40))),
            wave = wave(0L to 0, 8L to 70, 22L to 0, 8L to 110, 22L to 0, 10L to 150, 30L to 0, 20L to 255),
            predefined = PredefinedId.CLICK,
            legacy = longArrayOf(0, 15, 30, 40),
            token = Token.START,
        )

        // One feather-light grain; TextureGovernor decides when and how strong (scale is replaced).
        Effect.Texture -> Spec(
            effect, Usage.Media, priority = 0, minIntervalMs = 60,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform),
            timeline = listOf(preset(0, PresetId.LOW_TICK, 0.2f)),
            envelope = env(0.9f, pt(0.2f, 0.9f, 20), pt(0f, 0.9f, 20)),
            primitives = listOf(listOf(lowTick(0.2f)), listOf(tick(0.16f))),
            wave = wave(0L to 0, 12L to 80),
        )

        // Falling: intensity and sharpness sink together into a low settle. Informative, not alarming.
        Effect.Disconnect -> Spec(
            effect, Usage.Notification, priority = 40, minIntervalMs = 2_000,
            order = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined),
            timeline = listOf(
                preset(0, PresetId.TICK, 0.7f),
                envelopeAt(20, env(0.6f, pt(0.45f, 0.45f, 20), pt(0.25f, 0.2f, 100), pt(0f, 0f, 140))),
            ),
            envelope = env(0.7f, pt(0.6f, 0.6f, 20), pt(0.35f, 0.3f, 120), pt(0f, 0f, 160)),
            primitives = listOf(
                listOf(quickFall(0.6f), lowTick(0.5f, after = 60)),
                listOf(tick(0.8f), lowTick(0.6f, after = 80)),
                listOf(tick(0.8f), tick(0.5f, after = 80)),
            ),
            wave = wave(0L to 0, 30L to 170, 30L to 110, 40L to 65, 50L to 30),
            predefined = PredefinedId.TICK,
        )

        // Rising: the mirror of Disconnect; a low swell that brightens and lands on a crisp tick.
        Effect.Reconnect -> Spec(
            effect, Usage.Notification, priority = 40, minIntervalMs = 2_000,
            order = listOf(Tier.Timeline, Tier.Envelope, Tier.Primitives, Tier.Waveform, Tier.Predefined),
            timeline = listOf(
                envelopeAt(0, env(0f, pt(0.3f, 0.2f, 90), pt(0.55f, 0.7f, 70), pt(0f, 0.8f, 20))),
                preset(190, PresetId.TICK, 0.9f),
            ),
            envelope = env(0f, pt(0.3f, 0.2f, 100), pt(0.65f, 0.75f, 100), pt(0f, 0.85f, 40)),
            primitives = listOf(
                listOf(lowTick(0.5f), quickRise(0.5f, after = 40), tick(0.9f)),
                listOf(lowTick(0.6f), tick(0.8f, after = 80)),
                listOf(tick(0.5f), tick(0.8f, after = 80)),
            ),
            wave = wave(0L to 0, 40L to 40, 40L to 80, 40L to 140, 20L to 220),
            predefined = PredefinedId.CLICK,
        )

        // Bloop: a soft click with a tiny echo. Noticeable, polite.
        Effect.Message -> Spec(
            effect, Usage.Notification, priority = 35, minIntervalMs = 800,
            order = listOf(Tier.Primitives, Tier.Timeline, Tier.Envelope, Tier.Waveform, Tier.Predefined, Tier.Basic),
            timeline = listOf(preset(0, PresetId.CLICK, 0.55f), preset(60, PresetId.TICK, 0.35f)),
            envelope = env(
                0.45f,
                pt(0.6f, 0.55f, 20), pt(0f, 0.4f, 40), pt(0f, 0.4f, 30), pt(0.25f, 0.6f, 20), pt(0f, 0.5f, 30),
            ),
            primitives = listOf(listOf(click(0.55f), tick(0.35f, after = 50))),
            wave = wave(0L to 0, 20L to 150, 50L to 0, 12L to 70),
            predefined = PredefinedId.TICK,
            legacy = longArrayOf(0, 25),
        )
    }

    private val CHIME_ENVELOPE = env(
        0.5f,
        pt(0.35f, 0.6f, 20), pt(0f, 0.6f, 30), pt(0f, 0.6f, 40),
        pt(0.55f, 0.7f, 20), pt(0f, 0.7f, 30), pt(0f, 0.7f, 40),
        pt(1f, 0.85f, 20), pt(0.35f, 0.6f, 80), pt(0f, 0.45f, 160),
    )

    private val ALARM_ENVELOPE = env(
        0.1f,
        pt(1f, 0.15f, 20), pt(0.45f, 0.05f, 40), pt(0.75f, 0.1f, 30), pt(0.3f, 0.05f, 40),
        pt(0.55f, 0.1f, 30), pt(0.2f, 0f, 40), pt(0f, 0f, 120),
    )

    private fun pt(intensity: Float, sharpness: Float, ms: Long) = EnvPoint(intensity, sharpness, ms)
    private fun env(initialSharpness: Float, vararg points: EnvPoint) = EnvelopeRecipe(initialSharpness, points.toList())
    private fun preset(atMs: Long, id: Int, scale: Float) = PresetAt(atMs, id, scale)
    private fun envelopeAt(atMs: Long, envelope: EnvelopeRecipe) = EnvelopeAt(atMs, envelope)
    private fun click(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.CLICK, scale, after)
    private fun tick(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.TICK, scale, after)
    private fun lowTick(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.LOW_TICK, scale, after)
    private fun thud(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.THUD, scale, after)
    private fun quickRise(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.QUICK_RISE, scale, after)
    private fun quickFall(scale: Float, after: Int = 0) = PrimitiveStep(PrimitiveId.QUICK_FALL, scale, after)
    private fun wave(vararg steps: Pair<Long, Int>) =
        WaveRecipe(LongArray(steps.size) { steps[it].first }, IntArray(steps.size) { steps[it].second })
}
