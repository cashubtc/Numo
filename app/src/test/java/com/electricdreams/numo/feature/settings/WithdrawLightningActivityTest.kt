package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.network.ConnectivityMonitor
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.util.MintManager
import com.electricdreams.numo.core.util.LnUrlClient
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.scanner.QRScannerActivity
import com.electricdreams.numo.ui.components.ConfirmationBottomSheet
import com.google.android.material.textfield.TextInputLayout
import java.io.IOException
import java.time.Duration
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawLightningActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
        LightningAddressManager.getInstance(context).clearLightningAddress()
        online(true)
        // Every address has a wallet taking 1 to 1,000,000 sat unless a test says otherwise.
        lnurl()
    }

    @After
    fun tearDown() {
        LnUrlClient.client = OkHttpClient()
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    @Test
    fun `the amount typed on the keypad heads the screen`() {
        launch(amount = 1_500) { activity ->
            assertEquals(
                activity.getString(R.string.withdraw_to_amount_header, Amount(1_500, Amount.Currency.BTC).toString()),
                activity.findViewById<android.widget.TextView>(R.id.amount_text).text.toString()
            )
            assertFalse(next(activity).isEnabled)
        }
    }

    @Test
    fun `the current destination is filled in`() {
        ActivityScenario.launch<WithdrawLightningActivity>(intent(current = "shop@wallet.com")).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                assertEquals("shop@wallet.com", input(activity).text.toString())
                // A filled-in address is looked up at once.
                assertEquals(activity.getString(R.string.withdraw_to_checking), toLayout(activity).helperText)
                assertTrue(next(activity).isEnabled)
            }
            settle()
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.withdraw_to_detected_address), toLayout(activity).helperText)
            }
        }
    }

    @Test
    fun `opened empty, the field is ready to type`() {
        launch { activity ->
            assertTrue(input(activity).hasFocus())
            val mode = activity.window.attributes.softInputMode and
                android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
            assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE, mode)
        }
    }

    @Test
    fun `opened with a destination, the keyboard stays down`() {
        launch(current = "shop@wallet.com") { activity ->
            val mode = activity.window.attributes.softInputMode and
                android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE
            assertFalse(mode == android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
    }

    @Test
    fun `pasting a lightning link shows the invoice and its amount`() {
        clipboard().setPrimaryClip(ClipData.newPlainText("invoice", "lightning:" + INVOICE.uppercase()))

        launch(amount = 1_500) { activity ->
            activity.findViewById<Button>(R.id.paste_button).performClick()
            idle()

            assertEquals(INVOICE, input(activity).text.toString())
            assertEquals(
                activity.getString(
                    R.string.withdraw_to_detected_invoice_amount,
                    Amount(250_000L, Amount.Currency.BTC).toString()
                ),
                toLayout(activity).helperText
            )
            // The invoice's own amount is what will be paid, not the 1,500 typed.
            assertEquals(
                activity.getString(R.string.withdraw_to_amount_header, Amount(250_000L, Amount.Currency.BTC).toString()),
                activity.findViewById<TextView>(R.id.amount_text).text.toString()
            )
        }
    }

    @Test
    fun `Next hands the destination back to the keypad`() {
        val scenario = ActivityScenario.launchActivityForResult<WithdrawLightningActivity>(intent(current = INVOICE))
        idle()
        scenario.onActivity { next(it).performClick() }

        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertEquals(INVOICE, scenario.result.resultData.getStringExtra(WithdrawLightningActivity.EXTRA_DESTINATION))
        scenario.close()
    }

    @Test
    fun `with an amount to send, Next opens Confirm over this screen, so Back comes back here`() {
        val args = WithdrawConfirmActivity.args("https://mint.example.com", 1_500, 4_001, showFrom = false)
        val intent = intent(amount = 1_500).putExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS, args)
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                input(activity).setText("shop@wallet.com")
                next(activity).performClick()
            }
            // Tapped before the address was looked up: it carries on once it has been.
            settle()
            scenario.onActivity { activity ->
                val started = shadowOf(activity).nextStartedActivity
                assertEquals(WithdrawConfirmActivity::class.java.name, started.component?.className)
                assertEquals("shop@wallet.com", started.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
                assertEquals(1_500L, started.getLongExtra(WithdrawConfirmActivity.EXTRA_AMOUNT, 0))
                assertTrue(started.getBooleanExtra(WithdrawConfirmActivity.EXTRA_FROM_TO, false))
                assertFalse(activity.isFinishing)

                // Back from Confirm, nothing sent: this screen stays, as it was.
                shadowOf(activity).receiveResult(
                    started,
                    Activity.RESULT_OK,
                    Intent().putExtra(WithdrawConfirmActivity.EXTRA_DESTINATION, "shop@wallet.com")
                        .putExtra(WithdrawConfirmActivity.EXTRA_ENDED, false)
                )
                assertFalse(activity.isFinishing)
                assertEquals("shop@wallet.com", input(activity).text.toString())
            }
        }
    }

    @Test
    fun `a withdrawal that ended on Confirm is passed on to the keypad`() {
        // Offline, Next goes straight on without looking the address up.
        online(false)
        val scenario = ActivityScenario.launchActivityForResult<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com"))
        idle()
        scenario.onActivity { activity ->
            next(activity).performClick()
            val started = shadowOf(activity).nextStartedActivity
            shadowOf(activity).receiveResult(
                started,
                Activity.RESULT_OK,
                Intent().putExtra(WithdrawConfirmActivity.EXTRA_DESTINATION, "shop@wallet.com")
                    .putExtra(WithdrawConfirmActivity.EXTRA_ENDED, true)
            )
        }

        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        scenario.close()
    }

    @Test
    fun `an ecash token asks first, then is made on the token screen and the keypad starts over`() {
        val scenario = ActivityScenario.launchActivityForResult<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com"))
        idle()
        scenario.onActivity { activity ->
            val row = activity.findViewById<View>(R.id.ecash_row)
            assertEquals(View.VISIBLE, row.visibility)
            row.performClick()
            idle()

            // Nothing is made until the sheet is confirmed, and it says what a token means.
            assertNull(shadowOf(activity).nextStartedActivity)
            val sheet = ecashSheet(activity)
            assertEquals(
                activity.getString(R.string.withdraw_ecash_sheet_message, Amount(1_500, Amount.Currency.BTC).toString()),
                sheet.findViewById<TextView>(R.id.dialog_message).text.toString()
            )
            sheet.findViewById<Button>(R.id.confirm_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(WithdrawEcashActivity::class.java.name, started.component?.className)
            assertEquals("https://mint.example.com", started.getStringExtra(WithdrawEcashActivity.EXTRA_MINT_URL))
            assertEquals(1_500L, started.getLongExtra(WithdrawEcashActivity.EXTRA_AMOUNT, 0))
        }

        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ENDED, false))
        assertEquals("", scenario.result.resultData.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
        scenario.close()
    }

    @Test
    fun `closing the ecash sheet makes nothing`() {
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com")).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.ecash_row).performClick()
                idle()
                ecashSheet(activity).findViewById<View>(R.id.close_button).performClick()
                idle()

                assertNull(shadowOf(activity).nextStartedActivity)
                assertFalse(activity.isFinishing)
            }
        }
    }

    @Test
    fun `from confirm, an ecash token is confirmed here and handed back`() {
        val intent = intent(amount = 1_500, current = "shop@wallet.com")
            .putExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, true)
        val scenario = ActivityScenario.launchActivityForResult<WithdrawLightningActivity>(intent)
        idle()
        scenario.onActivity { activity ->
            activity.findViewById<View>(R.id.ecash_row).performClick()
            idle()
            ecashSheet(activity).findViewById<Button>(R.id.confirm_button).performClick()
        }

        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertTrue(scenario.result.resultData.getBooleanExtra(WithdrawLightningActivity.EXTRA_ECASH, false))
        scenario.close()
    }

    @Test
    fun `with no amount to make a token for, no ecash token is offered`() {
        launch { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.ecash_row).visibility)
        }
    }

    @Test
    fun `an address with no wallet says so on its field, and Confirm isn't opened`() {
        lnurl(code = 404, body = "")
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "nobody@wallet.com")).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.withdraw_to_not_found), toLayout(activity).error)
                next(activity).performClick()
            }
            settle()
            scenario.onActivity { activity ->
                assertNull(shadowOf(activity).nextStartedActivity)
                assertEquals(activity.getString(R.string.withdraw_to_not_found), toLayout(activity).error)
                assertTrue(next(activity).isEnabled)
            }
        }
    }

    @Test
    fun `an address that doesn't answer says to check it for typos`() {
        lnurl(fail = true)
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "shop@walet.com")).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.withdraw_to_unreachable), toLayout(activity).error)
            }
        }
    }

    @Test
    fun `an amount the wallet won't take is caught here, not on Confirm`() {
        lnurl(body = payRequest(minMsat = 1_000, maxMsat = 1_000_000))
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com", amount = 1_500)).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                assertEquals(
                    activity.getString(R.string.withdraw_to_max, "1,000 sat"),
                    toLayout(activity).error
                )
            }
        }
    }

    @Test
    fun `while an address is being looked up the field says so, and Next waits for it`() {
        lnurl(delayMs = 300)
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com")).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.withdraw_to_checking), toLayout(activity).helperText)
                next(activity).performClick()
                assertNull(shadowOf(activity).nextStartedActivity)
            }
            settle()
            scenario.onActivity { activity ->
                assertEquals(activity.getString(R.string.withdraw_to_detected_address), toLayout(activity).helperText)
                val started = shadowOf(activity).nextStartedActivity
                assertEquals(WithdrawConfirmActivity::class.java.name, started.component?.className)
            }
        }
    }

    @Test
    fun `offline, nothing is looked up and Next goes on to Confirm`() {
        online(false)
        lnurl(code = 404, body = "")
        ActivityScenario.launch<WithdrawLightningActivity>(toConfirm(current = "shop@wallet.com")).use { scenario ->
            settle()
            scenario.onActivity { activity ->
                assertNull(toLayout(activity).error)
                next(activity).performClick()
                assertEquals(WithdrawConfirmActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
            }
        }
    }

    @Test
    fun `malformed destination is only flagged once editing is done`() {
        launch { activity ->
            input(activity).setText("shop@wallet")
            assertNull(toLayout(activity).error)
            assertFalse(next(activity).isEnabled)

            input(activity).onEditorAction(EditorInfo.IME_ACTION_DONE)
            assertEquals(activity.getString(R.string.withdraw_to_invalid), toLayout(activity).error)

            input(activity).setText("shop@wallet.com")
            assertNull(toLayout(activity).error)
            assertTrue(next(activity).isEnabled)
        }
    }

    @Test
    fun `clear icon empties the field`() {
        launch { activity ->
            assertEquals(TextInputLayout.END_ICON_CLEAR_TEXT, toLayout(activity).endIconMode)

            input(activity).setText("shop@wallet.com")
            toLayout(activity).findViewById<View>(com.google.android.material.R.id.text_input_end_icon).performClick()
            assertEquals("", input(activity).text.toString())
        }
    }

    @Test
    fun `scan opens the QR scanner`() {
        launch { activity ->
            activity.findViewById<Button>(R.id.scan_button).performClick()

            val started = shadowOf(activity).nextStartedActivity
            assertEquals(QRScannerActivity::class.java.name, started.component?.className)
        }
    }

    private fun toConfirm(current: String, amount: Long = 1_500) = intent(amount = amount, current = current)
        .putExtra(
            WithdrawLightningActivity.EXTRA_CONFIRM_ARGS,
            WithdrawConfirmActivity.args("https://mint.example.com", amount, 4_001, showFrom = false)
        )

    /** Every address lookup answers [code] with [body] after [delayMs], or [fail]s to connect. */
    private fun lnurl(code: Int = 200, body: String = payRequest(), delayMs: Long = 0, fail: Boolean = false) {
        LnUrlClient.client = OkHttpClient.Builder().addInterceptor { chain ->
            if (delayMs > 0) Thread.sleep(delayMs)
            if (fail) throw IOException("No address associated with hostname")
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
    }

    private fun payRequest(minMsat: Long = 1_000, maxMsat: Long = 1_000_000_000) =
        """{"callback":"https://wallet.com/cb","minSendable":$minMsat,"maxSendable":$maxMsat,"metadata":"[]","tag":"payRequest"}"""

    /** Robolectric's network, with or without internet, as the app's monitor reads it. */
    private fun online(connected: Boolean) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        if (connected) shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        ReflectionHelpers.setStaticField(ConnectivityMonitor::class.java, "instance", null)
    }

    /** The lookup runs off the main thread after a pause in typing; let it land. */
    private fun settle() {
        repeat(60) {
            Thread.sleep(15)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
    }

    private fun intent(amount: Long = 0, current: String? = null) =
        Intent(context, WithdrawLightningActivity::class.java)
            .putExtra(WithdrawLightningActivity.EXTRA_AMOUNT, amount)
            .putExtra(WithdrawLightningActivity.EXTRA_CURRENT, current)

    private fun launch(amount: Long = 0, current: String? = null, block: (WithdrawLightningActivity) -> Unit) {
        ActivityScenario.launch<WithdrawLightningActivity>(intent(amount, current)).use { scenario ->
            idle()
            scenario.onActivity(block)
        }
    }

    @Test
    fun `an invoice with no amount stops here when the mint doesn't pay one`() {
        MintManager.getInstance(context).setMintInfo(MINT, mintInfo(amountless = false))
        ActivityScenario.launch<WithdrawLightningActivity>(paying(MINT)).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                input(activity).setText(INVOICE_NO_AMOUNT)
                assertEquals(activity.getString(R.string.withdraw_amountless_unsupported), toLayout(activity).error)
                assertFalse(next(activity).isEnabled)
            }
        }
    }

    @Test
    fun `an invoice with no amount goes on when the mint pays one, or when that isn't known yet`() {
        MintManager.getInstance(context).setMintInfo(MINT, mintInfo(amountless = true))
        for (mint in listOf(MINT, "https://unknown.example.com")) {
            ActivityScenario.launch<WithdrawLightningActivity>(paying(mint)).use { scenario ->
                idle()
                scenario.onActivity { activity ->
                    input(activity).setText(INVOICE_NO_AMOUNT)
                    assertNull(toLayout(activity).error)
                    assertEquals(activity.getString(R.string.withdraw_to_detected_invoice), toLayout(activity).helperText)
                    assertTrue(next(activity).isEnabled)
                }
            }
        }
    }

    /** To on the way to Confirm, paying 1,500 sat from [mint]. */
    private fun paying(mint: String) = intent(amount = 1_500).putExtra(
        WithdrawLightningActivity.EXTRA_CONFIRM_ARGS,
        WithdrawConfirmActivity.args(mint, 1_500, 4_001, showFrom = false)
    )

    /** The mint's cached info, as Numo stores it, saying whether it pays invoices with no amount. */
    private fun mintInfo(amountless: Boolean) =
        """{"nuts":{"5":{"disabled":false,"methods":[{"method":"bolt11","unit":"sat","amountless":$amountless}]}}}"""

    private fun input(activity: WithdrawLightningActivity): EditText = activity.findViewById(R.id.to_input)

    private fun toLayout(activity: WithdrawLightningActivity): TextInputLayout = activity.findViewById(R.id.to_layout)

    private fun next(activity: WithdrawLightningActivity): Button = activity.findViewById(R.id.next_button)

    /** The ecash token's confirmation sheet, once shown. */
    private fun ecashSheet(activity: WithdrawLightningActivity): View {
        val sheet = activity.supportFragmentManager.fragments.filterIsInstance<ConfirmationBottomSheet>().single()
        return requireNotNull(sheet.dialog?.findViewById(android.R.id.content))
    }

    private fun clipboard() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        private const val MINT = "https://mint.example.com"

        /** BOLT11's own example of an invoice that names no amount. */
        private const val INVOICE_NO_AMOUNT =
            "lnbc1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdpl2pkx2ctnv5sxxmmwwd5kgetjypeh2ursdae8g6twvus8g6rfwvs8qun0dfjkxaq8rkx3yf5tcsyz3d73gafnh3cax9rn449d9p5uxz9ezhhypd0elx87sjle52x86fux2ypatgddc6k63n7erqz25le42c4u4ecky03ylcqca784w"

        // BOLT11 specification example: 2500u = 250,000 sat.
        private const val INVOICE =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
    }
}
