package com.electricdreams.numo.payment

import android.content.Context
import android.util.Log
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry.Companion.RedemptionFrame
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ndef.CashuPaymentHelper.PaymentUnconfirmedException
import com.electricdreams.numo.ndef.CashuPaymentHelper.RedemptionException
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.cashudevkit.FfiException
import org.cashudevkit.Proof
import org.cashudevkit.ProofState
import org.cashudevkit.Transaction
import org.cashudevkit.TransactionDirection
import org.cashudevkit.TransactionStatus
import org.cashudevkit.WalletInterface
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Redeems ecash from one of the merchant's own mints.
 *
 * An error doesn't mean that the customer still has their ecash. Unless the mint refused it, the
 * wallet holds on to it and collects it later, at the latest when Numo starts again. So the
 * redemption is saved on its sale before it starts, and the wallet's own record tells how it ended.
 */
object EcashRedeemer {

    private const val TAG = "EcashRedeemer"

    /** Marks the wallet's record of a redemption with its [RedemptionFrame.id]. */
    internal const val RECORD_KEY = "numo_redemption"

    /** Some mints let the wallet repeat its request for days. Nobody waits that long at a counter. */
    private const val REDEEM_LIMIT_MS = 30_000L
    private const val RECOVERY_LIMIT_MS = 20_000L

    /** After a failure the mint is asked again before the merchant has to do it. */
    private const val RETRIES = 2
    private const val RETRY_DELAY_MS = 2_000L

    private const val MAX_STATES_BYTES = 256 * 1024L

    /** Cashu's error code for ecash that has been spent before. */
    private const val ALREADY_SPENT = 11001u

    /** How much is being redeemed or recovered right now. */
    private val busy = AtomicInteger()

    /** Tests replace this, so they don't have to wait out the limits. */
    @Volatile
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /**
     * Redeems [proofs] with [receive], which passes the given metadata on to the wallet. Returns
     * once the payment has arrived. [token] is what the sale keeps as proof of payment.
     *
     * @throws PaymentUnconfirmedException when the wallet may still collect the ecash later
     * @throws RedemptionException when it won't, so the customer can pay again
     */
    suspend fun redeem(
        appContext: Context,
        payment: SwapToLightningMintManager.PaymentContext,
        wallet: WalletInterface,
        mintUrl: String,
        token: String,
        proofs: suspend () -> List<Proof>,
        receive: suspend (metadata: Map<String, String>) -> Unit,
    ) = UnconfirmedEcash.lockOf(payment.paymentId).withLock {
        if (isBeingRedeemed(wallet, proofs)) {
            throw RedemptionException("This ecash is already being redeemed")
        }
        val redemption =
            RedemptionFrame(UUID.randomUUID().toString(), mintUrl, token, payment.paymentRequest)
        saveOnSale(appContext, payment, redemption)

        var problem: Throwable? = null
        val status = withContext(ioDispatcher) {
            withTimeoutOrNull(REDEEM_LIMIT_MS) {
                try {
                    busy.incrementAndGet()
                    try {
                        receive(mapOf(RECORD_KEY to redemption.id))
                    } finally {
                        busy.decrementAndGet()
                    }
                    EcashStatus.ARRIVED
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    Log.e(TAG, "Redeeming ecash from $mintUrl failed or its result was lost", t)
                    problem = t
                    settleAfter(t, appContext, redemption, wallet)
                }
            } ?: statusInWallet(redemption, wallet)
        }

        val reason = "Failed to redeem ecash: " +
            (problem?.let { it.message ?: it.javaClass.simpleName } ?: "the mint didn't answer")
        when (status) {
            EcashStatus.ARRIVED -> Unit
            EcashStatus.NOT_SENT -> {
                UnconfirmedEcash.forget(appContext, payment.paymentId)
                throw problem?.let { RedemptionException(reason, it) } ?: RedemptionException(reason)
            }
            EcashStatus.UNKNOWN -> throw PaymentUnconfirmedException(reason)
        }
    }

    /**
     * The same ecash shown for a second sale would make the wallet forget that it still has to
     * collect it for the first.
     */
    private suspend fun isBeingRedeemed(
        wallet: WalletInterface,
        proofs: suspend () -> List<Proof>,
    ): Boolean = try {
        val unfinished = wallet.getProofsByStates(listOf(ProofState.PENDING)).map { it.secret }.toSet()
        unfinished.isNotEmpty() && proofs().any { it.secret in unfinished }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        Log.w(TAG, "Could not check whether this ecash is already being redeemed", t)
        false
    }

    private suspend fun saveOnSale(
        appContext: Context,
        payment: SwapToLightningMintManager.PaymentContext,
        redemption: RedemptionFrame,
    ) {
        // On the main thread, like checkout's own updates of the sale, so none of them undoes this.
        withContext(Dispatchers.Main.immediate) {
            if (!payment.isWanted()) throw RedemptionException("Checkout was closed")
            val saleId = payment.paymentId ?: return@withContext
            if (PaymentsHistoryActivity.savePendingRedemption(appContext, saleId, redemption)) {
                return@withContext
            }
            val sale = PaymentsHistoryActivity.getPaymentEntryById(appContext, saleId)
            if (sale?.isWaitingForEcash() == true) {
                throw PaymentUnconfirmedException("An earlier payment is still unconfirmed")
            }
            if (sale != null) throw RedemptionException("The sale can't take this payment any more")
        }
    }

    /** What became of the ecash after [problem], which may have cost only the mint's answer. */
    private suspend fun settleAfter(
        problem: Throwable,
        appContext: Context,
        redemption: RedemptionFrame,
        wallet: WalletInterface,
    ): EcashStatus = unknownIfItFails {
        val record = walletRecord(redemption, wallet)
        when {
            // The mint refused it, or was never asked
            record == null || record.status == TransactionStatus.FAILED -> EcashStatus.NOT_SENT
            // Spent by somebody else, unless it was this very request and its answer got lost
            (problem as? FfiException.Cdk)?.code == ALREADY_SPENT ->
                if (settle(appContext, redemption, wallet) == EcashStatus.ARRIVED) EcashStatus.ARRIVED
                else EcashStatus.NOT_SENT
            else -> {
                var status = EcashStatus.UNKNOWN
                for (retry in 1..RETRIES) {
                    delay(RETRY_DELAY_MS)
                    status = settle(appContext, redemption, wallet)
                    if (status != EcashStatus.UNKNOWN) break
                }
                status
            }
        }
    }

    /**
     * Finds out how [redemption] ended, and lets the wallet finish it if the mint can be reached.
     *
     * The mint is asked about the ecash first. If it is still working on it, the wallet would take
     * that for a refusal and never collect the payment.
     */
    internal suspend fun settle(
        appContext: Context,
        redemption: RedemptionFrame,
        wallet: WalletInterface,
    ): EcashStatus = unknownIfItFails {
        val record = walletRecord(redemption, wallet)
        when (record?.status) {
            null -> EcashStatus.NOT_SENT
            TransactionStatus.COMPLETED -> EcashStatus.ARRIVED
            TransactionStatus.FAILED -> refused(redemption, record)
            TransactionStatus.PENDING -> {
                val state = stateAtMint(redemption, record)
                val canFinish = state == ProofState.UNSPENT || state == ProofState.SPENT
                if (!canFinish || !finishInterrupted(appContext, wallet)) {
                    EcashStatus.UNKNOWN
                } else {
                    when (walletRecord(redemption, wallet)?.status) {
                        TransactionStatus.COMPLETED -> EcashStatus.ARRIVED
                        TransactionStatus.FAILED -> refused(redemption, record)
                        else -> EcashStatus.UNKNOWN
                    }
                }
            }
        }
    }

    /** What the wallet's record says by itself, when there is no time left to ask the mint. */
    private suspend fun statusInWallet(
        redemption: RedemptionFrame,
        wallet: WalletInterface,
    ): EcashStatus = unknownIfItFails {
        when (walletRecord(redemption, wallet)?.status) {
            null -> EcashStatus.NOT_SENT
            TransactionStatus.COMPLETED -> EcashStatus.ARRIVED
            else -> EcashStatus.UNKNOWN
        }
    }

    /** The wallet gave up on the ecash. That only settles it if the mint never took it either. */
    private suspend fun refused(redemption: RedemptionFrame, record: Transaction): EcashStatus =
        if (stateAtMint(redemption, record) == ProofState.UNSPENT) EcashStatus.NOT_SENT
        else EcashStatus.UNKNOWN

    /** The wallet writes this record right before it asks the mint for anything. */
    private suspend fun walletRecord(redemption: RedemptionFrame, wallet: WalletInterface): Transaction? =
        wallet.listTransactions(TransactionDirection.INCOMING)
            .firstOrNull { it.metadata[RECORD_KEY] == redemption.id }

    /**
     * Makes the wallet finish what was interrupted, as it does when Numo starts. It can't tell that
     * from what is still running, so while other money is moving this is left for another time.
     */
    private suspend fun finishInterrupted(appContext: Context, wallet: WalletInterface): Boolean {
        if (AutoWithdrawManager.getInstance(appContext).isWithdrawing() || !busy.compareAndSet(0, 1)) {
            Log.d(TAG, "Not finishing anything now, the wallet is busy")
            return false
        }
        try {
            val report = withTimeoutOrNull(RECOVERY_LIMIT_MS) { wallet.recoverIncompleteSagas() }
            Log.d(TAG, "The wallet finished what was interrupted: $report")
        } finally {
            busy.decrementAndGet()
        }
        return true
    }

    /**
     * What the mint says about the ecash itself (NUT-07), or null when it can't be asked. PENDING
     * while it is working on a request with it, SPENT once all of it has been redeemed.
     */
    private suspend fun stateAtMint(redemption: RedemptionFrame, record: Transaction): ProofState? =
        runInterruptible(ioDispatcher) {
            try {
                val url = redemption.mintUrl.toHttpUrl().newBuilder()
                    .addPathSegments("v1/checkstate").build()
                val ys = JsonArray().apply { record.ys.forEach { add(it.hex) } }
                val body = JsonObject().apply { add("Ys", ys) }.toString()
                    .toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url(url).post(body).build()
                UnconfirmedEcash.mintClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@runInterruptible null
                    val states = JsonParser.parseString(response.peekBody(MAX_STATES_BYTES).string())
                        .asJsonObject.getAsJsonArray("states")
                        .map { it.asJsonObject.get("state").asString }
                    when {
                        states.isEmpty() || states.size != record.ys.size -> null
                        ProofState.PENDING.name in states -> ProofState.PENDING
                        states.all { it == ProofState.SPENT.name } -> ProofState.SPENT
                        else -> ProofState.UNSPENT
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "The mint could not be asked about the ecash", e)
                null
            }
        }

    /** Not knowing must never look like a refusal, or the customer would be asked to pay again. */
    private suspend fun unknownIfItFails(find: suspend () -> EcashStatus): EcashStatus = try {
        find()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (t: Throwable) {
        Log.w(TAG, "Could not find out what became of the ecash", t)
        EcashStatus.UNKNOWN
    }
}
