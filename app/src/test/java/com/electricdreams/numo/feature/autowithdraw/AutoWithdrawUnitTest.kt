package com.electricdreams.numo.feature.autowithdraw

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.util.MintManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.cashudevkit.Amount
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.FinalizedMelt
import org.cashudevkit.MeltQuote
import org.cashudevkit.MintQuote
import org.cashudevkit.MintUrl
import org.cashudevkit.PaymentMethod
import org.cashudevkit.PreparedMelt
import org.cashudevkit.QuoteState
import org.cashudevkit.Wallet
import org.cashudevkit.WalletKey
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class AutoWithdrawUnitTest {
    private lateinit var context: Context
    private lateinit var mints: MintManager
    private lateinit var settings: AutoWithdrawSettingsManager
    private lateinit var repository: WalletRepository
    private lateinit var wallet: Wallet
    private lateinit var prepared: PreparedMelt
    private val mintUrl = "https://mint.example"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        context = ApplicationProvider.getApplicationContext()
        mints = MintManager.getInstance(context).apply { setMintChangeListener(null); setPreferredUnit("sat") }
        settings = AutoWithdrawSettingsManager.getInstance(context).apply {
            setGloballyEnabled(true)
            saveMintSettings(MintWithdrawSettings(mintUrl, true, 50_000, 95, "merchant@example.com"))
        }
        repository = mock()
        wallet = mock()
        prepared = mock()
        CashuWalletManager.appContext = context
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", null)
        Dispatchers.resetMain()
    }

    private fun manager(scope: CoroutineScope? = null): AutoWithdrawManager {
        val decode: (String) -> ULong? = { request -> assertEquals("valuation-invoice", request); 100_000_000uL }
        return if (scope == null) AutoWithdrawManager(context, decode) else AutoWithdrawManager(context, decode, scope)
    }

    private suspend fun stubWallet(unit: CurrencyUnit, balanceAtomic: ULong, quoteAtomic: ULong, feeAtomic: ULong) {
        advertiseCapabilities(with(CashuWalletManager) { unit.toUnitString() })
        whenever(repository.getBalances()).thenReturn(mapOf(
            WalletKey(MintUrl(mintUrl), unit) to Amount(balanceAtomic),
            WalletKey(MintUrl("https://other.example"), CurrencyUnit.Sat) to Amount(900_000uL),
        ))
        whenever(repository.getWallet(any(), eq(unit))).thenReturn(wallet)
        val valuation = mock<MintQuote> {
            on { this.unit } doReturn unit
            on { amount } doReturn Amount(balanceAtomic)
            on { expiry } doReturn ULong.MAX_VALUE
            on { request } doReturn "valuation-invoice"
        }
        whenever(wallet.mintQuote(PaymentMethod.Bolt11, Amount(balanceAtomic), null, null)).thenReturn(valuation)
        val melt = mock<MeltQuote> {
            on { id } doReturn "melt-quote"
            on { this.unit } doReturn unit
            on { amount } doReturn Amount(quoteAtomic)
            on { feeReserve } doReturn Amount(feeAtomic)
        }
        whenever(wallet.meltLightningAddressQuote(any(), any())).thenReturn(melt)
        whenever(wallet.prepareMelt("melt-quote")).thenReturn(prepared)
        whenever(prepared.confirm()).thenReturn(FinalizedMelt(
            "melt-quote", QuoteState.PAID, "preimage", emptyList(), Amount(quoteAtomic), Amount(feeAtomic),
        ))
    }

    private fun advertiseCapabilities(
        unit: String, mintMethod: String = "bolt11", meltMethod: String = "bolt11",
        meltDisabled: Boolean = false, mintMax: Long? = null, meltMax: Long? = null,
    ) {
        mints.setMintInfo(mintUrl, """{"nuts":{"4":{"methods":[{"method":"$mintMethod","unit":"$unit","max_amount":$mintMax}]},""" +
            """"5":{"disabled":$meltDisabled,"methods":[{"method":"$meltMethod","unit":"$unit","max_amount":$meltMax}]}}}""")
    }

    @Test
    fun `custom unit withdraws when its issuer supports both bolt11 operations`() = runTest {
        stubWallet(CurrencyUnit.Custom("points"), 10_000uL, 9_500uL, 1uL)
        manager().checkAndTriggerWithdrawals(mintUrl, "points")
        verify(prepared).confirm()
        verify(wallet).mintQuote(PaymentMethod.Bolt11, Amount(10_000uL), null, null)
    }

    @Test
    fun `sat withdrawal needs only melt support and retains denomination when usd is preferred`() = runTest {
        stubWallet(CurrencyUnit.Sat, 100_000uL, 95_000uL, 10uL)
        advertiseCapabilities("sat", mintMethod = "bolt12")
        mints.setPreferredUnit("usd")
        val mgr = manager()
        mgr.checkAndTriggerWithdrawals(mintUrl, "sat")
        verify(wallet, never()).mintQuote(any(), any(), any(), any())
        verify(wallet).meltLightningAddressQuote("merchant@example.com", Amount(95_000_000uL))
        verify(prepared).confirm()
        val entry = mgr.getHistory().single()
        assertEquals(Triple(95_000L, 10L, "sat"), Triple(entry.amountSats, entry.feeSats, entry.sourceUnit))
    }

    @Test
    fun `incompatible capabilities and out of range limits block withdrawal`() = runTest {
        stubWallet(CurrencyUnit.Usd, 10_000uL, 9_500uL, 1uL)
        listOf(
            { advertiseCapabilities("usd", meltMethod = "bolt12") },
            { advertiseCapabilities("usd", mintMethod = "bolt12") },
            { advertiseCapabilities("sat") },
            { advertiseCapabilities("usd", meltDisabled = true) },
            { advertiseCapabilities("usd", mintMax = 9_999) },
        ).forEach { configure ->
            configure()
            manager().checkAndTriggerWithdrawals(mintUrl, "usd")
        }
        verify(wallet, never()).mintQuote(any(), any(), any(), any())
        verify(wallet, never()).meltLightningAddressQuote(any(), any())
        verify(prepared, never()).confirm()

        stubWallet(CurrencyUnit.Sat, 100_000uL, 95_000uL, 1uL)
        advertiseCapabilities("sat", meltMax = 94_999)
        manager().checkAndTriggerWithdrawals(mintUrl, "sat")
        verify(wallet).meltLightningAddressQuote(any(), any())
        verify(prepared, never()).confirm()
    }

    @Test
    fun `payment callback pins usd despite preference changes and accounts in both units`() = runTest {
        stubWallet(CurrencyUnit.Usd, 10_000uL, 9_500uL, 1uL)
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val mgr = manager(scope)
        try {
            mgr.onPaymentReceived("", "$mintUrl/", "USD")
            mints.setPreferredUnit("points")
            scope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
            verify(repository).getWallet(MintUrl(mintUrl), CurrencyUnit.Usd)
            verify(repository, never()).getWallet(any(), eq(CurrencyUnit.Sat))
            verify(wallet).meltLightningAddressQuote("merchant@example.com", Amount(95_000_000uL))
            verify(prepared).confirm()
            val entry = mgr.getHistory().single()
            assertEquals(WithdrawHistoryEntry.STATUS_COMPLETED, entry.status)
            assertEquals(Triple(95_000L, 10L, "usd"), Triple(entry.amountSats, entry.feeSats, entry.sourceUnit))
            assertEquals(9_500L to 1L, entry.sourceAmountAtomic to entry.sourceFeeAtomic)
            assertFalse(mgr.isWithdrawing())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `msat withdrawal converts threshold and invoice without thousandfold overpayment`() = runTest {
        stubWallet(CurrencyUnit.Msat, 100_000_000uL, 95_000_000uL, 1_000uL)
        val mgr = manager()
        mgr.checkAndTriggerWithdrawals(mintUrl, "msat")
        verify(wallet).meltLightningAddressQuote("merchant@example.com", Amount(95_000_000uL))
        verify(prepared).confirm()
        val entry = mgr.getHistory().single()
        assertEquals(95_000L to 1L, entry.amountSats to entry.feeSats)
    }

    @Test
    fun `melt overpayment and missing valuation quote do not spend funds`() = runTest {
        stubWallet(CurrencyUnit.Usd, 10_000uL, 9_600uL, 1uL)
        val mgr = manager()
        mgr.checkAndTriggerWithdrawals(mintUrl, "usd")
        verify(wallet, never()).prepareMelt(any())
        assertEquals(WithdrawHistoryEntry.STATUS_FAILED, mgr.getHistory().single().status)

        stubWallet(CurrencyUnit.Usd, 10_000uL, 9_500uL, 1uL)
        whenever(wallet.mintQuote(PaymentMethod.Bolt11, Amount(10_000uL), null, null))
            .thenThrow(IllegalStateException("No quote available"))
        mgr.clearHistory()
        mgr.checkAndTriggerWithdrawals(mintUrl, "usd")
        verify(wallet, never()).prepareMelt(any())
        verify(repository, never()).getWallet(any(), eq(CurrencyUnit.Sat))
        assertEquals(0, mgr.getHistory().size)
    }

    @Test
    fun `overlapping checks withdraw once and percentage calculation avoids overflow`() = runTest {
        assertEquals(8_762_203_435_012_037_016L, settings.calculateWithdrawAmount(mintUrl, Long.MAX_VALUE))
        stubWallet(CurrencyUnit.Usd, 10_000uL, 9_500uL, 1uL)
        val valuationStarted = CompletableDeferred<Unit>()
        val resumeValuation = CountDownLatch(1)
        val mgr = AutoWithdrawManager(context, {
            valuationStarted.complete(Unit)
            check(resumeValuation.await(5, TimeUnit.SECONDS))
            100_000_000uL
        })
        val firstCheck = launch { mgr.checkAndTriggerWithdrawals(mintUrl, "usd") }
        try {
            valuationStarted.await()
            mgr.checkAndTriggerWithdrawals(mintUrl, "usd")
            verify(repository).getBalances()
        } finally {
            resumeValuation.countDown()
            firstCheck.join()
        }
        verify(prepared).confirm()
        assertEquals(1, mgr.getHistory().size)
        assertFalse(mgr.isWithdrawing())
    }
}
