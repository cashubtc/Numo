package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.graphics.Paint
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.model.Amount
import java.text.SimpleDateFormat
import java.util.GregorianCalendar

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

    fun amount(hundredths: Long, currency: String): String =
        Amount(hundredths, Amount.Currency.fromCode(currency)).toString()

    /** A whole month by its name, anything else as a range of days. */
    fun period(context: Context, days: ClosedRange<LedgerDay>): String {
        val (first, last) = days.start to days.endInclusive
        if (first.day == 1 && last == first.endOfMonth()) {
            val locale = context.resources.configuration.locales[0]
            return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "yMMMM"), locale)
                .format(first.noon())
        }
        return DateUtils.formatDateRange(
            context, first.noon(), last.noon(),
            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH,
        )
    }

    /** Noon, so that no time zone or clock change moves it to another day */
    private fun LedgerDay.noon(): Long = GregorianCalendar(year, month - 1, day, 12, 0).timeInMillis
}

/** Underlines the text and makes it act, and sound to a screen reader, like the button it is. */
internal fun TextView.setLink(onClick: () -> Unit) {
    paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
    setOnClickListener { onClick() }
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfoCompat,
        ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = Button::class.java.name
        }
    })
}
