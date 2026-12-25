package com.electricdreams.numo.feature.pin

import android.content.Context
import androidx.fragment.app.FragmentActivity

/** Stands in for the system fingerprint prompt so tests can choose the outcome. */
class FakeBiometricUnlock : BiometricUnlock {
    var status = BiometricUnlock.Status.AVAILABLE
    var prompts = 0
        private set
    private var onSuccess: (() -> Unit)? = null
    private var onDismissed: (() -> Unit)? = null

    override fun status(context: Context) = status

    override fun authenticate(
        activity: FragmentActivity,
        prompt: BiometricUnlock.Prompt,
        onSuccess: () -> Unit,
        onDismissed: () -> Unit,
    ) {
        prompts++
        this.onSuccess = onSuccess
        this.onDismissed = onDismissed
    }

    fun succeed() = checkNotNull(onSuccess).invoke()

    fun dismiss() = checkNotNull(onDismissed).invoke()
}
