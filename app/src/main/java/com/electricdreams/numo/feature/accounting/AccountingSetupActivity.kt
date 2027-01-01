package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.Ledger
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerBuilder
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.databinding.ActivityAccountingSetupBinding
import com.electricdreams.numo.databinding.ItemAccountingFieldBinding
import com.electricdreams.numo.databinding.ItemAccountingSectionBinding
import com.electricdreams.numo.feature.history.PaymentsHistoryActivity
import com.electricdreams.numo.ui.util.applySettingsWindowInsets
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Which accounting program the shop uses, and which account each part of a sale goes to in it.
 * Set up once, and saved while typing.
 */
class AccountingSetupActivity : AppCompatActivity() {

    /** Fields that belong together, shown side by side under one title */
    private class Section(val title: String, val help: String?, val fields: List<Field>)

    private class Field(val label: String, val target: MappingField)

    private lateinit var binding: ActivityAccountingSetupBinding
    private val settings by lazy { AccountingSettings(this) }
    private var vatRates: List<Int> = emptyList()
    private var ledger: Ledger? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAccountingSetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySettingsWindowInsets(this, binding.root)
        binding.topBar.onNavClick { onBackPressedDispatcher.onBackPressed() }
        binding.sendList.setLink { sendList() }

        binding.programToggle.check(
            if (settings.program == AccountingProgram.XERO) R.id.program_xero else R.id.program_quickbooks
        )
        binding.programToggle.addOnButtonCheckedListener { _, id, checked ->
            if (checked) {
                settings.program = if (id == R.id.program_xero) {
                    AccountingProgram.XERO
                } else {
                    AccountingProgram.QUICKBOOKS
                }
                render()
            }
        }

        val example = LedgerDay(2026, 12, 31)
        binding.dateDayFirst.text = FileDateFormat.DAY_FIRST.format(example)
        binding.dateMonthFirst.text = FileDateFormat.MONTH_FIRST.format(example)
        binding.dateToggle.addOnButtonCheckedListener { _, id, checked ->
            val format =
                if (id == R.id.date_day_first) FileDateFormat.DAY_FIRST else FileDateFormat.MONTH_FIRST
            // Showing the guess must not save it: it follows the shop's currency until chosen
            if (checked && format != settings.dateFormat(settings.program)) {
                settings.setDateFormat(settings.program, format)
            }
        }

        lifecycleScope.launch {
            withContext(AccountingExportActivity.ioDispatcher) {
                val sales = PaymentsHistoryActivity.getPaymentHistory(applicationContext)
                vatRates = LedgerBuilder.vatRates(sales)
                ledger = intent.extras?.getDays()?.let {
                    LedgerBuilder.build(sales, it, intent.getStringExtra(EXTRA_CURRENCY))
                }
            }
            render()
            binding.content.isInvisible = false
        }
    }

    private fun render() {
        val program = settings.program
        // Xero reads dates with the year first everywhere, so it has nothing to choose
        val asksForDates = program == AccountingProgram.QUICKBOOKS
        binding.dateTitle.isVisible = asksForDates
        binding.dateToggle.isVisible = asksForDates
        binding.dateTitle.text = getString(R.string.accounting_dates_title, program.displayName)
        binding.dateToggle.check(
            if (settings.dateFormat(program) == FileDateFormat.DAY_FIRST) {
                R.id.date_day_first
            } else {
                R.id.date_month_first
            }
        )
        binding.intro.setText(
            if (program == AccountingProgram.XERO) {
                R.string.accounting_intro_xero
            } else {
                R.string.accounting_intro_quickbooks
            }
        )

        val needed = ledger?.let { settings.mapping(program, vatRates).neededFor(it) }
        val inputs = mutableListOf<TextInputEditText>()
        binding.sections.removeAllViews()
        sections(program).forEach { section ->
            val view = ItemAccountingSectionBinding.inflate(layoutInflater, binding.sections, true)
            view.title.text = section.title
            view.help.isVisible = section.help != null
            view.help.text = section.help
            listOf(view.first, view.second).forEachIndexed { index, row ->
                val field = section.fields.getOrNull(index)
                row.root.isVisible = field != null
                if (field != null) {
                    bind(row, program, field, isNeeded = needed == null || field.target in needed)
                    inputs += row.input
                }
            }
        }
        inputs.zipWithNext { input, next -> input.setNext(next) }
        inputs.lastOrNull()?.imeOptions = EditorInfo.IME_ACTION_DONE
    }

    /** Across before down: by itself Android skips the field beside this one. */
    private fun TextInputEditText.setNext(next: TextInputEditText) {
        setOnEditorActionListener { _, _, key ->
            // A physical Enter key comes twice, and moving when it is pressed would let its
            // release move on from the next field too
            key?.action == KeyEvent.ACTION_DOWN || next.requestFocus()
        }
    }

    private fun bind(
        row: ItemAccountingFieldBinding,
        program: AccountingProgram,
        field: Field,
        isNeeded: Boolean,
    ) {
        row.root.hint = field.label
        // The fields share one ID, so Android would restore the last one's text into all of them
        row.input.isSaveEnabled = false
        row.input.setText(settings.value(program, field.target))
        // Most fields are needed, so only the ones that can stay empty say something
        fun showUse() {
            row.root.helperText = getString(R.string.accounting_field_not_used)
                .takeIf { !isNeeded && row.input.text.isNullOrBlank() }
        }
        showUse()
        row.input.doAfterTextChanged {
            settings.setValue(program, field.target, it?.toString().orEmpty().trim())
            showUse()
        }
    }

    private fun sections(program: AccountingProgram): List<Section> = buildList {
        val isXero = program == AccountingProgram.XERO
        val salesLabel = getString(
            if (isXero) R.string.accounting_field_code else R.string.accounting_field_sales_account
        )
        fun account(label: Int, account: LedgerAccount) =
            Field(getString(label), MappingField.Account(account))

        add(
            Section(
                getString(R.string.accounting_section_money),
                getString(R.string.accounting_section_money_help_xero).takeIf { isXero },
                listOf(
                    account(R.string.accounting_field_bitcoin, LedgerAccount.BitcoinReceived),
                    account(R.string.accounting_field_card, LedgerAccount.CardClearing),
                ),
            )
        )
        vatRates.forEach { rate ->
            add(
                Section(
                    getString(R.string.accounting_account_sales, rate), null,
                    listOf(
                        Field(salesLabel, MappingField.Account(LedgerAccount.Sales(rate))),
                        if (isXero) {
                            Field(
                                getString(R.string.accounting_field_tax_rate),
                                MappingField.TaxRate(rate),
                            )
                        } else {
                            account(
                                R.string.accounting_field_vat_account, LedgerAccount.OutputVat(rate),
                            )
                        },
                    ),
                )
            )
        }
        add(
            Section(
                getString(R.string.accounting_account_sales_other),
                getString(R.string.accounting_account_sales_other_help),
                listOfNotNull(
                    Field(salesLabel, MappingField.Account(LedgerAccount.SalesWithoutVatDetails)),
                    Field(getString(R.string.accounting_field_tax_rate), MappingField.NoTaxRate)
                        .takeIf { isXero },
                ),
            )
        )
        add(
            Section(
                getString(R.string.accounting_section_tips_rounding), null,
                listOf(
                    account(R.string.accounting_account_tips, LedgerAccount.Tips),
                    account(R.string.accounting_field_rounding, LedgerAccount.Rounding),
                ),
            )
        )
    }

    /** The same list as text, for the person who knows the accounts. */
    private fun sendList() {
        val program = settings.program
        val list = sections(program).joinToString("\n\n") { section ->
            val fields = section.fields.joinToString("\n") {
                "${it.label}: ${settings.value(program, it.target)}".trimEnd()
            }
            listOfNotNull(section.title, section.help, fields).joinToString("\n")
        }
        val message = getString(R.string.accounting_list_message, program.displayName)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, "$message\n\n$list")
        startActivity(Intent.createChooser(send, null))
    }

    companion object {
        private const val EXTRA_CURRENCY = "currency"

        /** [days] and [currency] say which fields the merchant needs right now. */
        fun intent(context: Context, days: ClosedRange<LedgerDay>, currency: String?): Intent =
            Intent(context, AccountingSetupActivity::class.java)
                .putExtras(Bundle().apply { putDays(days) })
                .putExtra(EXTRA_CURRENCY, currency)
    }
}
