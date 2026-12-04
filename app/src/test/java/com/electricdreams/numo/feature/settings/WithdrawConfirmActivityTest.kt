package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import java.time.Duration
import org.cashudevkit.FfiException
import org.cashudevkit.FinalizedMelt
import org.cashudevkit.MeltQuote
import org.cashudevkit.PreparedMelt
import org.cashudevkit.QuoteState
import org.cashudevkit.Wallet
import org.cashudevkit.WalletRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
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
            assertFalse(activity.findViewById<View>(R.id.to_row).isEnabled)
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
    fun `an ecash token says what it means, and Create token makes it on the token screen`() {
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent(destination = "", ecash = true))
        settle()
        scenario.onActivity { activity ->
            assertEquals(activity.getString(R.string.withdraw_ecash_result_caption), text(activity, R.id.to_value))
            // No network, so no fee to ask the mint for.
            assertEquals(View.GONE, activity.findViewById<View>(R.id.fee_row).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.total_row).visibility)
            assertEquals(activity.getString(R.string.withdraw_ecash_confirm_message), text(activity, R.id.footnote))
            assertEquals(activity.getString(R.string.withdraw_ecash_create), text(activity, R.id.send_button))

            activity.findViewById<Button>(R.id.send_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawEcashActivity::class.java.name, started.component?.className)
            assertEquals(MINT, started.getStringExtra(WithdrawEcashActivity.EXTRA_MINT_URL))
            assertEquals(1_500L, started.getLongExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 0))
        }

        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        scenario.close()
        verifyBlocking(wallet, never()) { getWallet(any(), any()) }
    }

    @Test
    fun `To switches a Lightning send to an ecash token`() {
        launch { activity ->
            activity.findViewById<View>(R.id.to_row).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertTrue(started.getBooleanExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, false))

            shadowOf(activity).receiveResult(
                started,
                Activity.RESULT_OK,
                Intent().putExtra(WithdrawLightningActivity.EXTRA_ECASH, true)
            )
            settle()

            assertEquals(activity.getString(R.string.withdraw_ecash_result_caption), text(activity, R.id.to_value))
            assertEquals(activity.getString(R.string.withdraw_ecash_create), text(activity, R.id.send_button))
            // The failed quote's card gave way to what a token means.
            assertEquals(activity.getString(R.string.withdraw_ecash_confirm_message), text(activity, R.id.footnote))
            assertNotEquals(errorColor(activity), activity.findViewById<TextView>(R.id.to_value).currentTextColor)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.fee_row).visibility)
        }
    }

    @Test
    fun `To sends it somewhere else, asks again, and tells the keypad`() {
        val scenario = ActivityScenario.launchActivityForResult<WithdrawConfirmActivity>(intent())
        settle()
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.to_row).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawLightningActivity::class.java.name, started.component?.className)
            assertEquals("shop@wallet.com", started.getStringExtra(WithdrawLightningActivity.EXTRA_CURRENT))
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
            // Asked again for the new address (and failed again, with this mint).
            assertEquals(activity.getString(R.string.withdraw_outcome_mint), text(activity, R.id.footnote))
            activity.onBackPressedDispatcher.onBackPressed()
        }

        val result = scenario.result.resultData
        assertEquals("till@wallet.com", result.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        assertFalse(result.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, true))
        scenario.close()
    }

    /** A mint that quotes 20 sat for the fee and pays, spending 2. */
    private fun withMintThatPays() {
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
            onBlocking { meltLightningAddressQuote(any(), any()) } doReturn quote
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

    private fun intent(destination: String = "shop@wallet.com", ecash: Boolean = false) = WithdrawConfirmActivity.intent(
        context, WithdrawConfirmActivity.args(MINT, 1_500, 4_001, showFrom = false), destination, ecash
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

        /** BOLT11's own example invoice, for 2,500 µBTC: 250,000 sat. */
        private const val INVOICE_250K =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
    }
}
