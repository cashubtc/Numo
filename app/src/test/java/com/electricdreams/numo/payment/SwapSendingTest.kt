package com.electricdreams.numo.payment

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.payment.SwapToLightningMintManager.EcashNotSentException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.cashudevkit.Amount
import org.cashudevkit.FinalizedMelt
import org.cashudevkit.PreparedMelt
import org.cashudevkit.QuoteState
import org.cashudevkit.WalletInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** From the moment the customer's ecash may be gone, its sale has to say so. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SwapSendingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prepared = mock<PreparedMelt>()
    private val customerWallet = mock<WalletInterface>()
    private val swap = swap("swap-quote")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `the swap is on its sale before any ecash is sent`() = runTest {
        val saleId = pendingSale()
        var savedWhileSending: PaymentHistoryEntry.Companion.SwapToLightningMintFrame? = null
        val paid = finalized(QuoteState.PAID)
        sending { savedWhileSending = sale(saleId).unfinishedSwap(); paid }

        assertNull(send(paymentFor(saleId)))
        assertEquals(swap, savedWhileSending)
    }

    @Test
    fun `an error while sending leaves the swap on the sale, as the ecash may be gone`() = runTest {
        val saleId = pendingSale()
        sending { throw IOException("Timed out") }

        assertEquals("Timed out", send(paymentFor(saleId)))
        assertEquals(swap, sale(saleId).unfinishedSwap())
    }

    @Test
    fun `a checkout that was closed sends nothing`() = runTest {
        val saleId = pendingSale()

        assertNothingIsSent(paymentFor(saleId, isWanted = { false }))
        assertNull(sale(saleId).unfinishedSwap())
    }

    @Test
    fun `a sale paid meanwhile sends nothing`() = runTest {
        val saleId = pendingSale()
        PaymentsHistoryActivity.completePendingPayment(
            context, saleId, token = "", paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, mintUrl = null,
        )

        assertNothingIsSent(paymentFor(saleId))
    }

    @Test
    fun `a sale already waiting for a swap keeps that one and sends nothing`() = runTest {
        val saleId = pendingSale()
        val first = swap("first-quote")
        assertTrue(PaymentsHistoryActivity.savePendingSwap(context, saleId, first))

        assertNothingIsSent(paymentFor(saleId))
        assertEquals(first, sale(saleId).unfinishedSwap())
    }

    @Test
    fun `ecash that can't be prepared isn't sent, and leaves nothing on the sale`() = runTest {
        val saleId = pendingSale()
        whenever(customerWallet.prepareMeltProofs(any(), any())).thenAnswer { throw IOException("No keys") }

        assertNotNull(runCatching { send(paymentFor(saleId)) }.exceptionOrNull() as? EcashNotSentException)
        assertNull(sale(saleId).unfinishedSwap())
    }

    @Test
    fun `a finished or forgotten swap no longer holds its sale`() {
        val paid = pendingSale().also { PaymentsHistoryActivity.savePendingSwap(context, it, swap) }
        PaymentsHistoryActivity.completePendingPayment(
            context, paid, token = "", paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
            mintUrl = "https://our.mint", paidBySwap = true,
        )
        assertNull(sale(paid).unfinishedSwap())
        assertEquals("swap-quote", sale(paid).getSwapLightningQuoteId())

        val notSent = pendingSale().also { PaymentsHistoryActivity.savePendingSwap(context, it, swap) }
        assertTrue(PaymentsHistoryActivity.clearPendingEcash(context, notSent))
        assertNull(sale(notSent).unfinishedSwap())
    }

    private suspend fun assertNothingIsSent(payment: SwapToLightningMintManager.PaymentContext) {
        sending { finalized(QuoteState.PAID) }
        assertNotNull(runCatching { send(payment) }.exceptionOrNull() as? EcashNotSentException)
        verify(prepared, never()).confirmWithOptions(any())
    }

    private suspend fun send(payment: SwapToLightningMintManager.PaymentContext): String? =
        SwapToLightningMintManager.sendEcash(context, payment, swap, customerWallet, emptyList(), 100L)

    private suspend fun sending(result: suspend () -> FinalizedMelt) {
        whenever(customerWallet.prepareMeltProofs(any(), any())).thenReturn(prepared)
        whenever(prepared.confirmWithOptions(any())).doSuspendableAnswer { result() }
    }

    private fun paymentFor(saleId: String, isWanted: () -> Boolean = { true }) =
        SwapToLightningMintManager.PaymentContext(saleId, 100L, "sat", isWanted)

    private fun finalized(state: QuoteState): FinalizedMelt = mock<FinalizedMelt>().also {
        whenever(it.state).thenReturn(state)
        whenever(it.feePaid).thenReturn(Amount(1u))
    }

    private fun swap(quoteId: String) = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
        unknownMintUrl = "https://customer.mint", meltQuoteId = "melt",
        lightningMintUrl = "https://our.mint", lightningQuoteId = quoteId,
    )

    private fun sale(id: String): PaymentHistoryEntry =
        requireNotNull(PaymentsHistoryActivity.getPaymentEntryById(context, id))

    private fun pendingSale(): String = PaymentsHistoryActivity.addPendingPayment(
        context = context, amount = 100, entryUnit = "sat", enteredAmount = 100,
        bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
    )
}
