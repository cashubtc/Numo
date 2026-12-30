package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.text.format.DateFormat
import com.electricdreams.numo.core.accounting.AccountMapping
import com.electricdreams.numo.core.accounting.AccountingProgram
import com.electricdreams.numo.core.accounting.FileDateFormat
import com.electricdreams.numo.core.accounting.MappingField
import com.electricdreams.numo.core.prefs.PreferenceStore

/** What the merchant filled in for each accounting program, and the program used last. */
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
        return FileDateFormat.entries.firstOrNull { it.key == saved } ?: phoneDateFormat()
    }

    fun setDateFormat(program: AccountingProgram, format: FileDateFormat) =
        prefs.putString(key(program, KEY_DATE_FORMAT), format.key)

    fun mapping(program: AccountingProgram, vatRates: List<Int>): AccountMapping = AccountMapping(
        program = program,
        dateFormat = dateFormat(program),
        values = AccountMapping.allFields(program, vatRates)
            .associate { it.key to value(program, it) },
    )

    private fun phoneDateFormat(): FileDateFormat {
        val order = DateFormat.getDateFormatOrder(context)
        return if (order.firstOrNull() == 'M') FileDateFormat.MONTH_FIRST else FileDateFormat.DAY_FIRST
    }

    private fun key(program: AccountingProgram, name: String) = "accounting_${program.key}_$name"

    private companion object {
        const val KEY_PROGRAM = "accounting_program"
        const val KEY_DATE_FORMAT = "date_format"
    }
}
