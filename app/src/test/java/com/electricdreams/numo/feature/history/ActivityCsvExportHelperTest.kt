package com.electricdreams.numo.feature.history

import android.content.Context
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.feature.autowithdraw.AutoWithdrawManager
import com.electricdreams.numo.feature.autowithdraw.WithdrawHistoryEntry
import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class ActivityCsvExportHelperTest {

    private lateinit var context: Context

    private fun splitCsvLine(line: String): List<String> {
        return line.split(",(?=([^\"]*\"[^\"]*\")*[^\"]*$)".toRegex())
    }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // Clear history before each test
        val prefs = context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE)
        prefs.edit().clear().apply()
        // Reset MintPreferences to default state (including preferredUnit = "sat")
        val mintPrefs = context.getSharedPreferences("MintPreferences", Context.MODE_PRIVATE)
        mintPrefs.edit().clear().apply()
        com.electricdreams.numo.core.util.MintManager.getInstance(context).setPreferredUnit("sat")
        // Otherwise it keeps reading the storage of whichever test created it first
        AutoWithdrawManager::class.java.getDeclaredField("instance").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Test
    fun `Arkoor completion exports its address while retaining the unused Lightning quote`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 330, "sat", 330, null, null, "330 sat",
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context, id, "lnbc1unused", "ln-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.updatePendingWithArkoorInfo(
            context, id, "ark1paid", "ark-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.completePendingPayment(
            context, id, "", PaymentHistoryEntry.TYPE_ARKOOR, "https://mint.example",
        )
        val stream = ByteArrayOutputStream()
        assertTrue(ActivityCsvExportHelper.exportActivityToCsv(context, stream))
        val lines = stream.toString("UTF-8").trim().lines()
        val headers = splitCsvLine(lines[0])
        val row = splitCsvLine(lines[1])
        assertEquals("Arkoor", row[headers.indexOf("Payment Method")])
        assertEquals("ark1paid", row[headers.indexOf("Invoice/Cashu Request")])
    }

    @Test
    fun `Cashu completion exports its request while retaining both unused mint quotes`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 330, "sat", 330, null, null, "330 sat",
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context, id, "lnbc1unused", "ln-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.updatePendingWithArkoorInfo(
            context, id, "ark1paid", "ark-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.completePendingPayment(
            context, id, "cashuAtoken", PaymentHistoryEntry.TYPE_CASHU, "https://mint.example",
            paymentRequest = "CREQB1PAID",
        )
        val stream = ByteArrayOutputStream()
        assertTrue(ActivityCsvExportHelper.exportActivityToCsv(context, stream))
        val lines = stream.toString("UTF-8").trim().lines()
        val headers = splitCsvLine(lines[0])
        val row = splitCsvLine(lines[1])
        assertEquals("Cashu", row[headers.indexOf("Payment Method")])
        assertEquals("CREQB1PAID", row[headers.indexOf("Invoice/Cashu Request")])
    }

    @Test
    fun `Card completion exports its Stripe PaymentIntent instead of the unused Lightning invoice`() {
        val id = PaymentsHistoryActivity.addPendingPayment(
            context, 330, "sat", 330, null, null, "330 sat",
        )
        PaymentsHistoryActivity.updatePendingWithLightningInfo(
            context, id, "lnbc1unused", "ln-quote", "https://mint.example",
        )
        PaymentsHistoryActivity.completePendingPayment(
            context = context,
            paymentId = id,
            token = "",
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            mintUrl = null,
            paymentRequest = "pi_card_export",
        )

        val stream = ByteArrayOutputStream()
        assertTrue(ActivityCsvExportHelper.exportActivityToCsv(context, stream))
        val lines = stream.toString("UTF-8").trim().lines()
        val headers = splitCsvLine(lines[0])
        val row = splitCsvLine(lines[1])

        assertEquals("Card", row[headers.indexOf("Payment Method")])
        assertEquals("pi_card_export", row[headers.indexOf("Invoice/Cashu Request")])
    }

    @Test
    fun `export to CSV includes Items column with item names and quantities`() {
        // Create checkout items
        val item1 = CheckoutBasketItem(
            itemId = "item_a",
            uuid = "uuid_a",
            name = "Item A",
            variationName = null,
            sku = "sku_a",
            category = "cat_a",
            quantity = 2,
            priceType = "FIAT",
            netPriceCents = 100L,
            priceSats = 0L,
            priceCurrency = "USD",
            vatEnabled = false,
            vatRate = 0
        )
        
        val item2 = CheckoutBasketItem(
            itemId = "item_b",
            uuid = "uuid_b",
            name = "Item B",
            variationName = "Large",
            sku = "sku_b",
            category = "cat_b",
            quantity = 1,
            priceType = "FIAT",
            netPriceCents = 200L,
            priceSats = 0L,
            priceCurrency = "USD",
            vatEnabled = false,
            vatRate = 0
        )

        // Construct CheckoutBasket
        val basket = CheckoutBasket(
            id = "basket_id",
            checkoutTimestamp = System.currentTimeMillis(),
            items = listOf(item1, item2),
            currency = "USD",
            bitcoinPrice = 60000.0,
            totalSatoshis = 500L
        )

        // Add payment history entry with the checkout basket JSON
        PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 500L,
            entryUnit = "sat",
            enteredAmount = 500L,
            bitcoinPrice = 60000.0,
            paymentRequest = "lnbc...",
            formattedAmount = "₿0.00000500",
            checkoutBasketJson = basket.toJson()
        )

        // Add a payment entry without a checkout basket
        PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 300L,
            entryUnit = "sat",
            enteredAmount = 300L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = null,
            checkoutBasketJson = null
        )

        val outputStream = ByteArrayOutputStream()
        val success = ActivityCsvExportHelper.exportActivityToCsv(context, outputStream)
        assertTrue(success)

        val csvOutput = outputStream.toString("UTF-8")
        assertNotNull(csvOutput)

        // Split CSV into lines
        val lines = csvOutput.trim().split("\n")
        assertTrue(lines.size >= 3) // Header + 2 entries

        // Verify headers
        val headers = splitCsvLine(lines[0])
        assertEquals(19, headers.size)
        assertTrue(headers.contains("Items"))
        
        // Find index of "Items" column in the headers
        val itemsIndex = headers.indexOf("Items")
        val transactionIdIndex = headers.indexOf("Transaction ID")
        assertEquals(itemsIndex + 1, transactionIdIndex) // "Items" is right before "Transaction ID"

        // Verify that all rows have exactly 19 columns
        for (line in lines) {
            assertEquals(19, splitCsvLine(line).size)
        }

        // Verify that the Unit column contains "sat" and Amount (Formatted) contains "sat" representation
        val unitIndex = headers.indexOf("Unit")
        val formattedAmountIndex = headers.indexOf("Amount (Formatted)")
        
        val row1 = splitCsvLine(lines[1])
        val row2 = splitCsvLine(lines[2])
        
        assertEquals("sat", row1[unitIndex])
        assertEquals("sat", row2[unitIndex])
        
        // One should have 500 sat and other 300 sat
        val formattedAmounts = setOf(row1[formattedAmountIndex], row2[formattedAmountIndex])
        assertTrue(formattedAmounts.contains("500 sat"))
        assertTrue(formattedAmounts.contains("300 sat"))

        // Verify entries
        val expectedItemsStr = "Item A (x2); Item B - Large (x1)"
        assertTrue("CSV output should contain the formatted items list", csvOutput.contains(expectedItemsStr))
    }

    @Test
    fun `export to CSV supports custom units and formats correctly`() {
        // Set preferred unit to points
        com.electricdreams.numo.core.util.MintManager.getInstance(context).setPreferredUnit("points")

        // Add custom unit payment history entry
        PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 15L, // 15 points
            entryUnit = "points",
            enteredAmount = 15L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = "15 POINTS",
        )

        // Set preferred unit to USD
        com.electricdreams.numo.core.util.MintManager.getInstance(context).setPreferredUnit("usd")

        // Add custom unit payment history entry in USD cents
        PaymentsHistoryActivity.addPendingPayment(
            context = context,
            amount = 150L, // $1.50
            entryUnit = "usd",
            enteredAmount = 150L,
            bitcoinPrice = null,
            paymentRequest = null,
            formattedAmount = "$1.50",
        )

        val outputStream = ByteArrayOutputStream()
        val success = ActivityCsvExportHelper.exportActivityToCsv(context, outputStream)
        assertTrue(success)

        val csvOutput = outputStream.toString("UTF-8")
        assertNotNull(csvOutput)

        // Split CSV into lines
        val lines = csvOutput.trim().split("\n")
        assertTrue(lines.size >= 3) // Header + 2 entries

        // Verify headers
        val headers = splitCsvLine(lines[0])
        assertEquals(19, headers.size)
        val unitIndex = headers.indexOf("Unit")
        val formattedAmountIndex = headers.indexOf("Amount (Formatted)")

        assertEquals(5, unitIndex)
        assertEquals(6, formattedAmountIndex)

        // Verify that all rows have exactly 19 columns
        for (line in lines) {
            assertEquals(19, splitCsvLine(line).size)
        }

        val row1 = splitCsvLine(lines[1])
        val row2 = splitCsvLine(lines[2])

        val pointsRow = if (row1[unitIndex] == "points") row1 else row2
        val usdRow = if (row1[unitIndex] == "usd") row1 else row2

        assertEquals("points", pointsRow[unitIndex])
        assertEquals("15 POINTS", pointsRow[formattedAmountIndex])

        assertEquals("usd", usdRow[unitIndex])
        // Depending on formatting in test locale (should format with $ and 2 decimals)
        assertEquals("$1.50", usdRow[formattedAmountIndex])
    }

    private fun save(vararg entries: PaymentHistoryEntry) {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", PaymentHistoryJson.write(entries.toList())).commit()
    }

    private fun saveWithdrawals(vararg entries: WithdrawHistoryEntry) {
        context.getSharedPreferences("AutoWithdrawHistory", Context.MODE_PRIVATE).edit()
            .putString("history", Gson().toJson(entries.toList())).commit()
    }

    /** The exported rows by transaction ID, each as column name to value. */
    private fun export(): Map<String, Map<String, String>> {
        val stream = ByteArrayOutputStream()
        assertTrue(ActivityCsvExportHelper.exportActivityToCsv(context, stream))
        val lines = stream.toString("UTF-8").trim().lines()
        val headers = splitCsvLine(lines[0])
        return lines.drop(1).map { headers.zip(splitCsvLine(it)).toMap() }
            .associateBy { it.getValue("Transaction ID") }
    }

    private fun sale(id: String, status: String = "completed") = PaymentHistoryEntry(
        id = id,
        token = "",
        amount = 1_000,
        date = Date(1_767_225_540_000), // 2025-12-31T23:59:00Z
        enteredAmount = 1_000,
        rawStatus = status,
        paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
    )

    @Test
    fun `a sale nobody paid is not exported as completed`() {
        save(
            sale("paid"),
            sale("waiting", "pending"),
            sale("expired", "expired"),
            sale("failed", "failed"),
            sale("cancelled", "cancelled"),
        )

        val rows = export()

        assertEquals("Completed", rows.getValue("paid")["Status"])
        assertEquals("Pending", rows.getValue("waiting")["Status"])
        assertEquals("Expired", rows.getValue("expired")["Status"])
        assertEquals("Failed", rows.getValue("failed")["Status"])
        assertEquals("Cancelled", rows.getValue("cancelled")["Status"])
    }

    @Test
    fun `an ecash token never reaches the file`() {
        save(sale("sale").copy(token = "cashuBreceived", paymentType = null))
        saveWithdrawals(
            WithdrawHistoryEntry(
                id = "out", mintUrl = "https://mint.example", amountSats = 500, feeSats = 2,
                status = "completed", destinationType = "manual_token", automatic = false,
                token = "cashuBspendable",
            ),
        )

        val stream = ByteArrayOutputStream()
        assertTrue(ActivityCsvExportHelper.exportActivityToCsv(context, stream))

        assertEquals(setOf("sale", "out"), export().keys)
        assertFalse(stream.toString("UTF-8").contains("cashuB"))
    }

    @Test
    fun `a withdrawal shows how it was sent and what it cost`() {
        val withdrawal = WithdrawHistoryEntry(
            id = "ecash", mintUrl = "https://mint.example", amountSats = 500, feeSats = 2,
            status = "completed", destinationType = "manual_token", token = "cashuBspendable",
        )
        saveWithdrawals(
            withdrawal,
            withdrawal.copy(id = "address", destinationType = "auto_address", token = null),
            withdrawal.copy(
                id = "unfinished", destinationType = "manual_invoice", token = null,
                status = "pending",
            ),
        )

        val rows = export()

        assertEquals("Cashu", rows.getValue("ecash")["Payment Method"])
        assertEquals("2", rows.getValue("ecash")["Raw Fee"])
        assertEquals("Lightning", rows.getValue("address")["Payment Method"])
        assertEquals("", rows.getValue("unfinished")["Raw Fee"])
    }

    @Test
    fun `a card sale exports what the card was charged, not sats`() {
        val card = sale("typed").copy(
            paymentType = PaymentHistoryEntry.TYPE_CARD,
            rawEntryUnit = "USD", enteredAmount = 1_000, amount = 11_000, tipAmountSats = 1_000,
            cardAmountMinorUnits = 1_101, cardCurrency = "usd",
        )
        save(
            card,
            card.copy(id = "sats", rawEntryUnit = "sat", enteredAmount = 10_000),
            card.copy(id = "yen", rawEntryUnit = "JPY", enteredAmount = 150_000,
                cardAmountMinorUnits = 1_650, cardCurrency = "jpy"),
            card.copy(id = "old", cardAmountMinorUnits = null, cardCurrency = null),
        )

        val rows = export()

        with(rows.getValue("typed")) {
            assertEquals("1101", get("Raw Amount"))
            assertEquals("usd", get("Unit"))
            assertEquals("101", get("Raw Tip"))
            assertEquals("$10.00", get("Amount (Formatted)"))
            assertEquals("$10.00", get("Fiat Equivalent"))
        }
        // The tip is 1,000 of the 11,000 sats the charge was converted from
        assertEquals("100", rows.getValue("sats")["Raw Tip"])
        assertEquals("1650", rows.getValue("yen")["Raw Amount"])
        assertEquals("150", rows.getValue("yen")["Raw Tip"])
        assertEquals("", rows.getValue("old")["Raw Amount"])
        assertEquals("", rows.getValue("old")["Unit"])
    }

    @Test
    fun `a sale exports its tip, BTCPay invoice and time in UTC`() {
        save(sale("sale").copy(tipAmountSats = 100, btcPayInvoiceId = "InvoiceId"))

        with(export().getValue("sale")) {
            assertEquals("1000", get("Raw Amount"))
            assertEquals("100", get("Raw Tip"))
            assertEquals("InvoiceId", get("BTCPay Invoice ID"))
            assertEquals("2025-12-31T23:59:00Z", get("Date (UTC)"))
        }
    }

    @Test
    fun `a sale in sats is valued before its tip, in the currency of its own rate`() {
        save(
            sale("sale").copy(
                amount = 110_000, enteredAmount = 100_000, tipAmountSats = 10_000,
                bitcoinPrice = 50_000.0, bitcoinPriceCurrency = "GBP",
            ),
        )

        assertEquals("£50.00", export().getValue("sale")["Fiat Equivalent"])
    }
}
