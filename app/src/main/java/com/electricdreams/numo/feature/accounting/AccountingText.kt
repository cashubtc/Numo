package com.electricdreams.numo.feature.accounting

import android.content.Context
import android.graphics.Paint
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import com.electricdreams.numo.R
import com.electricdreams.numo.core.accounting.LedgerAccount
import com.electricdreams.numo.core.accounting.LedgerDay
import com.electricdreams.numo.core.accounting.LedgerMonth
import com.electricdreams.numo.core.accounting.XeroCountry
import com.electricdreams.numo.core.model.Amount
import java.text.SimpleDateFormat
import java.util.GregorianCalendar
import java.util.Locale
import kotlin.math.abs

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
        (if (hundredths < 0) "-" else "") +
            Amount(abs(hundredths), Amount.Currency.fromCode(currency)).toString()

    /** For example December 2026 */
    fun month(context: Context, month: LedgerMonth): String {
        val locale = context.resources.configuration.locales[0]
        return SimpleDateFormat(DateFormat.getBestDateTimePattern(locale, "yMMMM"), locale)
            .format(month.firstDay.noon())
    }

    /** With the year only when it isn't this one */
    fun day(context: Context, day: LedgerDay): String = day(context, day.noon())

    fun day(context: Context, millis: Long): String =
        DateUtils.formatDateTime(
            context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
        )

    fun country(context: Context, country: XeroCountry): String =
        country.code?.let {
            Locale.Builder().setRegion(it).build()
                .getDisplayCountry(context.resources.configuration.locales[0])
        }
            ?: context.getString(R.string.accounting_country_other)

    /** Noon, so that no time zone or clock change moves it to another day */
    private fun LedgerDay.noon(): Long = GregorianCalendar(year, month - 1, day, 12, 0).timeInMillis
}

/** Underlines the text and makes it act, and sound to a screen reader, like the button it is. */
internal fun TextView.setLink(onClick: () -> Unit) {
    paintFlags = paintFlags or Paint.UNDERLINE_TEXT_FLAG
    setButton(onClick)
}

/** Says to a screen reader that the whole view is a button. */
internal fun View.setButton(onClick: () -> Unit) {
    setOnClickListener { onClick() }
    describeAs { it.className = Button::class.java.name }
}

/** Says to a screen reader that the whole view is a checkbox. */
internal fun View.describeAsCheckBox(isChecked: () -> Boolean) = describeAs {
    it.className = CheckBox::class.java.name
    it.isCheckable = true
    it.isChecked = isChecked()
}

private fun View.describeAs(change: (AccessibilityNodeInfoCompat) -> Unit) =
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(
            host: View,
            info: AccessibilityNodeInfoCompat,
        ) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            change(info)
        }
    })
