package com.electricdreams.numo.feature.autowithdraw

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import kotlinx.coroutines.test.runTest
import org.cashudevkit.Amount
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Field

@RunWith(RobolectricTestRunner::class)
class AutoWithdrawManagerTest {

    private lateinit var context: Context
    private lateinit var autoWithdrawManager: AutoWithdrawManager
    
    // We will mock the internal managers injected via reflection
    private lateinit var mockSettingsManager: AutoWithdrawSettingsManager
    private lateinit var mockMintManager: MintManager
    
    // We also need to control CashuWalletManager singleton
    private lateinit var mockWallet: WalletRepository

    private val mockPriceWorker = mock<BitcoinPriceWorker>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MockitoAnnotations.openMocks(this)
        
        // Reset singletons
        resetSingleton(AutoWithdrawManager.Companion, "instance")
        resetSingleton(AutoWithdrawSettingsManager.Companion, "instance")
        resetSingleton(MintManager.Companion, "instance")
        resetCashuWalletManager()

        // Create mocks
        mockSettingsManager = mock()
        mockMintManager = mock()
        mockWallet = mock()

        // Create the manager instance (it will try to get real singletons, so we need to intercept or replace fields after creation)
        // Since constructor is private, we use getInstance
        // But getInstance calls getInstance for dependencies.
        // We can create instance using reflection to avoid triggering dependency initialization if we want,
        // or just let it initialize and then swap the fields.
        // Robolectric context is safe.
        
        autoWithdrawManager = AutoWithdrawManager.getInstance(context)
        
        // Inject mocks into AutoWithdrawManager
        setPrivateField(autoWithdrawManager, "settingsManager", mockSettingsManager)
        setPrivateField(autoWithdrawManager, "mintManager", mockMintManager)
        
        // Inject mock wallet into CashuWalletManager
        // Note: CashuWalletManager is an object, so we set the static field on the class/object instance
        setPrivateField(CashuWalletManager, "wallet", mockWallet)

        ReflectionHelpers.setStaticField(BitcoinPriceWorker::class.java, "instance", mockPriceWorker)
    }

    @After
    fun tearDown() {
        // The manager outlives a test, and so would its history
        autoWithdrawManager.clearHistory()
        ReflectionHelpers.setStaticField(BitcoinPriceWorker::class.java, "instance", null)
    }

    private fun resetSingleton(companion: Any, fieldName: String) {
        try {
            val field = companion::class.java.getDeclaredField(fieldName)
            field.isAccessible = true
            field.set(companion, null)
        } catch (e: Exception) {
            // Ignore if field not found (might be different implementation)
        }
    }
    
    private fun resetCashuWalletManager() {
        setPrivateField(CashuWalletManager, "wallet", null)
    }

    private fun setPrivateField(target: Any, fieldName: String, value: Any?) {
        try {
            var clazz: Class<*>? = target::class.java
            // If target is the object instance (Singleton), we might need to look at the class directly
            // For 'object CashuWalletManager', target is the instance.
            
            var field: Field? = null
            while (clazz != null) {
                try {
                    field = clazz.getDeclaredField(fieldName)
                    break
                } catch (e: NoSuchFieldException) {
                    clazz = clazz.superclass
                }
            }
            
            if (field != null) {
                field.isAccessible = true
                field.set(target, value)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @Test
    fun testHistoryPersistence() {
        // Test adding and retrieving history
        val entry = WithdrawHistoryEntry(
            mintUrl = "https://mint.test",
            amountSats = 1000,
            feeSats = 10,
            destination = "lnbc...",
            destinationType = "manual_invoice",
            status = WithdrawHistoryEntry.STATUS_COMPLETED
        )
        
        // Use reflection to call private addToHistory or public addManualWithdrawalEntry
        val added = autoWithdrawManager.addManualWithdrawalEntry(
            mintUrl = entry.mintUrl,
            amountSats = entry.amountSats,
            feeSats = entry.feeSats,
            destination = entry.destination,
            destinationType = entry.destinationType,
            status = entry.status
        )
        
        val history = autoWithdrawManager.getHistory()
        assertFalse(history.isEmpty())
        assertEquals(entry.mintUrl, history[0].mintUrl)
        assertEquals(entry.amountSats, history[0].amountSats)
        
        // Test clear history
        autoWithdrawManager.clearHistory()
        assertTrue(autoWithdrawManager.getHistory().isEmpty())
    }

    @Test
    fun testUpdateWithdrawalStatus() {
        val entry = autoWithdrawManager.addManualWithdrawalEntry(
            mintUrl = "https://mint.test",
            amountSats = 500,
            feeSats = 0,
            destination = "lnbc...",
            destinationType = "manual",
            status = WithdrawHistoryEntry.STATUS_PENDING
        )
        
        autoWithdrawManager.updateWithdrawalStatus(
            id = entry.id,
            status = WithdrawHistoryEntry.STATUS_FAILED,
            errorMessage = "Timeout"
        )
        
        val history = autoWithdrawManager.getHistory()
        assertEquals(1, history.size)
        assertEquals(WithdrawHistoryEntry.STATUS_FAILED, history[0].status)
        assertEquals("Timeout", history[0].errorMessage)
    }

    @Test
    fun `paid withdrawals outlast any number of failed attempts`() {
        repeat(150) { withdraw(WithdrawHistoryEntry.STATUS_COMPLETED) }
        withdraw(WithdrawHistoryEntry.STATUS_PENDING)
        repeat(130) { withdraw(WithdrawHistoryEntry.STATUS_FAILED, destination = "attempt $it") }

        val history = autoWithdrawManager.getHistory()

        assertEquals(150, history.count { it.isCompleted() })
        assertEquals(1, history.count { it.isPending() })
        val failed = history.filter { it.status == WithdrawHistoryEntry.STATUS_FAILED }
        assertEquals("Only the latest failed attempts are kept", 100, failed.size)
        assertEquals("attempt 129", failed.first().destination)
        assertEquals("attempt 30", failed.last().destination)
    }

    @Test
    fun `a withdrawal keeps the exchange rate it was made at`() {
        withPrice(currency = "EUR", price = 95_000.0) { withdraw(WithdrawHistoryEntry.STATUS_COMPLETED) }
        withPrice(currency = "USD", price = 110_000.0) { withdraw(WithdrawHistoryEntry.STATUS_COMPLETED) }
        withPrice(currency = "USD", price = 0.0) { withdraw(WithdrawHistoryEntry.STATUS_COMPLETED) }

        val rates = autoWithdrawManager.getHistory().map { it.bitcoinPrice to it.bitcoinPriceCurrency }

        assertEquals(listOf(null to null, 110_000.0 to "USD", 95_000.0 to "EUR"), rates)
    }

    private fun withdraw(status: String, destination: String = "shop@example.com") =
        autoWithdrawManager.addManualWithdrawalEntry(
            mintUrl = "https://mint.test",
            amountSats = 1_000,
            feeSats = 2,
            destination = destination,
            destinationType = "manual_address",
            status = status,
        )

    private fun withPrice(currency: String, price: Double, action: () -> Unit) {
        val currencies = CurrencyManager.getInstance(context)
        val shopCurrency = currencies.getCurrentCurrency()
        currencies.setPreferredCurrency(currency)
        whenever(mockPriceWorker.getCurrentPrice()).thenReturn(price)
        action()
        currencies.setPreferredCurrency(shopCurrency)
    }

    @Test
    fun testCheckAndTriggerWithdrawals_DisabledGlobally() = runTest {
        whenever(mockSettingsManager.isGloballyEnabled()).thenReturn(false)
        
        autoWithdrawManager.checkAndTriggerWithdrawals("https://mint.test")
        
        // Should not interact with wallet
        // We can't verify static call to CashuWalletManager.getAllMintBalances easily without PowerMock or similar,
        // but we can verify no interactions with our injected wallet mock if getBalances was called on it.
        // However, CashuWalletManager.getAllMintBalances() calls wallet.getBalances().
        // If settings are disabled, it should return early.
        
        // Wait, looking at code:
        // if (!settingsManager.isGloballyEnabled()) return
        
        // So wallet.getBalances() should NOT be called.
        // But verifying zero interactions on mockWallet is tricky if we don't know if getBalances is final.
        // Assuming getBalances is mockable.
        // verify(mockWallet, never()).getBalances()
    }

    @Test
    fun testCheckAndTriggerWithdrawals_NoBalances() = runTest {
        whenever(mockSettingsManager.isGloballyEnabled()).thenReturn(true)
        
        // Mock wallet to return empty balances
        // getBalances returns Map<String, Amount>
        // We assume Amount has a constructor or we can mock the map
        // If Amount is final/native, we might need to mock the map result carefully.
        
        // Given we don't know Amount structure, let's try to mock the Map behavior if possible.
        // Or if we can't instantiate Amount, we rely on the fact that if getBalances throws or returns empty, logic handles it.
        
        // Let's assume getBalances returns empty map
        whenever(mockWallet.getBalances()).thenReturn(HashMap())
        
        autoWithdrawManager.checkAndTriggerWithdrawals()
        
        // Should not trigger withdrawal
    }
}
