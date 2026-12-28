package com.electricdreams.numo.payment

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry.Companion.RedemptionFrame
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ndef.CashuPaymentHelper.PaymentUnconfirmedException
import com.electricdreams.numo.ndef.CashuPaymentHelper.RedemptionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.cashudevkit.FfiException
import org.cashudevkit.Proof
import org.cashudevkit.PublicKey
import org.cashudevkit.RecoveryReport
import org.cashudevkit.Transaction
import org.cashudevkit.TransactionStatus
import org.cashudevkit.WalletInterface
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
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException

/**
 * Ecash from one of our own mints: an error may only lead to "pay again" when it is certain that
 * the wallet won't collect the ecash later.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EcashRedeemerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val testScope = TestScope(StandardTestDispatcher())
    private val wallet = mock<WalletInterface>()
    private val withdrawals = mock<AutoWithdrawManager>()
    private val mint = MockWebServer()

    /** What the wallet has on record, as CDK keeps it while a redemption is going on. */
    private var record: Transaction? = null
    private var redemptionId: String? = null
    private var receives = 0

    @Before
    fun setUp() = runWithoutWaiting {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScope.testScheduler))
        EcashRedeemer.ioDispatcher = StandardTestDispatcher(testScope.testScheduler)
        ReflectionHelpers.setStaticField(AutoWithdrawManager::class.java, "instance", withdrawals)
        mint.start()
        whenever(wallet.getProofsByStates(any())).thenReturn(emptyList())
        whenever(wallet.listTransactions(any())).thenAnswer { listOfNotNull(record) }
        theWalletRecovers { }
    }

    @After
    fun tearDown() {
        mint.shutdown()
        ReflectionHelpers.setStaticField(AutoWithdrawManager::class.java, "instance", null)
        EcashRedeemer.ioDispatcher = Dispatchers.IO
        Dispatchers.resetMain()
    }

    @Test
    fun `the ecash is on its sale before the wallet sends it`() = testScope.runTest {
        val saleId = pendingSale()
        var saved: RedemptionFrame? = null

        redeem(saleId) { saved = sale(saleId).unfinishedRedemption() }

        assertEquals(RedemptionFrame(redemptionId.orEmpty(), mintUrl(), TOKEN, "creqA"), saved)
    }

    @Test
    fun `ecash the mint refuses leaves the sale payable`() = testScope.runTest {
        val saleId = pendingSale()

        val problem = problemOf {
            redeem(saleId) { onRecord(TransactionStatus.FAILED); throw FfiException.Cdk(11005u, "Unbalanced") }
        }

        assertRefused(problem, saleId)
        assertEquals("the mint isn't asked again", 0, mint.requestCount)
    }

    @Test
    fun `an error before the mint was asked leaves the sale payable`() = testScope.runTest {
        val saleId = pendingSale()

        assertRefused(problemOf { redeem(saleId) { throw IOException("No keys") } }, saleId)
    }

    @Test
    fun `without an answer from the mint the sale keeps waiting for the ecash`() = testScope.runTest {
        val saleId = pendingSale()
        mint.shutdown()

        val problem = problemOf { redeem(saleId) { theAnswerGetsLost() } }

        assertTrue("$problem", problem is PaymentUnconfirmedException)
        assertEquals(redemptionId, sale(saleId).unfinishedRedemption()?.id)
        verify(wallet, never()).recoverIncompleteSagas()
    }

    @Test
    fun `ecash the mint took counts as paid even if its answer got lost`() = testScope.runTest {
        val saleId = pendingSale()
        mintSays("SPENT")
        theWalletRecovers { onRecord(TransactionStatus.COMPLETED) }

        redeem(saleId) { theAnswerGetsLost() }
    }

    @Test
    fun `a request that never reached the mint is made again`() = testScope.runTest {
        mint.enqueue(MockResponse().setResponseCode(503))
        mintSays("UNSPENT")
        theWalletRecovers { onRecord(TransactionStatus.COMPLETED) }

        redeem(pendingSale()) { theAnswerGetsLost() }

        assertEquals("asked until it answered", 2, mint.requestCount)
    }

    @Test
    fun `while the mint is still working on it the wallet must not give up on it`() = testScope.runTest {
        val saleId = pendingSale()
        repeat(2) { mintSays("SPENT", "PENDING") }

        val problem = problemOf { redeem(saleId) { theAnswerGetsLost() } }

        assertTrue("$problem", problem is PaymentUnconfirmedException)
        verify(wallet, never()).recoverIncompleteSagas()
    }

    @Test
    fun `ecash that was spent before is refused at once`() = testScope.runTest {
        val saleId = pendingSale()
        mintSays("SPENT")

        val problem = problemOf {
            redeem(saleId) { onRecord(TransactionStatus.PENDING); throw FfiException.Cdk(11001u, "Already spent") }
        }

        assertRefused(problem, saleId)
        assertEquals("nobody waits for that", 0L, currentTime)
    }

    @Test
    fun `ecash that was spent by this very request counts as paid`() = testScope.runTest {
        mintSays("SPENT")
        theWalletRecovers { onRecord(TransactionStatus.COMPLETED) }

        redeem(pendingSale()) {
            onRecord(TransactionStatus.PENDING)
            throw FfiException.Cdk(11001u, "Already spent")
        }
    }

    @Test
    fun `a mint that doesn't answer keeps nobody waiting for long`() = testScope.runTest {
        val saleId = pendingSale()

        val problem = problemOf {
            redeem(saleId) { onRecord(TransactionStatus.PENDING); awaitCancellation() }
        }

        assertTrue("$problem", problem is PaymentUnconfirmedException)
        assertEquals(30_000L, currentTime)
        assertNotNull(sale(saleId).unfinishedRedemption())
    }

    @Test
    fun `running out of time before the mint was asked leaves the sale payable`() = testScope.runTest {
        val saleId = pendingSale()

        assertRefused(problemOf { redeem(saleId) { awaitCancellation() } }, saleId)
    }

    @Test
    fun `the same ecash can't pay a second sale while the first still waits for it`() = testScope.runTest {
        val saleId = pendingSale()
        val unfinished = listOf(proof("other"), proof("same"))
        val same = listOf(proof("same"))
        val new = listOf(proof("new"))
        whenever(wallet.getProofsByStates(any())).thenReturn(unfinished)

        assertRefused(problemOf { redeem(saleId, same) { } }, saleId)
        assertEquals(0, receives)

        redeem(saleId, new) { }
        assertEquals("other ecash still can", 1, receives)
    }

    @Test
    fun `a closed checkout and a sale that was paid meanwhile take no ecash`() = testScope.runTest {
        val closed = pendingSale()
        assertRefused(problemOf { redeem(closed, isWanted = { false }) { } }, closed)

        val paid = pendingSale()
        PaymentsHistoryActivity.completePendingPayment(
            context, paid, token = "", paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, mintUrl = null,
        )
        assertTrue(problemOf { redeem(paid) { } } is RedemptionException)
        assertTrue(sale(paid).isCompleted())
        assertEquals(0, receives)
    }

    @Test
    fun `a sale that waits for ecash takes no other ecash`() = testScope.runTest {
        val first = RedemptionFrame("first", mintUrl(), "cashuBfirst")
        val swap = PaymentHistoryEntry.Companion.SwapToLightningMintFrame(
            unknownMintUrl = "https://customer.mint", meltQuoteId = "melt",
            lightningMintUrl = mintUrl(), lightningQuoteId = "quote",
        )
        val redeeming = pendingSale()
            .also { assertTrue(PaymentsHistoryActivity.savePendingRedemption(context, it, first)) }
        val swapping = pendingSale()
            .also { assertTrue(PaymentsHistoryActivity.savePendingSwap(context, it, swap)) }

        for (saleId in listOf(redeeming, swapping)) {
            assertTrue(problemOf { redeem(saleId) { } } is PaymentUnconfirmedException)
        }
        assertEquals(0, receives)
        assertEquals(first, sale(redeeming).unfinishedRedemption())
        assertEquals(swap, sale(swapping).unfinishedSwap())
        assertFalse(PaymentsHistoryActivity.savePendingSwap(context, redeeming, swap))
    }

    @Test
    fun `ecash the wallet gave up on is only settled if the mint never took it`() = testScope.runTest {
        onRecord(TransactionStatus.FAILED, id = "earlier")
        val redemption = RedemptionFrame("earlier", mintUrl(), TOKEN)

        mintSays("UNSPENT", "UNSPENT")
        assertEquals(EcashStatus.NOT_SENT, settle(redemption))
        mintSays("SPENT", "SPENT")
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))
        mintSays("UNSPENT", "PENDING")
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))
        mint.enqueue(MockResponse().setBody("<html>Log in to use this Wi-Fi</html>"))
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))
        assertEquals("/v1/checkstate", mint.takeRequest().path)
        assertEquals("""{"Ys":["y0","y1"]}""", mint.takeRequest().body.readUtf8())
    }

    @Test
    fun `asking again after the wallet gave up doesn't trust the first answer`() = testScope.runTest {
        onRecord(TransactionStatus.PENDING, id = "earlier")
        val redemption = RedemptionFrame("earlier", mintUrl(), TOKEN)
        theWalletRecovers { onRecord(TransactionStatus.FAILED, id = "earlier") }

        // Its own last try got through after all
        mintSays("UNSPENT", "UNSPENT")
        mintSays("SPENT", "SPENT")
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))

        onRecord(TransactionStatus.PENDING, id = "earlier")
        mintSays("UNSPENT", "UNSPENT")
        mintSays("UNSPENT", "UNSPENT")
        assertEquals(EcashStatus.NOT_SENT, settle(redemption))
    }

    @Test
    fun `nothing is recovered while other money is moving`() = testScope.runTest {
        onRecord(TransactionStatus.PENDING, id = "earlier")
        val redemption = RedemptionFrame("earlier", mintUrl(), TOKEN)

        whenever(withdrawals.isWithdrawing()).thenReturn(true)
        mintSays("SPENT", "SPENT")
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))
        whenever(withdrawals.isWithdrawing()).thenReturn(false)

        // Ecash for another sale is being redeemed
        val other = launch { redeem(pendingSale()) { awaitCancellation() } }
        runCurrent()
        advanceTimeBy(1)
        onRecord(TransactionStatus.PENDING, id = "earlier")
        mintSays("SPENT", "SPENT")
        assertEquals(EcashStatus.UNKNOWN, settle(redemption))
        verify(wallet, never()).recoverIncompleteSagas()

        other.cancel()
        runCurrent()
        mintSays("SPENT", "SPENT")
        theWalletRecovers { onRecord(TransactionStatus.COMPLETED, id = "earlier") }
        assertEquals(EcashStatus.ARRIVED, settle(redemption))
    }

    @Test
    fun `a wallet that can't be read proves nothing`() = testScope.runTest {
        whenever(wallet.listTransactions(any())).thenAnswer { throw IOException("Database is locked") }
        val saleId = pendingSale()

        assertEquals(EcashStatus.UNKNOWN, settle(RedemptionFrame("earlier", mintUrl(), TOKEN)))
        val problem = problemOf { redeem(saleId) { throw IOException("Timed out") } }

        assertTrue("$problem", problem is PaymentUnconfirmedException)
        assertNotNull(sale(saleId).unfinishedRedemption())
    }

    private suspend fun redeem(
        saleId: String,
        proofs: List<Proof> = emptyList(),
        isWanted: () -> Boolean = { true },
        receive: suspend () -> Unit,
    ) = EcashRedeemer.redeem(
        context,
        SwapToLightningMintManager.PaymentContext(saleId, 100L, "sat", isWanted, "creqA"),
        wallet, mintUrl(), TOKEN, proofs = { proofs },
    ) { metadata ->
        receives++
        redemptionId = metadata["numo_redemption"]
        receive()
    }

    private suspend fun settle(redemption: RedemptionFrame) =
        EcashRedeemer.settle(context, redemption, wallet)

    private suspend fun problemOf(block: suspend () -> Unit): Throwable? =
        runCatching { block() }.exceptionOrNull()

    private fun assertRefused(problem: Throwable?, saleId: String) {
        assertTrue("$problem", problem is RedemptionException && problem !is PaymentUnconfirmedException)
        assertNull(sale(saleId).unfinishedRedemption())
        assertTrue(sale(saleId).isPending())
    }

    private fun theAnswerGetsLost(): Nothing {
        onRecord(TransactionStatus.PENDING)
        throw FfiException.Cdk(50000u, "Http transport error")
    }

    private fun onRecord(status: TransactionStatus, id: String? = redemptionId) {
        val entry = mock<Transaction>()
        whenever(entry.metadata).thenReturn(mapOf("numo_redemption" to id.orEmpty()))
        whenever(entry.status).thenReturn(status)
        whenever(entry.ys).thenReturn(listOf(PublicKey("y0"), PublicKey("y1")))
        record = entry
    }

    private fun theWalletRecovers(result: () -> Unit) = runWithoutWaiting {
        whenever(wallet.recoverIncompleteSagas()).doSuspendableAnswer {
            result()
            RecoveryReport(0u, 0u, 0u, 0u)
        }
    }

    /** One state for each of the two pieces of ecash */
    private fun mintSays(first: String, second: String = first) {
        val states = listOf(first, second).withIndex()
            .joinToString(",") { (i, state) -> """{"Y":"y$i","state":"$state","witness":null}""" }
        mint.enqueue(MockResponse().setBody("""{"states":[$states]}"""))
    }

    private fun mintUrl() = mint.url("/").toString().removeSuffix("/")

    private fun proof(secret: String) = mock<Proof>().also { whenever(it.secret).thenReturn(secret) }

    private fun sale(id: String): PaymentHistoryEntry =
        requireNotNull(PaymentsHistoryActivity.getPaymentEntryById(context, id))

    private fun pendingSale(): String = PaymentsHistoryActivity.addPendingPayment(
        context = context, amount = 100, entryUnit = "sat", enteredAmount = 100,
        bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
    )

    private fun runWithoutWaiting(block: suspend () -> Unit) = kotlinx.coroutines.runBlocking { block() }

    companion object {
        private const val TOKEN = "cashuBtoken"
    }
}
