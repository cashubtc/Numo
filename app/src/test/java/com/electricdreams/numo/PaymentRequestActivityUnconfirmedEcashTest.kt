package com.electricdreams.numo

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.WalletState
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.cashudevkit.Amount
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintQuote
import org.cashudevkit.MintUrl
import org.cashudevkit.Proof
import org.cashudevkit.QuoteState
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
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException

/** A customer whose ecash was sent but hasn't arrived must never be asked to pay again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentRequestActivityUnconfirmedEcashTest {

    private val context = RuntimeEnvironment.getApplication()
    private val wallet = mock<Wallet>()
    private val walletState: MutableStateFlow<WalletState> =
        ReflectionHelpers.getStaticField(CashuWalletManager::class.java, "_walletState")
    private lateinit var saleId: String
    private val opened = mutableListOf<ActivityController<PaymentRequestActivity>>()

    @Before
    fun setUp() {
        val repository = mock<WalletRepository>()
        whenever(repository.getWalletBlocking()).thenReturn(wallet)
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
        walletState.value = WalletState.READY
        ReflectionHelpers.setStaticField(AutoWithdrawManager::class.java, "instance", mock<AutoWithdrawManager>())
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

    private fun assertLocked(checkout: PaymentRequestActivity) {
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.qr_card).visibility)
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.tap_to_pay_hint).visibility)
        assertEquals(View.INVISIBLE, checkout.findViewById<View>(R.id.share_button).visibility)
        val button = checkButton(checkout)
        assertTrue(button.isShown && button.isEnabled)
        assertEquals(context.getString(R.string.payment_request_check_payment), button.text.toString())
        val message = checkout.findViewById<TextView>(R.id.card_message_text)
        assertEquals(context.getString(R.string.payment_request_payment_unconfirmed), message.text.toString())
        assertEquals("cut short with large text", Int.MAX_VALUE, message.maxLines)
    }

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
        kotlinx.coroutines.runBlocking { getWallet(MintUrl(OUR_MINT), CurrencyUnit.Sat) }

    companion object {
        private const val OUR_MINT = "https://our.mint"
    }
}
