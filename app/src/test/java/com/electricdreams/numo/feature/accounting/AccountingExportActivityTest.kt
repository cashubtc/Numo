package com.electricdreams.numo.feature.accounting

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.children
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.LedgerMonth
import com.electricdreams.numo.core.accounting.XeroCountry
import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import com.electricdreams.numo.core.data.model.PaymentHistoryJson
import com.electricdreams.numo.core.model.CheckoutBasket
import com.electricdreams.numo.core.model.CheckoutBasketItem
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.feature.history.TransactionDetailActivity
import com.google.android.material.checkbox.MaterialCheckBox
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class AccountingExportActivityTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        // The app keeps one copy of its settings in memory, which outlives a test
        PreferenceStore.app(context).run {
            listOf(
                "saved_months", "xero_country_GBP", "date_format_GBP",
                "xero_account_sales", "xero_account_bitcoin", "xero_UNITED_KINGDOM_tax_rate_none",
                "xero_OTHER_tax_rate_19",
            ).forEach { remove("accounting_$it") }
        }
        AccountingExportActivity.ioDispatcher = Dispatchers.Unconfined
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

    /** Noon on the 10th, so many months before this one. */
    private fun date(monthsAgo: Int): Date = Calendar.getInstance().apply {
        set(Calendar.DAY_OF_MONTH, 10)
        add(Calendar.MONTH, -monthsAgo)
        set(Calendar.HOUR_OF_DAY, 12)
    }.time

    private fun month(monthsAgo: Int) = LedgerMonth.of(date(monthsAgo).time)

    private fun sale(id: String, hundredths: Long, monthsAgo: Int = 1, currency: String = "GBP") =
        PaymentHistoryEntry(
            id = id, token = "", amount = hundredths * 20, date = date(monthsAgo),
            rawEntryUnit = currency, enteredAmount = hundredths, bitcoinPrice = 50_000.0,
            bitcoinPriceCurrency = currency, paymentType = PaymentHistoryEntry.TYPE_LIGHTNING,
        )

    private fun basket(vatRate: Int = 20, currency: String = "GBP", net: Long = 1_000) = CheckoutBasket(
        items = listOf(
            CheckoutBasketItem(
                itemId = "", uuid = "", name = "Tee", quantity = 1, priceType = "FIAT",
                netPriceCents = net, priceSats = 0, priceCurrency = currency,
                vatEnabled = true, vatRate = vatRate,
            ),
        ),
        currency = currency, bitcoinPrice = 50_000.0, totalSatoshis = 24_000,
    ).toJson()

    private fun save(vararg sales: PaymentHistoryEntry) {
        context.getSharedPreferences("PaymentHistory", Context.MODE_PRIVATE).edit()
            .putString("history", PaymentHistoryJson.write(sales.toList())).commit()
    }

    private fun open(block: (AccountingExportActivity) -> Unit) {
        ActivityScenario.launch(AccountingExportActivity::class.java).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity(block)
        }
    }

    private fun Activity.tap(id: Int) {
        findViewById<View>(id).performClick()
        ShadowLooper.idleMainLooper()
    }

    private fun Activity.text(id: Int): String = findViewById<TextView>(id).text.toString()

    private fun View.text(id: Int): String = findViewById<TextView>(id)?.text?.toString().orEmpty()

    private fun Activity.isShown(id: Int) = findViewById<View>(id).isShown

    private fun Activity.monthRow(index: Int): View =
        findViewById<ViewGroup>(R.id.months).getChildAt(index).findViewById(R.id.row)

    private fun Activity.ticks(): List<Boolean> = findViewById<ViewGroup>(R.id.months).children
        .map { it.findViewById<MaterialCheckBox>(R.id.check).isChecked }.toList()

    /** Goes on to what is in the file. */
    private fun AccountingExportActivity.choose(program: Int) {
        tap(R.id.next_button)
        tap(program)
    }

    /** Every line of the file step as its title, caption and amount. */
    private fun Activity.lines(): List<String> = findViewById<ViewGroup>(R.id.lines).children
        .map { listOf(it.text(R.id.title), it.text(R.id.caption), it.text(R.id.amount)) }
        .map { line -> line.filter { it.isNotEmpty() }.joinToString(" | ") }.toList()

    private fun Activity.line(title: String): View = findViewById<ViewGroup>(R.id.lines).children
        .first { it.text(R.id.title) == title }.let { it.findViewById(R.id.row) ?: it }

    private fun AccountingExportActivity.sheet(): View {
        ShadowLooper.idleMainLooper()
        return supportFragmentManager.fragments.filterIsInstance<AccountingLineSheet>().single()
            .requireView()
    }

    private fun View.field(id: Int): TextInputLayout = findViewById(id)

    private fun pickInDialog(index: Int) {
        val list = (ShadowDialog.getLatestDialog() as AlertDialog).listView
        list.performItemClick(null, index, index.toLong())
        ShadowLooper.idleMainLooper()
    }

    /** Taps Save, chooses a file and returns what was written to it. */
    private fun saveFile(activity: AccountingExportActivity): String {
        activity.tap(R.id.save_button)
        val request = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, request.intent.action)

        val file = ByteArrayOutputStream()
        shadowOf(context.contentResolver).registerOutputStream(FILE, file)
        shadowOf(activity).receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(FILE))
        ShadowLooper.idleMainLooper()
        return file.toString("UTF-8")
    }

    private fun share(activity: AccountingExportActivity): Intent {
        activity.tap(R.id.share_button)
        @Suppress("DEPRECATION")
        return shadowOf(activity).nextStartedActivity.getParcelableExtra(Intent.EXTRA_INTENT)
            ?: error("Nothing shared")
    }

    private fun steps(activity: AccountingExportActivity): List<String> =
        activity.findViewById<ViewGroup>(R.id.todos)
            .children.map { it.text(R.id.text) }.toList()

    @Test
    fun `the first time only the last month is ticked, and this month has to end first`() {
        save(sale("now", 100, monthsAgo = 0), sale("last", 1_000), sale("before", 2_000, monthsAgo = 2))
        open { activity ->
            assertEquals(listOf(false, true, false), activity.ticks())
            val thisMonth = activity.monthRow(0)
            assertTrue(thisMonth.text(R.id.caption).startsWith("Ready on "))
            assertFalse(thisMonth.hasOnClickListeners())
            assertEquals("£10.00", activity.text(R.id.total))
            assertEquals("1 sale", activity.text(R.id.sale_count))

            activity.monthRow(2).performClick()
            assertEquals("£30.00", activity.text(R.id.total))
            assertEquals("2 sales", activity.text(R.id.sale_count))

            activity.monthRow(1).performClick()
            activity.monthRow(2).performClick()
            assertFalse(activity.findViewById<View>(R.id.next_button).isEnabled)
        }
    }

    @Test
    fun `later every month since the last saved one is ticked`() {
        save(*(1..4).map { sale("$it", 1_000, monthsAgo = it) }.toTypedArray())
        val saved = SavedMonth(AccountingProgram.XERO, month(3), "GBP", savedAt = 1)
        AccountingSettings(context).addSavedMonths(listOf(saved))

        // The one before it was skipped on purpose, so it stays that way
        open { activity -> assertEquals(listOf(true, true, false, false), activity.ticks()) }
    }

    @Test
    fun `a month is read aloud as a checkbox`() = open { activity ->
        val row = activity.monthRow(0)
        fun isChecked() = AccessibilityNodeInfoCompat.wrap(row.createAccessibilityNodeInfo())
            .also {
                assertEquals("android.widget.CheckBox", it.className)
                assertTrue(it.isCheckable)
            }.isChecked

        assertTrue(ViewCompat.hasAccessibilityDelegate(row))
        assertTrue(isChecked())
        row.performClick()
        assertFalse(isChecked())
    }

    @Test
    fun `without sales there is nothing to choose`() {
        save()
        open { activity ->
            assertEquals("Nothing to export", activity.text(R.id.months_intro))
            assertFalse(activity.isShown(R.id.next_button))
        }
    }

    @Test
    fun `the file step shows every line and the account it goes to`() = open { activity ->
        assertTrue(activity.isShown(R.id.left_out_link))
        activity.choose(R.id.xero_button)

        val name = AccountingText.month(context, month(1))
        val dated = AccountingText.day(context, month(1).lastDay)
        assertEquals(
            listOf(
                "Country | Xero's names for tax depend on it | United Kingdom",
                "Money received | £32.00",
                "Bitcoin | NUMOBTC, No VAT | £12.00",
                "Card | NUMOCARD, No VAT | £20.00",
                "Booked as | £32.00",
                "Sales with 20% VAT | NUMOSALES, 20% (VAT on Income) | £10.00",
                "VAT on these sales | Xero adds this itself | £2.00",
                "Sales without VAT details | NUMOSALES, No VAT | £20.00",
                "Dated | $dated",
            ),
            activity.lines(),
        )
        assertTrue(activity.text(R.id.file_intro).contains(name))
        assertEquals("Save file", activity.text(R.id.save_button))
        assertFalse(activity.line("VAT on these sales").hasOnClickListeners())
    }

    @Test
    fun `saves a file Xero can import and says what to do with it`() = open { activity ->
        activity.choose(R.id.xero_button)
        val lines = saveFile(activity).trim().split("\r\n")

        assertEquals("*Narration,*Date,Description,*AccountCode,*TaxRate,*Amount", lines[0])
        assertEquals(month(1).lastDay.iso, lines[1].split(",")[1])
        assertEquals(
            listOf(
                "Bitcoin received,NUMOBTC,No VAT,12.00",
                "Card payments,NUMOCARD,No VAT,20.00",
                "Sales with 20% VAT,NUMOSALES,20% (VAT on Income),-10.00",
                "Sales without VAT details,NUMOSALES,No VAT,-20.00",
            ),
            lines.drop(1).map { it.split(",").drop(2).joinToString(",") },
        )

        assertTrue(activity.isShown(R.id.share_button))
        assertEquals(
            listOf(
                "First time only: add these accounts under Chart of accounts.",
                "Import the file in Xero, under Manual journals. Only do this once.",
                "Open the draft and check that every line has an account.",
                "Check that the total is £32.00, then post it.",
                "When the money reaches your bank, match it to these accounts. " +
                    "Put the fee or price change on its own line.",
            ),
            steps(activity),
        )
        val shared = share(activity)
        @Suppress("DEPRECATION")
        assertEquals(FILE, shared.getParcelableExtra(Intent.EXTRA_STREAM))
        val text = shared.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertTrue(
            text.contains(
                "\n   NUMOBTC, Numo bitcoin, Current Asset\n   NUMOCARD, Numo card, Current Asset" +
                    "\n   NUMOSALES, Numo sales, Revenue\n2. "
            )
        )
        assertTrue(text.endsWith("\n   Card, NUMOCARD\n   Bitcoin, NUMOBTC"))
    }

    @Test
    fun `several months are one journal each in one file`() {
        save(sale("last", 1_000), sale("before", 2_000, monthsAgo = 2))
        open { activity ->
            activity.monthRow(1).performClick()
            activity.choose(R.id.xero_button)
            val lines = activity.lines()
            assertEquals("One journal for each month", lines[lines.size - 3])
            assertTrue(lines[lines.size - 2].startsWith(AccountingText.month(context, month(2)) + " | Dated "))
            assertTrue(lines.last().endsWith("£10.00"))

            val dates = saveFile(activity).trim().split("\r\n").map { it.split(",")[1] }.filter { it.startsWith("2") }
            assertEquals(listOf(month(2).lastDay.iso, month(1).lastDay.iso), dates)
            assertEquals("Check these totals, then post the drafts.", steps(activity)[3])
            val text = share(activity).getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            assertTrue(text.contains("${AccountingText.month(context, month(2))}, £20.00\n   ${AccountingText.month(context, month(1))}, £10.00\n5. "))
            // No card sales, so no card account to match
            assertTrue(text.endsWith("own line.\n   Bitcoin, NUMOBTC"))
        }
    }

    @Test
    fun `a saved month isn't ticked again, and ticking it warns`() {
        open { activity ->
            activity.choose(R.id.xero_button)
            saveFile(activity)
        }
        open { activity ->
            assertEquals(listOf(false), activity.ticks())
            assertTrue(activity.monthRow(0).text(R.id.caption).startsWith("Saved for Xero on "))
            assertFalse(activity.isShown(R.id.saved_before))
            assertFalse(activity.findViewById<View>(R.id.next_button).isEnabled)

            activity.monthRow(0).performClick()
            assertTrue(activity.isShown(R.id.saved_before))
            assertTrue(activity.findViewById<View>(R.id.next_button).isEnabled)
        }
    }

    @Test
    fun `a file that can't be written isn't remembered as saved`() {
        open { activity ->
            activity.choose(R.id.xero_button)
            activity.tap(R.id.save_button)
            val request = shadowOf(activity).nextStartedActivityForResult
            shadowOf(context.contentResolver).registerOutputStreamSupplier(FILE) { error("No space left") }
            shadowOf(activity).receiveResult(request.intent, Activity.RESULT_OK, Intent().setData(FILE))
            ShadowLooper.idleMainLooper()

            assertTrue(activity.isShown(R.id.save_button))
        }
        open { activity -> assertEquals(listOf(true), activity.ticks()) }
    }

    @Test
    fun `a changed account is kept, and an empty one goes back to the suggestion`() {
        open { activity ->
            activity.choose(R.id.xero_button)
            activity.line("Sales with 20% VAT").performClick()
            activity.sheet().run {
                assertEquals("Account code", field(R.id.first).hint)
                assertEquals("Numo suggests NUMOSALES", field(R.id.first).helperText)
                assertEquals("20% (VAT on Income)", field(R.id.second).editText?.text.toString())
                field(R.id.first).editText?.setText(" 201 ")
                findViewById<View>(R.id.done_button).performClick()
            }
            ShadowLooper.idleMainLooper()
            assertTrue(activity.lines().contains("Sales with 20% VAT | 201, 20% (VAT on Income) | £10.00"))
            // All sales go to one account, so that it has to be changed only once
            assertTrue(activity.lines().contains("Sales without VAT details | 201, No VAT | £20.00"))
        }
        open { activity ->
            activity.choose(R.id.xero_button)
            assertTrue(activity.lines().any { it.contains("201, 20%") })
            activity.line("Sales with 20% VAT").performClick()
            activity.sheet().run {
                field(R.id.first).editText?.setText("")
                field(R.id.second).editText?.onEditorAction(EditorInfo.IME_ACTION_DONE)
            }
            ShadowLooper.idleMainLooper()
            assertTrue(activity.lines().any { it.contains("NUMOSALES, 20%") })
        }
    }

    @Test
    fun `an account the merchant already has isn't one to add`() = open { activity ->
        activity.choose(R.id.xero_button)
        activity.line("Bitcoin").performClick()
        activity.sheet().run {
            field(R.id.first).editText?.setText("620")
            findViewById<View>(R.id.done_button).performClick()
        }
        ShadowLooper.idleMainLooper()
        saveFile(activity)

        val text = share(activity).getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        assertFalse(text.contains("620, Numo bitcoin"))
        assertTrue(text.endsWith("\n   Bitcoin, 620"))
        assertTrue(text.contains("NUMOCARD, Numo card, Current Asset"))
    }

    @Test
    fun `another country has other tax names, and the same accounts`() = open { activity ->
        activity.choose(R.id.xero_button)
        activity.line("Sales without VAT details").performClick()
        activity.sheet().run {
            assertTrue(text(R.id.help).startsWith("Typed amounts"))
            field(R.id.second).editText?.setText("Zero Rated Income")
            findViewById<View>(R.id.done_button).performClick()
        }
        ShadowLooper.idleMainLooper()

        activity.line("Country").performClick()
        pickInDialog(XeroCountry.UNITED_STATES.ordinal)
        val american = activity.lines()
        assertTrue(american.contains("Sales without VAT details | NUMOSALES, Tax Exempt | £20.00"))
        // Xero has no standard name for a 20% rate there
        assertTrue(american.contains("Sales with 20% VAT | Tap to fill in | £10.00"))
        assertEquals("Fill in accounts", activity.text(R.id.save_button))

        activity.line("Country").performClick()
        pickInDialog(XeroCountry.UNITED_KINGDOM.ordinal)
        assertTrue(activity.lines().contains("Sales without VAT details | NUMOSALES, Zero Rated Income | £20.00"))
    }

    @Test
    fun `a penny of rounding goes to sales, without an account of its own`() {
        save(sale("odd", 1_005).copy(checkoutBasketJson = basket(net = 838)))
        open { activity ->
            activity.choose(R.id.xero_button)
            assertTrue(activity.lines().contains("Rounding differences | NUMOSALES, No VAT | -£0.01"))

            saveFile(activity)
            val text = share(activity).getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            assertEquals(1, Regex("NUMOSALES").findAll(text).count())
        }
    }

    @Test
    fun `what has no suggestion has to be filled in before saving`() {
        save(sale("euros", 1_190, currency = "EUR").copy(checkoutBasketJson = basket(19, "EUR")))
        open { activity ->
            activity.choose(R.id.xero_button)
            assertEquals("Country | Xero's names for tax depend on it | Another country", activity.lines()[0])

            activity.tap(R.id.save_button)
            activity.sheet().run {
                assertEquals("Sales with 19% VAT", text(R.id.title))
                field(R.id.second).editText?.setText("19% MwSt.")
                findViewById<View>(R.id.done_button).performClick()
            }
            ShadowLooper.idleMainLooper()

            assertEquals("Save file", activity.text(R.id.save_button))
            assertTrue(saveFile(activity).contains(",NUMOSALES,19% MwSt.,-10.00"))
        }
    }

    @Test
    fun `QuickBooks gets its own accounts, dates and steps`() = open { activity ->
        activity.choose(R.id.quickbooks_button)
        val last = month(1).lastDay
        val dayFirst = "%02d/%02d/%d".format(last.day, last.month, last.year)
        val lines = activity.lines()
        assertFalse(lines.any { it.startsWith("Country") || it.startsWith("VAT on these sales") })
        assertTrue(lines.contains("VAT at 20% | VAT Control | £2.00"))
        assertEquals("Dated | $dayFirst", lines.last())

        activity.line("Dated").performClick()
        pickInDialog(1)
        val monthFirst = "%02d/%02d/%d".format(last.month, last.day, last.year)
        assertEquals("Dated | $monthFirst", activity.lines().last())

        val file = saveFile(activity)
        assertTrue(file.startsWith("Journal No.,Journal Date,Account Name,"))
        assertTrue(file.contains(",$monthFirst,Numo bitcoin,Bitcoin received,12.00,"))
        assertEquals(5, steps(activity).size)
        assertTrue(steps(activity)[3].contains("VAT codes"))
        assertTrue(share(activity).getStringExtra(Intent.EXTRA_TEXT).orEmpty().endsWith("\n   Card, Numo card\n   Bitcoin, Numo bitcoin"))
    }

    @Test
    fun `back goes one step back, and leaves once the file is saved`() = open { activity ->
        activity.choose(R.id.xero_button)
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isShown(R.id.xero_button))
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isShown(R.id.next_button))

        activity.choose(R.id.xero_button)
        saveFile(activity)
        assertFalse(activity.isFinishing)
        activity.onBackPressedDispatcher.onBackPressed()
        assertTrue(activity.isFinishing)
    }

    @Test
    fun `comes back to the same step after Android closed it`() {
        save(sale("last", 1_000), sale("before", 2_000, monthsAgo = 2))
        ActivityScenario.launch(AccountingExportActivity::class.java).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity {
                it.choose(R.id.quickbooks_button)
            }
            scenario.recreate()
            ShadowLooper.idleMainLooper()
            scenario.onActivity {
                assertTrue(it.isShown(R.id.save_button))
                assertEquals("Money received | £10.00", it.lines().first())
                saveFile(it)
            }
            scenario.recreate()
            ShadowLooper.idleMainLooper()
            scenario.onActivity {
                assertTrue(it.isShown(R.id.share_button))
                assertTrue(share(it).getStringExtra(Intent.EXTRA_TEXT).orEmpty().contains("QuickBooks").not())
            }
        }
    }

    @Test
    fun `left out sales are grouped by what to do, open, and switch currency`() {
        save(
            sale("pounds", 1_000), sale("pounds too", 1_000),
            sale("no rate", 0).copy(
                rawEntryUnit = "sat", enteredAmount = 500, amount = 500, bitcoinPrice = null,
                formattedAmount = "500 sat",
            ),
            sale("euros", 700, currency = "EUR").copy(formattedAmount = "€7.00"),
            sale("another month", 0, monthsAgo = 2).copy(bitcoinPrice = null, amount = 9),
        )
        val intent = LeftOutSalesActivity.intent(context, setOf(month(1)), null)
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
                    (it.findViewById<TextView>(R.id.amount) ?: it.findViewById(R.id.title) ?: it as TextView).text
                }.map { it.toString() }.toList()
                assertEquals(
                    listOf(
                        "2 sales left out",
                        "Enter by hand",
                        "Numo didn't save what they were worth in your currency.",
                        "500 sat",
                        "Export separately",
                        "They are in another currency.",
                        "€7.00",
                        "Switch to EUR",
                    ),
                    rows,
                )

                list.getChildAt(3).performClick()
                assertEquals(
                    TransactionDetailActivity::class.java.name,
                    shadowOf(activity).nextStartedActivity.component?.className,
                )
                list.getChildAt(7).performClick()
            }
            assertEquals(
                "EUR",
                scenario.result.resultData.getStringExtra(LeftOutSalesActivity.RESULT_CURRENCY),
            )
        }
    }

    @Test
    fun `switching currency starts over with the months in it`() {
        save(
            sale("pounds", 1_000), sale("pounds too", 1_000),
            sale("euros before", 300, monthsAgo = 2, currency = "EUR"),
        )
        open { activity ->
            assertEquals("£20.00", activity.text(R.id.total))
            activity.tap(R.id.left_out_link)
            val request = shadowOf(activity).nextStartedActivityForResult
            shadowOf(activity).receiveResult(
                request.intent, Activity.RESULT_OK,
                Intent().putExtra(LeftOutSalesActivity.RESULT_CURRENCY, "EUR"),
            )
            ShadowLooper.idleMainLooper()

            // Another currency has its own latest month
            assertEquals(listOf(false, true), activity.ticks())
            assertEquals("€3.00", activity.text(R.id.total))
        }
    }

    private companion object {
        val FILE: Uri = Uri.parse("content://files/export.csv")
    }
}
