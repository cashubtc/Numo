package com.electricdreams.numo.core.cashu

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.prefs.PreferenceStore
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.cashudevkit.CurrencyUnit
import org.cashudevkit.MintUrl
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WalletLoadingTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val originalFactory = CashuWalletManager.repositoryFactory
    private val originalLimit = CashuWalletManager.recoveryLimitMs

    @Before
    fun setUp() {
        PreferenceStore.wallet(context).putString("wallet_mnemonic", "seed")
        CashuWalletManager.appContext = context
        CashuWalletManager.recoveryLimitMs = 200
    }

    @After
    fun tearDown() {
        CashuWalletManager.repositoryFactory = originalFactory
        CashuWalletManager.recoveryLimitMs = originalLimit
        for (name in listOf("wallet", "database", "appContext")) {
            ReflectionHelpers.setStaticField(CashuWalletManager::class.java, name, null)
        }
    }

    @Test
    fun `a mint that never answers about an unfinished payment doesn't stop the wallet from loading`() = runBlocking {
        val stalled = mock<Wallet>()
        whenever(stalled.recoverIncompleteSagas()).doSuspendableAnswer { awaitCancellation() }
        val working = mock<Wallet>()
        val repository = mock<WalletRepository>()
        whenever(repository.getWallet(MintUrl("https://stalled.mint"), CurrencyUnit.Sat)).thenReturn(stalled)
        whenever(repository.getWallet(MintUrl("https://working.mint"), CurrencyUnit.Sat)).thenReturn(working)
        CashuWalletManager.repositoryFactory = { _, _ -> repository }

        CashuWalletManager.onMintsChanged(listOf("https://stalled.mint", "https://working.mint"))
        val loaded = withTimeoutOrNull(5_000) {
            CashuWalletManager.walletState.first { it == WalletState.READY && CashuWalletManager.getWallet() === repository }
        }

        assertEquals(WalletState.READY, loaded)
        verify(working).recoverIncompleteSagas()
        Unit
    }
}
