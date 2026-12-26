package com.electricdreams.numo.payment

import android.util.Log
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.payment.SwapToLightningMintManager.SwapStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.cashudevkit.Amount
import org.cashudevkit.MintQuote
import org.cashudevkit.Proof
import org.cashudevkit.QuoteState
import org.cashudevkit.WalletInterface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class SwapToLightningMintManagerTest {
    private val testDispatcher = StandardTestDispatcher(TestCoroutineScheduler())
    private val wallet = mock<WalletInterface>()
    private val quoteId = "swap-lightning-quote"
    private val swap = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
        unknownMintUrl = "https://customer.mint", meltQuoteId = "melt",
        lightningMintUrl = "https://our.mint", lightningQuoteId = quoteId,
    )
    private lateinit var logMock: MockedStatic<Log>

    @Before
    fun setUp() {
        logMock = mockStatic(Log::class.java)
    }

    @After
    fun tearDown() {
        logMock.close()
    }

    @Test
    fun `paid quote returns immediately`() = runTest(testDispatcher) {
        val paid = quote(QuoteState.PAID)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(paid)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(paid, result)
        assertEquals(0L, testScheduler.currentTime)
        verify(wallet).checkMintQuote(quoteId)
    }

    @Test
    fun `issued quote returns immediately`() = runTest(testDispatcher) {
        val issued = quote(QuoteState.ISSUED)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(issued)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(issued, result)
        assertEquals(0L, testScheduler.currentTime)
        verify(wallet).checkMintQuote(quoteId)
    }

    @Test
    fun `unpaid and pending quotes retry until paid`() = runTest(testDispatcher) {
        val unpaid = quote(QuoteState.UNPAID)
        val pending = quote(QuoteState.PENDING)
        val paid = quote(QuoteState.PAID)
        whenever(wallet.checkMintQuote(quoteId))
            .thenReturn(unpaid, pending, paid)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(paid, result)
        assertEquals(2_000L, testScheduler.currentTime)
        verify(wallet, times(3)).checkMintQuote(quoteId)
    }

    @Test
    fun `pending quote can become issued by another component`() = runTest(testDispatcher) {
        val pending = quote(QuoteState.PENDING)
        val issued = quote(QuoteState.ISSUED)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(pending, issued)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(issued, result)
        assertEquals(1_000L, testScheduler.currentTime)
        verify(wallet, times(2)).checkMintQuote(quoteId)
    }

    @Test
    fun `unpaid quote stops after five checks`() = runTest(testDispatcher) {
        val unpaid = quote(QuoteState.UNPAID)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(unpaid)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(unpaid, result)
        assertEquals(4_000L, testScheduler.currentTime)
        verify(wallet, times(5)).checkMintQuote(quoteId)
    }

    @Test
    fun `pending quote stops after five checks`() = runTest(testDispatcher) {
        val pending = quote(QuoteState.PENDING)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(pending)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(pending, result)
        assertEquals(4_000L, testScheduler.currentTime)
        verify(wallet, times(5)).checkMintQuote(quoteId)
    }

    @Test
    fun `paid quote on final attempt succeeds`() = runTest(testDispatcher) {
        val unpaid = quote(QuoteState.UNPAID)
        val paid = quote(QuoteState.PAID)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(unpaid, unpaid, unpaid, unpaid, paid)

        val result = SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)

        assertSame(paid, result)
        assertEquals(4_000L, testScheduler.currentTime)
        verify(wallet, times(5)).checkMintQuote(quoteId)
    }

    @Test
    fun `quote check error propagates without retrying`() = runTest(testDispatcher) {
        val error = IOException("Mint unavailable")
        whenever(wallet.checkMintQuote(quoteId)).thenAnswer { throw error }

        val failure = runCatching {
            SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)
        }.exceptionOrNull()

        assertSame(error, failure)
        assertEquals(0L, testScheduler.currentTime)
        verify(wallet).checkMintQuote(quoteId)
    }

    @Test
    fun `cancellation during retry delay stops checking`() = runTest(testDispatcher) {
        val pending = quote(QuoteState.PENDING)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(pending)
        val checking = launch {
            SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)
        }
        runCurrent()
        advanceTimeBy(999L)
        verify(wallet).checkMintQuote(quoteId)

        checking.cancel()
        checking.join()
        advanceTimeBy(5_000L)
        runCurrent()

        assertTrue(checking.isCancelled)
        verify(wallet).checkMintQuote(quoteId)
    }

    @Test
    fun `cancellation during quote check propagates without retrying`() = runTest(testDispatcher) {
        val cancelled = CancellationException("Checkout closed")
        whenever(wallet.checkMintQuote(quoteId)).thenThrow(cancelled)

        val failure = runCatching {
            SwapToLightningMintManager.checkLightningMintQuoteWithRetry(wallet, quoteId)
        }.exceptionOrNull()

        assertSame(cancelled, failure)
        assertEquals(0L, testScheduler.currentTime)
        verify(wallet).checkMintQuote(quoteId)
    }

    @Test
    fun `a payment that arrived is collected without asking the customer's mint`() = runTest(testDispatcher) {
        receivingMintSays(QuoteState.PAID)
        collectingReturns(proof())

        assertEquals(SwapStatus.ARRIVED, settle(customersMint = { fail("Not needed"); null }))
        verify(wallet).mint(eq(quoteId), any(), anyOrNull())
    }

    @Test
    fun `a payment collected earlier has arrived, and isn't collected again`() = runTest(testDispatcher) {
        receivingMintSays(QuoteState.ISSUED)

        assertEquals(SwapStatus.ARRIVED, settle(customersMint = { null }))
        verify(wallet, never()).mint(any(), any(), anyOrNull())
    }

    @Test
    fun `a payment whose collection lost its answer has arrived once the mint issued it`() = runTest(testDispatcher) {
        receivingMintSays(QuoteState.PAID, QuoteState.ISSUED)
        whenever(wallet.mint(any(), any(), anyOrNull())).thenAnswer { throw IOException("Connection lost") }

        assertEquals(SwapStatus.ARRIVED, settle(customersMint = { null }))
    }

    @Test
    fun `money waiting at our mint is never called unsent, even if it can't be collected yet`() =
        runTest(testDispatcher) {
            receivingMintSays(QuoteState.PAID)
            whenever(wallet.mint(any(), any(), anyOrNull())).thenAnswer { throw IOException("Mint error") }

            assertEquals(SwapStatus.UNKNOWN, settle(customersMint = { QuoteState.UNPAID }))
        }

    @Test
    fun `ecash the customer's mint never sent frees the sale`() = runTest(testDispatcher) {
        receivingMintSays(QuoteState.UNPAID)
        assertEquals(SwapStatus.NOT_SENT, settle(customersMint = { QuoteState.UNPAID }))

        // Our mint being down changes nothing: the customer still has their ecash
        whenever(wallet.checkMintQuote(quoteId)).thenAnswer { throw IOException("Mint unavailable") }
        assertEquals(SwapStatus.NOT_SENT, settle(customersMint = { QuoteState.UNPAID }))
        verify(wallet, never()).mint(any(), any(), anyOrNull())
    }

    @Test
    fun `ecash that was sent, is on its way or can't be traced stays unknown`() = runTest(testDispatcher) {
        for (customersMint in listOf(QuoteState.PAID, QuoteState.PENDING, null)) {
            reset(wallet)
            receivingMintSays(QuoteState.UNPAID)
            assertEquals("customer's mint: $customersMint", SwapStatus.UNKNOWN, settle { customersMint })

            whenever(wallet.checkMintQuote(quoteId)).thenAnswer { throw IOException("Mint unavailable") }
            assertEquals("ours down, customer's: $customersMint", SwapStatus.UNKNOWN, settle { customersMint })
        }
    }

    @Test
    fun `a payment our mint sees a moment later has arrived`() = runTest(testDispatcher) {
        receivingMintSays(QuoteState.UNPAID, QuoteState.UNPAID, QuoteState.PAID)
        collectingReturns(proof())

        assertEquals(SwapStatus.ARRIVED, settle(customersMint = { QuoteState.PAID }))
    }

    @Test
    fun `an unpaid invoice frees the sale only well after it expired`() = runTest(testDispatcher) {
        val now = System.currentTimeMillis() / 1_000L
        val minutesAgo = quote(QuoteState.UNPAID, expiry = now - 5 * 60)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(minutesAgo)
        assertEquals(SwapStatus.UNKNOWN, settle(customersMint = { null }))

        val yesterday = quote(QuoteState.UNPAID, expiry = now - 24 * 60 * 60)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(yesterday)
        assertEquals(SwapStatus.NOT_SENT, settle(customersMint = { null }))
    }

    private suspend fun settle(customersMint: suspend () -> QuoteState?) =
        SwapToLightningMintManager.settle(swap, wallet, customersMint)

    private suspend fun receivingMintSays(first: QuoteState, vararg next: QuoteState) {
        val quotes = next.map { quote(it) }.toTypedArray()
        val firstQuote = quote(first)
        whenever(wallet.checkMintQuote(quoteId)).thenReturn(firstQuote, *quotes)
    }

    private suspend fun collectingReturns(proof: Proof) {
        whenever(wallet.mint(any(), any(), anyOrNull())).thenReturn(listOf(proof))
    }

    private fun proof(): Proof = mock<Proof>().also { whenever(it.amount).thenReturn(Amount(100u)) }

    private fun quote(state: QuoteState, expiry: Long = 0): MintQuote = mock<MintQuote>().also {
        whenever(it.state).thenReturn(state)
        whenever(it.expiry).thenReturn(expiry.toULong())
    }
}
