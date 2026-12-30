package com.electricdreams.numo.feature.accounting

import android.content.Context
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.core.accounting.SavedExport
import com.electricdreams.numo.core.prefs.PreferenceStore
import com.electricdreams.numo.core.util.CurrencyManager

/** What the merchant filled in and saved for each accounting program, and the one used last. */
class AccountingSettings(private val context: Context) {

    private val prefs = PreferenceStore.app(context)

    var program: AccountingProgram
        get() = prefs.getString(KEY_PROGRAM).let { saved ->
            AccountingProgram.entries.firstOrNull { it.key == saved } ?: AccountingProgram.XERO
        }
        set(value) = prefs.putString(KEY_PROGRAM, value.key)

    fun value(program: AccountingProgram, field: MappingField): String =
        prefs.getString(key(program, field.key)).orEmpty()

    fun setValue(program: AccountingProgram, field: MappingField, value: String) =
        prefs.putString(key(program, field.key), value)

    fun dateFormat(program: AccountingProgram): FileDateFormat {
        val saved = prefs.getString(key(program, KEY_DATE_FORMAT))
        return FileDateFormat.entries.firstOrNull { it.key == saved }
            ?: FileDateFormat.forCurrency(CurrencyManager.getInstance(context).getCurrentCurrency())
    }

    fun setDateFormat(program: AccountingProgram, format: FileDateFormat) =
        prefs.putString(key(program, KEY_DATE_FORMAT), format.key)

    fun mapping(program: AccountingProgram, vatRates: List<Int>): AccountMapping = AccountMapping(
        program = program,
        dateFormat = dateFormat(program),
        values = AccountMapping.allFields(program, vatRates)
            .associate { it.key to value(program, it) },
    )

    fun savedExports(program: AccountingProgram): List<SavedExport> =
        prefs.getString(key(program, KEY_SAVED_EXPORTS)).orEmpty().lines().mapNotNull(::parse)

    fun addSavedExport(program: AccountingProgram, export: SavedExport) {
        val lines = (savedExports(program) + export).joinToString("\n") {
            "${it.firstDay.iso} ${it.lastDay.iso} ${it.currency} ${it.savedAt}"
        }
        prefs.putString(key(program, KEY_SAVED_EXPORTS), lines)
    }

    private fun parse(line: String): SavedExport? {
        val parts = line.split(" ")
        if (parts.size != 4) return null
        return SavedExport(
            firstDay = LedgerDay.parse(parts[0]) ?: return null,
            lastDay = LedgerDay.parse(parts[1]) ?: return null,
            currency = parts[2],
            savedAt = parts[3].toLongOrNull() ?: return null,
        )
    }

    private fun key(program: AccountingProgram, name: String) = "accounting_${program.key}_$name"

    private companion object {
        const val KEY_PROGRAM = "accounting_program"
        const val KEY_DATE_FORMAT = "date_format"
        const val KEY_SAVED_EXPORTS = "saved_exports"
    }
}
