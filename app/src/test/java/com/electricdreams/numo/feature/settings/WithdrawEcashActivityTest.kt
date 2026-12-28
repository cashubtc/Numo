package com.electricdreams.numo.feature.settings

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.cashudevkit.Amount
import org.cashudevkit.PreparedSend
import org.cashudevkit.Token
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawEcashActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val previousWallet = CashuWalletManager.getWallet()
    private val mint = CountDownLatch(1)

    @After
    fun tearDown() {
        mint.countDown()
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
    }

    @Test
    fun `the spinner holds the code's place until the code is drawn`() {
        withMintMaking(TOKEN)
        val intent = Intent(context, WithdrawEcashActivity::class.java)
            .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, MINT)
            .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 1_500L)
        ActivityScenario.launch<WithdrawEcashActivity>(intent).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.qr_loading).visibility)
                assertEquals(View.INVISIBLE, activity.findViewById<View>(R.id.token_row).visibility)
            }

            mint.countDown()
            settle()

            scenario.onActivity { activity ->
                val code = activity.findViewById<ImageView>(R.id.token_qr)
                assertNotNull(code.drawable)
                assertEquals(1f, code.alpha)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.qr_loading).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.token_row).visibility)
            }
        }
    }

    @Test
    fun `the token shows its start and end, and the row copies all of it`() {
        withMintMaking(TOKEN)
        val intent = Intent(context, WithdrawEcashActivity::class.java)
            .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, MINT)
            .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 1_500L)
        ActivityScenario.launch<WithdrawEcashActivity>(intent).use { scenario ->
            mint.countDown()
            settle()
            scenario.onActivity { activity ->
                // Never the whole line of gibberish: the start, an ellipsis and the end.
                assertEquals("cashuBo2F\u2026hdWNzYXQ", activity.findViewById<TextView>(R.id.token_text).text.toString())

                activity.findViewById<View>(R.id.token_row).performClick()

                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                assertEquals(TOKEN, clipboard.primaryClip?.getItemAt(0)?.text.toString())
                val icon = activity.findViewById<ImageView>(R.id.copy_icon)
                assertEquals(R.drawable.ic_check, shadowOf(icon.drawable).createdFromResId)
            }
        }
    }

    @Test
    fun `an ecash withdrawal saves the fee the mint charged`() {
        val saved = withdrawEcash()

        assertEquals(1_500L, saved.amountSats)
        assertEquals(3L, saved.feeSats)
        assertEquals(TOKEN, saved.token)
    }

    @Test
    fun `a token is saved even when the activity log cannot be`() {
        // Its amount has already left the wallet, so losing the token would lose the money.
        context.getSharedPreferences("WalletActivityLogs", Context.MODE_PRIVATE).edit()
            .putString("logs", """[{"id":"1","timestamp":"not a date","direction":"IN","amount":1}]""").commit()

        assertEquals(TOKEN, withdrawEcash().token)
    }

    /** Withdraws 1,500 sat as ecash from a wallet whose mint charges 3 sat, and returns the record. */
    private fun withdrawEcash(): WithdrawHistoryEntry {
        withMintMaking(TOKEN, feeSats = 3)
        val withdrawals = AutoWithdrawManager.getInstance(context)
        withdrawals.clearHistory()
        val intent = Intent(context, WithdrawEcashActivity::class.java)
            .putExtra(WithdrawEcashActivity.EXTRA_MINT_URL, MINT)
            .putExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 1_500L)
        ActivityScenario.launch<WithdrawEcashActivity>(intent).use {
            mint.countDown()
            settle()
        }
        return withdrawals.getHistory().single()
    }

    /** A wallet whose mint makes [encoded] for [feeSats] once [mint] opens. */
    private fun withMintMaking(encoded: String, feeSats: Long = 0) {
        val token = mock<Token> { on { encode() } doReturn encoded }
        val prepared = mock<PreparedSend> {
            on { fee() } doReturn Amount(feeSats.toULong())
            onBlocking { confirm(anyOrNull()) } doReturn token
        }
        val wallet = mock<Wallet> {
            onBlocking { prepareSend(any(), any()) } doAnswer {
                mint.await(5, TimeUnit.SECONDS)
                prepared
            }
        }
        val repository = mock<WalletRepository> { onBlocking { getWallet(any(), any()) } doReturn wallet }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
    }

    /** The mint's work runs off the main thread; let it land and the reveal finish. */
    private fun settle() {
        repeat(40) {
            Thread.sleep(15)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    companion object {
        private const val MINT = "https://testnut.cashu.space"
        private const val TOKEN = "cashuBo2FteBtodHRwczovL3Rlc3RudXQuY2FzaHUuc3BhY2VhdWNzYXQ"
    }
}
