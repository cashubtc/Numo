package com.electricdreams.numo.core.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.model.BasketItem
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.model.PriceType
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Date

@RunWith(RobolectricTestRunner::class)
class ReceiptPrinterTest {

    @Test
    fun `legacy yen receipt preserves line prices and explicit payment denomination`() {
        val item = CheckoutBasketItem(
            itemId = "yen", uuid = "yen", name = "Coffee",
            quantity = 1, priceType = "FIAT", netPriceCents = 100_000,
            priceSats = 0, priceCurrency = "JPY", vatEnabled = false, vatRate = 0,
        )
        val data = ReceiptPrinter.ReceiptData(
            basket = CheckoutBasket(items = listOf(item), currency = "JPY", totalSatoshis = 1_000),
            paymentType = "cashu", paymentDate = Date(), transactionId = "legacy",
            mintUrl = null, bitcoinPrice = null, totalSatoshis = 1_000, paymentUnit = "jpy",
        )
        val expected = com.electricdreams.numo.core.model.UnitAmountFormatter.formatAtomic(
            1_000, com.electricdreams.numo.core.model.UnitDescriptor.defaultFor(
                com.electricdreams.numo.core.model.UnitId.of("jpy"),
            ),
        )
        val receipt = printer.generateTextReceipt(data)
        val html = printer.generateHtmlReceipt(data)
        assertTrue(receipt.contains("1 x $expected"))
        assertTrue(receipt.contains("Paid:"))
        assertTrue(!receipt.contains("100,000"))
        assertTrue(!receipt.contains("sat"))
        assertTrue(html.contains(expected))
        assertTrue(!html.contains("100,000"))
        assertTrue(!html.contains("sat"))
    }

    private lateinit var context: Context
    private lateinit var printer: ReceiptPrinter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        printer = ReceiptPrinter(context)
    }

    @Test
    fun testGenerateTextReceipt_FiatOnly() {
        val item1 = Item(name = "Coffee", price = 3.50, priceType = PriceType.FIAT)
        val item2 = Item(name = "Muffin", price = 2.50, priceType = PriceType.FIAT)
        
        val basketItem1 = BasketItem(item = item1, quantity = 2)
        val basketItem2 = BasketItem(item = item2, quantity = 1)
        
        // Use full path to avoid import issues if any
        val checkoutItem1 = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem1, "USD")
        val checkoutItem2 = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem2, "USD")
        
        val basket = CheckoutBasket(
            items = listOf(checkoutItem1, checkoutItem2),
            currency = "USD",
            totalSatoshis = 19000
        )
        
        val data = ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = "lightning",
            paymentDate = Date(),
            transactionId = "tx123",
            mintUrl = "https://mint.test",
            bitcoinPrice = 50000.0,
            totalSatoshis = 19000,
            enteredAmount = 950
        )
        
        val receipt = printer.generateTextReceipt(data)
        
        assertTrue(receipt.contains("NUMO POS"))
        assertTrue(receipt.contains("RECEIPT"))
        assertTrue(receipt.contains("Coffee"))
        assertTrue(receipt.contains("2 x $3.50"))
        assertTrue(receipt.contains("Muffin"))
        assertTrue(receipt.contains("TOTAL:"))
        assertTrue(receipt.contains("$9.50"))
        assertTrue(receipt.contains("Lightning Network"))
    }

    @Test
    fun testGenerateTextReceipt_SatsOnly() {
        val item = Item(name = "Sats Item", priceSats = 1000, priceType = PriceType.SATS)
        val basketItem = BasketItem(item = item, quantity = 2)
        
        val checkoutItem = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem, "USD")
        
        val basket = CheckoutBasket(
            items = listOf(checkoutItem),
            currency = "USD",
            totalSatoshis = 2000
        )
        
        val data = ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = "cashu",
            paymentDate = Date(),
            transactionId = "tx456",
            mintUrl = null,
            bitcoinPrice = 50000.0,
            totalSatoshis = 2000
        )
        
        val receipt = printer.generateTextReceipt(data)
        
        assertTrue(receipt.contains("Sats Item"))
        assertTrue(receipt.contains("2 x 1,000 sat"))
        assertTrue(receipt.contains("TOTAL:"))
        assertTrue(receipt.contains("2,000 sat"))
        assertTrue(receipt.contains("Cashu"))
    }

    @Test
    fun testGenerateTextReceipt_Mixed() {
        val fiatItem = Item(name = "Fiat", price = 1.00, priceType = PriceType.FIAT)
        val satsItem = Item(name = "Sats", priceSats = 2000, priceType = PriceType.SATS)
        
        val basketItem1 = BasketItem(item = fiatItem, quantity = 1)
        val basketItem2 = BasketItem(item = satsItem, quantity = 1)
        
        val checkoutItem1 = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem1, "USD")
        val checkoutItem2 = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem2, "USD")
        
        val basket = CheckoutBasket(
            items = listOf(checkoutItem1, checkoutItem2),
            currency = "USD",
            totalSatoshis = 4000
        )
        
        val data = ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = "lightning",
            paymentDate = Date(),
            transactionId = "txMixed",
            mintUrl = null,
            bitcoinPrice = 50000.0,
            totalSatoshis = 4000
        )
        
        val receipt = printer.generateTextReceipt(data)
        
        assertTrue(receipt.contains("Fiat"))
        assertTrue(receipt.contains("Sats"))
        assertTrue(receipt.contains("TOTAL:"))
        assertTrue(receipt.contains("4,000 sat"))
        assertTrue(receipt.contains("equivalent"))
    }

    @Test
    fun `card receipts name Stripe and show the exact fiat charge`() {
        val data = ReceiptPrinter.ReceiptData(
            basket = null,
            paymentType = "card",
            paymentDate = Date(),
            transactionId = "pi_card_receipt",
            mintUrl = null,
            bitcoinPrice = 80_000.0,
            totalSatoshis = 14_570,
            enteredAmount = 1_250,
            enteredCurrency = "USD",
            cardAmountMinorUnits = 1_250,
            cardCurrency = "usd",
        )

        val text = printer.generateTextReceipt(data)
        assertTrue(text.lines().any { it.startsWith("Payment:") && it.endsWith("Card (Stripe)") })
        assertTrue(text.lines().any { it.startsWith("Paid:") && it.endsWith("$12.50") })
        assertTrue(text.lines().none { it.startsWith("Paid:") && it.contains("sat") })

        val html = printer.generateHtmlReceipt(data)
        assertTrue(html.contains("<span>Card (Stripe)</span>"))
        assertTrue(html.contains("<span>Paid:</span>\n        <span>$12.50</span>"))
    }

    @Test
    fun testHtmlGeneration() {
        val item = Item(name = "HTML Item", price = 5.00)
        val basketItem = BasketItem(item = item, quantity = 1)
        val checkoutItem = com.electricdreams.numo.core.model.CheckoutBasketItem.fromBasketItem(basketItem, "EUR")
        
        val basket = CheckoutBasket(
            items = listOf(checkoutItem),
            currency = "EUR",
            totalSatoshis = 10000
        )
        
        val data = ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = "lightning",
            paymentDate = Date(),
            transactionId = "txHtml",
            mintUrl = "https://mint.test",
            bitcoinPrice = 50000.0,
            totalSatoshis = 10000
        )
        
        val html = printer.generateHtmlReceipt(data)
        
        assertTrue(html.contains("<!DOCTYPE html>"))
        assertTrue(html.contains("HTML Item"))
        // Note: the exact formatting of €5.00 vs €5,00 depends on the system locale which we mocked out in other tests.
        // To be safe and locale-independent, we'll just check for the presence of the 5 and the € symbol.
        assertTrue(html.contains("€5"))
        assertTrue(html.contains("NUMO POS"))
    }

    @Test
    fun `custom unit receipt never labels atomic amounts as sats`() {
        val issuer = "https://rewards.example"
        val item = CheckoutBasketItem(
            itemId = "item-points",
            uuid = "uuid-points",
            name = "Reward",
            quantity = 2,
            priceType = "FIAT",
            netPriceCents = 0,
            priceSats = 0,
            priceCurrency = "USD",
            vatEnabled = false,
            vatRate = 0,
            priceUnit = "points",
            netPriceAtomic = 25,
            grossPriceAtomic = 25,
            priceIssuerScope = issuer,
        )
        val basket = CheckoutBasket(
            items = listOf(item),
            currency = "USD",
            totalSatoshis = 50,
            chargeUnit = "points",
            chargeAmountAtomic = 50,
            chargeIssuerScope = issuer,
        )
        val data = ReceiptPrinter.ReceiptData(
            basket = basket,
            paymentType = "cashu",
            paymentDate = Date(),
            transactionId = "points-payment",
            mintUrl = issuer,
            bitcoinPrice = null,
            totalSatoshis = 50,
            paymentUnit = "points",
            paymentIssuerScope = issuer,
        )

        val receipt = printer.generateTextReceipt(data)
        val html = printer.generateHtmlReceipt(data)

        assertTrue(receipt.contains("25 POINTS"))
        assertTrue(receipt.contains("50 POINTS"))
        assertTrue(!receipt.contains("50 sat"))
        assertTrue(html.contains("50 POINTS"))
        assertTrue(!html.contains("50 sat"))
    }
}
