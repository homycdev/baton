package com.homycdev.baton.haptics

import java.util.Locale
import kotlin.math.roundToInt

/** One Haptics Lab gallery row: what [effect] plays on [tier] (or why it cannot). */
internal class LabRow(
    val effect: Effect,
    /** The tier that plays, or that the shown design belongs to; null when there is none. */
    val tier: Tier?,
    val trace: List<TracePoint>,
    val durationMs: Long,
    val playable: Boolean,
    /** Plain-language explanation when [playable] is false. */
    val reason: String?,
)

/** Why a vibration may not be felt, in plain language (the Lab's status notes). */
internal enum class StatusNote(val title: String, val text: String) {
    NoVibrator(
        "No vibration motor",
        "This device reports no vibrator, so Baton stays silent. Everything else still works.",
    ),
    HapticsOff(
        "Haptics are off in Baton",
        "Turn on Haptics in Baton's settings to feel the signatures.",
    ),
    BatterySaver(
        "Battery Saver is on",
        "Android pauses touch, media and notification vibrations to save power. Turn it off to try the Lab.",
    ),
    TouchFeedbackOff(
        "Touch feedback is off",
        "Android mutes taps and these previews while system touch feedback is off " +
            "(Settings > Sound & vibration > Vibration & haptics).",
    ),
    SilentMode(
        "Your phone is on silent",
        "Previews here still play, but Knock, Chime and Alarm stay still in the rest of Baton until you leave silent mode.",
    ),
    TextureOff(
        "Streaming texture is off",
        "Agents typing will not tick in your hand. The simulator below still lets you feel it.",
    ),
    EngineMissing(
        "Limited preview",
        "Baton's haptics engine is not running here, so curves are estimates and tier previews are unavailable.",
    ),
}

/** How the envelope playground renders a design. */
internal enum class DesignMode(val label: String) {
    Envelope("Envelope"),
    Waveform("Waveform"),
    Primitives("Primitives"),
    OnOff("On/off"),
}

/**
 * Everything the Haptics Lab screen needs, behind one object. Uses [HapticsEngineImpl]'s hooks
 * when LocalHaptics is the real engine; otherwise falls back to the public contract with curves
 * estimated from the reported [HapticCapabilities].
 */
internal class HapticsLab private constructor(private val engine: HapticEngine) {

    private val impl: HapticsEngineImpl? = engine as? HapticsEngineImpl

    /** False when only the public contract is available (no tier forcing, playground or simulator). */
    val connected: Boolean get() = impl != null

    val device: DeviceHaptics = impl?.device ?: engine.capabilities.toDeviceHaptics()

    private val planner = impl?.planner ?: Planner(device)
    private val factory = impl?.factory ?: EffectFactory(device, null)

    val bestTier: Tier get() = device.bestTier

    val limits: DesignLimits = DesignLimits.of(device)

    val tokensAvailable: Boolean get() = impl?.multisensoryAvailable == true

    /** Android 16 QPR2 (SDK 36.1): View.performHapticFeedback(HapticFeedbackRequest) with a usage. */
    val supportsFeedbackRequest: Boolean get() = Sdk.full >= Sdk.FULL_36_1

    var forcedTier: Tier?
        get() = impl?.forcedTier
        set(value) {
            impl?.forcedTier = value
        }

    var systemTokens: Boolean
        get() = impl?.systemTokens == true
        set(value) {
            impl?.systemTokens = value
        }

    /** Undo every Lab experiment (called when the screen leaves). */
    fun reset() {
        forcedTier = null
        systemTokens = false
        impl?.labTextureReset()
    }

    fun row(effect: Effect, tier: Tier?): LabRow = impl?.labRow(effect, tier) ?: contractRow(effect, tier)

    private fun contractRow(effect: Effect, tier: Tier?): LabRow {
        val spec = SignatureBook.spec(effect)
        val plan = if (tier == null) planner.candidates(effect).firstOrNull() else planner.designFor(spec, tier)
        val trace = plan?.let(factory::trace).orEmpty()
        val reason = when {
            !device.hasVibrator -> "This device has no vibrator"
            tier != null -> "Tier previews need Baton's haptics engine"
            plan == null -> "This phone cannot play ${effect.title}"
            else -> null
        }
        return LabRow(effect, plan?.tier, trace, trace.lastOrNull()?.tMs ?: 0L, reason == null, reason)
    }

    fun play(effect: Effect) {
        val i = impl
        if (i != null) i.playForLab(effect) else engine.play(effect.signature)
    }

    /** Makes binder calls: call off the main thread. */
    fun notes(): List<StatusNote> = impl?.statusNotes() ?: buildList {
        add(StatusNote.EngineMissing)
        if (!device.hasVibrator) add(StatusNote.NoVibrator) else if (!engine.enabled) add(StatusNote.HapticsOff)
    }

    /** Why this phone cannot render [mode]; null when it can. */
    fun modeReason(mode: DesignMode): String? {
        if (!device.hasVibrator) return "No vibrator"
        if (impl == null) return "Needs Baton's haptics engine"
        return when (mode) {
            DesignMode.Envelope -> when {
                device.envelopes -> null
                device.apiLevel < 36 -> "Needs Android 16"
                else -> "No envelope support"
            }
            DesignMode.Waveform -> if (device.amplitudeControl) null else "Needs amplitude control"
            DesignMode.Primitives -> when {
                device.apiLevel < 31 -> "Needs Android 12"
                device.supportsPrimitive(PrimitiveId.CLICK) -> null
                else -> "No CLICK primitive"
            }
            DesignMode.OnOff -> null
        }
    }

    /** The closest mode this phone can play, envelope first. */
    val bestMode: DesignMode? get() = DesignMode.entries.firstOrNull { modeReason(it) == null }

    fun designPlan(points: List<DesignPoint>, mode: DesignMode): Plan? = when (mode) {
        DesignMode.Envelope -> EnvelopeDesign.toRecipe(points, limits)?.let { EnvelopePlan(it) }
        DesignMode.Waveform -> EnvelopeDesign.toWaveform(points)?.let { WaveformPlan(it) }
        DesignMode.Primitives -> EnvelopeDesign.toPrimitives(points, device::supportsPrimitive, device::primitiveMs)
            .takeIf { it.isNotEmpty() }?.let { PrimitivePlan(it) }
        DesignMode.OnOff -> EnvelopeDesign.toOnOff(points)?.let { LegacyPlan(it) }
    }

    /** What [mode] actually plays for [points] (approximations differ from the drawn curve). */
    fun designTrace(points: List<DesignPoint>, mode: DesignMode): List<TracePoint> =
        designPlan(points, mode)?.let(factory::trace).orEmpty()

    fun playDesign(points: List<DesignPoint>, mode: DesignMode): Boolean {
        if (modeReason(mode) != null) return false
        val plan = designPlan(points, mode) ?: return false
        return impl?.playPlan(plan) == true
    }

    fun primitiveTrace(id: Int): List<TracePoint> = factory.trace(PrimitivePlan(listOf(PrimitiveStep(id, 1f))))

    fun playPrimitive(id: Int): Boolean =
        device.supportsPrimitive(id) && impl?.playPlan(PrimitivePlan(listOf(PrimitiveStep(id, 1f)))) == true

    /** Texture simulator: the emitted grain level, or null when the governor skipped this delta. */
    fun textureDelta(chars: Int): Float? = impl?.labTextureDelta(chars)

    fun textureReset() {
        impl?.labTextureReset()
    }

    fun textureFatigued(): Boolean = impl?.labTextureFatigued() == true

    /** An `adb` command that plays [points] (`cmd vibrator_manager xml`; the envelope form needs Android 16). */
    fun adbCommand(points: List<DesignPoint>): String {
        val xml = if (device.envelopes) envelopeXml(points) else waveformXml(points)
        return "adb shell cmd vibrator_manager xml -d playground '$xml'"
    }

    private fun envelopeXml(points: List<DesignPoint>): String = buildString {
        append("<vibration-effect><basic-envelope-effect initialSharpness=\"")
        append(num(EnvelopeDesign.initialSharpness(points))).append("\">")
        for (p in EnvelopeDesign.toEnvPoints(points)) {
            append("<control-point intensity=\"").append(num(p.intensity))
            append("\" sharpness=\"").append(num(p.sharpness))
            append("\" durationMs=\"").append(p.ms).append("\"/>")
        }
        append("</basic-envelope-effect></vibration-effect>")
    }

    private fun waveformXml(points: List<DesignPoint>): String = buildString {
        append("<vibration-effect><waveform-effect>")
        val wave = EnvelopeDesign.toWaveform(points)
        if (wave == null) {
            append("<waveform-entry durationMs=\"20\" amplitude=\"0\"/>")
        } else {
            for (i in wave.timings.indices) {
                append("<waveform-entry durationMs=\"").append(wave.timings[i])
                append("\" amplitude=\"").append(wave.amplitudes[i]).append("\"/>")
            }
        }
        append("</waveform-effect></vibration-effect>")
    }

    private fun num(v: Float): String = String.format(Locale.US, "%.2f", (v * 100f).roundToInt() / 100f)

    companion object {
        fun of(engine: HapticEngine): HapticsLab = HapticsLab(engine)
    }
}
