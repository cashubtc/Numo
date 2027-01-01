package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency
import java.util.TimeZone

/** Turns saved sales into balanced monthly journals. Withdrawals move money, so they aren't here. */
object LedgerBuilder {

    /**
     * @param currency the one currency to book; null picks the one with the most sales. Sales in
     *   any other are left out, because the files have no column to say which currency a line is in.
     */
    fun build(
        sales: List<PaymentHistoryEntry>,
        currency: String? = null,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Ledger {
        val leftOut = mutableListOf<LeftOutSale>()
        val booked = mutableListOf<BookedSale>()
        sales.filter { it.isCompleted() && it.amount > 0 }.forEach { sale ->
            val month = LedgerMonth.of(sale.date.time, timeZone)
            // Damaged saved items must cost the merchant one sale, listed, and not the whole export
            val booking = runCatching { SaleBooking.of(sale) }
                .getOrElse { SaleBooking.LeftOut(LeftOutReason.ITEMS_DONT_MATCH) }
            when (booking) {
                is SaleBooking.Booked ->
                    booked += BookedSale(sale, month, booking.currency, booking.lines)
                is SaleBooking.LeftOut ->
                    leftOut += LeftOutSale(sale.id, month, sale.date.time, booking.reason)
            }
        }

        val byCurrency = booked.groupBy { it.currency }
        val chosen = currency?.takeIf { it in byCurrency }
            ?: byCurrency.maxByOrNull { it.value.size }?.key
        booked.filter { it.currency != chosen }.forEach {
            leftOut += LeftOutSale(
                it.sale.id, it.month, it.sale.date.time, LeftOutReason.OTHER_CURRENCY, it.currency,
            )
        }

        return Ledger(
            currency = chosen,
            entries = byCurrency[chosen].orEmpty().groupBy { it.month }.toSortedMap()
                .map { (month, monthSales) -> journal(month, monthSales) },
            leftOut = leftOut.sortedBy { it.millis },
        )
    }

    private fun journal(month: LedgerMonth, sales: List<BookedSale>): JournalEntry {
        val currency = sales.first().currency
        val step = smallestAmount(currency)
        val paid = sales.flatMap { it.lines }.groupBy { it.account }
            .mapValues { (_, same) -> same.sumOf { it.amount }.roundTo(step) }
        val totals = paid.flatMap { (account, amount) ->
            if (account is LedgerAccount.Sales) {
                val vat = amount.share(account.vatRate, 100 + account.vatRate, step)
                listOf(account to amount - vat, LedgerAccount.OutputVat(account.vatRate) to vat)
            } else {
                listOf(account to amount)
            }
        }.toMap()
        // Rounding each line to what the currency can express can leave a difference
        val rounding = (totals[LedgerAccount.Rounding] ?: 0L) - totals.values.sum()
        val balanced = (totals + (LedgerAccount.Rounding to rounding))
            .filterValues { it != 0L }
            .map { (account, amount) -> LedgerLine(account, amount) }
            .sortedBy { order(it.account) }
        return JournalEntry(month, currency, balanced, sales.size)
    }

    /** In hundredths: 1 for most currencies, 100 for those without decimals, such as the yen. */
    internal fun smallestAmount(currency: String): Long {
        val digits = runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrNull()
        return if (digits == 0) 100L else 1L
    }

    /** This amount * [part] / [whole], with halves rounded away from zero as Xero does. */
    internal fun Long.share(part: Int, whole: Int, step: Long): Long =
        BigDecimal.valueOf(this).multiply(BigDecimal.valueOf(part.toLong()))
            .divide(BigDecimal.valueOf(whole * step), 0, RoundingMode.HALF_UP)
            .toLong() * step

    private fun Long.roundTo(step: Long): Long =
        if (step == 1L) this else Math.floorDiv(this + step / 2, step) * step

    /** Money received first, then what it was for */
    internal fun order(account: LedgerAccount): Int = when (account) {
        LedgerAccount.BitcoinReceived -> 0
        LedgerAccount.CardClearing -> 1
        is LedgerAccount.Sales -> 1_000 - account.vatRate
        LedgerAccount.SalesWithoutVatDetails -> 2_000
        is LedgerAccount.OutputVat -> 4_000 - account.vatRate
        LedgerAccount.Tips -> 5_000
        LedgerAccount.Rounding -> 6_000
    }

    private data class BookedSale(
        val sale: PaymentHistoryEntry,
        val month: LedgerMonth,
        val currency: String,
        val lines: List<LedgerLine>,
    )
}
