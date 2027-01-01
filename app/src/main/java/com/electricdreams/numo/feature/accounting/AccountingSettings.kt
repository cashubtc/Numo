package com.electricdreams.numo.feature.accounting

import android.content.Context
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerMonth
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.core.accounting.StandardAccounts
import com.electricdreams.numo.core.accounting.XeroCountry
import com.electricdreams.numo.core.prefs.PreferenceStore

/** One month the merchant saved a file for. */
data class SavedMonth(
    val program: AccountingProgram,
    val month: LedgerMonth,
    val currency: String,
    val savedAt: Long,
)

/**
 * What the merchant changed from the standard accounts, and which months were saved. The program
 * isn't here: every export asks for it.
 */
class AccountingSettings(context: Context) {

    private val prefs = PreferenceStore.app(context)

    fun xeroCountry(currency: String): XeroCountry {
        val saved = prefs.getString("accounting_xero_country_$currency")
        return XeroCountry.entries.firstOrNull { it.name == saved }
            ?: XeroCountry.forCurrency(currency)
    }

    fun setXeroCountry(currency: String, country: XeroCountry) =
        prefs.putString("accounting_xero_country_$currency", country.name)

    /** Only QuickBooks needs it: Xero files have the year first. */
    fun dateFormat(currency: String): FileDateFormat {
        val saved = prefs.getString("accounting_date_format_$currency")
        return FileDateFormat.entries.firstOrNull { it.key == saved }
            ?: FileDateFormat.forCurrency(currency)
    }

    fun setDateFormat(currency: String, format: FileDateFormat) =
        prefs.putString("accounting_date_format_$currency", format.key)

    /** What Numo fills in until the merchant changes it. */
    fun suggestion(program: AccountingProgram, currency: String, field: MappingField): String? = when {
        // Pennies aren't worth an account of their own
        field == ROUNDING -> value(program, currency, SALES)
        program == AccountingProgram.XERO ->
            StandardAccounts.forXero(xeroCountry(currency), field)
        else -> StandardAccounts.forQuickBooks(currency, field)
    }

    fun mapping(program: AccountingProgram, currency: String) =
        AccountMapping(program, dateFormat(currency)) { value(program, currency, it) }

    private fun value(program: AccountingProgram, currency: String, field: MappingField): String? =
        prefs.getString(key(program, currency, field)).orEmpty().trim()
            .ifEmpty { suggestion(program, currency, field) }

    /** An empty [value] brings the suggestion back. */
    fun setValue(program: AccountingProgram, currency: String, field: MappingField, value: String) =
        prefs.putString(key(program, currency, field), value.trim())

    fun savedMonths(currency: String): List<SavedMonth> = prefs.getString(KEY_SAVED_MONTHS)
        .orEmpty().lines().mapNotNull(::parse).filter { it.currency == currency }

    fun addSavedMonths(saved: List<SavedMonth>) {
        val lines = saved.map { "${it.program.key} ${it.month.iso} ${it.currency} ${it.savedAt}" }
        val before = prefs.getString(KEY_SAVED_MONTHS).orEmpty().lines().filter { it.isNotEmpty() }
        prefs.putString(KEY_SAVED_MONTHS, (before + lines).joinToString("\n"))
    }

    private fun parse(line: String): SavedMonth? {
        val parts = line.split(" ")
        if (parts.size != 4) return null
        return SavedMonth(
            program = AccountingProgram.entries.firstOrNull { it.key == parts[0] } ?: return null,
            month = LedgerMonth.parse(parts[1]) ?: return null,
            currency = parts[2],
            savedAt = parts[3].toLongOrNull() ?: return null,
        )
    }

    /** A tax rate has another name in another country, so a changed one stays with its country. */
    private fun key(program: AccountingProgram, currency: String, field: MappingField): String {
        val country = if (field is MappingField.Account) "" else "${xeroCountry(currency).name}_"
        return "accounting_${program.key}_$country${field.key}"
    }

    private companion object {
        const val KEY_SAVED_MONTHS = "accounting_saved_months"
        val SALES = MappingField.Account(LedgerAccount.SalesWithoutVatDetails)
        val ROUNDING = MappingField.Account(LedgerAccount.Rounding)
    }
}
