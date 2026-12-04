package com.electricdreams.numo.feature.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import com.electricdreams.numo.core.util.LightningAddressManager
import com.electricdreams.numo.core.worker.BitcoinPriceWorker
import com.electricdreams.numo.feature.scanner.QRScannerActivity
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class WithdrawLightningActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        BitcoinPriceWorker.isTesting = true
        ReflectionHelpers.setStaticField(LightningAddressManager::class.java, "instance", null)
        LightningAddressManager.getInstance(context).clearLightningAddress()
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
        launch(current = "shop@wallet.com") { activity ->
            assertEquals("shop@wallet.com", input(activity).text.toString())
            assertEquals(activity.getString(R.string.withdraw_to_detected_address), toLayout(activity).helperText)
            assertTrue(next(activity).isEnabled)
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
    fun `with an amount to send, Next carries on to confirm in this screen's place`() {
        val args = WithdrawConfirmActivity.args("https://mint.example.com", 1_500, 4_001, showFrom = false)
        val intent = intent(amount = 1_500).putExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS, args)
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                input(activity).setText("shop@wallet.com")
                next(activity).performClick()

                val started = shadowOf(activity).nextStartedActivity
                assertEquals(WithdrawConfirmActivity::class.java.name, started.component?.className)
                assertEquals("shop@wallet.com", started.getStringExtra(WithdrawConfirmActivity.EXTRA_DESTINATION))
                assertEquals(1_500L, started.getLongExtra(WithdrawConfirmActivity.EXTRA_AMOUNT, 0))
                // Confirm answers the keypad, and Back from it goes to the keypad, not here.
                assertTrue(started.flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT != 0)
                assertTrue(activity.isFinishing)
            }
        }
    }

    @Test
    fun `on the way to confirm, an ecash token is the other way to send it`() {
        val args = WithdrawConfirmActivity.args("https://mint.example.com", 1_500, 4_001, showFrom = false)
        val intent = intent(amount = 1_500, current = "shop@wallet.com")
            .putExtra(WithdrawLightningActivity.EXTRA_CONFIRM_ARGS, args)
        ActivityScenario.launch<WithdrawLightningActivity>(intent).use { scenario ->
            idle()
            scenario.onActivity { activity ->
                val row = activity.findViewById<View>(R.id.ecash_row)
                assertEquals(View.VISIBLE, row.visibility)
                row.performClick()

                val started = shadowOf(activity).nextStartedActivity
                assertEquals(WithdrawConfirmActivity::class.java.name, started.component?.className)
                assertTrue(started.getBooleanExtra(WithdrawConfirmActivity.EXTRA_ECASH, false))
                assertEquals(1_500L, started.getLongExtra(WithdrawConfirmActivity.EXTRA_AMOUNT, 0))
                assertTrue(started.flags and Intent.FLAG_ACTIVITY_FORWARD_RESULT != 0)
                assertTrue(activity.isFinishing)
            }
        }
    }

    @Test
    fun `from confirm, choosing an ecash token hands that back`() {
        val intent = intent(amount = 1_500, current = "shop@wallet.com")
            .putExtra(WithdrawLightningActivity.EXTRA_OFFER_ECASH, true)
        val scenario = ActivityScenario.launchActivityForResult<WithdrawLightningActivity>(intent)
        idle()
        scenario.onActivity { it.findViewById<View>(R.id.ecash_row).performClick() }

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

    private fun input(activity: WithdrawLightningActivity): EditText = activity.findViewById(R.id.to_input)

    private fun toLayout(activity: WithdrawLightningActivity): TextInputLayout = activity.findViewById(R.id.to_layout)

    private fun next(activity: WithdrawLightningActivity): Button = activity.findViewById(R.id.next_button)

    private fun clipboard() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    companion object {
        // BOLT11 specification example: 2500u = 250,000 sat.
        private const val INVOICE =
            "lnbc2500u1pvjluezpp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypqdq5xysxxatsyp3k7enxv4jsxqzpuaztrnwngzn3kdzw5hydlzf03qdgm2hdq27cqv3agm2awhz5se903vruatfhq77w3ls4evs3ch9zw97j25emudupq63nyw24cg27h2rspfj9srp"
    }
}
