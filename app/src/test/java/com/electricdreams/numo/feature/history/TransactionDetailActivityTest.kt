package com.electricdreams.numo.feature.history

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.electricdreams.numo.R
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.electricdreams.numo.payment.PaymentIntentFactory
import com.electricdreams.numo.ui.adapter.PaymentsHistoryAdapter
import com.electricdreams.numo.ui.components.ConfirmationBottomSheet
import com.electricdreams.numo.ui.components.CopyIconView
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun `one item is a single line at the price charged, with no total repeating it`() {
        // 2 × Cinnamon Bun at $4.25, paid as 10,109 sats
        details(sale(enteredCents = 850, sats = 10_109, basket = cinnamonBuns(quantity = 2))) { activity ->
            assertEquals("$8.50", activity.findViewById<TextView>(R.id.detail_amount).text.toString())
            assertEquals(listOf("2 × | Cinnamon Bun | $4.25 each | $8.50"), itemLines(activity))
            assertEquals(View.GONE, activity.findViewById<View>(R.id.sale_divider).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.sale_sums).visibility)
        }
    }

    @Test
    fun `several items end in a total, and a single one leaves out its unit price`() {
        val basket = basketOf(item("Cashu tee", cents = 3_000), item("Club-Mate", cents = 400, quantity = 2))

        details(sale(enteredCents = 3_800, sats = 45_000, basket = basket)) { activity ->
            assertEquals(
                listOf("1 × | Cashu tee | $30.00", "2 × | Club-Mate | $4.00 each | $8.00"),
                itemLines(activity),
            )
            assertEquals(listOf("Total | $38.00"), sums(activity))
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.sale_divider).visibility)
        }
    }

    @Test
    fun `a tip and what was paid with it follow the items`() {
        // $8.50 plus a 1,000 sat (12%) tip, paid at $80,000
        val sale = sale(
            enteredCents = 850, sats = 11_625, basket = cinnamonBuns(quantity = 2), tipSats = 1_000, tipPercent = 12,
        )

        details(sale) { activity ->
            // The headline and its sats are what the customer paid, the same as the total
            assertEquals("$9.30", textOf(activity, R.id.detail_amount))
            assertEquals("11,625 sat", textOf(activity, R.id.detail_amount_subtitle))
            assertEquals(listOf("Tip (12%) | $0.80", "Total paid | $9.30"), sums(activity))
        }
    }

    @Test
    fun `Activity shows the amount its details open with`() {
        val tipped = sale(enteredCents = 850, sats = 11_625, basket = null, tipSats = 1_000)
        val sales = listOf(
            tipped,
            tipped.copy(tipAmountSats = 0),
            tipped.copy(rawEntryUnit = "sat", enteredAmount = 10_625),
            // No rate to value the tip at
            tipped.copy(bitcoinPrice = null),
            // No tip, so no rate is needed
            tipped.copy(bitcoinPrice = null, tipAmountSats = 0),
            tipped.copy(paymentType = PaymentHistoryEntry.TYPE_CARD, cardAmountMinorUnits = 929, cardCurrency = "usd"),
            tipped.copy(rawUnit = "usd", amount = 950, tipAmountSats = 100),
        )

        assertEquals(
            listOf("$9.30", "$8.50", "11,625 sat", "11,625 sat", "$8.50", "$9.29", "$9.50"),
            sales.map { amountInActivity(it) },
        )
        sales.forEach { sale ->
            details(sale) { activity ->
                assertEquals(amountInActivity(sale), textOf(activity, R.id.detail_amount))
                assertFalse(
                    "sats under sats",
                    textOf(activity, R.id.detail_amount).endsWith("sat") &&
                        activity.findViewById<View>(R.id.detail_amount_subtitle).visibility == View.VISIBLE,
                )
            }
        }
    }

    @Test
    fun `a quick charge with a tip adds up the same way`() {
        details(sale(enteredCents = 850, sats = 11_625, basket = null, tipSats = 1_000)) { activity ->
            assertEquals("Amount", activity.findViewById<TextView>(R.id.items_header).text.toString())
            assertEquals(listOf("Quick charge | $8.50"), itemLines(activity))
            // With no quantity beside it, all of it starts where the payment rows do
            val edge = activity.findViewById<View>(R.id.row_transaction_type).paddingStart
            val sums = activity.findViewById<ViewGroup>(R.id.sale_sums)
            assertEquals(listOf(edge, edge), (0 until sums.childCount).map { sums.getChildAt(it).paddingStart })
            assertEquals(View.GONE, activity.findViewById<View>(R.id.line_quantity).visibility)
            assertEquals(listOf("Tip | $0.80", "Total paid | $9.30"), sums(activity))
        }
    }

    @Test
    fun `a quick charge without a tip has nothing to add up`() {
        details(sale(enteredCents = 850, sats = 10_109, basket = null)) { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.items_header).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.sale_items).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.sale_sums).visibility)
        }
    }

    @Test
    fun `a sale nobody paid has a total, not a total paid`() {
        val sale = sale(
            enteredCents = 850, sats = 11_625, basket = cinnamonBuns(quantity = 2), tipSats = 1_000,
            status = PaymentHistoryEntry.STATUS_EXPIRED,
        )

        details(sale) { activity -> assertEquals("Total | $9.30", sums(activity).last()) }
    }

    @Test
    fun `the sale comes before how it was paid`() {
        details(sale(enteredCents = 850, sats = 10_109, basket = cinnamonBuns(quantity = 2))) { activity ->
            val sums = activity.findViewById<View>(R.id.sale_sums)
            val payment = activity.findViewById<View>(R.id.row_transaction_type)
            val content = sums.parent as ViewGroup
            assertTrue(content.indexOfChild(sums) < content.indexOfChild(payment))
        }
    }

    @Test
    fun `a variation goes under the name, and neither is cut short`() {
        val name = "Cashu tee, organic cotton, heavyweight, with a print on the front and on the back"
        val basket = basketOf(
            item(name, cents = 3_000).copy(variationName = "Long sleeve"),
            item("Club-Mate", cents = 400, quantity = 2).copy(variationName = "Large"),
        )

        details(sale(enteredCents = 3_800, sats = 45_000, basket = basket)) { activity ->
            assertEquals(
                listOf("1 × | $name | Long sleeve | $30.00", "2 × | Club-Mate | Large, $4.00 each | $8.00"),
                itemLines(activity),
            )
            val firstName = activity.findViewById<View>(R.id.sale_items).findViewById<TextView>(R.id.line_name)
            assertNull(firstName.ellipsize)
            assertEquals(Int.MAX_VALUE, firstName.maxLines)
        }
    }

    @Test
    fun `the VAT in a sale follows its total, by rate`() {
        val basket = basketOf(
            item("Cashu tee", cents = 3_000, vatRate = 20), item("NUT sticker pack", cents = 500, vatRate = 10),
        )

        details(sale(enteredCents = 4_150, sats = 49_000, basket = basket)) { activity ->
            assertEquals(
                listOf("1 × | Cashu tee | $36.00", "1 × | NUT sticker pack | $5.50"),
                itemLines(activity),
            )
            assertEquals(
                listOf("Total | $41.50", "Includes 20% VAT | $6.00", "Includes 10% VAT | $0.50"),
                sums(activity),
            )
            // Part of the total, so smaller than the lines that add up to it
            val lines = activity.findViewById<ViewGroup>(R.id.sale_sums)
            fun size(line: Int) = lines.getChildAt(line).findViewById<TextView>(R.id.sum_amount).textSize
            assertTrue(size(1) < size(0))
        }
    }

    @Test
    fun `one item with VAT names the tax without repeating the price as a total`() {
        val basket = basketOf(item("Cashu tee", cents = 3_000, vatRate = 20))

        details(sale(enteredCents = 3_600, sats = 42_000, basket = basket)) { activity ->
            assertEquals(listOf("1 × | Cashu tee | $36.00"), itemLines(activity))
            assertEquals(listOf("Includes 20% VAT | $6.00"), sums(activity))
        }
    }

    @Test
    fun `a basket priced both ways adds up in sats, with each price kept under its item`() {
        val basket = basketOf(
            item("Cashu tee", cents = 3_000), item("Club-Mate", cents = 400, quantity = 2),
            item("Cashu tote", sats = 7_000, quantity = 3),
        )
        val sale = sale(enteredCents = 0, sats = 57_451, basket = basket).copy(rawEntryUnit = "sat")

        details(sale) { activity ->
            assertEquals(
                listOf(
                    "1 × | Cashu tee | $30.00 | 28,777 sat",
                    "2 × | Club-Mate | $4.00 each | 7,674 sat",
                    "3 × | Cashu tote | 7,000 sat each | 21,000 sat",
                ),
                itemLines(activity),
            )
            assertEquals(listOf("Total | 57,451 sat"), sums(activity))
        }
    }

    @Test
    fun `items sharing out an uneven amount still add up to the sat`() {
        // 1,000 sats over three equal prices, and a tip that isn't part of any item
        val basket = basketOf(
            item("A", cents = 100), item("B", cents = 100), item("Sats", sats = 500), item("C", cents = 100),
        )
        val sale = sale(enteredCents = 0, sats = 1_650, basket = basket, tipSats = 150).copy(rawEntryUnit = "sat")

        details(sale) { activity ->
            assertEquals(
                listOf("333 sat", "334 sat", "500 sat", "333 sat"),
                itemLines(activity).map { it.substringAfterLast(" | ") },
            )
            assertEquals(listOf("Tip | 150 sat", "Total paid | 1,650 sat"), sums(activity))
        }
    }

    @Test
    fun `a basket worth more than the sale keeps the prices as they were entered`() {
        // Nothing left to share out: a basket edited since, or saved wrong
        val basket = basketOf(item("Club-Mate", cents = 400), item("Cashu tote", sats = 20_000))
        val sale = sale(enteredCents = 0, sats = 15_000, basket = basket).copy(rawEntryUnit = "sat")

        details(sale) { activity ->
            assertEquals(listOf("1 × | Club-Mate | $4.00", "1 × | Cashu tote | 20,000 sat"), itemLines(activity))
        }
    }

    @Test
    fun `items priced in sats add up in sats, tip included`() {
        val basket = basketOf(item("Cashu tote", sats = 20_000), item("Club-Mate", sats = 5_000))
        val sale = sale(enteredCents = 0, sats = 27_500, basket = basket, tipSats = 2_500, tipPercent = 10)
            .copy(rawEntryUnit = "sat")

        details(sale) { activity ->
            assertEquals(listOf("Tip (10%) | 2,500 sat", "Total paid | 27,500 sat"), sums(activity))
        }
    }

    @Test
    fun `a card sale's total is exactly what Stripe charged`() {
        // Converted at the sale's rate the tip rounds to $0.79, but the card was charged $9.30
        val sale = sale(
            enteredCents = 850, sats = 11_615, basket = cinnamonBuns(quantity = 2), tipSats = 990, tipPercent = 9,
        ).copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD, paymentRequest = "pi_1",
            cardAmountMinorUnits = 930, cardCurrency = "usd",
        )

        details(sale) { activity -> assertEquals("Total paid | $9.30", sums(activity).last()) }
    }

    @Test
    fun `a BTCPay sale shows its invoice ID instead of an unknown mint`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = null)
            .copy(mintUrl = null, btcPayInvoiceId = "8fK2mQz5Lw7RtYvN3xPbAd")

        details(sale) { activity ->
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_btcpay_invoice).visibility)
            assertEquals(
                "8fK2mQz5Lw7RtYvN3xPbAd",
                activity.findViewById<TextView>(R.id.detail_btcpay_invoice).text.toString(),
            )
            assertEquals(View.GONE, activity.findViewById<View>(R.id.row_mint).visibility)

        }
    }

    @Test
    fun `tapping anywhere on a row copies it, and only its own icon shows a check`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, btcPayInvoiceId = "8fK2mQz5Lw7RtYvN3xPbAd",
            lightningInvoice = "lnbc8500n1p5example",
        )

        details(sale) { activity ->
            val btcPayIcon = activity.findViewById<CopyIconView>(R.id.icon_copy_btcpay_invoice)
            val invoiceIcon = activity.findViewById<CopyIconView>(R.id.icon_copy_invoice)
            assertEquals("Lightning invoice", textOf(activity, R.id.detail_invoice_label))

            activity.findViewById<View>(R.id.row_btcpay_invoice).performClick()
            assertEquals("8fK2mQz5Lw7RtYvN3xPbAd", copied(activity))
            assertTrue(btcPayIcon.isConfirming)
            assertFalse(invoiceIcon.isConfirming)

            activity.findViewById<View>(R.id.row_invoice).performClick()
            assertEquals("lnbc8500n1p5example", copied(activity))
            assertTrue(invoiceIcon.isConfirming)
        }
    }

    @Test
    fun `a withdrawal's destination copies from its whole row`() {
        val withdrawal = WithdrawHistoryEntry(
            mintUrl = "https://mint.example.com", amountSats = 20_000, feeSats = 2, status = "completed",
            destination = "shop@wallet.com", destinationType = "manual_address",
        )

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, withdrawal),
        ).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<View>(R.id.row_sent_to).performClick()
                assertEquals("shop@wallet.com", copied(activity))
                assertTrue(activity.findViewById<CopyIconView>(R.id.icon_copy_destination).isConfirming)
            }
        }
    }

    @Test
    fun `the copy icon is the only icon in the payment rows`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, lightningInvoice = "lnbc8500n1p5example",
        )

        details(sale) { activity ->
            listOf(R.id.row_transaction_type, R.id.row_exchange_rate, R.id.row_mint).forEach { id ->
                val row = activity.findViewById<View>(id)
                assertEquals(View.VISIBLE, row.visibility)
                assertFalse(row.isClickable)
                assertEquals(emptyList<ImageView>(), images(row))
            }
            val rowsThatCopy = mapOf(
                R.id.row_sent_to to R.id.icon_copy_destination,
                R.id.row_btcpay_invoice to R.id.icon_copy_btcpay_invoice,
                R.id.row_invoice to R.id.icon_copy_invoice,
            )
            rowsThatCopy.forEach { (rowId, iconId) ->
                val row = activity.findViewById<View>(rowId)
                assertTrue(row.isClickable)
                assertEquals(images(row.findViewById(iconId)), images(row))
            }
        }
    }

    @Test
    fun `an ID that fits is whole, and a long one keeps its start and end`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = null)
        val stripeId = "pi_3QxYz8LkdIwHu7ix0vB2mN4T"

        details(sale.copy(paymentType = PaymentHistoryEntry.TYPE_CARD, paymentRequest = stripeId)) { activity ->
            assertEquals(stripeId, textOf(activity, R.id.detail_invoice_value))
        }
        val invoice = "lnbc437000n1p5" + "qpzry9x8gf2tvdw0".repeat(16) + "ce6mua7lrqwzqf"
        details(sale.copy(paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, lightningInvoice = invoice)) { activity ->
            assertEquals("lnbc437000n1p5…ce6mua7lrqwzqf", textOf(activity, R.id.detail_invoice_value))
            // What it copies is never shortened
            activity.findViewById<View>(R.id.row_invoice).performClick()
            assertEquals(invoice, copied(activity))
        }
    }

    @Test
    fun `a card sale priced in fiat shows no sats and no exchange rate`() {
        val cardSale = sale(enteredCents = 850, sats = 10_109, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD, cardAmountMinorUnits = 850, cardCurrency = "usd",
        )
        details(cardSale) { activity ->
            assertEquals("$8.50", textOf(activity, R.id.detail_amount))
            assertEquals(View.GONE, activity.findViewById<View>(R.id.detail_amount_subtitle).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.row_exchange_rate).visibility)
        }
        // Priced in sats, the rate is what set the amount the card was charged
        val pricedInSats = cardSale.copy(rawEntryUnit = "sat", enteredAmount = 10_109)
        details(pricedInSats) { activity ->
            assertEquals("$8.50", textOf(activity, R.id.detail_amount))
            assertEquals("10,109 sat", textOf(activity, R.id.detail_amount_subtitle))
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_exchange_rate).visibility)
        }
    }

    @Test
    fun `a label is under the date, and tapping it changes it`() {
        val sale = sale(enteredCents = 850, sats = 10_109, basket = null)

        details(sale) { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.detail_label_value).visibility)
        }
        details(sale.copy(label = "Table 4")) { activity ->
            val label = activity.findViewById<TextView>(R.id.detail_label_value)
            val content = label.parent as ViewGroup
            assertEquals("Table 4", label.text.toString())
            assertTrue(content.indexOfChild(label) < content.indexOfChild(activity.findViewById(R.id.payment_header)))

            label.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.supportFragmentManager.fragments.isNotEmpty())
        }
    }

    @Test
    fun `Print receipt stays in place while the sale scrolls`() {
        details(sale(enteredCents = 850, sats = 10_109, basket = null)) { activity ->
            val scroll = activity.findViewById<ViewGroup>(R.id.detail_scroll)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btn_print_receipt).visibility)
            assertNull(scroll.findViewById<View>(R.id.btn_print_receipt))
        }
    }

    @Test
    fun `an expired sale is gray, with no rate and no header over nothing`() {
        val expired = sale(
            enteredCents = 1_225, sats = 14_570, basket = null, status = PaymentHistoryEntry.STATUS_EXPIRED,
        )
        details(expired) { activity ->
            assertEquals(
                activity.getColor(R.color.color_text_secondary),
                activity.findViewById<TextView>(R.id.detail_amount).currentTextColor,
            )
            assertEquals(View.GONE, activity.findViewById<View>(R.id.row_exchange_rate).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.payment_header).visibility)
        }
        details(expired.copy(lightningInvoice = "lnbc12250n1p5example")) { activity ->
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.payment_header).visibility)
        }
    }

    @Test
    fun `other sales show no BTCPay invoice`() {
        details(sale(enteredCents = 850, sats = 10_109, basket = null)) { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.row_btcpay_invoice).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_mint).visibility)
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
                assertEquals(View.GONE, activity.findViewById<View>(R.id.row_mint).visibility)
            }
        }
    }

    @Test
    fun `a settled card payment without a mint hides the Mint row`() {
        val cardSale = sale(enteredCents = 1_250, sats = 14_570, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            mintUrl = null,
            paymentRequest = "pi_card_no_mint",
            cardAmountMinorUnits = 1_250,
            cardCurrency = "usd",
        )

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, cardSale),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.row_mint).visibility)
                assertEquals(
                    activity.getString(R.string.transaction_detail_payment_type_card_value),
                    activity.findViewById<TextView>(R.id.detail_payment_type).text.toString(),
                )
            }
        }
    }

    @Test
    fun `a settled cashu payment without a mint still shows Mint Unknown`() {
        val cashuSale = sale(enteredCents = 850, sats = 10_109, basket = null).copy(
            paymentType = PaymentHistoryEntry.TYPE_CASHU,
            mintUrl = null,
        )

        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, cashuSale),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.row_mint).visibility)
                assertEquals(
                    activity.getString(R.string.transaction_detail_mint_unknown),
                    activity.findViewById<TextView>(R.id.detail_mint_url).text.toString(),
                )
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
                assertEquals(View.GONE, activity.findViewById<View>(R.id.sale_sums).visibility)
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

    private fun cinnamonBuns(quantity: Int) = basketOf(item("Cinnamon Bun", cents = 425, quantity = quantity))

    private fun basketOf(vararg items: CheckoutBasketItem) = CheckoutBasket(
        items = items.toList(),
        currency = "USD",
        bitcoinPrice = 84_079.72,
        totalSatoshis = 10_109,
    )

    private fun item(name: String, cents: Long = 0, sats: Long = 0, quantity: Int = 1, vatRate: Int = 0) =
        CheckoutBasketItem(
            itemId = name,
            uuid = name,
            name = name,
            quantity = quantity,
            priceType = if (sats > 0) "SATS" else "FIAT",
            netPriceCents = cents,
            priceSats = sats,
            priceCurrency = "USD",
            vatEnabled = vatRate > 0,
            vatRate = vatRate,
        )

    private fun details(entry: PaymentHistoryEntry, check: (TransactionDetailActivity) -> Unit) {
        ActivityScenario.launch<TransactionDetailActivity>(
            PaymentIntentFactory.createTransactionDetailIntent(context, entry),
        ).use { scenario -> scenario.onActivity(check) }
    }

    private fun amountInActivity(entry: PaymentHistoryEntry): String {
        val adapter = PaymentsHistoryAdapter().apply { setEntries(listOf(entry)) }
        val parent = LinearLayout(ContextThemeWrapper(context, R.style.Theme_Numo))
        // Position 0 is the month header
        val row = adapter.onCreateViewHolder(parent, adapter.getItemViewType(1))
        adapter.onBindViewHolder(row, 1)
        return row.itemView.findViewById<TextView>(R.id.amount_text).text.toString()
    }

    private fun textOf(activity: TransactionDetailActivity, id: Int): String =
        activity.findViewById<TextView>(id).text.toString()

    private fun copied(activity: TransactionDetailActivity): String {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return clipboard.primaryClip?.getItemAt(0)?.text.toString()
    }

    private fun images(view: View): List<ImageView> = when (view) {
        is ImageView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { images(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun itemLines(activity: TransactionDetailActivity) = linesIn(activity.findViewById(R.id.sale_items))

    private fun sums(activity: TransactionDetailActivity) = linesIn(activity.findViewById(R.id.sale_sums))

    /** Each line as its visible texts, left to right */
    private fun linesIn(parent: ViewGroup): List<String> = (0 until parent.childCount).map { index ->
        texts(parent.getChildAt(index)).joinToString(" | ")
    }

    private fun texts(view: View): List<String> = when {
        view.visibility != View.VISIBLE -> emptyList()
        view is TextView -> listOf(view.text.toString()).filter { it.isNotEmpty() }
        view is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun saveHistory(vararg entries: PaymentHistoryEntry) {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", Gson().toJson(entries.toList()))
            .commit()
    }
}
