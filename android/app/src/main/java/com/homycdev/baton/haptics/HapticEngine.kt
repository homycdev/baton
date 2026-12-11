package com.homycdev.baton.haptics

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Baton's haptic vocabulary. Each signature is designed to be recognisable without looking at the
 * phone. The engine picks the richest implementation the device supports (Android 17 QPR2
 * timelines → Android 16 envelope effects → composition primitives → amplitude waveforms →
 * predefined effects → on/off).
 */
enum class HapticSignature(val label: String, val description: String) {
    Tick("Tick", "Selection changed — chips, tabs, toggles"),
    Press("Press", "A button was pressed"),
    Detent("Detent", "A swipe crossed a notch"),
    Armed("Armed", "Release now to commit the swipe"),
    Approve("Approve", "Rising confirmation — you allowed an action"),
    Deny("Deny", "Two soft thuds — you denied an action"),
    Knock("Knock", "Knock-knock — an agent needs your approval"),
    Chime("Chime", "Swell and settle — an agent finished its turn"),
    Alarm("Alarm", "Low rumble — something failed"),
    Spark("Spark", "A new session started"),
    Texture("Texture", "Feather-light tick while an agent is typing"),
    Disconnect("Disconnect", "Falling — a computer went offline"),
    Reconnect("Reconnect", "Rising — a computer is back"),
    Message("Message", "A new message in a session you follow"),
}

/** What the device's vibrator can do (shown in the Haptics Lab). */
data class HapticCapabilities(
    val hasVibrator: Boolean,
    val hasAmplitudeControl: Boolean,
    /** Android 16+ VibrationEffect.BasicEnvelopeBuilder / WaveformEnvelopeBuilder. */
    val envelopeEffects: Boolean,
    val frequencyControl: Boolean,
    val resonantFrequencyHz: Float?,
    val qFactor: Float?,
    val minFrequencyHz: Float?,
    val maxFrequencyHz: Float?,
    /** Supported VibrationEffect.Composition primitive names, e.g. "CLICK", "THUD". */
    val primitives: List<String>,
    /**
     * Which tier the engine uses: "Timeline", "Envelope", "Primitives", "Waveform", "Predefined",
     * "Basic", "None".
     */
    val tier: String,
    val apiLevel: Int,
)

interface HapticEngine {
    val capabilities: HapticCapabilities

    /** Master switch + intensity (0.2–1.0) from app settings. */
    var enabled: Boolean
    var intensity: Float

    fun play(signature: HapticSignature)

    /** For the Haptics Lab visualisation: normalised intensity curve samples (0..1) over time. */
    fun curve(signature: HapticSignature): List<Pair<Long, Float>>
}

/** No-op engine for previews. */
object NoHaptics : HapticEngine {
    override val capabilities = HapticCapabilities(
        hasVibrator = false, hasAmplitudeControl = false, envelopeEffects = false,
        frequencyControl = false, resonantFrequencyHz = null, qFactor = null,
        minFrequencyHz = null, maxFrequencyHz = null, primitives = emptyList(), tier = "None", apiLevel = 0,
    )
    override var enabled: Boolean = false
    override var intensity: Float = 1f
    override fun play(signature: HapticSignature) = Unit
    override fun curve(signature: HapticSignature): List<Pair<Long, Float>> = emptyList()
}

val LocalHaptics = staticCompositionLocalOf<HapticEngine> { NoHaptics }
