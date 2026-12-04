package com.electricdreams.numo.feature.history

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.core.model.UnitAmountFormatter
import com.electricdreams.numo.core.model.UnitId
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.electricdreams.numo.ui.components.ConfirmationBottomSheet
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TransactionDetailActivityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `a sale keyed in dollars totals what was charged, not its sats`() {
        // 2 × Cinnamon Bun at $4.25, paid as 10,109 sats
        val sale = sale(enteredCents = 850, sats = 10_109, basket = cinnamonBuns(quantity = 2))

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, sale),
        ).use { scenario ->
            scenario.onActivity { activity ->
                val headline = activity.findViewById<TextView>(R.id.detail_amount).text.toString()
                val total = activity.findViewById<TextView>(R.id.final_total_value).text.toString()
                assertEquals("$8.50", headline)
                assertEquals(headline, total)
            }
        }
    }

    @Test
    fun `a basket with nothing itemised shows its total without an empty band above it`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = cinnamonBuns(quantity = 2))

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, sale),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.totals_divider).visibility)
                assertEquals(
                    View.GONE,
                    activity.findViewById<View>(R.id.vat_breakdown_container).visibility,
                )
            }
        }
    }

    @Test
    fun `a tip shows on its own row, apart from the sale`() {
        // $8.50 sale plus a 1,000 sat (12%) tip, paid at $80,000
        val sale = sale(enteredCents = 850, sats = 11_000, basket = null, tipSats = 1_000, tipPercent = 12)

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, sale),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("$8.50", activity.findViewById<TextView>(R.id.detail_amount).text.toString())
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_tip).visibility)
                assertEquals("$0.80 · 12%", activity.findViewById<TextView>(R.id.detail_tip).text.toString())
            }
        }
    }

    @Test
    fun `a card payment shows its Stripe intent and exact charge metadata`() {
        val sale = sale(enteredCents = 1_250, sats = 14_570, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            paymentRequest = "pi_card_detail",
            lightningInvoice = "lnbc1unused",
            cardAmountMinorUnits = 1_250,
            cardCurrency = "usd",
        )
        val intent = PaymentIntentFactory.createTransactionDetailIntent(context, sale)
        assertEquals(
            1_250L,
            intent.getLongExtra(TransactionDetailActivity.EXTRA_TRANSACTION_CARD_AMOUNT_MINOR_UNITS, 0),
        )

        ActivityScenario.launch<TransactionDetailActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(
                    activity.getString(R.string.transaction_detail_transaction_id_label),
                    activity.findViewById<TextView>(R.id.detail_invoice_label).text.toString(),
                )
                assertEquals(
                    "pi_card_detail",
                    activity.findViewById<TextView>(R.id.detail_invoice_value).text.toString(),
                )
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_invoice).visibility)
            }
        }
    }

    @Test
    fun `an expired payment says so and offers no receipt`() {
        val expired = sale(
            enteredCents = 1_225, sats = 14_570, basket = null,
            status = PaymentHistoryEntry.STATUS_EXPIRED,
        )

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, expired),
        ).use { scenario ->
            scenario.onActivity { activity ->
                val status = activity.findViewById<TextView>(R.id.detail_status)
                assertEquals(View.VISIBLE, status.visibility)
                assertEquals(activity.getString(R.string.history_row_status_expired), status.text.toString())
                assertEquals(View.GONE, activity.findViewById<View>(R.id.btn_print_receipt).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.row_tip).visibility)
                // It was never received, so it has no payment type to name
                assertEquals(View.GONE, activity.findViewById<View>(R.id.row_transaction_type).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.row_mint).visibility)
            }
        }
    }

    @Test
    fun `deleting a sale removes it from history wherever details were opened from`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = cinnamonBuns(quantity = 2))
        val kept = sale(enteredCents = 375, sats = 4_460, basket = null)
        saveHistory(sale, kept)

        // Opened as Sales, the payment screen and the basket archive open it: no result is read
        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, sale),
        ).use { scenario ->
            // The overflow's Delete item; Robolectric can't reach into an AppCompat PopupMenu
            scenario.onActivity { activity ->
                TransactionDetailActivity::class.java.getDeclaredMethod("showDeleteConfirmation")
                    .apply { isAccessible = true }
                    .invoke(activity)
            }
            shadowOf(Looper.getMainLooper()).idle()
            scenario.onActivity { activity ->
                confirmationSheet(activity).requireView()
                    .findViewById<View>(R.id.confirm_button).performClick()
                assertTrue(activity.isFinishing)
            }
        }

        assertEquals(
            listOf(kept.id),
            PaymentsHistoryActivity.getPaymentHistory(context).map { it.id },
        )
    }

    @Test
    fun `custom receipt separates amount from issuer and legacy yen payments retain precision`() {
        val issuer = "https://merchant-loyalty-rewards.example"
        val customBasket = CheckoutBasket(
            items = listOf(CheckoutBasketItem(
                itemId = "coffee", uuid = "coffee", name = "Coffee", quantity = 2, priceType = "FIAT",
                netPriceCents = 0, priceSats = 0, priceCurrency = "POINTS", vatEnabled = false, vatRate = 0,
                priceUnit = "points", netPriceAtomic = 25, grossPriceAtomic = 25, priceIssuerScope = issuer,
            )),
            currency = "EUR", totalSatoshis = 50,
            chargeUnit = "points", chargeAmountAtomic = 50, chargeIssuerScope = issuer,
        )
        val customIntent = Intent(context, TransactionDetailActivity::class.java)
            .putExtra(TransactionDetailActivity.EXTRA_CHECKOUT_BASKET_JSON, customBasket.toJson())
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_AMOUNT, 50L)
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_UNIT, "points")
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ISSUER_SCOPE, issuer)
        ActivityScenario.launch<TransactionDetailActivity>(customIntent).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("50 POINTS", activity.findViewById<TextView>(R.id.detail_amount).text.toString())
                val subtitle = activity.findViewById<TextView>(R.id.detail_mint_url)
                assertEquals("merchant-loyalty-rewards.example", subtitle.text.toString())
                assertEquals(View.VISIBLE, subtitle.visibility)
                assertEquals("50 POINTS · merchant-loyalty-rewards.example", activity.findViewById<TextView>(R.id.item_total).text.toString())
                assertEquals("25 POINTS · merchant-loyalty-rewards.example each", activity.findViewById<TextView>(R.id.item_unit_price).text.toString())
            }
        }

        val yenBasket = CheckoutBasket(
            items = listOf(CheckoutBasketItem(
                itemId = "coffee", uuid = "coffee", name = "Coffee", quantity = 1, priceType = "FIAT",
                netPriceCents = 100_000, priceSats = 0, priceCurrency = "JPY", vatEnabled = false, vatRate = 0,
            )),
            currency = "JPY", totalSatoshis = 1_000,
        )
        val directYen = Intent(context, TransactionDetailActivity::class.java)
            .putExtra(TransactionDetailActivity.EXTRA_CHECKOUT_BASKET_JSON, yenBasket.toJson())
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_UNIT, "jpy")
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_AMOUNT, 1_000L)
        ActivityScenario.launch<TransactionDetailActivity>(directYen).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(
                    UnitAmountFormatter.formatAtomic(1_000, UnitId.of("jpy")),
                    activity.findViewById<TextView>(R.id.final_total_value).text.toString(),
                )
            }
        }

        val satYen = Intent(context, TransactionDetailActivity::class.java)
            .putExtra(TransactionDetailActivity.EXTRA_CHECKOUT_BASKET_JSON, yenBasket.toJson())
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_UNIT, "sat")
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_AMOUNT, 10_000L)
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ENTRY_UNIT, "JPY")
            .putExtra(TransactionDetailActivity.EXTRA_TRANSACTION_ENTERED_AMOUNT, 100_000L)
        ActivityScenario.launch<TransactionDetailActivity>(satYen).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(Amount(100_000, Amount.Currency.JPY).toString(), activity.findViewById<TextView>(R.id.final_total_value).text.toString())
                assertEquals("≈ " + Amount(10_000, Amount.Currency.BTC), activity.findViewById<TextView>(R.id.sats_equivalent).text.toString())
            }
        }
    }

    private fun confirmationSheet(activity: AppCompatActivity): ConfirmationBottomSheet =
        activity.supportFragmentManager.fragments.filterIsInstance<ConfirmationBottomSheet>().single()

    private fun sale(
        enteredCents: Long,
        sats: Long,
        basket: CheckoutBasket?,
        tipSats: Long = 0,
        tipPercent: Int = 0,
        status: String = PaymentHistoryEntry.STATUS_COMPLETED,
    ) = PaymentHistoryEntry(
        token = "",
        amount = sats,
        date = Date(),
        rawUnit = "sat",
        rawEntryUnit = "USD",
        enteredAmount = enteredCents,
        bitcoinPrice = if (tipSats > 0) 80_000.0 else 84_079.72,
        // A payment only learns its mint and type once it settles
        mintUrl = if (status == PaymentHistoryEntry.STATUS_COMPLETED) "https://mint.example.com" else null,
        paymentRequest = null,
        rawStatus = status,
        paymentType = if (status == PaymentHistoryEntry.STATUS_COMPLETED) PaymentHistoryEntry.TYPE_CASHU else null,
        checkoutBasketJson = basket?.toJson(),
        tipAmountSats = tipSats,
        tipPercentage = tipPercent,
    )

    private fun cinnamonBuns(quantity: Int) = CheckoutBasket(
        items = listOf(
            CheckoutBasketItem(
                itemId = "bun",
                uuid = "bun-uuid",
                name = "Cinnamon Bun",
                quantity = quantity,
                priceType = "FIAT",
                netPriceCents = 425,
                priceSats = 0,
                priceCurrency = "USD",
                vatEnabled = false,
                vatRate = 0,
            ),
        ),
        currency = "USD",
        bitcoinPrice = 84_079.72,
        totalSatoshis = 10_109,
    )

    private fun saveHistory(vararg entries: PaymentHistoryEntry) {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", Gson().toJson(entries.toList()))
            .commit()
    }
}
