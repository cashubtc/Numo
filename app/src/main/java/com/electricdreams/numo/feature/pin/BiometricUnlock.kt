package com.electricdreams.numo.feature.pin

import android.content.Context
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/**
 * Fingerprint (or other strong biometric) as an alternative to typing the PIN.
 *
 * Only strong (Class 3) biometrics are accepted, and never the phone's own screen lock, so the
 * phone's PIN can't stand in for the app's PIN.
 */
interface BiometricUnlock {

    enum class Status {
        /** A strong biometric is enrolled and ready. */
        AVAILABLE,

        /** The phone supports it, but no fingerprint is enrolled yet. */
        NOT_ENROLLED,

        /** No usable strong biometric hardware. */
        UNSUPPORTED,
    }

    fun status(context: Context): Status

    /**
     * Shows the system biometric prompt. [onSuccess] runs after a match. [onDismissed] runs when
     * the user picks the PIN instead, cancels, or the prompt gives up after repeated failures.
     */
    fun authenticate(
        activity: FragmentActivity,
        prompt: Prompt,
        onSuccess: () -> Unit,
        onDismissed: () -> Unit,
    )

    data class Prompt(val title: String, val subtitle: String?, val negativeButton: String)

    companion object {
        /** The real prompt in the app; tests swap in a fake. */
        @set:VisibleForTesting
        var instance: BiometricUnlock = AndroidBiometricUnlock
    }
}

private object AndroidBiometricUnlock : BiometricUnlock {

    private const val TAG = "BiometricUnlock"

    override fun status(context: Context): BiometricUnlock.Status =
        when (BiometricManager.from(context).canAuthenticate(BIOMETRIC_STRONG)) {
            BiometricManager.BIOMETRIC_SUCCESS -> BiometricUnlock.Status.AVAILABLE
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> BiometricUnlock.Status.NOT_ENROLLED
            else -> BiometricUnlock.Status.UNSUPPORTED
        }

    override fun authenticate(
        activity: FragmentActivity,
        prompt: BiometricUnlock.Prompt,
        onSuccess: () -> Unit,
        onDismissed: () -> Unit,
    ) {
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                // Covers "Use PIN", cancel and lockout after too many failed reads.
                Log.d(TAG, "Biometric prompt ended: $errorCode $errString")
                onDismissed()
            }
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(prompt.title)
            .apply { prompt.subtitle?.let(::setSubtitle) }
            .setNegativeButtonText(prompt.negativeButton)
            .setAllowedAuthenticators(BIOMETRIC_STRONG)
            .setConfirmationRequired(false)
            .build()
        try {
            BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback)
                .authenticate(info)
        } catch (e: Exception) {
            Log.e(TAG, "Could not show biometric prompt", e)
            onDismissed()
        }
    }
}
