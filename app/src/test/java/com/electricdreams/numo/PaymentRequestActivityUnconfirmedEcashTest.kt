package com.electricdreams.numo

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.WalletState
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.electricdreams.numo.payment.PaymentWebhookDispatcher
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.cashudevkit.Amount
import org.cashudevkit.MintQuote
import org.cashudevkit.Proof
import org.cashudevkit.PublicKey
import org.cashudevkit.QuoteState
import org.cashudevkit.Transaction
import org.cashudevkit.TransactionStatus
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.util.Locale

/** A customer whose ecash may have been sent must never be asked to pay again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentRequestActivityUnconfirmedEcashTest {

    private val context = RuntimeEnvironment.getApplication()
    private val wallet = mock<Wallet>()
    private val walletState: MutableStateFlow<WalletState> =
        ReflectionHelpers.getStaticField(CashuWalletManager::class.java, "_walletState")
    private val withdrawals = mock<AutoWithdrawManager>()
    private val webhooks = mock<PaymentWebhookDispatcher>()
    private lateinit var saleId: String
    private val opened = mutableListOf<ActivityController<PaymentRequestActivity>>()

    @Before
    fun setUp() {
        val repository = mock<WalletRepository>()
        whenever(repository.getWalletBlocking()).thenReturn(wallet)
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
        walletState.value = WalletState.READY
        ReflectionHelpers.setStaticField(AutoWithdrawManager::class.java, "instance", withdrawals)
        ReflectionHelpers.setStaticField(PaymentWebhookDispatcher::class.java, "instance", webhooks)
        saleId = PaymentsHistoryActivity.addPendingPayment(
            context = context, amount = 100L, entryUnit = "sat", enteredAmount = 100L,
            bitcoinPrice = null, paymentRequest = null, formattedAmount = "100 sat",
        )
        PaymentsHistoryActivity.savePendingSwap(
            context, saleId,
            PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
                unknownMintUrl = "https://customer.invalid", meltQuoteId = "melt",
                lightningMintUrl = OUR_MINT, lightningQuoteId = "swap-quote",
            ),
        )
    }

    @After
    fun tearDown() {
        // A checkout left open would keep running into the tests after this one
        opened.filterNot { it.get().isDestroyed }.forEach { it.pause().stop().destroy() }
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", null)
        walletState.value = WalletState.UNINITIALIZED
        ReflectionHelpers.setStaticField(AutoWithdrawManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(PaymentWebhookDispatcher::class.java, "instance", null)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    @Test
    fun `reopening the sale completes it once the payment has arrived`() {
        ourMintSays(QuoteState.PAID)

        val checkout = reopen().get()
        awaitCheck(checkout)

        val sale = sale()
        assertTrue(sale.isCompleted())
        assertEquals(PaymentHistoryEntry.TYPE_LIGHTNING, sale.paymentType)
        assertEquals(OUR_MINT, sale.mintUrl)
        assertEquals("swap-quote", sale.getSwapLightningQuoteId())
        assertEquals(Activity.RESULT_OK, shadowOf(checkout).resultCode)
    }

    @Test
    fun `while nobody can say, checkout shows no way to pay and offers to check`() {
        ourMintIsDown()

        val checkout = reopen().get()
        awaitCheck(checkout)

        assertLocked(checkout)
        assertTrue(sale().isPending())
        assertNotNull(sale().unfinishedSwap())
        for (method in listOf("nostrHandler", "lightningHandler", "arkoorJob", "hcePaymentRequest")) {
            assertNull(method, ReflectionHelpers.getField<Any?>(checkout, method))
        }

        // The mint is back: the same button settles it
        ourMintSays(QuoteState.PAID)
        checkButton(checkout).performClick()
        awaitCheck(checkout)
        assertTrue(sale().isCompleted())
    }

    @Test
    fun `a payment that can't arrive any more gives the customer a fresh checkout`() {
        ourMintSays(QuoteState.UNPAID, expiry = 1)

        val checkout = reopen().get()
        awaitCheck(checkout)

        assertNull(sale().unfinishedSwap())
        assertTrue(sale().isPending())
        val next = shadowOf(checkout).nextStartedActivity
        assertEquals(PaymentRequestActivity::class.java.name, next?.component?.className)
        assertEquals(saleId, next?.getStringExtra(PaymentRequestActivity.EXTRA_RESUME_PAYMENT_ID))
        assertTrue(checkout.isFinishing)
    }

    @Test
    fun `a failure after the ecash was sent locks checkout instead of offering another try`() {
        ourMintIsDown()
        val checkout = reopen().get()
        awaitCheck(checkout)
        ReflectionHelpers.setField(checkout, "isEcashUnconfirmed", false)

        ReflectionHelpers.callInstanceMethod<Any?>(checkout, "onEcashUnconfirmed")

        assertLocked(checkout)
        assertFalse(ReflectionHelpers.getField(checkout, "hasTerminalOutcome"))
        assertEquals(View.GONE, checkout.findViewById<View>(R.id.nfc_animation_container).visibility)
    }

    @Test
    fun `checkout says why it is locked while it checks too`() {
        val answer = CompletableDeferred<MintQuote>()
        kotlinx.coroutines.runBlocking {
            whenever(wallet.checkMintQuote(any())).doSuspendableAnswer { answer.await() }
        }

        val checkout = reopen().get()

        assertEquals(
            context.getString(R.string.payment_request_checking_payment), checkButton(checkout).text.toString(),
        )
        assertSaysWhy(checkout)
        answer.completeExceptionally(IOException("Mint unavailable"))
        awaitCheck(checkout)
        assertLocked(checkout)
    }

    @Test
    fun `every language has a headline and an explanation for a locked checkout`() {
        for (language in listOf("en", "de", "es", "ja", "ko", "pt")) {
            val config = Configuration(context.resources.configuration).apply { setLocale(Locale(language)) }
            val localized = context.createConfigurationContext(config)
            for (message in listOf(
                R.string.payment_request_payment_unconfirmed,
                R.string.card_payment_status_unresolved,
                R.string.card_payment_status_processing,
            )) {
                val lines = localized.getString(message).split("\n")
                assertEquals("$language: $lines", 2, lines.size)
                assertTrue("$language: $lines", lines.all { it.isNotBlank() })
            }
        }
    }

    @Test
    fun `offline, the note about paying later gives way to the one about this payment`() {
        val monitor = mock<ConnectivityMonitor>()
        whenever(monitor.isOnline).thenReturn(MutableStateFlow(false))
        whenever(monitor.isOnlineNow()).thenReturn(false)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", monitor)
        ourMintIsDown()
        val checkout = reopen().get()
        awaitCheck(checkout)
        val note = checkout.findViewById<TextView>(R.id.payment_status_text)
        ReflectionHelpers.setField(checkout, "isEcashUnconfirmed", false)
        ReflectionHelpers.callInstanceMethod<Any?>(checkout, "showWaitingStatus")
        assertEquals(context.getString(R.string.payment_request_offline_note), note.text.toString())

        ReflectionHelpers.callInstanceMethod<Any?>(checkout, "onEcashUnconfirmed")

        assertLocked(checkout)
        assertEquals(View.GONE, note.visibility)
    }

    @Test
    fun `checkout rebuilt by the system comes back to the same sale`() {
        ourMintIsDown()
        val before = reopen()
        awaitCheck(before.get())
        val state = Bundle().also { before.saveInstanceState(it) }
        before.pause().stop().destroy()

        // As the system does for a sale that wasn't resumed: its intent doesn't name the sale
        val intent = Intent(resumeIntent()).apply { removeExtra(PaymentRequestActivity.EXTRA_RESUME_PAYMENT_ID) }
        val after = Robolectric.buildActivity(PaymentRequestActivity::class.java, intent)
            .also { opened += it }.setup(state).get()
        awaitCheck(after)

        assertLocked(after)
        assertEquals(1, PaymentsHistoryActivity.getPaymentHistory(context).size)
    }

    @Test
    fun `checkout rebuilt while a tap is processed comes back to the same sale`() {
        ourMintIsDown()
        val before = reopen()
        awaitCheck(before.get())
        ReflectionHelpers.setField(before.get(), "isEcashUnconfirmed", false)
        ReflectionHelpers.setField(before.get(), "isProcessingNfcPayment", true)
        val state = Bundle().also { before.saveInstanceState(it) }

        assertEquals(saleId, state.getString("sale_id"))
    }

    @Test
    fun `a sale settled in the meantime opens its details, not another checkout`() {
        PaymentsHistoryActivity.completePendingPayment(
            context, saleId, token = "", paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
            mintUrl = OUR_MINT, paidBySwap = true,
        )

        val checkout = reopen().get()

        val opened = shadowOf(checkout).nextStartedActivity
        assertEquals(TransactionDetailActivity::class.java.name, opened?.component?.className)
        assertEquals(saleId, opened?.getStringExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ID))
        assertTrue(checkout.isFinishing)
        assertNull(ReflectionHelpers.getField<Any?>(checkout, "nostrHandler"))
    }

    @Test
    fun `ecash from our own mint completes the sale as if it had never been late`() {
        saleWaitsForOurOwnEcash(TransactionStatus.COMPLETED)

        val checkout = reopen().get()
        awaitCheck(checkout)

        assertPaidWithOurOwnEcash()
        assertEquals(Activity.RESULT_OK, shadowOf(checkout).resultCode)
        verify(webhooks).dispatchPaymentReceived(any<PaymentHistoryEntry>())
    }

    @Test
    fun `while our own mint can't be asked checkout is locked too`() {
        saleWaitsForOurOwnEcash(TransactionStatus.PENDING)

        val checkout = reopen().get()
        awaitCheck(checkout)

        assertLocked(checkout)
        assertNotNull(sale().unfinishedRedemption())
    }

    @Test
    fun `ecash the wallet never sent gives the customer a fresh checkout`() {
        saleWaitsForOurOwnEcash(null)

        val checkout = reopen().get()
        awaitCheck(checkout)

        assertFalse(sale().isWaitingForEcash())
        val next = shadowOf(checkout).nextStartedActivity
        assertEquals(PaymentRequestActivity::class.java.name, next?.component?.className)
        assertEquals(saleId, next?.getStringExtra(PaymentRequestActivity.EXTRA_RESUME_PAYMENT_ID))
    }

    @Test
    fun `ecash that arrives after checkout was closed still pays the sale, once`() {
        saleWaitsForOurOwnEcash(TransactionStatus.PENDING)
        val checkout = reopen().get()
        awaitCheck(checkout)
        close(checkout)

        ecashArrives(checkout, PAYLOAD)
        ecashArrives(checkout, PAYLOAD)

        assertPaidWithOurOwnEcash()
        verify(webhooks, times(1)).dispatchPaymentReceived(any<PaymentHistoryEntry>())
        verify(withdrawals, times(1)).onPaymentReceived(PAYLOAD, OUR_MINT)
        assertEquals(
            context.getString(R.string.transaction_detail_type_payment_received),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a swap that arrives after checkout was closed still pays the sale`() {
        ourMintIsDown()
        val checkout = reopen().get()
        awaitCheck(checkout)
        close(checkout)

        ecashArrives(checkout, "")

        assertTrue(sale().isCompleted())
        assertEquals(PaymentHistoryEntry.TYPE_LIGHTNING, sale().paymentType)
        assertEquals(OUR_MINT, sale().mintUrl)
        assertEquals("swap-quote", sale().getSwapLightningQuoteId())
        verify(webhooks).dispatchPaymentReceived(any<PaymentHistoryEntry>())
        verify(withdrawals).onPaymentReceived("", OUR_MINT)
    }

    @Test
    fun `the sale opened again shows what its closed checkout recorded`() {
        saleWaitsForOurOwnEcash(TransactionStatus.PENDING)
        val first = reopen().get()
        awaitCheck(first)
        close(first)
        val second = reopen().get()
        awaitCheck(second)

        ecashArrives(first, PAYLOAD)
        checkButton(second).performClick()
        awaitCheck(second)

        val shown = shadowOf(second).nextStartedActivity
        assertEquals(TransactionDetailActivity::class.java.name, shown?.component?.className)
        assertTrue(second.isFinishing)
        verify(webhooks, times(1)).dispatchPaymentReceived(any<PaymentHistoryEntry>())
    }

    @Test
    fun `ecash for a sale that was deleted isn't announced as a payment`() {
        saleWaitsForOurOwnEcash(TransactionStatus.PENDING)
        val checkout = reopen().get()
        awaitCheck(checkout)
        close(checkout)
        PaymentsHistoryActivity.deletePayment(context, saleId)

        ecashArrives(checkout, PAYLOAD)

        verify(webhooks, never()).dispatchPaymentReceived(any<PaymentHistoryEntry>())
        verify(withdrawals, never()).onPaymentReceived(any(), anyOrNull())
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun `back online an unconfirmed payment is checked without a tap`() {
        val online = MutableStateFlow(false)
        val monitor = mock<ConnectivityMonitor>()
        whenever(monitor.isOnline).thenReturn(online)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", monitor)
        saleWaitsForOurOwnEcash(TransactionStatus.PENDING)
        val checkout = reopen().get()
        awaitCheck(checkout)
        assertLocked(checkout)

        walletRecords(TransactionStatus.COMPLETED)
        online.value = true
        awaitCheck(checkout)

        assertPaidWithOurOwnEcash()
    }

    @Test
    fun `checkout rebuilt while a scanned payment is on its way comes back to the same sale`() {
        ourMintIsDown()
        val checkout = reopen()
        awaitCheck(checkout.get())
        // As when a wallet pays over Nostr: nothing on this screen shows it yet
        ReflectionHelpers.setField(checkout.get(), "isEcashUnconfirmed", false)

        assertEquals(saleId, Bundle().also { checkout.saveInstanceState(it) }.getString("sale_id"))
    }

    private fun assertPaidWithOurOwnEcash() {
        val sale = sale()
        assertTrue(sale.isCompleted())
        assertEquals(PaymentHistoryEntry.TYPE_CASHU, sale.paymentType)
        assertEquals(PAYLOAD, sale.token)
        assertEquals(OUR_MINT, sale.mintUrl)
        assertEquals("creqA", sale.paymentRequest)
        assertNull(sale.redemptionJson)
        assertNotNull(sale.paidAt)
    }

    private fun assertLocked(checkout: PaymentRequestActivity) {
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.qr_card).visibility)
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.tap_to_pay_hint).visibility)
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.share_button).visibility)
        val button = checkButton(checkout)
        assertTrue(button.isShown && button.isEnabled)
        assertEquals(context.getString(R.string.payment_request_check_payment), button.text.toString())
        assertSaysWhy(checkout)
    }

    /** In the place of the QR, not in small print above the button */
    private fun assertSaysWhy(checkout: PaymentRequestActivity) {
        val (title, text) = context.getString(R.string.payment_request_payment_unconfirmed).split("\n")
        for ((id, expected) in listOf(R.id.payment_lock_title to title, R.id.payment_lock_text to text)) {
            val view = checkout.findViewById<TextView>(id)
            assertTrue(view.isShown)
            assertEquals(expected, view.text.toString())
        }
        assertEquals(View.GONE, checkout.findViewById<View>(R.id.card_message_text).visibility)
    }

    /** The sale waits for ecash from our own mint, and the wallet has [status] on record for it. */
    private fun saleWaitsForOurOwnEcash(status: TransactionStatus?) {
        PaymentsHistoryActivity.clearPendingEcash(context, saleId)
        assertTrue(
            PaymentsHistoryActivity.savePendingRedemption(
                context, saleId,
                PaymentHistoryEntry.Companion.RedemptionFrame("ours", UNREACHABLE_MINT, PAYLOAD, "creqA"),
            ),
        )
        walletRecords(status)
    }

    private fun walletRecords(status: TransactionStatus?) = kotlinx.coroutines.runBlocking {
        val record = mock<Transaction>()
        whenever(record.metadata).thenReturn(mapOf("numo_redemption" to "ours"))
        whenever(record.status).thenReturn(status)
        whenever(record.ys).thenReturn(listOf(PublicKey("y")))
        whenever(wallet.listTransactions(any())).thenReturn(if (status == null) emptyList() else listOf(record))
        Unit
    }

    /** As the redemption does that this checkout started before it was closed */
    private fun ecashArrives(checkout: PaymentRequestActivity, token: String) {
        ReflectionHelpers.callInstanceMethod<Any?>(
            checkout, "handleEcashReceived",
            ReflectionHelpers.ClassParameter.from(String::class.java, token),
        )
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Suppress("DEPRECATION")
    private fun close(checkout: PaymentRequestActivity) = checkout.onBackPressed()

    private fun checkButton(checkout: PaymentRequestActivity): MaterialButton =
        checkout.findViewById(R.id.card_pay_button)

    private fun resumeIntent(): Intent = PaymentIntentFactory.createResumePaymentIntent(context, sale())

    private fun reopen(): ActivityController<PaymentRequestActivity> =
        Robolectric.buildActivity(PaymentRequestActivity::class.java, resumeIntent())
            .also { opened += it }.setup()

    private fun sale(): PaymentHistoryEntry =
        requireNotNull(PaymentsHistoryActivity.getPaymentEntryById(context, saleId))

    private fun awaitCheck(checkout: PaymentRequestActivity) {
        repeat(1_000) {
            shadowOf(Looper.getMainLooper()).idle()
            if (ReflectionHelpers.getField<Job?>(checkout, "ecashCheckJob")?.isActive != true) return
            Thread.sleep(20)
        }
        throw AssertionError("The check didn't finish")
    }

    private fun ourMintSays(state: QuoteState, expiry: Long = 0) = kotlinx.coroutines.runBlocking {
        val quote = mock<MintQuote>()
        whenever(quote.state).thenReturn(state)
        whenever(quote.expiry).thenReturn(expiry.toULong())
        val proof = mock<Proof>()
        whenever(proof.amount).thenReturn(Amount(100u))
        org.mockito.kotlin.reset(wallet)
        whenever(wallet.checkMintQuote(any())).thenReturn(quote)
        whenever(wallet.mint(any(), any(), anyOrNull())).thenReturn(listOf(proof))
        Unit
    }

    private fun ourMintIsDown() = kotlinx.coroutines.runBlocking {
        whenever(wallet.checkMintQuote(any())).thenAnswer { throw IOException("Mint unavailable") }
        Unit
    }

    private fun WalletRepository.getWalletBlocking(): Wallet? =
        kotlinx.coroutines.runBlocking { getWallet(any(), any()) }

    companion object {
        private const val OUR_MINT = "https://our.mint"

        /** Refuses every connection at once */
        private const val UNREACHABLE_MINT = "http://127.0.0.1:1"
        private const val PAYLOAD = """{"mint":"$OUR_MINT","unit":"sat","proofs":[]}"""
    }
}
