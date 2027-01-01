package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.accounting.LedgerAccount.BitcoinReceived
import com.electricdreams.numo.core.accounting.LedgerAccount.OutputVat
import com.electricdreams.numo.core.accounting.LedgerAccount.Rounding
import com.electricdreams.numo.core.accounting.LedgerAccount.Sales
import com.electricdreams.numo.core.accounting.LedgerAccount.SalesWithoutVatDetails
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.model.PriceType
import com.electricdreams.numo.core.util.BasketManager
import com.electricdreams.numo.feature.items.handlers.VatCalculator
import java.util.Date
import java.util.Random
import java.util.TimeZone
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sales that went through the real checkout code, against sums made from the prices on the menu. */
class LedgerAccuracyTest {

    private class Product(val price: Long, val vatRate: Int, val quantity: Int)

    private val basket = BasketManager.getInstance()
    private val bitcoinPrice = 41_237.55

    @After
    fun tearDown() = basket.clearBasket()

    /** What checkout saves for [products], priced in hundredths with their VAT included. */
    private fun sell(products: List<Product>, sats: Long = 0): PaymentHistoryEntry {
        basket.clearBasket()
        products.forEachIndexed { index, product ->
            val net = VatCalculator.calculateNetPriceForStorage(
                product.price / 100.0, product.vatRate > 0, true, product.vatRate,
            )
            basket.addItem(
                Item(
                    id = "$index", name = "Item", price = net, priceType = PriceType.FIAT,
                    vatEnabled = product.vatRate > 0, vatRate = product.vatRate,
                ),
                product.quantity,
            )
        }
        if (sats > 0) {
            basket.addItem(Item(id = "sats", name = "Sats", priceType = PriceType.SATS, priceSats = sats), 1)
        }
        val total = basket.getTotalSatoshis(bitcoinPrice)
        val isMixed = sats > 0
        return PaymentHistoryEntry(
            id = "sale", token = "", amount = total, date = Date(1_700_000_000_000),
            rawEntryUnit = if (isMixed) "sat" else "GBP",
            // As CheckoutHandler shows it and PaymentRequestActivity reads it back
            enteredAmount = if (isMixed) total else (basket.getTotalPrice() * 100).toLong(),
            bitcoinPrice = bitcoinPrice, bitcoinPriceCurrency = "GBP",
            paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
            checkoutBasketJson =
                CheckoutBasket.fromBasketManager(basket, "GBP", bitcoinPrice, total).toJson(),
        )
    }

    private fun build(sales: List<PaymentHistoryEntry>): Ledger {
        val ledger = LedgerBuilder.build(sales, "GBP", TimeZone.getTimeZone("UTC"))
        assertEquals(emptyList<LeftOutSale>(), ledger.leftOut)
        return ledger
    }

    private fun Ledger.withVat(rate: Int) = -totalOf(Sales(rate)) - totalOf(OutputVat(rate))

    @Test
    fun `a thousand small sales have the VAT of what was paid for them`() {
        val rates = listOf(5, 7, 10, 15, 19, 20, 21, 25)
        listOf(250L, 320L, 395L, 499L, 1_200L, 3_800L).forEach { price ->
            rates.forEach { rate ->
                val sale = sell(listOf(Product(price, rate, quantity = 1)))
                val ledger = build(List(1_000) { sale })

                val paid = 1_000 * sale.enteredAmount
                assertEquals(paid, ledger.withVat(rate))
                assertEquals(Math.round(paid * rate / (100.0 + rate)), -ledger.totalOf(OutputVat(rate)))
                assertEquals(0L, ledger.totalOf(Rounding))
            }
        }
    }

    @Test
    fun `random baskets add up to the prices on the menu`() {
        val random = Random(20_270_101)
        val rates = listOf(0, 5, 20)
        val menu = mutableMapOf<Int, Long>()
        val sales = List(4_000) {
            val products = List(1 + random.nextInt(4)) {
                Product(50L + random.nextInt(6_000), rates[random.nextInt(3)], 1 + random.nextInt(3))
            }
            products.forEach { menu.merge(it.vatRate, it.price * it.quantity, Long::plus) }
            sell(products)
        }
        val ledger = build(sales)

        assertEquals(sales.sumOf { it.enteredAmount }, ledger.totalReceived)
        // A basket with several rates only has its pennies as one sum, so those can't be told
        // apart exactly. They must not add up in one direction.
        mapOf(
            5 to ledger.withVat(5), 20 to ledger.withVat(20),
            0 to -ledger.totalOf(SalesWithoutVatDetails),
        ).forEach { (rate, booked) ->
            val off = booked - menu.getValue(rate)
            assertTrue("$rate% is off by $off of $booked", abs(off) < booked / 10_000)
        }
    }

    @Test
    fun `an item priced in sats doesn't take pennies from the others`() {
        val sale = sell(listOf(Product(250, 20, quantity = 1)), sats = 5_000)
        val ledger = build(List(100) { sale })

        // 5,000 sats at 41,237.55 are 2.06
        assertEquals(100 * 456L, ledger.totalOf(BitcoinReceived))
        assertEquals(100 * 250L, ledger.withVat(20))
        assertEquals(100 * 206L, -ledger.totalOf(SalesWithoutVatDetails))
    }

    @Test
    fun `a card charged at a newer bitcoin price leaves the change to the sats items`() {
        val sale = sell(listOf(Product(250, 20, quantity = 1)), sats = 5_000).copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            cardAmountMinorUnits = 480, cardCurrency = Amount.Currency.fromCode("GBP").name.lowercase(),
        )
        val ledger = build(listOf(sale))

        assertEquals(480L, ledger.totalReceived)
        assertEquals(249L, ledger.withVat(20))
        assertEquals(231L, -ledger.totalOf(SalesWithoutVatDetails))
    }
}
