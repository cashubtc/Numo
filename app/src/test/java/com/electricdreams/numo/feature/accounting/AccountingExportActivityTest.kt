package com.electricdreams.numo.feature.accounting

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.google.android.material.button.MaterialButton
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class AccountingExportActivityTest {

    private lateinit var context: Context
    private lateinit var settings: AccountingSettings

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AccountingExportActivity.ioDispatcher = Dispatchers.Unconfined
        settings = AccountingSettings(context)
        settings.program = AccountingProgram.XERO
        AccountingProgram.entries.forEach { program ->
            settings.setDateFormat(program, FileDateFormat.DAY_FIRST)
            AccountMapping.allFields(program, listOf(20)).forEach { settings.setValue(program, it, "") }
        }
        save(
            sale("vat", 1_200).copy(checkoutBasketJson = basket()),
            sale("card", 2_000).copy(
                paymentType = PaymentHistoryEntry.TYPE_CARD,
                cardAmountMinorUnits = 2_000, cardCurrency = "gbp",
            ),
            sale("no rate", 0).copy(
                rawEntryUnit = "sat", enteredAmount = 500, amount = 500, bitcoinPrice = null,
                formattedAmount = "500 sat",
            ),
        )
    }

    @After
    fun tearDown() {
        AccountingExportActivity.ioDispatcher = Dispatchers.IO
    }

    /** Noon on the 10th of last month, inside the period the screen opens with. */
    private fun lastMonth(): Date = Calendar.getInstance().apply {
        set(Calendar.DAY_OF_MONTH, 10)
        add(Calendar.MONTH, -1)
        set(Calendar.HOUR_OF_DAY, 12)
    }.time

    private fun sale(id: String, pence: Long) = PaymentHistoryEntry(
        id = id, token = "", amount = pence * 20, date = lastMonth(), rawEntryUnit = "GBP",
        enteredAmount = pence, bitcoinPrice = 50_000.0, bitcoinPriceCurrency = "GBP",
        paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
    )

    private fun basket() = CheckoutBasket(
        items = listOf(
            CheckoutBasketItem(
                itemId = "", uuid = "", name = "Tee", quantity = 1, priceType = "FIAT",
                netPriceCents = 1_000, priceSats = 0, priceCurrency = "GBP",
                vatEnabled = true, vatRate = 20,
            ),
        ),
        currency = "GBP", bitcoinPrice = 50_000.0, totalSatoshis = 24_000,
    ).toJson()

    private fun save(vararg sales: PaymentHistoryEntry) {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", PaymentHistoryJson.write(sales.toList())).commit()
    }

    private fun fillIn(program: AccountingProgram) =
        AccountMapping.allFields(program, listOf(20))
            .forEach { settings.setValue(program, it, it.key) }

    private fun open(block: (AccountingExportActivity) -> Unit) {
        ActivityScenario.launch(AccountingExportActivity::class.java).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity(block)
        }
    }

    /** Taps Save, chooses a file and returns what was written to it. */
    private fun saveFile(activity: AccountingExportActivity): String {
        activity.findViewById<View>(R.id.save_button).performClick()
        val request = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)

        val uri = Uri.parse("content://files/export.csv")
        val file = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(uri, file)
        shadowOf(activity)
            .receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(uri))
        ShadowLooper.idleMainLooper()
        return file.toString("UTF-8")
    }

    private fun Activity.trailing(row: Int): String =
        findViewById<View>(row).findViewById<TextView>(R.id.row_trailing_text).text.toString()

    private fun Activity.isShown(id: Int) = findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun `shows what the file holds and what is left out`() = open { activity ->
        assertEquals("2", activity.trailing(R.id.sales_row))
        assertEquals("£12.00", activity.trailing(R.id.bitcoin_row))
        assertEquals("£20.00", activity.trailing(R.id.card_row))
        assertEquals("£2.00", activity.trailing(R.id.vat_row))
        assertFalse(activity.isShown(R.id.tips_row))
        assertFalse(activity.isShown(R.id.currency_row))
        assertEquals("1", activity.trailing(R.id.left_out_row))
    }

    @Test
    fun `asks for accounts before a file can be saved`() = open { activity ->
        val button = activity.findViewById<MaterialButton>(R.id.save_button)
        assertEquals("Fill in accounts", button.text)
        // Bitcoin, card, 20% sales and its tax rate, other sales and their tax rate
        assertEquals("6 to fill in", activity.trailing(R.id.accounts_row))

        button.performClick()

        assertEquals(
            AccountMappingActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }

    @Test
    fun `saves a file Xero can import`() {
        fillIn(AccountingProgram.XERO)
        open { activity ->
            val lines = saveFile(activity).trim().split("\r\n")
            assertEquals("*Narration,*Date,Description,*AccountCode,*TaxRate,*Amount", lines[0])
            assertEquals(
                listOf(
                    "Bitcoin received,account_bitcoin,tax_rate_none,12.00",
                    "Card payments,account_card,tax_rate_none,20.00",
                    "Sales with 20% VAT,account_sales_20,tax_rate_20,-12.00",
                    "Sales without VAT details,account_sales_other,tax_rate_none,-20.00",
                ),
                lines.drop(1).map { it.split(",").drop(2).joinToString(",") },
            )
        }
    }

    @Test
    fun `saving for QuickBooks says that VAT codes don't come along`() {
        settings.program = AccountingProgram.QUICKBOOKS
        fillIn(AccountingProgram.QUICKBOOKS)
        open { activity ->
            val file = saveFile(activity)

            assertTrue(file.startsWith("Journal No.,Journal Date,Account Name,"))
            val message = ShadowDialog.getLatestDialog()
                .findViewById<TextView>(android.R.id.message).text
            assertTrue(message.contains("VAT code"))
        }
    }

    @Test
    fun `a period without sales can't be saved`() {
        save()
        open { activity ->
            assertFalse(activity.findViewById<View>(R.id.save_button).isEnabled)
            assertFalse(activity.isShown(R.id.accounts_row))
            assertEquals("0", activity.trailing(R.id.sales_row))
        }
    }

    @Test
    fun `accounts are saved per program while typing`() {
        val xero = AccountMapping.allFields(AccountingProgram.XERO, listOf(20))
        val intent = AccountMappingActivity
            .intent(context, AccountingProgram.XERO, listOf(20), xero.toSet())
        ActivityScenario.launch<AccountMappingActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                val fields = activity.findViewById<ViewGroup>(R.id.money_fields)
                fields.getChildAt(0).findViewById<TextView>(R.id.input).text = " 620 "
            }
        }

        assertEquals("620", settings.value(AccountingProgram.XERO, xero.first()))
        assertEquals("", settings.value(AccountingProgram.QUICKBOOKS, xero.first()))
    }

    @Test
    fun `left out sales show their reason`() {
        val today = LedgerDay.of(System.currentTimeMillis())
        val intent = LeftOutSalesActivity.intent(context, today.copy(year = today.year - 1), today, null)
        ActivityScenario.launch<LeftOutSalesActivity>(intent).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.sales_list)
                assertEquals(1, list.adapter?.itemCount)
                list.measure(
                    View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY),
                )
                list.layout(0, 0, 1000, 2000)
                val row = list.getChildAt(0)
                assertEquals("500 sat", row.findViewById<TextView>(R.id.amount).text)
                assertEquals(
                    "No bitcoin price was saved with this sale.",
                    row.findViewById<TextView>(R.id.reason).text,
                )
            }
        }
    }
}
