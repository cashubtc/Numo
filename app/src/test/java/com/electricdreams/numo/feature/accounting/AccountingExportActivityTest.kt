package com.electricdreams.numo.feature.accounting

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.core.util.CurrencyManager
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputLayout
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
            PreferenceStore.app(context).remove("accounting_${program.key}_saved_exports")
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

            val file = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(FILE, file)
        shadowOf(activity)
            .receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(FILE))
        ShadowLooper.idleMainLooper()
        return file.toString("UTF-8")
    }

    private fun Activity.text(id: Int): String = findViewById<TextView>(id).text.toString()

    private fun Activity.amount(line: Int): String =
        findViewById<View>(line).findViewById<TextView>(R.id.amount).text.toString()

    private fun Activity.isShown(id: Int) = findViewById<View>(id).visibility == View.VISIBLE

    private fun lastMonthDays(): ClosedRange<LedgerDay> =
        LedgerDay.of(lastMonth().time).let { it.copy(day = 1)..it.endOfMonth() }

    private fun setup(block: (AccountingSetupActivity) -> Unit) {
        val intent = AccountingSetupActivity.intent(context, lastMonthDays(), null)
        ActivityScenario.launch<AccountingSetupActivity>(intent).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity(block)
        }
    }

    /** The field with [label] in the section with [title]. */
    private fun Activity.field(title: String, label: String): TextInputLayout =
        findViewById<ViewGroup>(R.id.sections).children
            .first { it.findViewById<TextView>(R.id.title).text == title }
            .let { listOf<TextInputLayout>(it.findViewById(R.id.first), it.findViewById(R.id.second)) }
            .first { it.hint == label }

    @Test
    fun `leads with the total and says what is left out`() = open { activity ->
        assertEquals("£32.00", activity.text(R.id.total))
        assertEquals("2 sales", activity.text(R.id.sale_count))
        assertEquals("1 sale left out", activity.text(R.id.left_out_link))
        assertEquals("£12.00", activity.amount(R.id.bitcoin_line))
        assertEquals("£20.00", activity.amount(R.id.card_line))
        assertEquals("£2.00", activity.amount(R.id.vat_line))
        assertFalse(activity.isShown(R.id.tips_line))
        assertFalse(activity.isShown(R.id.currency_button))
    }

    @Test
    fun `amounts can't be tapped`() = open { activity ->
        listOf(R.id.total, R.id.bitcoin_line, R.id.vat_line).forEach {
            assertFalse(activity.findViewById<View>(it).isClickable)
        }
    }

    @Test
    fun `asks for accounts before a file can be saved`() = open { activity ->
        assertEquals("Fill in accounts", activity.text(R.id.save_button))
        // Bitcoin, card, 20% sales and its tax rate, other sales and their tax rate
        assertEquals("6 fields to fill in", activity.text(R.id.row_subtitle))

        activity.findViewById<View>(R.id.save_button).performClick()

        assertEquals(
            AccountingSetupActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className,
        )
    }

    @Test
    fun `saves a file Xero can import and says what to do with it`() {
        fillIn(AccountingProgram.XERO)
        open { activity ->
            val lines = saveFile(activity).trim().split("\r\n")
            val end = lastMonthDays().endInclusive

            assertEquals("*Narration,*Date,Description,*AccountCode,*TaxRate,*Amount", lines[0])
            assertEquals(end.iso, lines[1].split(",")[1])
            assertEquals(
                listOf(
                    "Bitcoin received,account_bitcoin,tax_rate_none,12.00",
                    "Card payments,account_card,tax_rate_none,20.00",
                    "Sales with 20% VAT,account_sales_20,tax_rate_20,-10.00",
                    "Sales without VAT details,account_sales_other,tax_rate_none,-20.00",
                ),
                lines.drop(1).map { it.split(",").drop(2).joinToString(",") },
            )

            val shared = shareFromSheet(activity)
            assertEquals(FILE, shared.getParcelableExtra(Intent.EXTRA_STREAM))
            val steps = shared.getStringExtra(Intent.EXTRA_TEXT).orEmpty().lines()
            assertEquals(3, steps.size)
            assertEquals("2. Open the draft and check that every line has an account.", steps[1])
            assertEquals("3. Check that the total is £32.00, then post it.", steps[2])
        }
    }

    @Test
    fun `the steps for QuickBooks say that VAT codes don't come along`() {
        settings.program = AccountingProgram.QUICKBOOKS
        fillIn(AccountingProgram.QUICKBOOKS)
        open { activity ->
            assertTrue(saveFile(activity).startsWith("Journal No.,Journal Date,Account Name,"))
            assertTrue(
                shareFromSheet(activity).getStringExtra(Intent.EXTRA_TEXT).orEmpty()
                    .contains("VAT codes")
            )
        }
    }

    @Test
    fun `warns about days that were saved before`() {
        fillIn(AccountingProgram.XERO)
        open { activity ->
            assertEquals("Save file", activity.text(R.id.save_button))
            assertTrue(activity.text(R.id.note).startsWith("Only sales still saved"))

            saveFile(activity)

            assertEquals("Save again", activity.text(R.id.save_button))
            assertTrue(activity.text(R.id.note).contains("counts their sales twice"))
        }
        // QuickBooks has its own books
        settings.program = AccountingProgram.QUICKBOOKS
        open { activity -> assertTrue(activity.text(R.id.note).startsWith("Only sales still saved")) }
    }

    @Test
    fun `a period without sales says why nothing can be saved`() {
        save()
        open { activity ->
            assertEquals("Nothing to export", activity.text(R.id.total))
            assertFalse(activity.findViewById<View>(R.id.save_button).isEnabled)
            assertEquals("Choose another period to save a file.", activity.text(R.id.note))
            assertFalse(activity.isShown(R.id.row_subtitle))
        }
    }

    @Test
    fun `accounts are saved per program while typing`() {
        val bitcoin = MappingField.Account(LedgerAccount.BitcoinReceived)
        setup { activity ->
            activity.field("Money received", "Bitcoin").editText?.setText(" 620 ")
            activity.findViewById<View>(R.id.program_quickbooks).performClick()
            assertEquals(
                "", activity.field("Money received", "Bitcoin").editText?.text.toString(),
            )
        }

        assertEquals("620", settings.value(AccountingProgram.XERO, bitcoin))
        assertEquals("", settings.value(AccountingProgram.QUICKBOOKS, bitcoin))
    }

    @Test
    fun `next goes to the field beside before the one below`() = setup { activity ->
        val code = activity.field("Sales with 20% VAT", "Account code").editText
        code?.requestFocus()
        code?.onEditorAction(EditorInfo.IME_ACTION_NEXT)

        val taxRate = activity.field("Sales with 20% VAT", "Tax rate name").editText
        assertTrue(taxRate?.isFocused == true)

        // The Enter key of a physical keyboard
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        assertTrue(
            activity.field("Sales without VAT details", "Account code").editText?.isFocused == true
        )
    }

    @Test
    fun `only fields that can stay empty say so, and the help is always there`() = setup { activity ->
        assertEquals(null, activity.field("Sales with 20% VAT", "Account code").helperText)
        assertEquals("Not used in this period", activity.field("Tips and rounding", "Tips").helperText)
        val other = activity.findViewById<ViewGroup>(R.id.sections).children
            .first { it.findViewById<TextView>(R.id.title).text == "Sales without VAT details" }
        assertTrue(other.findViewById<View>(R.id.help).isShown)
    }

    @Test
    fun `the date order comes from the shop's currency until one is chosen`() {
        val key = "accounting_quickbooks_date_format"
        settings.program = AccountingProgram.QUICKBOOKS
        PreferenceStore.app(context).remove(key)
        CurrencyManager.getInstance(context).setPreferredCurrency("GBP")
        setup { activity ->
            assertEquals(
                R.id.date_day_first,
                activity.findViewById<MaterialButtonToggleGroup>(R.id.date_toggle).checkedButtonId,
            )
            // Showing the guess doesn't turn it into a choice
            assertFalse(PreferenceStore.app(context).contains(key))
        }
        CurrencyManager.getInstance(context).setPreferredCurrency("USD")
        assertEquals(FileDateFormat.MONTH_FIRST, settings.dateFormat(AccountingProgram.QUICKBOOKS))
    }

    @Test
    fun `only QuickBooks asks how its dates look`() = setup { activity ->
        assertFalse(activity.findViewById<View>(R.id.date_toggle).isShown)
        assertFalse(activity.findViewById<View>(R.id.date_title).isShown)

        activity.findViewById<View>(R.id.program_quickbooks).performClick()

        assertTrue(activity.findViewById<View>(R.id.date_toggle).isShown)
        assertTrue(activity.findViewById<View>(R.id.date_title).isShown)
    }

    @Test
    fun `the list for the accountant has every field and what is known`() = setup { activity ->
        activity.field("Sales with 20% VAT", "Account code").editText?.setText("201")
        activity.findViewById<View>(R.id.send_list).performClick()

        val text = shadowOf(activity).nextStartedActivity
            .getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.getStringExtra(Intent.EXTRA_TEXT)
            .orEmpty()
        assertTrue(text.contains("Sales with 20% VAT\nAccount code: 201\nTax rate name:"))
        assertTrue(text.contains("Tips:"))
    }

    @Test
    fun `left out sales are grouped by what to do, open, and switch currency`() {
        save(
            sale("pounds", 1_000), sale("pounds too", 1_000),
            sale("no rate", 0).copy(
                rawEntryUnit = "sat", enteredAmount = 500, amount = 500, bitcoinPrice = null,
                formattedAmount = "500 sat",
            ),
            sale("euros", 700).copy(
                rawEntryUnit = "EUR", bitcoinPriceCurrency = "EUR", formattedAmount = "€7.00",
            ),
        )
        val intent = LeftOutSalesActivity.intent(context, lastMonthDays(), null)
        ActivityScenario.launchActivityForResult<LeftOutSalesActivity>(intent).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity { activity ->
                val list = activity.findViewById<RecyclerView>(R.id.sales_list)
                list.measure(
                    View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(3000, View.MeasureSpec.EXACTLY),
                )
                list.layout(0, 0, 1000, 3000)
                val rows = list.children.map {
                    it.findViewById<TextView>(R.id.amount)?.text ?: (it as TextView).text
                }.map { it.toString() }.toList()
                assertEquals(
                    listOf(
                        "Enter by hand in Xero",
                        "Numo didn't save what they were worth in your currency.",
                        "500 sat",
                        "Export separately",
                        "They are in another currency.",
                        "€7.00",
                        "Switch to EUR",
                    ),
                    rows,
                )

                list.getChildAt(2).performClick()
                assertEquals(
                    TransactionDetailActivity::class.java.name,
                    shadowOf(activity).nextStartedActivity.component?.className,
                )
                list.getChildAt(6).performClick()
            }
            assertEquals(
                "EUR",
                scenario.result.resultData.getStringExtra(LeftOutSalesActivity.RESULT_CURRENCY),
            )
        }
    }

    /** Taps Share on the sheet that follows saving, and returns what would be sent. */
    private fun shareFromSheet(activity: AccountingExportActivity): Intent {
        val sheet = activity.supportFragmentManager.fragments
            .filterIsInstance<AccountingSavedSheet>().single()
        sheet.requireView().findViewById<View>(R.id.share_button).performClick()
        return shadowOf(activity).nextStartedActivity
            .getParcelableExtra(Intent.EXTRA_INTENT) ?: error("Nothing shared")
    }

    private companion object {
        val FILE: Uri = Uri.parse("content://files/export.csv")
    }
}
