package com.electricdreams.numo.core.accounting

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** A calendar day on the merchant's clock. */
data class LedgerDay(val year: Int, val month: Int, val day: Int) : Comparable<LedgerDay> {

    /** For example 2026-12-31 */
    val iso: String get() = String.format(Locale.US, "%04d-%02d-%02d", year, month, day)

    override fun compareTo(other: LedgerDay): Int =
        compareValuesBy(this, other, { it.year }, { it.month }, { it.day })

    /** The last day of this day's month */
    fun endOfMonth(): LedgerDay = GregorianCalendar(year, month - 1, 1).let {
        copy(day = it.getActualMaximum(Calendar.DAY_OF_MONTH))
    }

    companion object {
        /** Reads [iso] back; null for anything else. */
        fun parse(iso: String): LedgerDay? {
            val parts = iso.split("-").map { it.toIntOrNull() ?: return null }
            return if (parts.size == 3) LedgerDay(parts[0], parts[1], parts[2]) else null
        }

        fun of(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): LedgerDay {
            val calendar = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
            return LedgerDay(
                calendar.get(Calendar.YEAR),
                calendar.get(Calendar.MONTH) + 1,
                calendar.get(Calendar.DAY_OF_MONTH),
            )
        }
    }
}

/** What a line of a journal is for. The merchant says which account each one goes to. */
sealed interface LedgerAccount {
    data object BitcoinReceived : LedgerAccount
    data object CardClearing : LedgerAccount

    /** Sales without their VAT, at one VAT percentage */
    data class Sales(val vatRate: Int) : LedgerAccount

    /** Typed amounts, and items Numo has no VAT for. Numo doesn't know if VAT applies. */
    data object SalesWithoutVatDetails : LedgerAccount

    data class OutputVat(val vatRate: Int) : LedgerAccount
    data object Tips : LedgerAccount
    data object Rounding : LedgerAccount
}

/** [amount] is in hundredths of the entry's currency. Debits are positive, credits negative. */
data class LedgerLine(val account: LedgerAccount, val amount: Long)

/**
 * Everything sold in one calendar month, or the part of it that was asked for, in one currency.
 * One journal a month keeps the work in the accounting program to one draft: Xero and QuickBooks
 * both need something set by hand on each. The lines always add up to zero.
 */
data class JournalEntry(
    val firstDay: LedgerDay,
    /** Also the date of the journal */
    val lastDay: LedgerDay,
    val currency: String,
    val lines: List<LedgerLine>,
) {

    init {
        check(lines.sumOf { it.amount } == 0L) { "Journal for ${lastDay.iso} doesn't balance" }
    }

    fun amountOf(account: LedgerAccount): Long =
        lines.filter { it.account == account }.sumOf { it.amount }
}

/** Why a paid sale can't be booked. */
enum class LeftOutReason {
    /** No bitcoin price was saved with it */
    NO_PRICE,

    /** A price was saved, but not in which currency */
    UNKNOWN_CURRENCY,

    /** A card sale saved before Numo kept what the card was charged */
    NO_CARD_AMOUNT,

    /** Paid in a mint's own unit instead of sats */
    CUSTOM_UNIT,

    /** Has an item priced in sats with VAT on. Checkout doesn't add VAT to those. */
    SATS_ITEM_WITH_VAT,

    /** The saved items can't be read, or don't add up to what was charged */
    ITEMS_DONT_MATCH,

    /** Fine, but in another currency than the file */
    OTHER_CURRENCY,
}

data class LeftOutSale(
    val id: String,
    val millis: Long,
    val reason: LeftOutReason,
    /** Set for [LeftOutReason.OTHER_CURRENCY] */
    val currency: String? = null,
)

/** The books for a period: one journal per month, and every paid sale that isn't in them. */
data class Ledger(
    val currency: String?,
    val entries: List<JournalEntry>,
    val saleCount: Int,
    val leftOut: List<LeftOutSale>,
    /** Every currency with sales that can be booked in the period */
    val currencies: List<String>,
) {
    fun totalOf(account: LedgerAccount): Long = entries.sumOf { it.amountOf(account) }

    /** Everything customers paid, tips and VAT included */
    val totalReceived: Long
        get() = totalOf(LedgerAccount.BitcoinReceived) + totalOf(LedgerAccount.CardClearing)

    val totalVat: Long
        get() = entries.sumOf { entry ->
            entry.lines.filter { it.account is LedgerAccount.OutputVat }.sumOf { it.amount }
        }
}
