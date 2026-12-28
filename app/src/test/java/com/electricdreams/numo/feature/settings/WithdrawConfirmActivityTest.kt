package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import java.time.Duration
import org.cashudevkit.FfiException
import org.cashudevkit.FinalizedMelt
import org.cashudevkit.MeltOptions
import org.cashudevkit.MeltQuote
import org.cashudevkit.PreparedMelt
import org.cashudevkit.QuoteState
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawConfirmActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val previousWallet = CashuWalletManager.getWallet()

    /** A mint with no wallet behind it: every quote fails. */
    private val wallet = mock<WalletRepository>()

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", wallet)
        online(true)
    }

    @After
    fun tearDown() {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", previousWallet)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    @Test
    fun `a mint that doesn't answer says so in one line over Try again`() {
        launch { activity ->
            assertEquals(activity.getString(R.string.withdraw_outcome_mint), text(activity, R.id.footnote))
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.footnote).visibility)
            assertEquals(activity.getString(R.string.withdraw_fee_unknown), text(activity, R.id.fee_value))
            assertEquals(activity.getString(R.string.withdraw_try_again), text(activity, R.id.send_button))
            // Not the destination's fault, so its row keeps its color.
            assertNotEquals(errorColor(activity), activity.findViewById<TextView>(R.id.to_value).currentTextColor)
        }
    }

    @Test
    fun `an address that doesn't answer turns its row red and says so`() {
        withQuoteFailing(
            FfiException.Cdk(
                50_000u,
                "Failed to request invoice from Lightning address service: Failed to fetch pay request data: " +
                    "Http transport error None: failed to lookup address information"
            )
        )
        launch { activity ->
            assertEquals(activity.getString(R.string.withdraw_outcome_address), text(activity, R.id.footnote))
            assertEquals(errorColor(activity), activity.findViewById<TextView>(R.id.to_value).currentTextColor)
            assertEquals(activity.getString(R.string.withdraw_try_again), text(activity, R.id.send_button))
        }
    }

    @Test
    fun `an invoice the mint won't pay offers somewhere else, not another try`() {
        withQuoteFailing(FfiException.Cdk(20_007u, "Quote expired"))
        launch(destination = INVOICE_1K) { activity ->
            assertEquals(activity.getString(R.string.withdraw_outcome_invoice), text(activity, R.id.footnote))
            assertEquals(errorColor(activity), activity.findViewById<TextView>(R.id.to_value).currentTextColor)
            assertEquals(activity.getString(R.string.withdraw_send_elsewhere), text(activity, R.id.send_button))

            activity.findViewById<Button>(R.id.send_button).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
        }
    }

    @Test
    fun `offline, it says to connect rather than blaming the mint or the address`() {
        online(false)
        launch { activity ->
            assertEquals(activity.getString(R.string.withdraw_outcome_offline), text(activity, R.id.footnote))
            assertNotEquals(errorColor(activity), activity.findViewById<TextView>(R.id.to_value).currentTextColor)
        }
    }

    @Test
    fun `an invoice for more than the balance says so without asking the mint`() {
        launch(destination = INVOICE_250K) { activity ->
            assertEquals(
                activity.getString(R.string.withdraw_outcome_insufficient, "4,001 sat"),
                text(activity, R.id.footnote)
            )
            assertEquals(errorColor(activity), activity.findViewById<TextView>(R.id.total_value).currentTextColor)
            assertEquals(activity.getString(R.string.withdraw_change_amount), text(activity, R.id.send_button))
            assertEquals("250,000 sat", text(activity, R.id.amount_text))
        }
        verifyBlocking(wallet, never()) { getWallet(any(), any()) }
    }

    @Test
    fun `Back waits while a payment is in flight`() {
        launch { activity ->
            setState(activity, "SENDING")
            activity.onBackPressedDispatcher.onBackPressed()
            assertFalse(activity.isFinishing)

            setState(activity, "REFUSED")
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        }
    }

    @Test
    fun `once a payment may have left, Done tells the keypad to start over`() {
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent())
        settle()
        scenario.onActivity { activity ->
            setState(activity, "SENDING")
            setState(activity, "PENDING")
            assertEquals(activity.getString(R.string.withdraw_done), text(activity, R.id.send_button))
            activity.findViewById<Button>(R.id.send_button).performClick()
        }

        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        scenario.close()
    }

    @Test
    fun `a paid withdrawal goes on to Sent and tells the keypad to start over`() {
        withMintThatPays()
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent())
        settle()
        scenario.onActivity { activity ->
            assertEquals(activity.getString(R.string.withdraw_send_amount, "1,500 sat"), text(activity, R.id.send_button))
            activity.findViewById<Button>(R.id.send_button).performClick()
        }
        settle()
        scenario.onActivity { activity ->
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawSuccessActivity::class.java.name, started.component?.className)
            assertEquals(2L, started.getLongExtra(WithdrawSuccessActivity.EXTRA_FEE_PAID, -1))
        }

        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        scenario.close()
    }

    @Test
    fun `an ecash token confirmed on To is made at once, for the amount typed`() {
        withQuoteFailing(FfiException.Cdk(20_007u, "Quote expired"))
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent(destination = INVOICE_1K))
        settle()
        scenario.onActivity { activity ->
            // The mint won't pay this invoice: Send somewhere else opens To, which offers a token.
            activity.findViewById<Button>(R.id.send_button).performClick()
            val to = shadowOf(activity).nextStartedActivity
            assertTrue(to.getBooleanExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, false))

            // To asked on its own sheet; nothing more to confirm here.
            shadowOf(activity).receiveResult(to, Activity.RESULT_OK, Intent().putExtra(WithdrawLightningActivity.EXTRA_ECASH, true))

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawEcashActivity::class.java.name, started.component?.className)
            assertEquals(MINT, started.getStringExtra(WithdrawEcashActivity.EXTRA_MINT_URL))
            // The amount typed, not the invoice's own 1,000 sat.
            assertEquals(1_500L, started.getLongExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 0))
            assertTrue(activity.isFinishing)
        }

        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        assertEquals("", scenario.result.resultData.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        scenario.close()
    }

    @Test
    fun `opened from To, Send somewhere else goes back to it rather than opening another`() {
        withQuoteFailing(FfiException.Cdk(20_007u, "Quote expired"))
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(
            intent(destination = INVOICE_1K, fromTo = true)
        )
        settle()
        scenario.onActivity { activity ->
            activity.findViewById<Button>(R.id.send_button).performClick()

            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(activity.isFinishing)
        }

        // Nothing was sent, so To stays and the keypad doesn't start over.
        assertFalse(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, true))
        assertEquals(INVOICE_1K, scenario.result.resultData.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        scenario.close()
    }

    @Test
    fun `Send somewhere else opens To, asks again for the new destination, and tells the keypad`() {
        withQuoteFailing(FfiException.Cdk(20_007u, "Quote expired"))
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent(destination = INVOICE_1K))
        settle()
        scenario.onActivity { activity ->
            activity.findViewById<Button>(R.id.send_button).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            assertEquals(INVOICE_1K, started.getStringExtra(WithdrawLightningActivity.EXTRA_CURRENT))
            assertEquals(null, started.getBundleExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS))

            shadowOf(activity).receiveResult(
                started,
                Activity.RESULT_OK,
                Intent().putExtra(WithdrawLightningActivity.EXTRA_DESTINATION, "till@wallet.com")
            )
        }
        settle()
        scenario.onActivity { activity ->
            assertEquals("till@wallet.com", text(activity, R.id.to_value))
            activity.onBackPressedDispatcher.onBackPressed()
        }

        val result = scenario.result.resultData
        assertEquals("till@wallet.com", result.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        assertFalse(result.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, true))
        scenario.close()
    }

    @Test
    fun `To only says where it goes, as it was chosen on the step before`() {
        launch { activity ->
            val row = activity.findViewById<View>(R.id.to_row)
            assertFalse(row.isClickable)
            row.performClick()
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test
    fun `the fee row's bolt is a spinner until the fee lands`() {
        Settings.Global.putFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        val quoteGate = CompletableDeferred<Unit>()
        withMintThatPays(quoteGate)
        ActivityScenario.launch<WithdrawConfirmActivity>(intent()).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                // Still asking the mint.
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.fee_spinner).visibility)
                assertEquals(0f, activity.findViewById<View>(R.id.fee_icon).alpha)
            }
            quoteGate.complete(Unit)
            settle()
            scenario.onActivity { activity ->
                assertTrue(text(activity, R.id.fee_value).contains(sats(20)))
                assertEquals(View.GONE, activity.findViewById<View>(R.id.fee_spinner).visibility)
                assertEquals(1f, activity.findViewById<View>(R.id.fee_icon).alpha)
            }
        }
    }

    @Test
    fun `an invoice with no amount is quoted for the amount typed`() {
        val mintWallet = withMintThatQuotesInvoices()
        launch(destination = INVOICE_NO_AMOUNT) { activity ->
            assertTrue(text(activity, R.id.fee_value).contains(sats(20)))
        }
        verifyBlocking(mintWallet) {
            meltQuote(any(), eq(INVOICE_NO_AMOUNT), eq(MeltOptions.Amountless(org.cashudevkit.Amount(1_500_000uL))), isNull())
        }
    }

    @Test
    fun `an invoice with its own amount is quoted as it is`() {
        val mintWallet = withMintThatQuotesInvoices()
        launch(destination = INVOICE_1K) {}
        verifyBlocking(mintWallet) { meltQuote(any(), eq(INVOICE_1K), isNull(), isNull()) }
    }

    @Test
    fun `a mint answering with an error CDK has no name for answered, so it isn't called unreachable`() {
        // What Minibits answered for an invoice with no amount sent with it.
        withQuoteFailing(FfiException.Cdk(50_000u, "Unknown error response: `code: 50000, detail: Payment backend error`"))
        launch(destination = INVOICE_1K) { activity ->
            assertEquals(activity.getString(R.string.withdraw_outcome_invoice), text(activity, R.id.footnote))
        }
    }

    @Test
    fun `a mint that doesn't pay invoices with no amount says so when it refuses one`() {
        MintManager.getInstance(context).setMintInfo(MINT, mintInfo(amountless = false))
        withQuoteFailing(FfiException.Cdk(50_000u, "Unknown error response: `code: 50000, detail: Payment backend error`"))
        launch(destination = INVOICE_NO_AMOUNT) { activity ->
            assertEquals(activity.getString(R.string.withdraw_amountless_unsupported), text(activity, R.id.footnote))
            assertEquals(activity.getString(R.string.withdraw_send_elsewhere), text(activity, R.id.send_button))
        }
    }

    /** The mint's cached info, as Numo stores it, saying whether it pays invoices with no amount. */
    private fun mintInfo(amountless: Boolean) =
        """{"nuts":{"5":{"disabled":false,"methods":[{"method":"bolt11","unit":"sat","amountless":$amountless}]}}}"""

    /** A mint that quotes 20 sat for any invoice; returned to check what it was asked. */
    private fun withMintThatQuotesInvoices(): Wallet {
        val quote = mock<MeltQuote> {
            on { id } doReturn "quote"
            on { amount } doReturn org.cashudevkit.Amount(1_500uL)
            on { feeReserve } doReturn org.cashudevkit.Amount(20uL)
        }
        val mintWallet = mock<Wallet> { onBlocking { meltQuote(any(), any(), anyOrNull(), anyOrNull()) } doReturn quote }
        val repository = mock<WalletRepository> { onBlocking { getWallet(any(), any()) } doReturn mintWallet }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
        return mintWallet
    }

    /** A mint that quotes 20 sat for the fee and pays, spending 2; the quote waits for [quoteGate]. */
    private fun withMintThatPays(quoteGate: CompletableDeferred<Unit>? = null) {
        val quote = mock<MeltQuote> {
            on { id } doReturn "quote"
            on { amount } doReturn org.cashudevkit.Amount(1_500uL)
            on { feeReserve } doReturn org.cashudevkit.Amount(20uL)
        }
        val finalized = mock<FinalizedMelt> {
            on { state } doReturn QuoteState.PAID
            on { feePaid } doReturn org.cashudevkit.Amount(2uL)
        }
        val prepared = mock<PreparedMelt> { onBlocking { confirm() } doReturn finalized }
        val mintWallet = mock<Wallet> {
            onBlocking { meltLightningAddressQuote(any(), any()) } doSuspendableAnswer {
                quoteGate?.await()
                quote
            }
            onBlocking { prepareMelt(any()) } doReturn prepared
        }
        val repository = mock<WalletRepository> { onBlocking { getWallet(any(), any()) } doReturn mintWallet }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
    }

    /** The mint's wallet fails every quote with [error], as CDK does. */
    private fun withQuoteFailing(error: Exception) {
        val mintWallet = mock<Wallet> {
            onBlocking { meltLightningAddressQuote(any(), any()) } doAnswer { throw error }
            onBlocking { meltQuote(any(), any(), anyOrNull(), anyOrNull()) } doAnswer { throw error }
        }
        val repository = mock<WalletRepository> { onBlocking { getWallet(any(), any()) } doReturn mintWallet }
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", repository)
    }

    /** Robolectric's network, with or without internet, as the app's monitor reads it. */
    private fun online(connected: Boolean) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        if (connected) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    private fun errorColor(activity: Activity) = activity.getColor(R.color.color_error)

    private fun intent(destination: String = "shop@wallet.com", fromTo: Boolean = false) = WithdrawConfirmActivity.intent(
        context, WithdrawConfirmActivity.args(MINT, 1_500, 4_001, showFrom = false), destination, fromTo = fromTo
    )

    private fun launch(destination: String = "shop@wallet.com", block: (WithdrawConfirmActivity) -> Unit) {
        ActivityScenario.launch<WithdrawConfirmActivity>(intent(destination)).use { scenario ->
            settle()
            scenario.onActivity(block)
        }
    }

    private fun setState(activity: WithdrawConfirmActivity, name: String) {
        val states = Class.forName("${WithdrawConfirmActivity::class.java.name}\$State").enumConstants
        ReflectionHelpers.callInstanceMethod<Unit>(
            activity, "setState",
            ReflectionHelpers.ClassParameter(states.first().javaClass, states.first { (it as Enum<*>).name == name })
        )
    }

    private fun text(activity: Activity, id: Int) = activity.findViewById<TextView>(id).text.toString()

    /** The quote is asked for off the main thread; let its answer land. */
    private fun sats(value: Long) = Amount(value, Amount.Currency.BTC).toString()

    private fun settle() {
        repeat(40) {
            Thread.sleep(15)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    companion object {
        private const val MINT = "https://testnut.cashu.space"

        /** A signed invoice for 1,000 sat (a throwaway key), within the balance. */
        private const val INVOICE_1K =
            "lnbc10u1p439dcupp5p23th3he3ru6emeny7l9nanm8jldvtgfez64qajss346scsczpqssp564rcq5s5jtrtnh3xy9hcd4eq3m4pdsk5e6pa0ntj52fe9v3v5t6sdqade6k6meqwa5hg6rywfshwgr5v4ehgcqpjxqrrss9qrsgqymugw83urtsx2g7wdleucdxazsqesagek6ekzljspvylhaxyjzwkkxays42zdud82rkaqgm0a4f95cqthaysuy6334h5lu9c3cr3eysp8pp33g"

        /** BOLT11's own example of an invoice that names no amount. */
        private const val INVOICE_NO_AMOUNT =
            "lnbc1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdpl2pkx2ctnv5sxxmmwwd5kgetjypeh2ursdae8g6twvus8g6rfwvs8qun0dfjkxaq8rkx3yf5tcsyz3d73gafnh3cax9rn449d9p5uxz9ezhhypd0elx87sjle52x86fux2ypatgddc6k63n7erqz25le42c4u4ecky03ylcqca784w"

        /** BOLT11's own example invoice, for 2,500 µBTC: 250,000 sat. */
        private const val INVOICE_250K =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
    }
}
