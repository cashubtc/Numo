package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.accounting.LedgerAccount.BitcoinReceived
import com.electricdreams.numo.core.accounting.LedgerAccount.CardClearing
import com.electricdreams.numo.core.accounting.LedgerAccount.OutputVat
import com.electricdreams.numo.core.accounting.LedgerAccount.Rounding
import com.electricdreams.numo.core.accounting.LedgerAccount.Sales
import com.electricdreams.numo.core.accounting.LedgerAccount.SalesWithoutVatDetails
import com.electricdreams.numo.core.accounting.LedgerAccount.Tips
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerBuilderTest {

    private val london: TimeZone = TimeZone.getTimeZone("Europe/London")

    /** 50,000.00 for one bitcoin makes 1,000 sats worth 0.50 */
    private val price = 50_000.0

    private fun utc(text: String): Date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(text) ?: error(text)

    /** A typed amount paid in bitcoin, in hundredths of [currency]. */
    private fun fiatSale(
        id: String,
        amount: Long,
        tip: Long = 0,
        at: String = "2026-03-10 12:00",
        currency: String = "GBP",
        items: List<CheckoutBasketItem> = emptyList(),
        status: String = PaymentHistoryEntry.STATUS_COMPLETED,
    ) = PaymentHistoryEntry(
        id = id,
        token = "",
        amount = (amount + tip) * 20,
        date = utc(at),
        rawEntryUnit = currency,
        enteredAmount = amount,
        bitcoinPrice = price,
        bitcoinPriceCurrency = currency,
        rawStatus = status,
        paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
        tipAmountSats = tip * 20,
        checkoutBasketJson = basket(items, currency),
    )

    /** An amount paid and entered in sats. */
    private fun satsSale(
        id: String,
        sats: Long,
        items: List<CheckoutBasketItem> = emptyList(),
        currency: String = "GBP",
    ) = fiatSale(id, 0).copy(
        amount = sats,
        rawEntryUnit = "sat",
        enteredAmount = sats,
        bitcoinPriceCurrency = currency,
        checkoutBasketJson = basket(items, currency),
    )

    private fun PaymentHistoryEntry.byCard(charged: Long, currency: String) = copy(
        paymentType = PaymentHistoryEntry.TYPE_CARD,
        cardAmountMinorUnits = charged,
        cardCurrency = currency,
    )

    private fun basket(items: List<CheckoutBasketItem>, currency: String): String? =
        items.takeIf { it.isNotEmpty() }?.let {
            CheckoutBasket(
                items = it, currency = currency, bitcoinPrice = price, totalSatoshis = 1,
            ).toJson()
        }

    private fun item(net: Long, vat: Int = 0, quantity: Int = 1, sats: Long = 0) =
        CheckoutBasketItem(
            itemId = "", uuid = "", name = "Item", quantity = quantity,
            priceType = if (sats > 0) "SATS" else "FIAT", netPriceCents = net, priceSats = sats,
            priceCurrency = "GBP", vatEnabled = vat > 0, vatRate = vat,
        )

    private fun build(vararg sales: PaymentHistoryEntry, currency: String? = null) =
        LedgerBuilder.build(sales.toList(), currency, london)

    private fun Ledger.lines(): Map<LedgerAccount, Long> =
        entries.single().lines.associate { it.account to it.amount }

    private fun Ledger.reasons() = leftOut.associate { it.id to it.reason }

    @Test
    fun `splits sales and VAT at 25, 12 and 6 percent`() {
        val sale = fiatSale(
            "sale", 12_500 + 11_200 + 10_600,
            items = listOf(item(10_000, 25), item(10_000, 12), item(10_000, 6)),
        )

        assertEquals(
            mapOf(
                BitcoinReceived to 34_300L,
                Sales(25) to -10_000L, Sales(12) to -10_000L, Sales(6) to -10_000L,
                OutputVat(25) to -2_500L, OutputVat(12) to -1_200L, OutputVat(6) to -600L,
            ),
            build(sale).lines(),
        )
    }

    @Test
    fun `a tip has its own line and is received once`() {
        assertEquals(
            mapOf(BitcoinReceived to 1_100L, SalesWithoutVatDetails to -1_000L, Tips to -100L),
            build(fiatSale("sale", 1_000, tip = 100)).lines(),
        )
    }

    @Test
    fun `card and bitcoin are received in different accounts`() {
        val ledger = build(
            fiatSale("bitcoin", 1_000),
            // The charge is the total; the sats on a card sale say nothing about it
            fiatSale("card", 2_000, tip = 200).byCard(2_200, "gbp"),
        )

        assertEquals(
            mapOf(
                BitcoinReceived to 1_000L, CardClearing to 2_200L,
                SalesWithoutVatDetails to -3_000L, Tips to -200L,
            ),
            ledger.lines(),
        )
        assertEquals(2, ledger.saleCount)
    }

    @Test
    fun `a card sale in sats books its share of the charge as a tip`() {
        val sale = satsSale("sale", 22_000).copy(tipAmountSats = 2_000).byCard(1_144, "gbp")

        assertEquals(
            mapOf(CardClearing to 1_144L, SalesWithoutVatDetails to -1_040L, Tips to -104L),
            build(sale).lines(),
        )
    }

    @Test
    fun `an item priced in sats is valued at the sale's own rate`() {
        val sale = satsSale("sale", 44_000, listOf(item(1_000, 20), item(0, sats = 20_000)))

        assertEquals(
            mapOf(
                BitcoinReceived to 2_200L, Sales(20) to -1_000L,
                SalesWithoutVatDetails to -1_000L, OutputVat(20) to -200L,
            ),
            build(sale).lines(),
        )
    }

    @Test
    fun `a sale with a sats item that has VAT on is left out`() {
        val ledger = build(
            satsSale("vat", 20_000, listOf(item(0, vat = 20, sats = 20_000))),
            satsSale("plain", 20_000, listOf(item(0, sats = 20_000))),
        )

        assertEquals(mapOf("vat" to LeftOutReason.SATS_ITEM_WITH_VAT), ledger.reasons())
        assertEquals(1_000L, ledger.totalOf(BitcoinReceived))
    }

    @Test
    fun `cents lost by rounding each piece go to rounding`() {
        // 10 pieces of 1.99 and 25% VAT cost 24.87 at checkout, and 24.80 piece by piece
        val sale = fiatSale("sale", 2_487, items = listOf(item(199, 25, quantity = 10)))

        assertEquals(
            mapOf(
                BitcoinReceived to 2_487L, Sales(25) to -1_990L, OutputVat(25) to -490L,
                Rounding to -7L,
            ),
            build(sale).lines(),
        )
    }

    @Test
    fun `items that don't explain the amount are left out, not rounded`() {
        assertEquals(
            mapOf("sale" to LeftOutReason.ITEMS_DONT_MATCH),
            build(fiatSale("sale", 5_000, items = listOf(item(1_000)))).reasons(),
        )
    }

    @Test
    fun `damaged items leave out one sale, not the export`() {
        val ledger = build(
            fiatSale("text", 1_000).copy(checkoutBasketJson = "not json"),
            fiatSale("empty", 1_000).copy(checkoutBasketJson = "{}"),
            fiatSale("good", 1_000),
        )

        assertEquals(setOf("text", "empty"), ledger.reasons().keys)
        assertEquals(1, ledger.saleCount)
    }

    @Test
    fun `sales that can't be valued are left out with the reason`() {
        val ledger = build(
            satsSale("no price", 1_000).copy(bitcoinPrice = null),
            satsSale("which currency", 1_000).copy(bitcoinPriceCurrency = null),
            fiatSale("tip at another rate", 1_000, tip = 100).copy(bitcoinPriceCurrency = "EUR"),
            fiatSale("old card", 1_000).copy(paymentType = PaymentHistoryEntry.TYPE_CARD),
            fiatSale("mint unit", 1_000).copy(rawUnit = "usd"),
        )

        assertEquals(
            mapOf(
                "no price" to LeftOutReason.NO_PRICE,
                "which currency" to LeftOutReason.UNKNOWN_CURRENCY,
                "tip at another rate" to LeftOutReason.UNKNOWN_CURRENCY,
                "old card" to LeftOutReason.NO_CARD_AMOUNT,
                "mint unit" to LeftOutReason.CUSTOM_UNIT,
            ),
            ledger.reasons(),
        )
        assertTrue(ledger.entries.isEmpty())
    }

    @Test
    fun `only paid sales are booked, and unpaid ones aren't listed as left out`() {
        val ledger = build(
            fiatSale("paid", 1_000),
            fiatSale("pending", 1_000, status = PaymentHistoryEntry.STATUS_PENDING),
            fiatSale("failed", 1_000, status = PaymentHistoryEntry.STATUS_FAILED),
            fiatSale("expired", 1_000, status = PaymentHistoryEntry.STATUS_EXPIRED),
            fiatSale("cancelled", 1_000, status = PaymentHistoryEntry.STATUS_CANCELLED),
        )

        assertEquals(1, ledger.saleCount)
        assertTrue(ledger.leftOut.isEmpty())
    }

    @Test
    fun `one currency per file, and the other is listed`() {
        val sales = arrayOf(
            fiatSale("a", 1_000), fiatSale("b", 1_000), fiatSale("euro", 700, currency = "EUR"),
        )

        val pounds = build(*sales)
        assertEquals("GBP", pounds.currency)
        assertEquals(2_000L, pounds.totalOf(BitcoinReceived))
        assertEquals("EUR", pounds.leftOut.single().currency)

        val euros = build(*sales, currency = "EUR")
        assertEquals(700L, euros.totalOf(BitcoinReceived))
        assertEquals(2, euros.leftOut.size)
    }

    @Test
    fun `each month is one journal, on the shop's clock`() {
        val ledger = LedgerBuilder.build(
            listOf(
                // Newest first, as the history is saved. London is an hour ahead from 29 March.
                fiatSale("april", 1_000, at = "2026-03-31 23:00"),
                fiatSale("march", 100, at = "2026-03-31 22:59"),
                fiatSale("february", 10, at = "2026-02-28 23:59"),
                fiatSale("february too", 1, at = "2026-02-03 12:00"),
            ),
            null, london,
        )

        assertEquals(
            listOf("2026-02" to 11L, "2026-03" to 100L, "2026-04" to 1_000L),
            ledger.entries.map { it.month.iso to it.totalReceived },
        )
        assertEquals(listOf(2, 1, 1), ledger.entries.map { it.saleCount })
    }

    @Test
    fun `chosen months keep their own sales and the ones left out of them`() {
        val ledger = build(
            fiatSale("february", 1, at = "2026-02-10 12:00"),
            fiatSale("march", 10),
            satsSale("no price", 1_000).copy(bitcoinPrice = null),
            satsSale("no price in april", 1_000).copy(bitcoinPrice = null, date = utc("2026-04-10 12:00")),
        )

        assertEquals(listOf("2026-04", "2026-03", "2026-02"), ledger.months.map { it.iso })
        val march = ledger.only(setOf(LedgerMonth(2026, 3)))
        assertEquals(10L, march.totalReceived)
        assertEquals(setOf("no price"), march.reasons().keys)
        assertEquals("GBP", march.currency)
    }

    @Test
    fun `months know their days, and read back`() {
        assertEquals("2028-02-29", LedgerMonth(2028, 2).lastDay.iso)
        assertEquals(LedgerMonth(2027, 1), LedgerMonth(2026, 12).next)
        assertEquals(LedgerMonth(2026, 12), LedgerMonth.parse("2026-12"))
        assertEquals(null, LedgerMonth.parse("2026-12-01"))
        assertEquals(null, LedgerMonth.parse(""))
    }

    @Test
    fun `a currency without decimals is booked in whole amounts`() {
        // 101 yen with 8% is 109.08, charged as 109
        val sale = fiatSale("sale", 10_900, currency = "JPY", items = listOf(item(10_100, 8)))

        val lines = build(sale).lines()

        assertEquals(-10_100L, lines[Sales(8)])
        assertEquals(-800L, lines[OutputVat(8)])
        assertTrue(lines.values.all { it % 100 == 0L })
    }
}
