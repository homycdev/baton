package com.homycdev.baton.security

import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Ask the user to prove it's them (fingerprint / face / PIN) before a high-risk approval.
 * Uses the framework BiometricPrompt (no FragmentActivity needed). Returns true when confirmed,
 * or when the device has no secure lock screen at all (nothing to confirm with).
 */
object SecureConfirm {

    suspend fun confirm(context: Context, title: String, subtitle: String): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || !keyguard.isDeviceSecure) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return confirmLegacy(context, title, subtitle)

        return suspendCancellableCoroutine { cont ->
            val cancel = CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            val prompt = BiometricPrompt.Builder(context.findActivity() ?: context)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
                .build()
            prompt.authenticate(
                cancel,
                ContextCompat.getMainExecutor(context),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
        }
    }

    /** API 28–29: biometric-or-credential via the older builder flag. */
    @Suppress("DEPRECATION")
    private suspend fun confirmLegacy(context: Context, title: String, subtitle: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return suspendCancellableCoroutine { cont ->
            val cancel = CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            val prompt = BiometricPrompt.Builder(context.findActivity() ?: context)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setDeviceCredentialAllowed(true)
                .build()
            prompt.authenticate(
                cancel,
                ContextCompat.getMainExecutor(context),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
            )
        }
    }

    private fun Context.findActivity(): ComponentActivity? {
        var c: Context? = this
        while (c is ContextWrapper) {
            if (c is ComponentActivity) return c
            c = c.baseContext
        }
        return null
    }
}
