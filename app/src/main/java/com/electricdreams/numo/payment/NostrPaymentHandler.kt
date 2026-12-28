package com.electricdreams.numo.payment

import android.content.Context
import com.electricdreams.numo.R
import android.util.Log
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.ndef.CashuPaymentHelper
import com.electricdreams.numo.nostr.Nip19
import com.electricdreams.numo.nostr.NostrKeyPair
import com.electricdreams.numo.nostr.NostrPaymentListener

/**
 * Handles Nostr-based payment listening for Cashu over Nostr (NIP-17).
 *
 * This class encapsulates:
 * - Generating or restoring ephemeral Nostr keypairs
 * - Creating payment requests with Nostr transport
 * - Starting/stopping the NIP-17 payment listener
 * - Persisting nostr keys for resume capability
 */
class NostrPaymentHandler(
    private val context: Context,
    private val allowedMints: List<String>,
    private val paymentUnit: String? = null,
) {
    /**
     * Callback interface for Nostr payment events.
     */
    interface Callback {
        /** Called when a payment request is ready for display */
        fun onPaymentRequestReady(paymentRequest: String)
        
        /** Called when a Cashu token is received via Nostr */
        fun onTokenReceived(token: String)
        
        /** Called when a payment attempt fails */
        fun onPaymentFailure(message: String)

        /** Called when ecash may have been sent but hasn't arrived, so nobody should pay again yet */
        fun onPaymentUnconfirmed()
        
        /** Called when an error occurs */
        fun onError(message: String)
    }

    private var listener: NostrPaymentListener? = null
    private var keyPair: NostrKeyPair? = null
    private var nprofile: String? = null
    private var secretHex: String? = null

    /** The generated/restored nprofile */
    val currentNprofile: String? get() = nprofile

    /** The secret key hex for persistence */
    val currentSecretHex: String? get() = secretHex

    /** The generated payment request string */
    var paymentRequest: String? = null
        private set

    /** The generated payment request string (bech32) */
    var paymentRequestBech32: String? = null
        private set

    /** The NUT-18 request ID (`i`) embedded in the active payment request */
    var paymentRequestId: String? = null
        private set

    /**
     * Start a new Nostr payment flow with fresh keys.
     *
     * @param paymentAmount Amount in satoshis
     * @param pendingPaymentId Optional ID for updating pending payment record
     * @param callback Callback for payment events
     */
    fun start(
        paymentAmount: Long,
        pendingPaymentId: String?,
        callback: Callback
    ) {
        // Generate new ephemeral keys
        val eph = NostrKeyPair.generate()
        keyPair = eph
        
        val profile = Nip19.encodeNprofile(eph.publicKeyBytes, NOSTR_RELAYS.toList())
        nprofile = profile
        secretHex = eph.hexSec

        Log.d(TAG, "Generated ephemeral nostr pubkey=${eph.hexPub} nprofile=$profile")

        // Store nostr info for future resume
        pendingPaymentId?.let { paymentId ->
            PaymentsHistoryActivity.updatePendingWithNostrInfo(
                context = context,
                paymentId = paymentId,
                nostrSecretHex = eph.hexSec,
                nostrNprofile = profile,
            )
        }

        // Create and start listener
        startListener(paymentAmount, pendingPaymentId, eph, profile, callback)
    }

    /**
     * Resume a Nostr payment flow with stored keys.
     *
     * @param paymentAmount Amount in satoshis
     * @param pendingPaymentId The sale being resumed
     * @param storedSecretHex Previously stored secret key hex
     * @param storedNprofile Previously stored nprofile
     * @param callback Callback for payment events
     */
    fun resume(
        paymentAmount: Long,
        pendingPaymentId: String?,
        storedSecretHex: String,
        storedNprofile: String,
        callback: Callback
    ) {
        Log.d(TAG, "Resuming with stored nostr keys")
        
        val eph = NostrKeyPair.fromSecretHex(storedSecretHex)
        keyPair = eph
        nprofile = storedNprofile
        secretHex = storedSecretHex

        // Create and start listener
        startListener(paymentAmount, pendingPaymentId, eph, storedNprofile, callback)
    }

    private fun startListener(
        paymentAmount: Long,
        pendingPaymentId: String?,
        eph: NostrKeyPair,
        profile: String,
        callback: Callback
    ) {
        val nostrPubHex = eph.hexPub
        val nostrSecret = eph.secretKeyBytes
        val relayList = NOSTR_RELAYS.toList()

        // Derive the mint list to embed into the PaymentRequest depending on
        // the user's setting. When "Accept payments from unknown mints" is
        // enabled, we deliberately omit the mints field entirely so paying
        // wallets do not treat it as a strict requirement. The listener still
        // enforces the expected amount, and unknown-mint tokens can be
        // swapped into the configured Lightning mint if that feature is
        // enabled.
        val mintManager = MintManager.getInstance(context)
        val mintsForPaymentRequest =
            if (mintManager.isSwapFromUnknownMintsEnabled()) null else allowedMints

        // Derive a stable 8-char request ID (`i`) from the ephemeral pubkey so both fresh and
        // resumed checkouts using the same Nostr identity share the same NUT-18 request ID.
        val requestId = nostrPubHex.take(8)

        // Create payment request with Nostr transport
        val request = CashuPaymentHelper.createPaymentRequestWithNostr(
            paymentAmount,
            context.getString(R.string.payment_request_default_description, paymentAmount),
            mintsForPaymentRequest,
            profile,
            paymentUnit = paymentUnit,
            requestId = requestId,
        )

        if (request == null) {
            Log.e(TAG, "Failed to create payment request with Nostr transport")
            callback.onError("Failed to create payment request")
            return
        }

        paymentRequest = request.original
        paymentRequestBech32 = request.bech32
        paymentRequestId = request.id ?: CashuPaymentHelper.getId(request.original)
        Log.d(TAG, "Created payment request with Nostr: ${request.original} (id=$paymentRequestId)")
        callback.onPaymentRequestReady(request.original)

        // Stop any existing listener
        listener?.stop()

        // Start new listener
        listener = NostrPaymentListener(
            nostrSecret,
            nostrPubHex,
            paymentAmount,
            allowedMints,
            relayList,
            { token -> callback.onTokenReceived(token) },
            object : NostrPaymentListener.ErrorHandler {
                override fun onPaymentFailure(message: String, t: Throwable?) {
                    Log.e(TAG, "NostrPaymentListener payment failure: $message", t)
                    if (t is CashuPaymentHelper.PaymentUnconfirmedException) {
                        callback.onPaymentUnconfirmed()
                    } else {
                        callback.onPaymentFailure(message ?: t?.message ?: "Unknown Nostr payment failure")
                    }
                }
            },
            paymentUnit,
            paymentRequestId,
            pendingPaymentId,
            paymentRequestBech32,
        ).also { it.start() }

        Log.d(TAG, "Nostr payment listener started")
    }

    /**
     * Atomically rotates the Nostr identity keys for a pending payment so that
     * if the payment fails and is retried, the paying wallet won't hit the
     * same rejected event again.
     * 
     * @param pendingPaymentId The pending payment ID to update
     */
    fun rotateKeys(pendingPaymentId: String?) {
        if (pendingPaymentId == null) return
        
        Log.d(TAG, "Rotating nostr keys for pending payment id=$pendingPaymentId")
        // Generate new ephemeral keys
        val eph = NostrKeyPair.generate()
        keyPair = eph
        
        val profile = Nip19.encodeNprofile(eph.publicKeyBytes, NOSTR_RELAYS.toList())
        nprofile = profile
        secretHex = eph.hexSec

        // Update the database immediately
        PaymentsHistoryActivity.updatePendingWithNostrInfo(
            context = context,
            paymentId = pendingPaymentId,
            nostrSecretHex = eph.hexSec,
            nostrNprofile = profile,
        )
    }

    /**
     * Stop the Nostr payment listener.
     */
    fun stop() {
        listener?.let {
            Log.d(TAG, "Stopping NostrPaymentListener")
            it.stop()
        }
        listener = null
    }

    companion object {
        private const val TAG = "NostrPaymentHandler"

        // Nostr relays to use for NIP-17 gift-wrapped DMs
        val NOSTR_RELAYS = arrayOf(
            "wss://relay.primal.net",
            "wss://relay.damus.io",
            "wss://nos.lol",
            "wss://nostr.mom"
        )
    }
}

