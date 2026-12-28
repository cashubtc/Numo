/**
 * Developer logging helper for wallet activity.
 *
 * This logger persists wallet activity to [WalletLogStore] so it can
 * be inspected from the in-app Developer Settings.
 */
package com.electricdreams.numo.core.dev

import android.util.Log

object WalletLogger {

    private const val TAG = "WalletLogger"

    /**
     * Log a wallet activity and persist it to [WalletLogStore]. Callers have just moved money and
     * still have to record it, so a log that can't be saved must never stop them.
     */
    @JvmStatic
    fun log(direction: String, amount: Long, mintUrl: String, message: String) {
        try {
            WalletLogStore.appendEntry(
                direction = direction,
                amount = amount,
                mintUrl = mintUrl,
                message = message
            )
        } catch (e: Exception) {
            Log.e(TAG, "Could not save wallet activity: $message", e)
        }
    }
}
