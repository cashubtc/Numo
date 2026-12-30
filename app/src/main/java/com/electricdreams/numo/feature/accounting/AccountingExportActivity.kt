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
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.JournalCsvWriter
import com.electricdreams.numo.core.accounting.Ledger
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.databinding.ActivityAccountingExportBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ui.components.SettingsRowView
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.google.android.material.datepicker.CalendarConstraints
import com.google.android.material.datepicker.DateValidatorPointBackward
import com.google.android.material.datepicker.MaterialDatePicker
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import java.util.Calendar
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
        val ledger: Ledger,
        val mapping: AccountMapping,
        val vatRates: List<Int>,
        val rowCount: Int,
    ) {
        val missing = mapping.missingFor(ledger)
    }

    private lateinit var binding: ActivityAccountingExportBinding
    private val settings by lazy { AccountingSettings(this) }

    private var program = AccountingProgram.XERO
    private lateinit var firstDay: LedgerDay
    private lateinit var lastDay: LedgerDay
    private var currency: String? = null

    private var export: Export? = null
    private var loadJob: Job? = null

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri != null) save(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountingExportBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        program = settings.program
        val lastMonth = lastMonth()
        firstDay = savedInstanceState?.getIntArray(STATE_FIRST_DAY)?.toLedgerDay() ?: lastMonth.start
        lastDay = savedInstanceState?.getIntArray(STATE_LAST_DAY)?.toLedgerDay()
            ?: lastMonth.endInclusive
        currency = savedInstanceState?.getString(STATE_CURRENCY)

        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.programToggle.check(
            if (program == AccountingProgram.XERO) R.id.program_xero else R.id.program_quickbooks
        )
        binding.programToggle.addOnButtonCheckedListener { _, id, checked ->
            if (checked) {
                program = if (id == R.id.program_xero) {
                    AccountingProgram.XERO
                } else {
                    AccountingProgram.QUICKBOOKS
                }
                settings.program = program
                load()
            }
        }
        binding.periodRow.setOnClickListener { pickPeriod() }
        binding.currencyRow.setOnClickListener { pickCurrency() }
        binding.accountsRow.setOnClickListener { openAccounts() }
        binding.leftOutRow.setOnClickListener {
            startActivity(LeftOutSalesActivity.intent(this, firstDay, lastDay, currency))
        }
        binding.saveButton.setOnClickListener {
            val ready = export ?: return@setOnClickListener
            if (ready.missing.isNotEmpty()) openAccounts() else filePicker.launch(fileName())
        }
    }

    // Also picks up accounts filled in on the next screen
    override fun onStart() {
        super.onStart()
        load()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putIntArray(STATE_FIRST_DAY, firstDay.toIntArray())
        outState.putIntArray(STATE_LAST_DAY, lastDay.toIntArray())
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
        val sales = PaymentsHistoryActivity.getPaymentHistory(applicationContext)
        val ledger = LedgerBuilder.build(sales, firstDay..lastDay, currency)
        val vatRates = LedgerBuilder.vatRates(sales)
        // The header, and one row per line; Xero has fewer, as it posts the VAT itself
        val rowCount = 1 + ledger.entries.sumOf { entry ->
            entry.lines.count {
                program == AccountingProgram.QUICKBOOKS || it.account !is LedgerAccount.OutputVat
            }
        }
        return Export(ledger, settings.mapping(program, vatRates), vatRates, rowCount)
    }

    private fun render(export: Export) = with(binding) {
        val ledger = export.ledger
        val hasSales = ledger.saleCount > 0
        val tooLong = export.rowCount > program.maxRows

        periodRow.setTrailingText(
            getString(
                R.string.history_filter_date_range_format,
                AccountingText.day(firstDay), AccountingText.day(lastDay),
            )
        )
        currencyRow.isVisible = ledger.currencies.size > 1
        currencyRow.setTrailingText(ledger.currency)
        accountsRow.setTrailingText(
            if (export.missing.isEmpty()) {
                getString(R.string.accounting_accounts_ready)
            } else {
                resources.getQuantityString(
                    R.plurals.accounting_accounts_missing, export.missing.size, export.missing.size,
                )
            }
        )
        accountsRow.isVisible = hasSales

        salesRow.setTrailingText(ledger.saleCount.toString())
        showAmount(bitcoinRow, ledger, ledger.totalOf(LedgerAccount.BitcoinReceived))
        showAmount(cardRow, ledger, ledger.totalOf(LedgerAccount.CardClearing))
        showAmount(vatRow, ledger, -ledger.totalVat)
        showAmount(tipsRow, ledger, -ledger.totalOf(LedgerAccount.Tips))

        leftOutRow.isVisible = ledger.leftOut.isNotEmpty()
        leftOutRow.setTrailingText(ledger.leftOut.size.toString())

        note.text = if (tooLong) {
            getString(
                R.string.accounting_too_long,
                export.rowCount, program.displayName, program.maxRows,
            )
        } else {
            getString(R.string.accounting_note_once)
        }

        saveButton.isEnabled = hasSales && !tooLong
        saveButton.setText(
            if (export.missing.isEmpty()) R.string.accounting_save else R.string.accounting_fill_in
        )
        content.isInvisible = false
    }

    private fun showAmount(
        row: SettingsRowView,
        ledger: Ledger,
        hundredths: Long,
    ) {
        val currency = ledger.currency
        row.isVisible = hundredths != 0L && currency != null
        if (currency != null) {
            row.setTrailingText(Amount(hundredths, Amount.Currency.fromCode(currency)).toString())
        }
    }

    private fun openAccounts() {
        val export = export ?: return
        startActivity(
            AccountMappingActivity.intent(this, program, export.vatRates, export.missing)
        )
    }

    private fun pickPeriod() {
        // Up to yesterday: today's entry would be missing whatever is sold after the export
        val yesterday = MaterialDatePicker.todayInUtcMilliseconds() - DAY_MILLIS
        val picker = MaterialDatePicker.Builder.dateRangePicker()
            .setTitleText(R.string.history_filter_date_picker_title)
            .setCalendarConstraints(
                CalendarConstraints.Builder()
                    .setEnd(yesterday)
                    .setOpenAt(lastDay.toUtcMillis().coerceAtMost(yesterday))
                    .setValidator(DateValidatorPointBackward.before(yesterday))
                    .build()
            )
            .setSelection(Pair(firstDay.toUtcMillis(), lastDay.toUtcMillis()))
            .build()
        picker.addOnPositiveButtonClickListener { selection ->
            val start = selection.first ?: return@addOnPositiveButtonClickListener
            val end = selection.second ?: return@addOnPositiveButtonClickListener
            firstDay = LedgerDay.of(start, UTC)
            lastDay = LedgerDay.of(end, UTC)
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

    private fun fileName() = "numo-${program.key}-${firstDay.iso}-to-${lastDay.iso}.csv"

    private fun save(uri: Uri) {
        lifecycleScope.launch {
            val saved: Export? = withContext(ioDispatcher) {
                try {
                    // Read again: the app may have been closed while the file was being named
                    val export = createExport()
                    val csv = JournalCsvWriter(export.mapping) {
                        AccountingText.account(this@AccountingExportActivity, it)
                    }.write(export.ledger)
                    contentResolver.openOutputStream(uri, "wt")
                        ?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                        ?: throw IOException("No stream for the chosen file")
                    export
                } catch (e: Exception) {
                    Log.e(TAG, "Couldn't save the accounting export", e)
                    null
                }
            }
            if (saved == null) {
                Toast.makeText(
                    this@AccountingExportActivity, R.string.accounting_save_failed, Toast.LENGTH_LONG,
                ).show()
            } else {
                showSaved(saved)
            }
        }
    }

    /** Says what the file can't do by itself, now that the merchant is about to import it. */
    private fun showSaved(export: Export) {
        val nextStep = when {
            export.mapping.program == AccountingProgram.XERO -> R.string.accounting_note_xero
            export.ledger.totalVat != 0L -> R.string.accounting_note_quickbooks_vat
            else -> null
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.accounting_saved)
            .apply { if (nextStep != null) setMessage(nextStep) }
            .setPositiveButton(android.R.string.ok, null)
            .show()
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
        private const val STATE_FIRST_DAY = "first_day"
        private const val STATE_LAST_DAY = "last_day"
        private const val STATE_CURRENCY = "currency"
        private const val DAY_MILLIS = 24 * 60 * 60 * 1000L
        private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

        @Volatile
        var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

        fun intent(context: Context) =
            Intent(context, AccountingExportActivity::class.java)
    }
}

internal fun LedgerDay.toIntArray(): IntArray = intArrayOf(year, month, day)

internal fun IntArray.toLedgerDay(): LedgerDay = LedgerDay(this[0], this[1], this[2])
