package com.electricdreams.numo

import android.app.Application
import android.util.Log
import com.electricdreams.numo.core.dev.ErrorLogCollector
import com.electricdreams.numo.core.network.MintReachabilityMonitor
import com.electricdreams.numo.core.update.UpdateController
import com.electricdreams.numo.feature.settings.DeveloperPrefs
import com.electricdreams.numo.payment.card.StripeTerminalManager
import com.electricdreams.numo.ui.offline.OfflineStripController

/**
 * Custom Application class for global initialisation.
 */
class NumoApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // Stripe Tap to Pay runs in a dedicated ":stripetaptopay" process that creates a second
        // instance of this class. Wallet, update, and UI initialisation must not run there.
        if (StripeTerminalManager.isInTapToPayProcess()) return
        StripeTerminalManager.onApplicationCreate(this)

        // Expose application context for components without direct Android context (e.g., Nostr listeners)
        AppGlobals.init(this)
        // Reconcile an interrupted install before wallet or payment work can start.
        UpdateController.getInstance(this)
        // Notices when the phone is online but the mint that issues charges doesn't answer.
        MintReachabilityMonitor.install(this)
        // App-wide "Offline ⓘ" strip above every screen; tapping it explains what still works.
        OfflineStripController.install(this)
        // Wallet initialisation is handled by onboarding / ModernPOS flows.
        Log.d("NumoApplication", "Application initialised")

        // Developer Mode enables diagnostics in installed release builds too.
        if (DeveloperPrefs.isDeveloperModeEnabled(this)) {
            ErrorLogCollector.start()
        }
    }
}
