package com.homycdev.baton.haptics

import android.app.NotificationChannel
import android.os.Build
import android.os.VibrationEffect
import androidx.annotation.RequiresApi

/**
 * Channel vibrations. A channel's vibration is frozen once createNotificationChannel() has been
 * called for its id, so call [apply] before creating the channel, and bump the channel id
 * (e.g. "approvals.v2") whenever a recipe here changes.
 */
object NotificationVibrations {

    @Volatile
    private var device: DeviceHaptics? = null

    /** Called by HapticsEngineImpl's constructor so channels can use the richest supported effect. */
    internal fun attach(device: DeviceHaptics) {
        this.device = device
    }

    /**
     * Give [channel] the vibration of [signature]: a rich VibrationEffect on API 35+
     * (NotificationChannel.setVibrationEffect was added in API 35), else an on/off pattern.
     * Also enables vibration.
     */
    fun apply(channel: NotificationChannel, signature: HapticSignature) {
        val spec = SignatureBook.spec(signature.toEffect())
        val variant = spec.channel ?: ChannelVariant.of(spec)
        channel.enableVibration(true)
        if (Build.VERSION.SDK_INT >= 35) {
            val effect = runCatching { Api35.richEffect(variant, device) }.getOrNull()
            if (effect != null && runCatching { Api35.set(channel, effect) }.isSuccess) return
        }
        channel.vibrationPattern = variant.pattern
    }

    @RequiresApi(35)
    private object Api35 {
        fun set(channel: NotificationChannel, effect: VibrationEffect) = channel.setVibrationEffect(effect)

        /**
         * Envelope (API 36, if the vibrator supports it) -> primitives (if all supported) ->
         * amplitude waveform. Null = use the plain pattern. Gain is always 1: the system applies
         * the user's notification vibration intensity itself.
         */
        fun richEffect(variant: ChannelVariant, d: DeviceHaptics?): VibrationEffect? {
            if (d == null || !d.hasVibrator) return null
            val envelope = variant.envelope
            if (Build.VERSION.SDK_INT >= 36 && d.envelopes && envelope != null) {
                return EnvelopeBuilders.basic(envelope, 1f, d.minPointMs, d.maxPointMs).build()
            }
            val primitives = variant.primitives
            if (primitives != null && primitives.all { d.supportsPrimitive(it.id) }) {
                return Compositions.build(primitives, 1f)
            }
            val wave = variant.wave
            if (wave != null && d.amplitudeControl) {
                return VibrationEffect.createWaveform(wave.timings, wave.amplitudes, -1)
            }
            return null
        }
    }
}
