package com.electricdreams.numo.feature.history

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.core.util.SavedBasketManager
import com.electricdreams.numo.payment.PaymentIntentFactory
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Date

/** A saved basket keeps its prices without their currency, so its sale has to say which it was */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SavedBasketCurrencyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var basketId: String

    @Before
    fun setUp() {
        CurrencyManager.getInstance(context).setPreferredCurrency("USD")
        val basket = BasketManager.getInstance()
        basket.clearBasket()
        basket.addItem(Item(id = "tee", name = "Cashu tee", price = 30.0), 1)
        basket.addItem(Item(id = "mate", name = "Club-Mate", price = 4.0), 2)
        basketId = SavedBasketManager.getInstance(context).saveCurrentBasket("Table 4", basket).id
        basket.clearBasket()
    }

    @After
    fun tearDown() {
        SavedBasketManager.getInstance(context).deleteBasket(basketId)
        CurrencyManager.getInstance(context).setPreferredCurrency("USD")
    }

    @Test
    fun `items stay in the currency they were sold in when the shop changes its own`() {
        CurrencyManager.getInstance(context).setPreferredCurrency("EUR")

        val texts = textsInDetails(sale(entryUnit = "USD", enteredAmount = 3_800))

        assertTrue("$texts", texts.any { it == "$30.00" } && texts.any { it == "$8.00" })
        assertTrue("$texts", texts.none { "€" in it })
    }

    @Test
    fun `a sale charged in sats takes the currency from its checkout`() {
        val checkout = CheckoutBasket(items = emptyList(), currency = "USD", totalSatoshis = 36_451)
        CurrencyManager.getInstance(context).setPreferredCurrency("EUR")

        val texts = textsInDetails(
            sale(entryUnit = "sat", enteredAmount = 36_451).copy(
                bitcoinPrice = null, checkoutBasketJson = checkout.toJson(),
            ),
        )

        assertTrue("$texts", texts.any { "$30.00" in it })
        assertTrue("$texts", texts.none { "€" in it })
    }

    private fun sale(entryUnit: String, enteredAmount: Long) = PaymentHistoryEntry(
        token = "",
        amount = 36_451,
        date = Date(),
        rawUnit = "sat",
        rawEntryUnit = entryUnit,
        enteredAmount = enteredAmount,
        bitcoinPrice = 104_250.0,
        paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
        basketId = basketId,
    )

    private fun textsInDetails(entry: PaymentHistoryEntry): List<String> {
        var texts = emptyList<String>()
        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, entry),
        ).use { scenario -> scenario.onActivity { texts = visibleTexts(it.findViewById(android.R.id.content)) } }
        return texts
    }

    private fun visibleTexts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view.text.toString())
        view is ViewGroup -> (0 until view.childCount).flatMap { visibleTexts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
