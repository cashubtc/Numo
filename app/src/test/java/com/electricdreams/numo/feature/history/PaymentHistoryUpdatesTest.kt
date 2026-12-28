package com.electricdreams.numo.feature.history

import android.content.Context
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.model.CheckoutBasket
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Date

/** An update to a sale changes what it is about and leaves every other saved field as it was */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PaymentHistoryUpdatesTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)

    /** A pending sale with every field set, so an update that drops one is caught */
    private val full = PaymentHistoryEntry(
        id = "sale",
        token = "token",
        amount = 11_000,
        date = Date(1_766_518_000_000L),
        rawUnit = "sat",
        rawEntryUnit = "USD",
        enteredAmount = 1_000,
        bitcoinPrice = 100_000.0,
        mintUrl = "https://mint.example",
        paymentRequest = "request",
        rawStatus = PaymentHistoryEntry.STATUS_PENDING,
        paymentType = PaymentHistoryEntry.TYPE_CASHU,
        lightningInvoice = "lnbc1",
        lightningQuoteId = "quote",
        lightningMintUrl = "https://lightning.example",
        arkoorAddress = "ark1",
        arkoorQuoteId = "ark-quote",
        arkoorMintUrl = "https://ark.example",
        formattedAmount = "$10.00",
        nostrNprofile = "nprofile",
        nostrSecretHex = "secret",
        checkoutBasketJson = CheckoutBasket(items = emptyList(), currency = "USD", totalSatoshis = 10_000).toJson(),
        basketId = "basket",
        tipAmountSats = 1_000,
        tipPercentage = 10,
        swapToLightningMintJson = "{\"lightningQuoteId\":\"swap\"}",
        btcPayInvoiceId = "invoice",
        cardPaymentIntentId = "pi_1",
        cardPaymentClientSecret = "pi_1_secret",
        cardPaymentReviewRequired = true,
        cardAmountMinorUnits = 1_100,
        cardCurrency = "usd",
        label = "Table 4",
        bitcoinPriceCurrency = "USD",
        paidAt = Date(1_766_518_060_000L),
        redemptionJson = """{"id":"redemption","mintUrl":"https://mint.example","token":"token","paymentRequest":"creqA"}""",
    )

    @Before
    fun setUp() {
        prefs.edit().clear().commit()
        PaymentsHistoryActivity.ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined
    }

    @Test
    fun `the sale above sets every saved field`() {
        val saved = PaymentHistoryEntry::class.java.declaredFields
            .mapNotNull { it.getAnnotation(SerializedName::class.java)?.value }.toSet()

        assertEquals("Give the new field a value above", saved, fields(full).keySet())
    }

    @Test
    fun `each update keeps the fields it is not about`() {
        assertOnlyChanges("label") { PaymentsHistoryActivity.updateLabel(context, "sale", "Table 5") }
        assertOnlyChanges("status") { PaymentsHistoryActivity.markPaymentExpired(context, "sale") }
        assertOnlyChanges("status") { PaymentsHistoryActivity.markPaymentFailed(context, "sale") }
        assertOnlyChanges("amount", "tipAmountSats", "tipPercentage") {
            PaymentsHistoryActivity.updatePendingWithTipInfo(context, "sale", 2_000, 20, 12_000)
        }
        assertOnlyChanges("nostrNprofile", "nostrSecretHex") {
            PaymentsHistoryActivity.updatePendingWithNostrInfo(context, "sale", "new-secret", "new-profile")
        }
        assertOnlyChanges("lightningInvoice", "lightningQuoteId", "lightningMintUrl") {
            PaymentsHistoryActivity.updatePendingWithLightningInfo(
                context, "sale", "lnbc2", "quote-2", "https://other.example",
            )
        }
        assertOnlyChanges("arkoorAddress", "arkoorQuoteId", "arkoorMintUrl") {
            PaymentsHistoryActivity.updatePendingWithArkoorInfo(
                context, "sale", "ark2", "ark-quote-2", "https://other.example",
            )
        }
        assertOnlyChanges("cardPaymentIntentId", "cardPaymentClientSecret") {
            PaymentsHistoryActivity.updatePendingWithCardPaymentAttempt(context, "sale", "pi_2", "pi_2_secret")
        }
        assertOnlyChanges(
            "token", "status", "paymentType", "paidAt", "cardPaymentReviewRequired", "swapToLightningMintJson",
            "redemptionJson",
        ) {
            PaymentsHistoryActivity.completePendingPayment(
                context, "sale", "", PaymentHistoryEntry.TYPE_LIGHTNING, null,
            )
        }
    }

    @Test
    fun `an unpaid sale expires with its label`() {
        // Without anything that may already have paid it, or still can
        save(
            full.copy(
                cardPaymentReviewRequired = false, arkoorQuoteId = null,
                swapToLightningMintJson = null, redemptionJson = null,
            ),
        )

        val controller = Robolectric.buildActivity(PaymentsHistoryActivity::class.java).setup()

        assertTrue(entry().isExpired())
        assertEquals("Table 4", entry().label)
        assertEquals("invoice", entry().btcPayInvoiceId)
        controller.pause().stop().destroy()
    }

    @Test
    fun `labelling a paid BTCPay sale keeps its invoice ID`() {
        val id = paidThroughBtcPay()

        PaymentsHistoryActivity.updateLabel(context, id, "Table 4")

        assertEquals("invoice-1", entry(id).btcPayInvoiceId)
        assertEquals("Table 4", entry(id).label)
    }

    @Test
    fun `a BTCPay sale whose invoice ID was erased gets it back`() {
        val id = paidThroughBtcPay()
        save(entry(id).copy(btcPayInvoiceId = null, label = "Table 4"))

        assertEquals("invoice-1", entry(id).btcPayInvoiceId)
    }

    @Test
    fun `sales that did not go through BTCPay get no invoice ID`() {
        val sale = PaymentHistoryEntry(
            id = "sale", token = "", amount = 1_000, date = Date(), enteredAmount = 1_000,
            paymentType = PaymentHistoryEntry.TYPE_LIGHTNING, lightningQuoteId = "quote",
        )
        listOf(
            sale.copy(mintUrl = "https://mint.example", lightningMintUrl = "https://mint.example"),
            sale.copy(paymentType = PaymentHistoryEntry.TYPE_CARD, paymentRequest = "pi_1"),
            sale.copy(rawStatus = PaymentHistoryEntry.STATUS_PENDING),
            sale.copy(rawStatus = PaymentHistoryEntry.STATUS_EXPIRED),
            sale.copy(nostrNprofile = "nprofile"),
            sale.copy(lightningQuoteId = null),
        ).forEach { other ->
            save(other)
            assertNull(other.toString(), entry().btcPayInvoiceId)
        }
    }

    @Test
    fun `a paid sale records when the money arrived, beside when it was opened`() {
        val opened = Date(System.currentTimeMillis() - 3_600_000L)
        save(full.copy(date = opened, paidAt = null))
        val before = Date()

        PaymentsHistoryActivity.completePendingPayment(
            context, "sale", "", PaymentHistoryEntry.TYPE_LIGHTNING, "https://mint.example",
        )

        val paidAt = entry().paidAt
        assertNotNull(paidAt)
        assertTrue("$paidAt should not be before $before", paidAt!!.time >= before.time)
        assertEquals(opened, entry().date)
    }

    @Test
    fun `a pending sale keeps the currency of its exchange rate`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 10_000, "sat", 10_000, 95_000.0, null, "10,000 sat", bitcoinPriceCurrency = "EUR",
        )

        assertEquals("EUR", entry(id).bitcoinPriceCurrency)
        assertNull(entry(id).paidAt)
    }

    @Test
    fun `the swap record stays only when the swap paid the sale`() {
        save(full)
        PaymentsHistoryActivity.completePendingPayment(
            context, "sale", "", PaymentHistoryEntry.TYPE_LIGHTNING, "https://mint.example", paidBySwap = true,
        )
        assertEquals("swap", entry().getSwapLightningQuoteId())

        // The swap failed and the customer paid by card instead
        save(full)
        PaymentsHistoryActivity.completePendingPayment(
            context, "sale", "", PaymentHistoryEntry.TYPE_CARD, null, paymentRequest = "pi_1",
        )
        assertNull(entry().getSwapLightningQuoteId())
    }

    @Test
    fun `the request the ecash was sent for stays only when the ecash paid the sale`() {
        save(full)
        PaymentsHistoryActivity.completePendingPayment(
            context, "sale", "token", PaymentHistoryEntry.TYPE_CASHU, "https://mint.example",
        )
        assertEquals("creqA", entry().paymentRequest)

        // The ecash never arrived and the customer paid by card instead
        save(full)
        PaymentsHistoryActivity.completePendingPayment(
            context, "sale", "", PaymentHistoryEntry.TYPE_CARD, null, paymentRequest = "pi_1",
        )
        assertEquals("pi_1", entry().paymentRequest)
    }

    private fun paidThroughBtcPay(): String {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 10_000, "USD", 1_000, 100_000.0, null, "$10.00",
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(context, id, lightningQuoteId = "invoice-1")
        PaymentsHistoryActivity.completePendingPayment(
            context, id, "", PaymentHistoryEntry.TYPE_LIGHTNING, null, btcPayInvoiceId = "invoice-1",
        )
        return id
    }

    private fun assertOnlyChanges(vararg about: String, update: () -> Unit) {
        save(full)
        update()
        val before = fields(full)
        val after = fields(entry())
        val changed = (before.keySet() + after.keySet()).filter { before[it] != after[it] }.toSet()
        assertEquals(about.toSet(), changed)
    }

    private fun save(entry: PaymentHistoryEntry) {
        prefs.edit().putString("history", PaymentHistoryJson.write(listOf(entry))).commit()
    }

    private fun entry(id: String = "sale"): PaymentHistoryEntry =
        requireNotNull(PaymentsHistoryActivity.getPaymentEntryById(context, id))

    private fun fields(entry: PaymentHistoryEntry): JsonObject =
        JsonParser.parseString(PaymentHistoryJson.write(listOf(entry))).asJsonArray.single().asJsonObject
}
