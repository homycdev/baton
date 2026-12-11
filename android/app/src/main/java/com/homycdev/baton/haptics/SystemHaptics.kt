package com.homycdev.baton.haptics

import android.os.Build
import android.os.vibrator.HapticFeedbackRequest
import android.util.Log
import android.view.View

/**
 * System haptic constants (HapticFeedbackConstants.*) on a View: no VIBRATE permission needed and
 * the touch-feedback setting is respected. On Android 16 QPR2+ (SDK 36.1) a HapticFeedbackRequest
 * can also carry a VibrationAttributes usage (e.g. USAGE_GESTURE_INPUT, 36.1).
 *
 * The 36.1 call stays inline in the guarded branch: androidx @RequiresApi cannot express a minor
 * version, so lint only accepts the call where it can see the SDK_INT_FULL check.
 */
fun View.performSystemHaptic(constant: Int, usage: Int? = null): Boolean {
    if (usage != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA &&
        Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
    ) {
        try {
            val request = HapticFeedbackRequest.Builder(constant).setUsage(usage).build()
            return performHapticFeedback(request)
        } catch (e: RuntimeException) {
            // Not yet exercised on hardware: a constant or usage the platform rejects falls back below.
            Log.w("BatonHaptics", "HapticFeedbackRequest($constant, usage $usage) rejected", e)
        }
    }
    return performHapticFeedback(constant)
}
