package com.electricdreams.numo.feature.settings

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.cashudevkit.MeltOptions
import org.cashudevkit.MeltQuote
import org.cashudevkit.MintUrl
import org.cashudevkit.PaymentMethod
import org.cashudevkit.QuoteState

import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.update.withPaymentOperation
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry

/** How a melt ended, as far as the merchant needs to know. */
sealed class MeltResult {
    data class Paid(val feePaid: Long) : MeltResult()
    object Pending : MeltResult()
    object Refused : MeltResult()
    object Unconfirmed : MeltResult()
    object WalletUnavailable : MeltResult()
}

/**
 * Quotes and melts for a withdrawal. A melt runs in a process-wide scope, so once started it
 * always finishes and records its outcome, even if the screen that started it goes away; and
 * it holds the update gate, so an app update can't install mid-payment.
 */
internal object WithdrawMelt {

    private const val TAG = "WithdrawMelt"
    private const val BOLT11 = "bolt11"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Asks [mintUrl] what paying [destination] costs. [amountSats] is what to pay an address or an
     * invoice that names no amount of its own; an invoice with an amount is paid for that.
     */
    suspend fun quote(context: Context, mintUrl: String, destination: WithdrawDestination, amountSats: Long): MeltQuote =
        withContext(Dispatchers.IO) {
            val wallet = CashuWalletManager.getWallet() ?: throw IllegalStateException("Wallet not initialized")
            val unit = MintManager.getInstance(context).getPreferredUnit()
            val mintWallet = wallet.getWallet(MintUrl(mintUrl), CashuWalletManager.getCurrencyUnit(unit))
                ?: throw IllegalStateException("No wallet for mint $mintUrl")
            when (destination) {
                is WithdrawDestination.Invoice -> {
                    // Without its amount the mint has nothing to pay and refuses the quote.
                    val options = if (destination.amountSats == null) {
                        MeltOptions.Amountless(org.cashudevkit.Amount((amountSats * 1000).toULong()))
                    } else {
                        null
                    }
                    mintWallet.meltQuote(PaymentMethod.Bolt11, destination.invoice, options, null)
                }
                is WithdrawDestination.LightningAddress ->
                    mintWallet.meltLightningAddressQuote(destination.address, org.cashudevkit.Amount((amountSats * 1000).toULong()))
                else -> throw IllegalStateException("Unsupported destination")
            }
        }

    /**
     * Whether [mintUrl] pays Lightning invoices that name no amount (NUT-05's amountless), from
     * its cached info; null when that isn't known yet.
     */
    fun paysAmountlessInvoices(context: Context, mintUrl: String?): Boolean? {
        val json = mintUrl?.let { MintManager.getInstance(context).getMintInfo(it) } ?: return null
        val bolt11 = CashuWalletManager.extractMintLimitsFromJson(json)?.meltMethods
            ?.filter { it.method.contains(BOLT11, ignoreCase = true) && it.amountless != null }
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return bolt11.any { it.amountless == true }
    }

    fun start(
        context: Context,
        mintUrl: String,
        quoteId: String,
        amount: Long,
        destination: String,
        entryId: String,
    ): Deferred<MeltResult> {
        val app = context.applicationContext
        return scope.async {
            withPaymentOperation(Dispatchers.Main.immediate) {
                run(app, mintUrl, quoteId, amount, destination, entryId)
            }
        }
    }

    private suspend fun run(
        context: Context,
        mintUrl: String,
        quoteId: String,
        amount: Long,
        destination: String,
        entryId: String,
    ): MeltResult {
        val wallet = CashuWalletManager.getWallet() ?: return MeltResult.WalletUnavailable
        val manager = AutoWithdrawManager.getInstance(context)
        return try {
            val finalized = withContext(Dispatchers.IO) {
                val unit = MintManager.getInstance(context).getPreferredUnit()
                val mintWallet = wallet.getWallet(MintUrl(mintUrl), CashuWalletManager.getCurrencyUnit(unit))
                    ?: throw IllegalStateException("No wallet for mint $mintUrl")
                mintWallet.prepareMelt(quoteId).confirm()
            }
            Log.d(TAG, "Melt finished: state=${finalized.state}, feePaid=${finalized.feePaid.value}")
            when (finalized.state) {
                QuoteState.PAID -> {
                    val feePaid = finalized.feePaid.value.toLong()
                    manager.updateWithdrawalStatus(entryId, WithdrawHistoryEntry.STATUS_COMPLETED, feeSats = feePaid)
                    WalletLogger.log("OUT", amount, mintUrl, "Withdrawal successful: $destination")
                    MeltResult.Paid(feePaid)
                }
                // The entry stays pending: the payment may still settle.
                QuoteState.PENDING -> MeltResult.Pending
                else -> {
                    manager.updateWithdrawalStatus(
                        entryId,
                        WithdrawHistoryEntry.STATUS_FAILED,
                        errorMessage = context.getString(R.string.withdraw_melt_error_invoice_not_paid)
                    )
                    MeltResult.Refused
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Melt failed", e)
            when (MeltOutcome.forError(e)) {
                MeltOutcome.REFUSED -> {
                    manager.updateWithdrawalStatus(entryId, WithdrawHistoryEntry.STATUS_FAILED, errorMessage = e.message)
                    MeltResult.Refused
                }
                MeltOutcome.PENDING -> MeltResult.Pending
                MeltOutcome.UNCONFIRMED -> MeltResult.Unconfirmed
            }
        }
    }
}
