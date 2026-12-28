package com.electricdreams.numo.payment

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.WalletState
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry.Companion.RedemptionFrame
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UnconfirmedEcashTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val walletState: MutableStateFlow<WalletState> =
        ReflectionHelpers.getStaticField(CashuWalletManager::class.java, "_walletState")
    private val redemption = RedemptionFrame("id", "https://our.mint", "cashuBtoken")

    @Before
    fun setUp() {
        // The tests block the main thread while they wait
        Dispatchers.setMain(UnconfinedTestDispatcher())
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", null)
        walletState.value = WalletState.READY
    }

    @After
    fun tearDown() {
        walletState.value = WalletState.UNINITIALIZED
        Dispatchers.resetMain()
    }

    @Test
    fun `a sale that waits for nothing can be paid, and one that was paid is not asked about`() = runBlocking {
        val saleId = pendingSale()
        assertEquals(EcashStatus.NOT_SENT, UnconfirmedEcash.settle(context, saleId))
        assertEquals(EcashStatus.NOT_SENT, UnconfirmedEcash.settle(context, "deleted"))

        complete(saleId)
        assertEquals(EcashStatus.ARRIVED, UnconfirmedEcash.settle(context, saleId))
    }

    @Test
    fun `without a wallet to ask, the sale keeps waiting`() = runBlocking {
        val saleId = pendingSale().also { PaymentsHistoryActivity.savePendingRedemption(context, it, redemption) }

        assertEquals(EcashStatus.UNKNOWN, UnconfirmedEcash.settle(context, saleId))
        assertNotNull(PaymentsHistoryActivity.getPaymentEntryById(context, saleId)?.unfinishedRedemption())
    }

    @Test
    fun `ecash that is still being redeemed is waited for before anybody is asked`() = runBlocking {
        val saleId = pendingSale().also { PaymentsHistoryActivity.savePendingRedemption(context, it, redemption) }
        val lock = UnconfirmedEcash.lockOf(saleId)
        lock.lock()

        val asked = async(Dispatchers.Default) { UnconfirmedEcash.settle(context, saleId) }
        delay(300)
        assertFalse("asked while the ecash was still being redeemed", asked.isCompleted)

        // The checkout that was closed records the payment, and only then is the sale free
        complete(saleId)
        lock.unlock()
        assertEquals(EcashStatus.ARRIVED, asked.await())
        assertFalse("the sale stays locked", lock.isLocked)
    }

    private fun complete(saleId: String) = PaymentsHistoryActivity.completePendingPayment(
        context, saleId, token = "cashuBtoken", paymentType = PaymentHistoryEntry.TYPE_CASHU,
        mintUrl = "https://our.mint",
    )

    private fun pendingSale(): String = PaymentsHistoryActivity.addPendingPayment(
        context = context, amount = 100, entryUnit = "sat", enteredAmount = 100,
        bitcoinPrice = null, paymentRequest = null, formattedAmount = null,
    )
}
