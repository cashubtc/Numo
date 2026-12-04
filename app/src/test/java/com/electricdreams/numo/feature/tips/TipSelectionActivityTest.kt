package com.electricdreams.numo.feature.tips

import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.GridLayout
import android.widget.TextView
import androidx.core.view.children
import com.electricdreams.numo.PaymentRequestActivity
import com.electricdreams.numo.R
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.Amount.Currency
import com.electricdreams.numo.core.util.MintManager
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class TipSelectionActivityTest {

    private lateinit var activity: TipSelectionActivity

    @Before
    fun setUp() {
        val intent = Intent().apply {
            putExtra(TipSelectionActivity.EXTRA_PAYMENT_AMOUNT, 1000L)
            putExtra(TipSelectionActivity.EXTRA_FORMATTED_AMOUNT, "$10.00")
        }
        activity = Robolectric.buildActivity(TipSelectionActivity::class.java, intent)
            .create()
            .get()
    }

    @Test
    fun `customInputCurrency is initialized from entryCurrency when order is in fiat`() {
        val entryCurrency = activity.javaClass.getDeclaredField("entryCurrency").let { field ->
            field.isAccessible = true
            field.get(activity) as Currency
        }
        
        val customInputCurrency = activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.get(activity) as Currency
        }

        assertEquals(entryCurrency, customInputCurrency)
    }

    @Test
    fun `customInputCurrency is initialized from entryCurrency when order is in sats`() {
        val intent = Intent().apply {
            putExtra(TipSelectionActivity.EXTRA_PAYMENT_AMOUNT, 1000L)
            putExtra(TipSelectionActivity.EXTRA_FORMATTED_AMOUNT, "1,000 sat")
        }
        val satActivity = Robolectric.buildActivity(TipSelectionActivity::class.java, intent)
            .create()
            .get()

        val entryCurrency = satActivity.javaClass.getDeclaredField("entryCurrency").let { field ->
            field.isAccessible = true
            field.get(satActivity) as Currency
        }
        
        val customInputCurrency = satActivity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.get(satActivity) as Currency
        }

        assertEquals(Currency.BTC, entryCurrency)
        assertEquals(Currency.BTC, customInputCurrency)
    }

    @Test
    fun `toggleCustomCurrency switches customInputCurrency from BTC to fiat`() {
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, true)
        }
        activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.BTC)
        }

        val toggleMethod = activity.javaClass.getDeclaredMethod("toggleCustomCurrency")
        toggleMethod.isAccessible = true
        toggleMethod.invoke(activity)

        val customInputIsBtc = activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.get(activity) as Boolean
        }
        val customInputCurrency = activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.get(activity) as Currency
        }

        assertFalse(customInputIsBtc)
        assertNotEquals(Currency.BTC, customInputCurrency)
    }

    @Test
    fun `toggleCustomCurrency switches customInputCurrency from fiat to BTC`() {
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, false)
        }
        activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.USD)
        }

        val toggleMethod = activity.javaClass.getDeclaredMethod("toggleCustomCurrency")
        toggleMethod.isAccessible = true
        toggleMethod.invoke(activity)

        val customInputIsBtc = activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.get(activity) as Boolean
        }
        val customInputCurrency = activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.get(activity) as Currency
        }

        assertTrue(customInputIsBtc)
        assertEquals(Currency.BTC, customInputCurrency)
    }

    @Test
    fun `getCurrentFiatCurrency returns system currency`() {
        val getCurrentFiatCurrency = activity.javaClass.getDeclaredMethod("getCurrentFiatCurrency")
        getCurrentFiatCurrency.isAccessible = true
        val result = getCurrentFiatCurrency.invoke(activity) as Currency

        assertNotNull(result)
        assertNotEquals(Currency.BTC, result)
    }

    @Test
    fun `updateCustomCurrencyDisplay uses customInputCurrency for prefix`() {
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, false)
        }
        activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.EUR)
        }
        activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.EUR)
        }

        val updateDisplay = activity.javaClass.getDeclaredMethod("updateCustomCurrencyDisplay")
        updateDisplay.isAccessible = true
        updateDisplay.invoke(activity)

        val currencyPrefix = activity.javaClass.getDeclaredField("customCurrencyPrefix").let { field ->
            field.isAccessible = true
            field.get(activity) as android.widget.TextView
        }

        assertEquals("€", currencyPrefix.text.toString())
    }

    @Test
    fun `updateCustomCurrencyDisplay shows BTC symbol when customInputIsBtc is true`() {
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, true)
        }
        activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.BTC)
        }

        val updateDisplay = activity.javaClass.getDeclaredMethod("updateCustomCurrencyDisplay")
        updateDisplay.isAccessible = true
        updateDisplay.invoke(activity)

        val currencyPrefix = activity.javaClass.getDeclaredField("customCurrencyPrefix").let { field ->
            field.isAccessible = true
            field.get(activity) as android.widget.TextView
        }

        assertEquals("₿", currencyPrefix.text.toString())
    }

    @Test
    fun `toggleCustomCurrency clears customInputValue`() {
        activity.javaClass.getDeclaredField("customInputValue").let { field ->
            field.isAccessible = true
            field.set(activity, "500")
        }

        val toggleMethod = activity.javaClass.getDeclaredMethod("toggleCustomCurrency")
        toggleMethod.isAccessible = true
        toggleMethod.invoke(activity)

        val customInputValue = activity.javaClass.getDeclaredField("customInputValue").let { field ->
            field.isAccessible = true
            field.get(activity) as String
        }

        assertEquals("", customInputValue)
    }

    @Test
    fun `toggleCustomCurrency from BTC restores entryCurrency if it was fiat`() {
        // Set entry currency to EUR
        activity.javaClass.getDeclaredField("entryCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.EUR)
        }
        
        // Setup current state to BTC mode
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, true)
        }

        // Toggle back to fiat
        val toggleMethod = activity.javaClass.getDeclaredMethod("toggleCustomCurrency")
        toggleMethod.isAccessible = true
        toggleMethod.invoke(activity)

        val customInputIsBtc = activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.get(activity) as Boolean
        }
        val customInputCurrency = activity.javaClass.getDeclaredField("customInputCurrency").let { field ->
            field.isAccessible = true
            field.get(activity) as Currency
        }

        assertFalse(customInputIsBtc)
        // Should restore to EUR, not system default fiat currency
        assertEquals(Currency.EUR, customInputCurrency)
    }

    @Test
    fun `updateCustomCurrencyDisplay shows correct fiat symbol on toggle button when in BTC mode`() {
        // Set entry currency to EUR
        activity.javaClass.getDeclaredField("entryCurrency").let { field ->
            field.isAccessible = true
            field.set(activity, Currency.EUR)
        }
        
        // Setup current state to BTC mode
        activity.javaClass.getDeclaredField("customInputIsBtc").let { field ->
            field.isAccessible = true
            field.set(activity, true)
        }

        val updateDisplay = activity.javaClass.getDeclaredMethod("updateCustomCurrencyDisplay")
        updateDisplay.isAccessible = true
        updateDisplay.invoke(activity)

        val customCurrencyToggle = activity.javaClass.getDeclaredField("customCurrencyToggle").let { field ->
            field.isAccessible = true
            field.get(activity) as android.widget.TextView
        }

        val toggleText = customCurrencyToggle.text.toString()
        assertTrue("Toggle text should contain EUR symbol. Was: $toggleText", toggleText.contains("€"))
    }

    @Test
    fun `formatTotalAmount with custom unit does not perform fiat conversion`() {
        val app = RuntimeEnvironment.getApplication()
        com.electricdreams.numo.core.util.MintManager.getInstance(app).setPreferredUnit("MLC")
        
        val intent = Intent().apply {
            putExtra(TipSelectionActivity.EXTRA_PAYMENT_AMOUNT, 1000L)
            putExtra(TipSelectionActivity.EXTRA_FORMATTED_AMOUNT, "MLC 10.00")
        }
        val customActivity = Robolectric.buildActivity(TipSelectionActivity::class.java, intent)
            .create()
            .get()
            
        val formatTotalAmount = customActivity.javaClass.getDeclaredMethod("formatTotalAmount", Long::class.java)
        formatTotalAmount.isAccessible = true
        
        val result = formatTotalAmount.invoke(customActivity, 1100L) as String
        
        assertTrue("Result should contain MLC. Was: $result", result.contains("MLC"))
        assertFalse("Result should not contain USD/fiat symbol. Was: $result", result.contains("$"))
        
        // Reset preferred unit back to standard for other tests
        com.electricdreams.numo.core.util.MintManager.getInstance(app).setPreferredUnit("sat")
    }

    @Test
    fun `tips preserve selected custom issuer limits and enforce decimal keypad precision`() {
        val mints = MintManager.getInstance(RuntimeEnvironment.getApplication())
        val selected = "https://selected.example"
        val other = "https://other.example"
        mints.setMintChangeListener(null)
        mints.getAllowedMints().forEach { mints.removeMint(it) }
        for ((mint, minimum) in listOf(selected to 1, other to 1000)) {
            mints.addMint(mint)
            mints.setMintUnits(mint, listOf("bux"))
            mints.setMintInfo(mint, """{"nuts":{"4":{"methods":[{"method":"bolt11","unit":"bux","min_amount":$minimum}]}}}""")
        }
        mints.setPreferredUnit("bux")
        assertTrue(mints.setPreferredLightningMint(other))
        val scopedController = Robolectric.buildActivity(
            TipSelectionActivity::class.java,
            Intent()
                .putExtra(TipSelectionActivity.EXTRA_PAYMENT_UNIT, "bux")
                .putExtra(TipSelectionActivity.EXTRA_PAYMENT_AMOUNT, 125L)
                .putExtra(TipSelectionActivity.EXTRA_FORMATTED_AMOUNT, "125 BUX")
                .putExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE, selected),
        ).setup()
        try {
            scopedController.get().findViewById<View>(R.id.no_tip_button).performClick()
            val payment = shadowOf(scopedController.get()).nextStartedActivity
            assertNotNull(payment)
            assertEquals(selected, payment.getStringExtra(PaymentRequestActivity.EXTRA_PAYMENT_ISSUER_SCOPE))
        } finally {
            scopedController.pause().stop().destroy()
            mints.setPreferredUnit("sat")
        }

        for ((unit, decimalEnabled, expectedInput) in listOf(Triple("bux", false, "12"), Triple("usd", true, "1.2"))) {
            val controller = Robolectric.buildActivity(
                TipSelectionActivity::class.java,
                Intent()
                    .putExtra(TipSelectionActivity.EXTRA_PAYMENT_UNIT, unit)
                    .putExtra(TipSelectionActivity.EXTRA_PAYMENT_AMOUNT, 125L)
                    .putExtra(TipSelectionActivity.EXTRA_FORMATTED_AMOUNT, if (unit == "bux") "125 BUX" else "$1.25"),
            ).setup()
            val act = controller.get()
            try {
                act.findViewById<View>(R.id.custom_tip_button).performClick()
                val keypad = act.findViewById<GridLayout>(R.id.custom_keypad)
                fun key(label: String): View = keypad.children.single { it.findViewById<TextView>(R.id.key_text).text.toString() == label }
                val decimal = key(".")
                assertEquals(decimalEnabled, decimal.isClickable)
                assertEquals(decimalEnabled, decimal.isFocusable)
                key("1").performClick()
                if (decimalEnabled) decimal.performClick()
                key("2").performClick()
                assertEquals(expectedInput, act.findViewById<TextView>(R.id.custom_amount_display).text.toString())
                val tipField = TipSelectionActivity::class.java.getDeclaredField("selectedTipSats").apply { isAccessible = true }
                assertEquals(if (decimalEnabled) 120L else 12L, tipField.getLong(act))
                if (!decimalEnabled) {
                    assertFalse(act.findViewById<View>(R.id.custom_currency_toggle).isShown)
                    assertTrue(act.findViewById<TextView>(R.id.amount_display).text.contains("125 BUX"))
                }
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }
}
