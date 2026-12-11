package com.homycdev.baton.haptics

import android.app.NotificationChannel

// CONTRACT STUB (owner: haptics). Keep the signature; replace the body.
object NotificationVibrations {
    /**
     * Give [channel] the vibration of [signature]: a rich VibrationEffect on Android 16+ when the
     * platform supports channel effects, else an equivalent waveform pattern. Also enables vibration.
     */
    fun apply(channel: NotificationChannel, signature: HapticSignature) {
        channel.enableVibration(true)
    }
}
