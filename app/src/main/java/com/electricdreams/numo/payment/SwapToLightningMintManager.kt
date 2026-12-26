package com.electricdreams.numo.payment

import android.util.Log
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.WalletState
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.update.withPaymentOperation
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.cashudevkit.MeltConfirmOptions
import org.cashudevkit.MeltQuote
import org.cashudevkit.MintQuote
import org.cashudevkit.MintUrl
import org.cashudevkit.QuoteState
import org.cashudevkit.WalletInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import org.cashudevkit.Amount as CdkAmount

/**
 * Coordinates swapping a Cashu payment from an unknown mint into the
 * merchant's configured Lightning mint.
 *
 * High-level flow (see docs/SwapToLightningMint.md):
 * 1. Detect that the incoming Cashu token is from an unknown mint.
 * 2. Ensure the unknown mint is reachable via CDK (fetchMintInfo).
 * 3. Obtain (or reuse) a Lightning invoice from the preferred Lightning mint
 *    for the POS payment amount.
 * 4. Request a melt quote from the unknown mint to pay that Lightning invoice.
 * 5. Enforce a maximum fee reserve of 5% of the quote amount.
 * 6. Execute the melt and fetch the final melt quote state.
 * 7. Collect the payment on the Lightning mint once it reports the invoice as paid.
 *
 * The swap is saved on its sale right before step 6. From then on the customer's ecash may be
 * gone, so the sale takes no other payment until [settlePendingSwap] knows how the swap ended.
 */
object SwapToLightningMintManager {

    private const val TAG = "SwapToLightningMintManager"

    /** Maximum allowed melt fee reserve as a fraction of the quote amount (5%). */
    private const val MAX_FEE_RESERVE_RATIO = 0.05
    private const val MIN_FEE_OVERHEAD = 0.005
    private const val LIGHTNING_QUOTE_MAX_ATTEMPTS = 5
    private const val LIGHTNING_QUOTE_RETRY_DELAY_MS = 1_000L

    /** How long past its expiry an unpaid invoice counts as certain not to be paid. */
    private const val EXPIRY_MARGIN_S = 60 * 60L
    private const val WALLET_WAIT_MS = 10_000L
    private const val QUOTE_CHECK_TIMEOUT_MS = 15_000L
    private const val MAX_QUOTE_BYTES = 64 * 1024L

    /** For one sale, sending ecash and finding out what became of it never overlap. */
    private val saleLocks = ConcurrentHashMap<String, Mutex>()
    private fun lockOf(saleId: String?) = saleLocks.getOrPut(saleId.orEmpty()) { Mutex() }

    private val httpClient by lazy {
        OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    }

    /**
     * Result of attempting to swap a payment from an unknown mint.
     */
    sealed class SwapResult {
        data class Success(
            val lightningMintUrl: String?,
            val amountSats: Long
        ) : SwapResult()

        /** Nothing was sent, so the customer still has their ecash and can pay again. */
        data class Failure(val errorMessage: String) : SwapResult()

        /** The ecash may have been sent but hasn't arrived. [settlePendingSwap] finds out later. */
        data class Unconfirmed(val errorMessage: String) : SwapResult()
    }

    /** How a swap ended, once the customer's ecash may have been sent. */
    enum class SwapStatus {
        /** The payment is in the merchant's wallet. */
        ARRIVED,

        /** No ecash was sent, or it can't arrive any more. */
        NOT_SENT,

        /** The ecash is on its way, or a mint that would know can't be asked. */
        UNKNOWN,
    }

    /**
     * Lightweight appContext for a POS payment used to associate Lightning
     * invoices and quotes with the payment history entry.
     *
     * [isWanted] is asked on the main thread right before any ecash is sent. A checkout that was
     * closed answers no: its sale may be open again, asking for a new payment.
     */
    data class PaymentContext @JvmOverloads constructor(
        val paymentId: String?,
        val amountSats: Long,
        val unit: String? = null,
        val isWanted: () -> Boolean = { true },
    )

    /**
     * Entry point for swapping a Cashu token from an unknown mint into the
     * merchant's configured Lightning mint.
     *
     * This method performs network and wallet I/O and must be called from a
     * coroutine appContext.
     *
     * @param appContext Android application appContext for accessing MintManager
     *                   and updating payment history.
     * @param proofs The Cashu proofs presented by the payer.
     * @param expectedAmount Amount in satoshis that the POS expects to receive
     *                       for this payment (excluding tip).
     * @param unknownMintUrl The mint URL extracted from the token which is not
     *                       present in the merchant's allowed mints list.
     * @param paymentContext Context describing the POS payment (id, amount).
     */
    suspend fun swapFromUnknownMint(
        appContext: android.content.Context,
        proofs: List<org.cashudevkit.Proof>,
        expectedAmount: Long,
        unknownMintUrl: String,
        paymentContext: PaymentContext
    ): SwapResult = withPaymentOperation(Dispatchers.IO) {
        Log.d(
            TAG,
            "swapFromUnknownMint: start " +
                "unknownMintUrl=$unknownMintUrl, " +
                "expectedAmount=$expectedAmount, " +
                "paymentContext.paymentId=${paymentContext.paymentId}, " +
                "paymentContext.amountSats=${paymentContext.amountSats}, " +
                "proofsCount=${proofs.size}"
        )

        val saleId = paymentContext.paymentId
        if (saleId != null &&
            PaymentsHistoryActivity.getPaymentEntryById(appContext, saleId)?.unfinishedSwap() != null
        ) {
            Log.w(TAG, "swapFromUnknownMint: sale $saleId is still waiting for an earlier swap")
            return@withPaymentOperation SwapResult.Unconfirmed("An earlier payment is still unconfirmed")
        }

        // 1) Create a temporary single-mint Wallet and receive the payer's
        //    token so that it holds the proofs we want to melt. This wallet
        //    is entirely ephemeral and uses its own random seed.

        val mintManager = MintManager.getInstance(appContext)
        val paymentUnit = paymentContext.unit ?: mintManager.getPreferredUnit()
        val tempWallet = try {
            CashuWalletManager.getTemporaryWalletForMint(unknownMintUrl, paymentUnit)
        } catch (t: Throwable) {
            val msg = "Failed to create temporary wallet for unknown mint: ${'$'}{t.message}"
            Log.e(TAG, msg, t)
            return@withPaymentOperation SwapResult.Failure(msg)
        }
        tempWallet.keysets(org.cashudevkit.KeysetLoadPolicy.REFRESH)

        Log.d(TAG, "swapFromUnknownMint: temporary wallet created for mint=$unknownMintUrl")

        val wallet = CashuWalletManager.getWallet()
            ?: run {
                Log.e(TAG, "swapFromUnknownMint: main wallet not initialized for Lightning mint")
                return@withPaymentOperation SwapResult.Failure("Wallet not initialized for Lightning mint")
            }

        Log.d(TAG, "swapFromUnknownMint: main wallet for Lightning mint is available")

        // We request a mint quote, just to have the bolt11 request to feed to the melt quote request
        // Then, we take the fee estimate from the melt quote response and
        // ask for a new mint quote with the adjusted amount

        val feeBuffer = kotlin.math.ceil(paymentContext.amountSats * MAX_FEE_RESERVE_RATIO).toLong()
        var lightningAmount = paymentContext.amountSats - feeBuffer

        Log.d(
            TAG,
            "swapFromUnknownMint: initial fee buffer=$feeBuffer (ratio=${"%.2f".format(MAX_FEE_RESERVE_RATIO * 100)}%), " +
                "initialLightningAmount=$lightningAmount from received=${paymentContext.amountSats}"
        )

        if (lightningAmount <= 0L) {
            val msg = "Received amount $lightningAmount is too small after 5% fee buffer"
            Log.e(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val lightningMintUrl = mintManager.getPreferredLightningMint(paymentUnit)
            ?: run {
                Log.e(TAG, "No preferred Lightning mint configured")
                try { tempWallet.close() } catch (_: Throwable) {}
                return@withPaymentOperation SwapResult.Failure("No Lightning mint configured")
            }
        Log.d(TAG, "swapFromUnknownMint: preferred Lightning mint is $lightningMintUrl")
        
        // Check if the preferred lightning mint actually supports bolt11
        val limits = mintManager.getMintLimits(lightningMintUrl, appContext)
        val limitCheck = com.electricdreams.numo.core.util.MintLimitChecker.checkMintLimits(paymentContext.amountSats, limits, paymentUnit)
        if (!limitCheck.isBolt11Supported) {
            val msg = "Preferred mint does not support Lightning (bolt11). Cannot perform swap."
            Log.e(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }
        if (!limitCheck.isValid) {
            val msg = "Amount ${paymentContext.amountSats} is not within Lightning limits for preferred mint."
            Log.e(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        Log.d(
            TAG,
            "swapFromUnknownMint: requesting initial Lightning mint quote for fee estimation: " +
                "lightningMintUrl=$lightningMintUrl, amount=$lightningAmount"
        )

        val lightningMintUrlObj = MintUrl(lightningMintUrl)
        val unit = CashuWalletManager.getCurrencyUnit(paymentUnit)
        val lightningWallet = wallet.getWallet(lightningMintUrlObj, unit)
            ?: run {
                Log.e(TAG, "Failed to get Lightning wallet for: $lightningMintUrl")
                return@withPaymentOperation SwapResult.Failure("Failed to get Lightning wallet")
            }
        val mintQuote = lightningWallet.mintQuote(org.cashudevkit.PaymentMethod.Bolt11, CdkAmount(lightningAmount.toULong()), null, null)

        Log.d(
            TAG,
            "swapFromUnknownMint: received initial Lightning mint quote: " +
                "quoteId=${mintQuote.id}, requestLength=${mintQuote.request.length}"
        )

        var meltQuote: MeltQuote = try {
            Log.d(TAG, "swapFromUnknownMint: requesting initial melt quote from unknown mint for preliminary Lightning invoice")
            tempWallet.meltQuote(org.cashudevkit.PaymentMethod.Bolt11, mintQuote.request, null, null)
        } catch (t: Throwable) {
            val msg = "Failed to request melt quote from unknown mint: ${'$'}{t.message}"
            Log.e(TAG, msg, t)
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val feeReserveEstimate = meltQuote.feeReserve.value.toLong()
        Log.d(
            TAG,
            "swapFromUnknownMint: initial melt quote from unknown mint: " +
                "meltQuoteId=${meltQuote.id}, amount=${meltQuote.amount.value.toLong()}, feeReserveEstimate=$feeReserveEstimate"
        )
        if (feeReserveEstimate > feeBuffer) {
            val msg = "Lightning fee reserve estimate is too big ($feeReserveEstimate)"
            Log.e(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val minOverhead = kotlin.math.ceil(paymentContext.amountSats * MIN_FEE_OVERHEAD).toLong()
        lightningAmount = paymentContext.amountSats - minOverhead - feeReserveEstimate

        Log.d(
            TAG,
            "swapFromUnknownMint: adjusted Lightning amount=$lightningAmount after applying " +
                "minFeeOverheadCeil=$minOverhead and feeReserveEstimate=$feeReserveEstimate"
        )

        if (lightningAmount <= 0L) {
            val msg = "Adjusted lightning amount is non-positive after fees (overhead=$minOverhead, feeReserve=$feeReserveEstimate, received=${paymentContext.amountSats})"
            Log.e(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        Log.d(
            TAG,
            "swapFromUnknownMint: requesting Lightning mint quote: " +
                "lightningMintUrl=$lightningMintUrl, mintQuoteAmount=$lightningAmount"
        )

        val finalMintQuote = lightningWallet.mintQuote(org.cashudevkit.PaymentMethod.Bolt11, CdkAmount(lightningAmount.toULong()), null, null)

        val bolt11 = finalMintQuote.request
        Log.d(
            TAG,
            "swapFromUnknownMint: using Lightning invoice for swap: " +
                "quoteId=${finalMintQuote.id}, bolt11Length=${bolt11.length}"
        )

        // 4) Request a melt quote from the unknown mint for this bolt11.
        meltQuote = try {
            Log.d(TAG, "swapFromUnknownMint: requesting final melt quote from unknown mint using Lightning bolt11 invoice")
            tempWallet.meltQuote(org.cashudevkit.PaymentMethod.Bolt11, bolt11, null, null)
        } catch (t: Throwable) {
            val msg = "Failed to request melt quote from unknown mint: ${'$'}{t.message}"
            Log.e(TAG, msg, t)
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val quoteAmount = meltQuote.amount.value.toLong()
        val feeReserve = meltQuote.feeReserve.value.toLong()

        Log.d(
            TAG,
            "swapFromUnknownMint: melt quote details: " +
                "meltQuoteAmount=$quoteAmount, " +
                "meltQuoteFeeReserve=$feeReserve, " +
                "totalMeltRequired=${quoteAmount + feeReserve}, " +
                "receivedSats=${paymentContext.amountSats}, " +
                "feeBufferReserved=$feeBuffer (ratio=${"%.2f".format(MAX_FEE_RESERVE_RATIO * 100)}%), " +
                "lightningMintQuoteAmount=$lightningAmount"
        )

        if (quoteAmount <= 0) {
            val msg = "Invalid melt quote amount (zero or negative)"
            Log.e(TAG, msg)
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val totalMeltRequired = quoteAmount + feeReserve
        if (totalMeltRequired > paymentContext.amountSats) {
            val msg = "Unknown-mint melt requires $totalMeltRequired sats but temp wallet balance is ${paymentContext.amountSats}"
            Log.w(TAG, msg)
            try { tempWallet.close() } catch (_: Throwable) {}
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        val swap = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
            unknownMintUrl = unknownMintUrl,
            meltQuoteId = meltQuote.id,
            lightningMintUrl = lightningMintUrl,
            lightningQuoteId = finalMintQuote.id,
        )
        lockOf(saleId).withLock {
            val problem = try {
                sendEcash(appContext, paymentContext, swap, tempWallet, proofs, quoteAmount)
            } catch (notSent: EcashNotSentException) {
                Log.e(TAG, "Swap stopped before sending any ecash", notSent)
                return@withPaymentOperation SwapResult.Failure(notSent.message.orEmpty())
            } finally {
                try {
                    tempWallet.close()
                } catch (_: Throwable) {
                }
            }

            // A mint that just confirmed sending the ecash doesn't have to be asked again.
            val status = if (problem == null) {
                settle(swap, lightningWallet) { QuoteState.PAID }
            } else {
                settle(swap, lightningWallet)
            }
            when (status) {
                SwapStatus.ARRIVED -> {
                    Log.d(TAG, "Swap for sale $saleId arrived on $lightningMintUrl")
                    SwapResult.Success(lightningMintUrl = lightningMintUrl, amountSats = expectedAmount)
                }
                SwapStatus.NOT_SENT -> {
                    forgetSwap(appContext, saleId)
                    SwapResult.Failure(problem ?: "The payment did not go through")
                }
                SwapStatus.UNKNOWN -> {
                    Log.w(TAG, "Swap for sale $saleId is unconfirmed: ${problem ?: "not arrived yet"}")
                    SwapResult.Unconfirmed(problem ?: "The payment has not arrived yet")
                }
            }
        }
    }

    /** Thrown while it is still certain that the customer kept their ecash. */
    internal class EcashNotSentException(message: String, cause: Throwable? = null) :
        Exception(message, cause)

    /**
     * Saves [swap] on its sale, then sends the customer's ecash. Whatever goes wrong while sending
     * is returned rather than thrown, because the ecash may be gone all the same.
     */
    internal suspend fun sendEcash(
        appContext: android.content.Context,
        payment: PaymentContext,
        swap: PaymentHistoryEntry.Companion.SwapToLightningMintFrame,
        customerWallet: WalletInterface,
        proofs: List<org.cashudevkit.Proof>,
        amount: Long,
    ): String? {
        val prepared = try {
            customerWallet.prepareMeltProofs(swap.meltQuoteId, proofs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            throw EcashNotSentException("Could not prepare the ecash: ${t.message}", t)
        }
        // On the main thread, like checkout's own updates of the sale, so none of them undoes this.
        val saved = withContext(Dispatchers.Main) {
            payment.isWanted() && (
                payment.paymentId == null ||
                    PaymentsHistoryActivity.savePendingSwap(appContext, payment.paymentId, swap)
                )
        }
        if (!saved) throw EcashNotSentException("The sale can't take this payment any more")

        return try {
            val finalized = prepared.confirmWithOptions(MeltConfirmOptions(skipSwap = true))
            Log.d(TAG, "Melt result: state=${finalized.state}, feePaid=${finalized.feePaid.value}")
            if (finalized.state == QuoteState.PAID) {
                WalletLogger.log("OUT", amount, swap.unknownMintUrl, "Melt successful during swap")
                null
            } else {
                "The customer's mint reports ${finalized.state}"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.e(TAG, "Sending the ecash failed or its result was lost", t)
            t.message ?: t.javaClass.simpleName
        }
    }

    private suspend fun forgetSwap(appContext: android.content.Context, saleId: String?) {
        if (saleId == null) return
        withContext(Dispatchers.Main) { PaymentsHistoryActivity.clearPendingSwap(appContext, saleId) }
    }

    /**
     * Finds out how the swap that sale [saleId] is waiting for ended, and collects the payment if
     * it arrived; completing the sale is up to the caller. When nothing was sent, the swap is
     * removed from the sale so it can be paid again.
     */
    suspend fun settlePendingSwap(
        appContext: android.content.Context,
        saleId: String,
    ): SwapStatus = withPaymentOperation(Dispatchers.IO) {
        // A swap that is still being sent has to finish first, or it could look like it never was.
        lockOf(saleId).withLock {
            val sale = PaymentsHistoryActivity.getPaymentEntryById(appContext, saleId)
            val swap = sale?.unfinishedSwap() ?: return@withPaymentOperation SwapStatus.NOT_SENT
            val status = try {
                // Right after the app starts, the wallet may still be loading.
                withTimeoutOrNull(WALLET_WAIT_MS) {
                    CashuWalletManager.walletState.first { it == WalletState.READY }
                }
                val unit = CashuWalletManager.getCurrencyUnit(sale.getUnit())
                val wallet = CashuWalletManager.getWallet()?.getWallet(MintUrl(swap.lightningMintUrl), unit)
                if (wallet == null) SwapStatus.UNKNOWN else settle(swap, wallet)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Log.w(TAG, "Could not check the swap for sale $saleId", t)
                SwapStatus.UNKNOWN
            }
            Log.d(TAG, "settlePendingSwap: sale $saleId is $status")
            if (status == SwapStatus.NOT_SENT) forgetSwap(appContext, saleId)
            status
        }
    }

    /**
     * Asks both mints how [swap] ended. The receiving mint decides whether the payment arrived.
     * Only the customer's own mint saying the ecash was never sent, or an invoice that expired
     * unpaid, counts as not sent. No answer is no proof either way.
     */
    internal suspend fun settle(
        swap: PaymentHistoryEntry.Companion.SwapToLightningMintFrame,
        lightningWallet: WalletInterface,
        askCustomersMint: suspend () -> QuoteState? = { sendState(swap) },
    ): SwapStatus {
        val quoteId = swap.lightningQuoteId
        receivedStatus(swap, lightningWallet, checkQuote { lightningWallet.checkMintQuote(quoteId) })
            ?.let { return it }

        if (askCustomersMint() == QuoteState.UNPAID) return SwapStatus.NOT_SENT

        val quote = checkQuote { checkLightningMintQuoteWithRetry(lightningWallet, quoteId) }
        receivedStatus(swap, lightningWallet, quote)?.let { return it }

        return if (quote != null && isLongExpired(quote)) SwapStatus.NOT_SENT else SwapStatus.UNKNOWN
    }

    /** What the receiving mint's [quote] settles: null while it hasn't seen the payment. */
    private suspend fun receivedStatus(
        swap: PaymentHistoryEntry.Companion.SwapToLightningMintFrame,
        lightningWallet: WalletInterface,
        quote: MintQuote?,
    ): SwapStatus? = when (quote?.state) {
        QuoteState.ISSUED -> SwapStatus.ARRIVED
        // It is here, so asking the customer again is out of the question, collected or not.
        QuoteState.PAID ->
            if (collect(swap, lightningWallet)) SwapStatus.ARRIVED else SwapStatus.UNKNOWN
        else -> null
    }

    private suspend fun collect(
        swap: PaymentHistoryEntry.Companion.SwapToLightningMintFrame,
        lightningWallet: WalletInterface,
    ): Boolean = try {
        val proofs = lightningWallet.mint(
            swap.lightningQuoteId, org.cashudevkit.SplitTarget.None, null,
        )
        if (proofs.isNotEmpty()) {
            val amount = proofs.sumOf { it.amount.value.toLong() }
            WalletLogger.log("IN", amount, swap.lightningMintUrl, "Mint successful during swap")
        }
        proofs.isNotEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        // The mint may have issued the ecash and only its answer got lost. Checking the quote
        // makes the wallet finish an interrupted collection.
        Log.e(TAG, "Collecting quote ${swap.lightningQuoteId} failed", t)
        checkQuote { lightningWallet.checkMintQuote(swap.lightningQuoteId) }?.state == QuoteState.ISSUED
    }

    private suspend fun checkQuote(check: suspend () -> MintQuote): MintQuote? = try {
        withTimeoutOrNull(QUOTE_CHECK_TIMEOUT_MS) { check() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        Log.w(TAG, "The receiving mint could not be asked", t)
        null
    }

    /** An expired invoice can't be paid any more. The margin covers a payment already under way. */
    private fun isLongExpired(quote: MintQuote): Boolean {
        val expiry = quote.expiry.toLong()
        val now = System.currentTimeMillis() / 1_000L
        return quote.state == QuoteState.UNPAID && expiry > 0 && now > expiry + EXPIRY_MARGIN_S
    }

    /**
     * What the customer's mint says about the ecash it was asked to send (NUT-05), or null when it
     * can't be asked. The wallet that sent it is gone by now, so this asks the mint directly.
     */
    private suspend fun sendState(
        swap: PaymentHistoryEntry.Companion.SwapToLightningMintFrame,
    ): QuoteState? = withContext(Dispatchers.IO) {
        try {
            val url = swap.unknownMintUrl.toHttpUrl().newBuilder()
                .addPathSegments("v1/melt/quote/bolt11")
                .addPathSegment(swap.meltQuoteId)
                .build()
            httpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val body = response.peekBody(MAX_QUOTE_BYTES).string()
                val state = JsonParser.parseString(body).asJsonObject.get("state")?.asString
                QuoteState.entries.firstOrNull { it.name == state }
            }
        } catch (e: Exception) {
            Log.w(TAG, "The customer's mint could not be asked", e)
            null
        }
    }

    internal suspend fun checkLightningMintQuoteWithRetry(
        lightningWallet: WalletInterface,
        quoteId: String,
    ): MintQuote {
        var quote = lightningWallet.checkMintQuote(quoteId)
        for (attempt in 1 until LIGHTNING_QUOTE_MAX_ATTEMPTS) {
            if (quote.state != QuoteState.UNPAID && quote.state != QuoteState.PENDING) {
                return quote
            }

            // The receiving mint may need time to observe the successful melt's payment.
            Log.d(
                TAG,
                "Lightning mint quote $quoteId is ${quote.state}; " +
                    "retrying check (${attempt + 1}/$LIGHTNING_QUOTE_MAX_ATTEMPTS)",
            )
            delay(LIGHTNING_QUOTE_RETRY_DELAY_MS)
            quote = lightningWallet.checkMintQuote(quoteId)
        }
        return quote
    }
}
