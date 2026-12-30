package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.util.Pair
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.JournalCsvWriter
import com.electricdreams.numo.core.accounting.Ledger
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.SavedExport
import com.electricdreams.numo.core.accounting.SavedExports
import com.electricdreams.numo.databinding.ActivityAccountingExportBinding
import com.electricdreams.numo.databinding.ComponentAccountingAmountBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.google.android.material.datepicker.CalendarConstraints
import com.google.android.material.datepicker.DateValidatorPointBackward
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saves the sales of a period as a journal file for Xero or QuickBooks. */
class AccountingExportActivity : AppCompatActivity() {

    /** Everything the screen shows, worked out together from one read of the history. */
    private class Export(
        val program: AccountingProgram,
        val ledger: Ledger,
        val mapping: AccountMapping,
        val rowCount: Int,
        /** An earlier file with some of the same days */
        val savedBefore: SavedExport?,
    ) {
        val missing = mapping.missingFor(ledger)
        val isTooLong = rowCount > program.maxRows
    }

    private lateinit var binding: ActivityAccountingExportBinding
    private val settings by lazy { AccountingSettings(this) }

    private lateinit var days: ClosedRange<LedgerDay>
    private var currency: String? = null

    private var export: Export? = null
    private var loadJob: Job? = null

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri != null) save(uri)
        }

    private val leftOutSales =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            result.data?.getStringExtra(LeftOutSalesActivity.RESULT_CURRENCY)?.let {
                currency = it
                load()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountingExportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        days = savedInstanceState?.getDays() ?: lastMonth()
        currency = savedInstanceState?.getString(STATE_CURRENCY)

        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.periodButton.setOnClickListener { pickPeriod() }
        binding.currencyButton.setOnClickListener { pickCurrency() }
        binding.programRow.setOnClickListener { openSetup() }
        binding.leftOutLink.setLink {
            leftOutSales.launch(LeftOutSalesActivity.intent(this, days, currency))
        }
        binding.saveButton.setOnClickListener {
            val ready = export ?: return@setOnClickListener
            if (ready.missing.isNotEmpty()) openSetup() else filePicker.launch(fileName())
        }
    }

    // Also picks up what was filled in on the next screen
    override fun onStart() {
        super.onStart()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putDays(days)
        outState.putString(STATE_CURRENCY, currency)
    }

    private fun load() {
        loadJob?.cancel()
        loadJob = lifecycleScope.launch {
            val loaded = withContext(ioDispatcher) { createExport() }
            export = loaded
            render(loaded)
        }
    }

    private fun createExport(): Export {
        val program = settings.program
        val sales = PaymentsHistoryActivity.getPaymentHistory(applicationContext)
        val ledger = LedgerBuilder.build(sales, days, currency)
        // The header, and one row per line; Xero has fewer, as it posts the VAT itself
        val rowCount = 1 + ledger.entries.sumOf { entry ->
            entry.lines.count {
                program == AccountingProgram.QUICKBOOKS || it.account !is LedgerAccount.OutputVat
            }
        }
        return Export(
            program = program,
            ledger = ledger,
            mapping = settings.mapping(program, LedgerBuilder.vatRates(sales)),
            rowCount = rowCount,
            savedBefore =
                SavedExports.conflict(settings.savedExports(program), days, ledger.currency),
        )
    }

    private fun render(export: Export) = with(binding) {
        val ledger = export.ledger
        val hasSales = ledger.saleCount > 0
        val leftOut = ledger.leftOut.size

        periodButton.text = AccountingText.period(this@AccountingExportActivity, days)
        currencyButton.isVisible = ledger.currencies.size > 1
        currencyButton.text = ledger.currency

        total.text = ledger.currency?.let { AccountingText.amount(ledger.totalReceived, it) }
            ?: getString(R.string.accounting_nothing)
        saleCount.isVisible = hasSales
        saleCount.text = resources.getQuantityString(
            R.plurals.accounting_sales_count, ledger.saleCount, ledger.saleCount,
        )
        leftOutLink.isVisible = leftOut > 0
        leftOutLink.text =
            resources.getQuantityString(R.plurals.accounting_left_out_count, leftOut, leftOut)

        val bitcoin = ledger.totalOf(LedgerAccount.BitcoinReceived)
        val card = ledger.totalOf(LedgerAccount.CardClearing)
        val tips = -ledger.totalOf(LedgerAccount.Tips)
        showAmount(bitcoinLine, R.string.accounting_account_bitcoin, bitcoin, ledger.currency)
        showAmount(cardLine, R.string.accounting_account_card, card, ledger.currency)
        showAmount(vatLine, R.string.accounting_vat_in_total, -ledger.totalVat, ledger.currency)
        showAmount(tipsLine, R.string.accounting_tips_in_total, tips, ledger.currency)
        inTotalRule.isVisible = vatLine.root.isVisible || tipsLine.root.isVisible
        programRule.isVisible = hasSales

        programRow.setTitle(export.program.displayName)
        programRow.setSubtitle(
            when {
                // Without sales nothing is needed, and "filled in" would be wrong
                !hasSales -> null
                export.missing.isEmpty() -> getString(R.string.accounting_accounts_filled)
                else -> resources.getQuantityString(
                    R.plurals.accounting_accounts_missing, export.missing.size, export.missing.size,
                )
            }
        )

        note.text = noteFor(export)
        saveButton.isEnabled = hasSales && !export.isTooLong
        saveButton.setText(
            when {
                export.missing.isNotEmpty() -> R.string.accounting_fill_in
                export.savedBefore?.covers(days) == true -> R.string.accounting_save_again
                else -> R.string.accounting_save
            }
        )
        content.isInvisible = false
        footer.isInvisible = false
    }

    /** The one thing to know before pressing the button, or why it can't be pressed. */
    private fun noteFor(export: Export): String {
        val savedBefore = export.savedBefore
        return when {
            export.ledger.saleCount == 0 -> getString(R.string.accounting_note_choose_period)
            export.isTooLong -> getString(
                R.string.accounting_too_long,
                export.rowCount, export.program.displayName, export.program.maxRows,
            )
            savedBefore != null -> getString(
                R.string.accounting_note_saved_before,
                AccountingText.period(this, savedBefore.firstDay..savedBefore.lastDay),
                export.program.displayName,
                DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(savedBefore.savedAt)),
            )
            else -> getString(R.string.accounting_note_on_phone)
        }
    }

    private fun showAmount(
        line: ComponentAccountingAmountBinding,
        label: Int,
        hundredths: Long,
        currency: String?,
    ) {
        line.root.isVisible = hundredths != 0L && currency != null
        line.label.setText(label)
        line.amount.text = currency?.let { AccountingText.amount(hundredths, it) }
    }

    private fun openSetup() {
        startActivity(AccountingSetupActivity.intent(this, days, currency))
    }

    private fun pickPeriod() {
        // Up to yesterday: today's sales would be missing whatever is sold after the export
        val yesterday = MaterialDatePicker.todayInUtcMilliseconds() - DAY_MILLIS
        val picker = MaterialDatePicker.Builder.dateRangePicker()
            .setTitleText(R.string.history_filter_date_picker_title)
            .setCalendarConstraints(
                CalendarConstraints.Builder()
                    .setEnd(yesterday)
                    .setOpenAt(days.endInclusive.toUtcMillis().coerceAtMost(yesterday))
                    .setValidator(DateValidatorPointBackward.before(yesterday))
                    .build()
            )
            .setSelection(Pair(days.start.toUtcMillis(), days.endInclusive.toUtcMillis()))
            .build()
        picker.addOnPositiveButtonClickListener { selection ->
            val start = selection.first ?: return@addOnPositiveButtonClickListener
            val end = selection.second ?: return@addOnPositiveButtonClickListener
            days = LedgerDay.of(start, UTC)..LedgerDay.of(end, UTC)
            load()
        }
        picker.show(supportFragmentManager, "ACCOUNTING_PERIOD")
    }

    private fun pickCurrency() {
        val ledger = export?.ledger ?: return
        val options = ledger.currencies.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.accounting_currency)
            .setSingleChoiceItems(options, options.indexOf(ledger.currency)) { dialog, index ->
                currency = options[index]
                dialog.dismiss()
                load()
            }
            .show()
    }

    private fun fileName() =
        "numo-${settings.program.key}-${days.start.iso}-to-${days.endInclusive.iso}.csv"

    private fun save(uri: Uri) {
        lifecycleScope.launch {
            val saved = withContext(ioDispatcher) { write(uri) }
            if (saved == null) {
                Toast.makeText(
                    this@AccountingExportActivity, R.string.accounting_save_failed, Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            load()
            lifecycle.withStarted {
                AccountingSavedSheet.show(
                    supportFragmentManager, uri, fileName(), saved.program, saved.ledger,
                )
            }
        }
    }

    /** Writes the file and remembers its days, or returns null when it couldn't be written. */
    private fun write(uri: Uri): Export? = try {
        // Read again: the app may have been closed while the file was being named
        val export = createExport()
        val csv = JournalCsvWriter(export.mapping) { AccountingText.account(this, it) }
            .write(export.ledger)
        contentResolver.openOutputStream(uri, "wt")
            ?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
            ?: throw IOException("No stream for the chosen file")
        export.ledger.currency?.let { currency ->
            settings.addSavedExport(
                export.program,
                SavedExport(days.start, days.endInclusive, currency, System.currentTimeMillis()),
            )
        }
        export
    } catch (e: Exception) {
        Log.e(TAG, "Couldn't save the accounting export", e)
        null
    }

    private fun lastMonth(): ClosedRange<LedgerDay> {
        val calendar = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }
        calendar.add(Calendar.DAY_OF_MONTH, -1)
        val end = LedgerDay.of(calendar.timeInMillis)
        return end.copy(day = 1)..end
    }

    private fun LedgerDay.toUtcMillis(): Long = Calendar.getInstance(UTC).apply {
        clear()
        set(year, month - 1, day)
    }.timeInMillis

    companion object {
        private const val TAG = "AccountingExport"
        private const val STATE_CURRENCY = "currency"
        private const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

        @Volatile
        var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

        fun intent(context: Context) =
            Intent(context, AccountingExportActivity::class.java)
    }
}

private const val KEY_FIRST_DAY = "first_day"
private const val KEY_LAST_DAY = "last_day"

internal fun Bundle.putDays(days: ClosedRange<LedgerDay>) {
    putString(KEY_FIRST_DAY, days.start.iso)
    putString(KEY_LAST_DAY, days.endInclusive.iso)
}

internal fun Bundle.getDays(): ClosedRange<LedgerDay>? {
    val first = getString(KEY_FIRST_DAY)?.let(LedgerDay::parse) ?: return null
    val last = getString(KEY_LAST_DAY)?.let(LedgerDay::parse) ?: return null
    return first..last
}
