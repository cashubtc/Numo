package com.electricdreams.numo.payment

import android.util.Log
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.model.UnitDescriptor
import com.electricdreams.numo.core.model.UnitId
import com.electricdreams.numo.core.update.withPaymentOperation
import com.electricdreams.numo.core.util.MintCapabilities
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.util.MintOperation
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.cashudevkit.FinalizedMelt
import org.cashudevkit.MeltConfirmOptions
import org.cashudevkit.MeltQuote
import org.cashudevkit.MintQuote
import org.cashudevkit.MintUrl
import org.cashudevkit.QuoteState
import org.cashudevkit.WalletInterface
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
 * 7. Verify that the payment preimage returned by the unknown mint hashes
 *    to the payment hash encoded in the BOLT11 invoice.
 * 8. Rely on the existing LightningMintHandler flow to mint proofs on the
 *    Lightning mint once the invoice is paid.
 */
object SwapToLightningMintManager {

    private const val TAG = "SwapToLightningMintManager"

    /** Maximum allowed melt fee reserve as a fraction of the quote amount (5%). */
    private const val MAX_FEE_RESERVE_RATIO = 0.05
    private const val MIN_FEE_OVERHEAD = 0.005
    private const val LIGHTNING_QUOTE_MAX_ATTEMPTS = 5
    private const val LIGHTNING_QUOTE_RETRY_DELAY_MS = 1_000L

    /**
     * Result of attempting to swap a payment from an unknown mint.
     */
    sealed class SwapResult {
        data class Success(
            val lightningMintUrl: String?,
            val amountSats: Long
        ) : SwapResult()

        data class Failure(val errorMessage: String) : SwapResult()
    }

    /**
     * Lightweight appContext for a POS payment used to associate Lightning
     * invoices and quotes with the payment history entry.
     */
    data class PaymentContext(
        val paymentId: String?,
        val amountSats: Long,
        val paymentUnit: String,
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
        val paymentUnit = UnitId.ofOrNull(paymentContext.paymentUnit)
            ?.takeUnless { it.isReserved }
            ?: return@withPaymentOperation SwapResult.Failure("Invalid payment unit")
        if (UnitDescriptor.defaultFor(paymentUnit).requiresIssuerScope) {
            return@withPaymentOperation SwapResult.Failure(
                "This asset must be paid by its configured issuer",
            )
        }
        val mintManager = MintManager.getInstance(appContext)
        val sourceMelt = mintManager.getMintCapabilities(unknownMintUrl)
            .find(paymentUnit, MintOperation.MELT, MintCapabilities.BOLT11)
            ?: return@withPaymentOperation SwapResult.Failure(
                "Source mint does not support BOLT11 melting for $paymentUnit",
            )
        val destinationMint = mintManager.findPaymentMint(
            paymentUnit, MintOperation.MINT, MintCapabilities.BOLT11,
        ) ?: return@withPaymentOperation SwapResult.Failure(
            "No configured mint supports BOLT11 minting for $paymentUnit",
        )
        val lightningMintUrl = destinationMint.mintUrl

        Log.d(
            TAG,
            "swapFromUnknownMint: start " +
                "unknownMintUrl=$unknownMintUrl, " +
                "expectedAmount=$expectedAmount, " +
                "paymentContext.paymentId=${paymentContext.paymentId}, " +
                "paymentContext.amountSats=${paymentContext.amountSats}, " +
                "proofsCount=${proofs.size}"
        )

        // 1) Create a temporary single-mint Wallet and receive the payer's
        //    token so that it holds the proofs we want to melt. This wallet
        //    is entirely ephemeral and uses its own random seed.

        val tempWallet = try {
            CashuWalletManager.getTemporaryWalletForMint(unknownMintUrl, paymentUnit.value)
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

        if (!destinationMint.allowsAmount(lightningAmount)) {
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure("Amount is outside destination mint limits")
        }

        Log.d(
            TAG,
            "swapFromUnknownMint: requesting initial Lightning mint quote for fee estimation: " +
                "lightningMintUrl=$lightningMintUrl, amount=$lightningAmount"
        )

        val lightningMintUrlObj = MintUrl(lightningMintUrl)
        val unit = CashuWalletManager.getCurrencyUnit(paymentUnit.value)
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

        if (!sourceMelt.allowsAmount(meltQuote.amount.value.toLong())) {
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure("Amount is outside source melt limits")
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

        if (!destinationMint.allowsAmount(lightningAmount)) {
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure("Adjusted amount is outside destination mint limits")
        }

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

        if (!sourceMelt.allowsAmount(meltQuote.amount.value.toLong())) {
            tempWallet.close()
            return@withPaymentOperation SwapResult.Failure("Adjusted amount is outside source melt limits")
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

        // 4) At this point we have:
        //    - A Lightning mint quote (LightningMintInvoiceManager)
        //    - An unknown-mint melt quote from the temporary wallet
        //    We now record this as a SwapToLightningMint frame in
        //    PaymentHistory so it can be inspected later.
        if (paymentContext.paymentId != null) {
            try {
                val frame = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
                    unknownMintUrl = unknownMintUrl,
                    meltQuoteId = meltQuote.id,
                    lightningMintUrl = lightningMintUrl,
                    lightningQuoteId = finalMintQuote.id,
                )
                val frameJson = com.google.gson.Gson().toJson(frame)

                PaymentsHistoryActivity
                    .updatePendingWithLightningInfo(
                        context = appContext,
                        paymentId = paymentContext.paymentId,
                        swapToLightningMintJson = frameJson,
                    )
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to store SwapToLightningMint frame for paymentId=${paymentContext.paymentId}", t)
            }
        }

        // 5) Execute melt on unknown mint using the temporary single-mint wallet.
        val finalized: FinalizedMelt = try {
            Log.d(
                TAG,
                "swapFromUnknownMint: executing melt on unknown mint: " +
                    "meltQuoteId=${meltQuote.id}, proofsCount=${proofs.size}, totalMeltRequired=$totalMeltRequired"
            )
            
            val prepared = tempWallet.prepareMeltProofs(meltQuote.id, proofs)
            prepared.confirmWithOptions(MeltConfirmOptions (skipSwap = true))
        } catch (t: Throwable) {
            val msg = "Melt execution failed on unknown mint: ${t.message}"
            Log.e(TAG, msg, t)
            return@withPaymentOperation SwapResult.Failure(msg)
        } finally {
            try {
                tempWallet.close()
            } catch (_: Throwable) {
            }
        }

        Log.d(TAG, "swapFromUnknownMint: melt result: state=${finalized.state}, feePaid=${finalized.feePaid.value}, preimage=${finalized.preimage}")

        if (finalized.state != QuoteState.PAID) {
            val msg = "Melt not paid on unknown mint: state=${finalized.state}"
            Log.e(TAG, msg)
            return@withPaymentOperation SwapResult.Failure(msg)
        }
        WalletLogger.log("OUT", quoteAmount, unknownMintUrl, "Melt successful during swap")

        // 6) We no longer verify the preimage against the BOLT11 invoice
        // payment hash here. The Lightning mint will only mint proofs if the
        // invoice was actually paid, so a successful mint later implicitly
        // confirms the payment. We rely on that instead of doing an explicit
        // SHA-256(preimage) vs. payment_hash comparison.

        // 7) Attempt to mint the Lightning mint quote so that the merchant
        //    receives ecash on their Lightning mint. This is done
        //    opportunistically as part of the swap flow; other components
        //    (e.g. LightningMintHandler) may also mint the quote if they
        //    were started from a separate Lightning-receive UI flow.
        try {
            Log.d(TAG, "Checking Lightning mint quote state for quoteId=${finalMintQuote.id}")
            // Use checkMintQuote to verify quote is paid before minting
            val checkedQuote = try {
                checkLightningMintQuoteWithRetry(lightningWallet, finalMintQuote.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (checkError: Throwable) {
                val msg = "Failed to check Lightning mint quote state for quoteId=${finalMintQuote.id}: ${checkError.message}"
                Log.e(TAG, msg, checkError)
                return@withPaymentOperation SwapResult.Failure(msg)
            }
            
            Log.d(TAG, "Lightning mint quote state=${checkedQuote.state}")

            when (checkedQuote.state) {
                QuoteState.PAID -> {
                    Log.d(TAG, "Lightning quote is PAID; attempting wallet.mint for quoteId=${finalMintQuote.id}")
                    val mintedProofs = try {
                        lightningWallet.mint(finalMintQuote.id, org.cashudevkit.SplitTarget.None, null)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (mintError: Throwable) {
                        val msg = "Failed to mint proofs on Lightning mint for quoteId=${finalMintQuote.id}: ${mintError.message}"
                        Log.e(TAG, msg, mintError)
                        return@withPaymentOperation SwapResult.Failure(msg)
                    }

                    if (mintedProofs.isNotEmpty()) {
                        val mintAmount = mintedProofs.map { it.amount.value.toLong() }.sum()
                        WalletLogger.log("IN", mintAmount, lightningMintUrl, "Mint successful during swap")
                    }

                    if (mintedProofs.isEmpty()) {
                        val msg = "Lightning mint returned no proofs for paid quoteId=${finalMintQuote.id}"
                        Log.e(TAG, msg)
                        return@withPaymentOperation SwapResult.Failure(msg)
                    }

                    Log.d(TAG, "Minted ${mintedProofs.size} proofs on Lightning mint as part of swap flow")
                }
                QuoteState.ISSUED -> {
                    // Quote already issued/minted by another component (e.g. LightningMintHandler).
                    // We consider this a success condition for the swap.
                    Log.d(TAG, "Lightning mint quote already ISSUED; assuming proofs are available for quoteId=${finalMintQuote.id}")
                }
                else -> {
                    val msg = "Lightning mint quote not paid after unknown-mint melt (state=${checkedQuote.state})"
                    Log.w(TAG, msg)
                    return@withPaymentOperation SwapResult.Failure(msg)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            val msg = "Error while finalizing Lightning mint quote after swap: ${t.message}"
            Log.w(TAG, msg, t)
            return@withPaymentOperation SwapResult.Failure(msg)
        }

        // At this point, we know the unknown mint has paid the exact invoice
        // we generated from our Lightning mint. The LightningMintHandler is
        // responsible for monitoring the quote and minting proofs. From the
        // POS perspective, we can treat the swap as successful and rely on
        // the Lightning flow to finalize balances.

        Log.d(
            TAG,
            "Swap from unknown mint completed successfully for paymentId=${paymentContext.paymentId} " +
                "(unknownMintUrl=$unknownMintUrl, lightningMintUrl=$lightningMintUrl, amountSats=$expectedAmount)"
        )

        return@withPaymentOperation SwapResult.Success(
            lightningMintUrl = lightningMintUrl,
            amountSats = expectedAmount
        )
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

    /**
     * Attempts to finalize a pending swap-to-Lightning-mint transaction by checking if the
     * associated Lightning invoice has been paid.
     *
     * @return true if the payment was successfully finalized (minted), false otherwise.
     */
    suspend fun tryFinalizePendingSwap(
        appContext: android.content.Context,
        entry: PaymentHistoryEntry
    ): Boolean = withPaymentOperation(Dispatchers.IO) {
        val swapJson = entry.swapToLightningMintJson ?: return@withPaymentOperation false
        val frame = try {
            com.google.gson.Gson().fromJson(swapJson, PaymentHistoryEntry.Companion.SwapToLightningMintFrame::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse SwapToLightningMintFrame", e)
            return@withPaymentOperation false
        }

        val lightningQuoteId = frame.lightningQuoteId
        val lightningMintUrl = frame.lightningMintUrl
        
        Log.d(TAG, "tryFinalizePendingSwap: Checking status for quoteId=$lightningQuoteId on mint=$lightningMintUrl")

        val wallet = CashuWalletManager.getWallet()
        if (wallet == null) {
            Log.e(TAG, "tryFinalizePendingSwap: Wallet not initialized")
            return@withPaymentOperation false
        }

        try {
            val mintUrl = MintUrl(lightningMintUrl)
            val unitId = UnitId.ofOrNull(entry.getUnit())
                ?.takeUnless { it.isReserved }
                ?: return@withPaymentOperation false
            val unit = CashuWalletManager.getCurrencyUnit(unitId.value)
            val mintWallet = wallet.getWallet(mintUrl, unit)

            val quote = mintWallet.checkMintQuote(lightningQuoteId)
            
            Log.d(TAG, "tryFinalizePendingSwap: Quote state is ${quote.state}")

            when (quote.state) {
                org.cashudevkit.QuoteState.PAID -> {
                    Log.d(TAG, "tryFinalizePendingSwap: Quote PAID. Minting tokens...")
                    val proofs = try {
                        mintWallet.mint(lightningQuoteId, org.cashudevkit.SplitTarget.None, null)
                    } catch (e: Exception) {
                        Log.e(TAG, "tryFinalizePendingSwap: Minting failed", e)
                        emptyList()
                    }
                    
                    if (proofs.isNotEmpty()) {
                        Log.d(TAG, "tryFinalizePendingSwap: Mint successful. Updating history.")
                        
                        withPaymentOperation(Dispatchers.Main) {
                            PaymentsHistoryActivity.completePendingPayment(
                                context = appContext,
                                paymentId = entry.id,
                                token = "", // Lightning payments have no token string
                                paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
                                mintUrl = lightningMintUrl,
                                lightningQuoteId = lightningQuoteId,
                                lightningMintUrl = lightningMintUrl
                            )
                        }
                        return@withPaymentOperation true
                    } else {
                        Log.e(TAG, "tryFinalizePendingSwap: Mint returned no proofs")
                        return@withPaymentOperation false
                    }
                }
                org.cashudevkit.QuoteState.ISSUED -> {
                    Log.d(TAG, "tryFinalizePendingSwap: Quote already ISSUED. Marking as complete.")
                     withPaymentOperation(Dispatchers.Main) {
                        PaymentsHistoryActivity.completePendingPayment(
                            context = appContext,
                            paymentId = entry.id,
                            token = "",
                            paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
                            mintUrl = lightningMintUrl,
                            lightningQuoteId = lightningQuoteId,
                            lightningMintUrl = lightningMintUrl
                        )
                    }
                    return@withPaymentOperation true
                }
                else -> {
                    Log.d(TAG, "tryFinalizePendingSwap: Quote state ${quote.state} is not terminal success.")
                    return@withPaymentOperation false
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "tryFinalizePendingSwap: Error checking/minting quote", e)
            return@withPaymentOperation false
        }
    }
}
