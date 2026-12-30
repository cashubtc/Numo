package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.databinding.ActivityAccountMappingBinding
import com.electricdreams.numo.databinding.ItemAccountingFieldBinding
import com.electricdreams.numo.ui.util.applySettingsWindowInsets

/** Where the merchant enters which account each part of a sale goes to. Saved while typing. */
class AccountMappingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAccountMappingBinding
    private val settings by lazy { AccountingSettings(this) }
    private lateinit var program: AccountingProgram
    private var missing: Set<String> = emptySet()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountMappingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)

        program = AccountingProgram.entries
            .firstOrNull { it.key == intent.getStringExtra(EXTRA_PROGRAM) } ?: settings.program
        missing = intent.getStringArrayExtra(EXTRA_MISSING).orEmpty().toSet()

        binding.topBar.setTitle(getString(R.string.accounting_accounts_title, program.displayName))
        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.intro.setText(
            if (program == AccountingProgram.XERO) {
                R.string.accounting_accounts_intro_xero
            } else {
                R.string.accounting_accounts_intro_quickbooks
            }
        )

        val vatRates = intent.getIntArrayExtra(EXTRA_VAT_RATES)?.toList().orEmpty()
        AccountMapping.allFields(program, vatRates).forEach { addField(groupFor(it), it) }
        setupDateFormat()
    }

    private fun groupFor(field: MappingField): ViewGroup = when (field) {
        is MappingField.TaxRate, MappingField.NoTaxRate -> binding.salesFields
        is MappingField.Account -> when (field.account) {
            LedgerAccount.BitcoinReceived, LedgerAccount.CardClearing -> binding.moneyFields
            LedgerAccount.Tips, LedgerAccount.Rounding -> binding.otherFields
            else -> binding.salesFields
        }
    }

    private fun addField(group: ViewGroup, field: MappingField) {
        val row = ItemAccountingFieldBinding.inflate(layoutInflater, group, true)
        row.root.hint = AccountingText.field(this, field)
        // The fields share one ID, so Android would restore the last one's text into all of them
        row.input.isSaveEnabled = false
        row.input.setText(settings.value(program, field))
        showNeeded(row, field)
        row.input.doAfterTextChanged {
            settings.setValue(program, field, it?.toString().orEmpty().trim())
            showNeeded(row, field)
        }
    }

    private fun showNeeded(row: ItemAccountingFieldBinding, field: MappingField) {
        val needed = field.key in missing && row.input.text.isNullOrBlank()
        row.root.helperText = when {
            needed -> getString(R.string.accounting_field_needed)
            field == MappingField.Account(LedgerAccount.SalesWithoutVatDetails) ->
                getString(R.string.accounting_account_sales_other_help)
            else -> null
        }
    }

    private fun setupDateFormat() {
        val example = LedgerDay(2026, 12, 31)
        binding.dateDayFirst.text = FileDateFormat.DAY_FIRST.format(example)
        binding.dateMonthFirst.text = FileDateFormat.MONTH_FIRST.format(example)
        binding.dateHelp.text = getString(R.string.accounting_dates_help, program.displayName)
        binding.dateToggle.check(
            if (settings.dateFormat(program) == FileDateFormat.DAY_FIRST) {
                R.id.date_day_first
            } else {
                R.id.date_month_first
            }
        )
        binding.dateToggle.addOnButtonCheckedListener { _, id, checked ->
            if (checked) {
                settings.setDateFormat(
                    program,
                    if (id == R.id.date_day_first) {
                        FileDateFormat.DAY_FIRST
                    } else {
                        FileDateFormat.MONTH_FIRST
                    },
                )
            }
        }
    }

    companion object {
        private const val EXTRA_PROGRAM = "program"
        private const val EXTRA_VAT_RATES = "vat_rates"
        private const val EXTRA_MISSING = "missing"

        fun intent(
            context: Context,
            program: AccountingProgram,
            vatRates: List<Int>,
            missing: Set<MappingField>,
        ): Intent = Intent(context, AccountMappingActivity::class.java)
            .putExtra(EXTRA_PROGRAM, program.key)
            .putExtra(EXTRA_VAT_RATES, vatRates.toIntArray())
            .putExtra(EXTRA_MISSING, missing.map { it.key }.toTypedArray())
    }
}
