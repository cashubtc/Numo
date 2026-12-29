package com.electricdreams.numo.feature.settings

import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import org.cashudevkit.Amount
import org.cashudevkit.PreparedSend
import org.cashudevkit.Token
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawLightningActivityTest {

    private val mintUrl = "https://test.mint.com"
    private val balance = 1000L

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // Ensure MintManager is initialized and has the mint
        val mintManager = MintManager.getInstance(context)
        if (!mintManager.getAllowedMints().contains(mintUrl)) {
            mintManager.addMint(mintUrl)
        }
    }

    @Test
    fun `initial load defaults to lightning tab`() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), WithdrawLightningActivity::class.java).apply {
            putExtra("mint_url", mintUrl)
            putExtra("balance", balance)
        }

        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val tabLightning = activity.findViewById<TextView>(R.id.tab_lightning)
                val tabCashu = activity.findViewById<TextView>(R.id.tab_cashu)
                val lightningContainer = activity.findViewById<View>(R.id.lightning_options_container)
                val cashuContainer = activity.findViewById<View>(R.id.cashu_token_options_container)

                // Verify initial visibility
                assertEquals("Lightning container should be visible", View.VISIBLE, lightningContainer.visibility)
                assertEquals("Cashu container should be gone", View.GONE, cashuContainer.visibility)
                
                // Verify tab styling (checking text color is a proxy for selection)
                val selectedColor = activity.getColor(R.color.color_bg_white)
                assertEquals(selectedColor, tabLightning.currentTextColor)
            }
        }
    }

    @Test
    fun `switching to cashu tab updates ui`() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), WithdrawLightningActivity::class.java).apply {
            putExtra("mint_url", mintUrl)
            putExtra("balance", balance)
        }

        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val tabCashu = activity.findViewById<TextView>(R.id.tab_cashu)
                
                // Switch to Cashu tab
                tabCashu.performClick()
                
                val lightningContainer = activity.findViewById<View>(R.id.lightning_options_container)
                val cashuContainer = activity.findViewById<View>(R.id.cashu_token_options_container)

                // Verify visibility toggled
                assertEquals("Lightning container should be gone", View.GONE, lightningContainer.visibility)
                assertEquals("Cashu container should be visible", View.VISIBLE, cashuContainer.visibility)
            }
        }
    }

    @Test
    fun `create token button is disabled initially`() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), WithdrawLightningActivity::class.java).apply {
            putExtra("mint_url", mintUrl)
            putExtra("balance", balance)
        }

        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                // Switch to Cashu tab first to ensure views are "visible" logically
                activity.findViewById<TextView>(R.id.tab_cashu).performClick()
                
                val createButton = activity.findViewById<Button>(R.id.create_token_button)
                assertTrue("Button should be disabled initially", !createButton.isEnabled)
            }
        }
    }

    @Test
    fun `entering amount enables create token button`() {
        val intent = Intent(ApplicationProvider.getApplicationContext(), WithdrawLightningActivity::class.java).apply {
            putExtra("mint_url", mintUrl)
            putExtra("balance", balance)
        }

        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<TextView>(R.id.tab_cashu).performClick()
                
                val amountInput = activity.findViewById<EditText>(R.id.cashu_amount_input)
                val createButton = activity.findViewById<Button>(R.id.create_token_button)
                
                amountInput.setText("100")
                
                assertTrue("Button should be enabled with valid amount", createButton.isEnabled)
                
                amountInput.setText("")
                assertTrue("Button should be disabled with empty amount", !createButton.isEnabled)
                
                amountInput.setText("0")
                assertTrue("Button should be disabled with 0 amount", !createButton.isEnabled)
            }
        }
    }

    @Test
    fun `an ecash withdrawal saves the fee the mint charged`() {
        val saved = withdrawEcash()

        assertEquals(100L, saved.amountSats)
        assertEquals(3L, saved.feeSats)
        assertEquals("cashuBtoken", saved.token)
    }

    @Test
    fun `a token is saved even when the activity log cannot be`() {
        // Its amount has already left the wallet, so losing the token would lose the money
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("WalletActivityLogs", android.content.Context.MODE_PRIVATE).edit()
            .putString("logs", """[{"id":"1","timestamp":"not a date","direction":"IN","amount":1}]""").commit()

        assertEquals("cashuBtoken", withdrawEcash().token)
    }

    /** Withdraws 100 sat as ecash from a wallet whose mint charges 3 sat, and returns the record */
    private fun withdrawEcash(): WithdrawHistoryEntry {
        val token = mock<Token> { on { encode() } doReturn "cashuBtoken" }
        val send = mock<PreparedSend> {
            on { fee() } doReturn Amount(3UL)
            onBlocking { confirm(anyOrNull()) } doReturn token
        }
        val wallet = mock<Wallet> { onBlocking { prepareSend(any(), any()) } doReturn send }
        val wallets = mock<WalletRepository> { onBlocking { getWallet(any(), any()) } doReturn wallet }
        val before = ReflectionHelpers.getField<WalletRepository?>(CashuWalletManager, "wallet")
        ReflectionHelpers.setField(CashuWalletManager, "wallet", wallets)
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        AutoWithdrawManager.getInstance(context).clearHistory()
        val intent = Intent(context, WithdrawLightningActivity::class.java).apply {
            putExtra("mint_url", mintUrl)
            putExtra("balance", balance)
        }

        try {
            return ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
                scenario.onActivity { activity ->
                    activity.findViewById<TextView>(R.id.tab_cashu).performClick()
                    activity.findViewById<EditText>(R.id.cashu_amount_input).setText("100")
                    activity.findViewById<Button>(R.id.create_token_button).performClick()
                }
                waitForWithdrawal(context)
            }
        } finally {
            ReflectionHelpers.setField(CashuWalletManager, "wallet", before)
        }
    }

    /** The token is made on the IO dispatcher, so let it and the main thread take turns */
    private fun waitForWithdrawal(context: android.content.Context): WithdrawHistoryEntry {
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idle()
            AutoWithdrawManager.getInstance(context).getHistory().firstOrNull()?.let { return it }
            Thread.sleep(10)
        }
        error("The withdrawal was never saved")
    }
}
