package com.electricdreams.numo.feature.accounting

import android.content.Context
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.LeftOutReason
import com.electricdreams.numo.core.accounting.LeftOutSale
import com.electricdreams.numo.core.accounting.MappingField
import java.text.DateFormat
import java.util.Calendar

/** The words for accounting terms, on screen and in the exported lines. */
internal object AccountingText {

    fun account(context: Context, account: LedgerAccount): String = when (account) {
        LedgerAccount.BitcoinReceived -> context.getString(R.string.accounting_account_bitcoin)
        LedgerAccount.CardClearing -> context.getString(R.string.accounting_account_card)
        is LedgerAccount.Sales ->
            context.getString(R.string.accounting_account_sales, account.vatRate)
        LedgerAccount.SalesWithoutVatDetails ->
            context.getString(R.string.accounting_account_sales_other)
        is LedgerAccount.OutputVat ->
            context.getString(R.string.accounting_account_vat, account.vatRate)
        LedgerAccount.Tips -> context.getString(R.string.accounting_account_tips)
        LedgerAccount.Rounding -> context.getString(R.string.accounting_account_rounding)
    }

    fun field(context: Context, field: MappingField): String = when (field) {
        is MappingField.Account -> account(context, field.account)
        is MappingField.TaxRate -> context.getString(R.string.accounting_tax_rate, field.vatRate)
        MappingField.NoTaxRate -> context.getString(R.string.accounting_tax_rate_none)
    }

    fun reason(context: Context, sale: LeftOutSale): String = when (sale.reason) {
        LeftOutReason.NO_PRICE -> context.getString(R.string.accounting_left_out_no_price)
        LeftOutReason.UNKNOWN_CURRENCY ->
            context.getString(R.string.accounting_left_out_unknown_currency)
        LeftOutReason.NO_CARD_AMOUNT ->
            context.getString(R.string.accounting_left_out_no_card_amount)
        LeftOutReason.CUSTOM_UNIT -> context.getString(R.string.accounting_left_out_custom_unit)
        LeftOutReason.SATS_ITEM_WITH_VAT ->
            context.getString(R.string.accounting_left_out_sats_item_with_vat)
        LeftOutReason.ITEMS_DONT_MATCH ->
            context.getString(R.string.accounting_left_out_items_dont_match)
        LeftOutReason.OTHER_CURRENCY ->
            context.getString(R.string.accounting_left_out_other_currency, sale.currency.orEmpty())
    }

    fun day(day: LedgerDay): String {
        val calendar = Calendar.getInstance().apply {
            clear()
            set(day.year, day.month - 1, day.day)
        }
        return DateFormat.getDateInstance(DateFormat.MEDIUM).format(calendar.time)
    }
}
