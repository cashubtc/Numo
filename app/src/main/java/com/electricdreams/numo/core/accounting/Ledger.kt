package com.electricdreams.numo.core.accounting

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

data class LedgerDay(val year: Int, val month: Int, val day: Int) {

    /** For example 2026-12-31 */
    val iso: String get() = String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
}

/** A calendar month on the merchant's clock. */
data class LedgerMonth(val year: Int, val month: Int) : Comparable<LedgerMonth> {

    /** For example 2026-12 */
    val iso: String get() = String.format(Locale.US, "%04d-%02d", year, month)

    val firstDay: LedgerDay get() = LedgerDay(year, month, 1)

    val lastDay: LedgerDay
        get() = GregorianCalendar(year, month - 1, 1)
            .let { LedgerDay(year, month, it.getActualMaximum(Calendar.DAY_OF_MONTH)) }

    val next: LedgerMonth
        get() = if (month == 12) LedgerMonth(year + 1, 1) else LedgerMonth(year, month + 1)

    override fun compareTo(other: LedgerMonth): Int =
        compareValuesBy(this, other, { it.year }, { it.month })

    companion object {
        /** Reads [iso] back; null for anything else. */
        fun parse(iso: String): LedgerMonth? {
            val parts = iso.split("-").map { it.toIntOrNull() ?: return null }
            return if (parts.size == 2) LedgerMonth(parts[0], parts[1]) else null
        }

        fun of(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): LedgerMonth {
            val calendar = Calendar.getInstance(timeZone).apply { timeInMillis = millis }
            return LedgerMonth(calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1)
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
 * Everything sold in one calendar month, in one currency. One journal a month keeps the work in the
 * accounting program to one draft: each has to be checked by hand there. The lines always add up to zero.
 */
data class JournalEntry(
    val month: LedgerMonth,
    val currency: String,
    val lines: List<LedgerLine>,
    val saleCount: Int,
) {

    init {
        check(lines.sumOf { it.amount } == 0L) { "Journal for ${month.iso} doesn't balance" }
    }

    fun amountOf(account: LedgerAccount): Long =
        lines.filter { it.account == account }.sumOf { it.amount }

    /** Everything customers paid, tips and VAT included */
    val totalReceived: Long
        get() = amountOf(LedgerAccount.BitcoinReceived) + amountOf(LedgerAccount.CardClearing)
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
    val month: LedgerMonth,
    val millis: Long,
    val reason: LeftOutReason,
    /** Set for [LeftOutReason.OTHER_CURRENCY] */
    val currency: String? = null,
)

/** The books in one currency: a journal per month, and every paid sale that isn't in them. */
data class Ledger(
    val currency: String?,
    val entries: List<JournalEntry>,
    val leftOut: List<LeftOutSale>,
) {
    /** Every month with paid sales, the latest first */
    val months: List<LedgerMonth>
        get() = (entries.map { it.month } + leftOut.map { it.month }).distinct().sortedDescending()

    val saleCount: Int get() = entries.sumOf { it.saleCount }

    fun only(months: Set<LedgerMonth>): Ledger = copy(
        entries = entries.filter { it.month in months },
        leftOut = leftOut.filter { it.month in months },
    )

    fun totalOf(account: LedgerAccount): Long = entries.sumOf { it.amountOf(account) }

    val totalReceived: Long get() = entries.sumOf { it.totalReceived }
}
