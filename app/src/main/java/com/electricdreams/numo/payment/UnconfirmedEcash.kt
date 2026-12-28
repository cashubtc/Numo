package com.electricdreams.numo.payment

import android.content.Context
import android.util.Log
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.WalletState
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.dev.WalletLogger
import com.electricdreams.numo.core.update.withPaymentOperation
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.cashudevkit.MintUrl
import org.cashudevkit.Wallet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** What became of a customer's ecash, once it may have left their hands. */
enum class EcashStatus {
    /** The payment is in the merchant's wallet. */
    ARRIVED,

    /** No ecash was taken, or it can't arrive any more. */
    NOT_SENT,

    /** The ecash is on its way, or a mint that would know can't be asked. */
    UNKNOWN,
}

/**
 * Ecash that may have left the customer's hands without having arrived. It is saved on its sale
 * before it is sent, and the sale takes no other payment until [settle] knows how it ended.
 *
 * [SwapToLightningMintManager] handles ecash from unknown mints, [EcashRedeemer] ecash from our own.
 */
object UnconfirmedEcash {

    private const val TAG = "UnconfirmedEcash"
    private const val WALLET_WAIT_MS = 10_000L

    /** Longer than redeeming takes at most. A swap can take longer still, and is asked about later. */
    private const val SALE_WAIT_MS = 35_000L
    private const val SALE_POLL_MS = 100L

    /** For one sale, sending ecash and finding out what became of it never overlap. */
    private val saleLocks = ConcurrentHashMap<String, Mutex>()
    internal fun lockOf(saleId: String?): Mutex = saleLocks.getOrPut(saleId.orEmpty()) { Mutex() }

    /** For questions the wallet can't ask a mint. */
    internal val mintClient by lazy {
        OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
    }

    /**
     * Finds out what became of the ecash that sale [saleId] is waiting for, and collects it if it
     * can still arrive; completing the sale is up to the caller. When no ecash was taken, the sale
     * forgets about it and can be paid again.
     */
    suspend fun settle(appContext: Context, saleId: String): EcashStatus =
        withPaymentOperation(Dispatchers.IO) {
            // Ecash that is still being sent has to finish first, or it could look like it never was.
            val lock = lockOf(saleId)
            if (!lock.lockWithin(SALE_WAIT_MS)) return@withPaymentOperation EcashStatus.UNKNOWN
            try {
                val sale = PaymentsHistoryActivity.getPaymentEntryById(appContext, saleId)
                val status = when {
                    sale == null -> EcashStatus.NOT_SENT
                    sale.isCompleted() -> EcashStatus.ARRIVED
                    else -> askAbout(sale, appContext)
                }
                Log.d(TAG, "Ecash for sale $saleId: $status")
                if (status == EcashStatus.NOT_SENT) forget(appContext, saleId)
                status
            } finally {
                lock.unlock()
            }
        }

    private suspend fun askAbout(sale: PaymentHistoryEntry, appContext: Context): EcashStatus = try {
        // Right after the app starts, the wallet may still be loading.
        withTimeoutOrNull(WALLET_WAIT_MS) {
            CashuWalletManager.walletState.first { it == WalletState.READY }
        }
        val swap = sale.unfinishedSwap()
        val redemption = sale.unfinishedRedemption()
        when {
            swap != null -> walletFor(sale, swap.lightningMintUrl)
                ?.let { SwapToLightningMintManager.settle(swap, it) }
            redemption != null -> walletFor(sale, redemption.mintUrl)
                ?.let { EcashRedeemer.settle(appContext, redemption, it) }
                ?.also { status ->
                    if (status == EcashStatus.ARRIVED) {
                        WalletLogger.log("IN", sale.amount, redemption.mintUrl, "Token redeemed later")
                    }
                }
            else -> EcashStatus.NOT_SENT
        } ?: EcashStatus.UNKNOWN
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        Log.w(TAG, "Could not check the ecash for sale ${sale.id}", t)
        EcashStatus.UNKNOWN
    }

    private suspend fun walletFor(sale: PaymentHistoryEntry, mintUrl: String): Wallet? =
        CashuWalletManager.getWallet()
            ?.getWallet(MintUrl(mintUrl), CashuWalletManager.getCurrencyUnit(sale.getUnit()))

    /** Lets a sale be paid again, once it is certain that the customer kept their ecash. */
    internal suspend fun forget(appContext: Context, saleId: String?) {
        if (saleId == null) return
        // On the main thread, like checkout's own updates of the sale, so none of them undoes this.
        withContext(Dispatchers.Main.immediate) {
            PaymentsHistoryActivity.clearPendingEcash(appContext, saleId)
        }
    }

    /** Polls, because a timeout around [Mutex.lock] could leave the sale locked for good. */
    private suspend fun Mutex.lockWithin(limitMs: Long): Boolean {
        val attempts = limitMs / SALE_POLL_MS
        for (attempt in 0..attempts) {
            if (tryLock()) return true
            delay(SALE_POLL_MS)
        }
        return false
    }
}
