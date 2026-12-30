package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.data.model.PaymentHistoryEntry
import java.util.Currency
import java.util.TimeZone

/** Turns saved sales into balanced monthly journals. Withdrawals move money, so they aren't here. */
object LedgerBuilder {

    /**
     * @param days the first and last day to include, on the clock of [timeZone].
     * @param currency the one currency to book; null picks the one with the most sales. Sales in
     *   any other are left out, because the files have no column to say which currency a line is in.
     */
    fun build(
        sales: List<PaymentHistoryEntry>,
        days: ClosedRange<LedgerDay>,
        currency: String? = null,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Ledger {
        val paid = sales
            .filter { it.isCompleted() && it.amount > 0 }
            .map { it to LedgerDay.of(it.date.time, timeZone) }
            .filter { (_, day) -> day in days }
            .sortedBy { (sale, _) -> sale.date.time }

        val leftOut = mutableListOf<LeftOutSale>()
        val booked = mutableListOf<BookedSale>()
        paid.forEach { (sale, day) ->
            // Damaged saved items must cost the merchant one sale, listed, and not the whole export
            val booking = runCatching { SaleBooking.of(sale) }
                .getOrElse { SaleBooking.LeftOut(LeftOutReason.ITEMS_DONT_MATCH) }
            when (booking) {
                is SaleBooking.Booked ->
                    booked += BookedSale(sale, day, booking.currency, booking.lines)
                is SaleBooking.LeftOut ->
                    leftOut += LeftOutSale(sale.id, sale.date.time, booking.reason)
            }
        }

        val byCurrency = booked.groupBy { it.currency }
        val currencies = byCurrency.keys.sortedByDescending { byCurrency.getValue(it).size }
        val chosen = currency?.takeIf { it in currencies } ?: currencies.firstOrNull()
        booked.filter { it.currency != chosen }.forEach {
            leftOut += LeftOutSale(
                it.sale.id, it.sale.date.time, LeftOutReason.OTHER_CURRENCY, it.currency,
            )
        }

        val exported = byCurrency[chosen].orEmpty()
        return Ledger(
            currency = chosen,
            entries = exported.groupBy { it.day.copy(day = 1) }.toSortedMap()
                .map { (monthStart, monthSales) ->
                    journal(
                        firstDay = maxOf(monthStart, days.start),
                        lastDay = minOf(monthStart.endOfMonth(), days.endInclusive),
                        currency = monthSales.first().currency,
                        lines = monthSales.flatMap { it.lines },
                    )
                },
            saleCount = exported.size,
            leftOut = leftOut.sortedBy { it.millis },
            currencies = currencies,
        )
    }

    /** Every VAT percentage in [sales], so accounts can be set up before an export needs them. */
    fun vatRates(sales: List<PaymentHistoryEntry>): List<Int> = sales
        .filter { it.isCompleted() }
        .mapNotNull { it.getCheckoutBasket() }
        .flatMap { it.getVatBreakdown().keys }
        .distinct()
        .sortedDescending()

    private fun journal(
        firstDay: LedgerDay,
        lastDay: LedgerDay,
        currency: String,
        lines: List<LedgerLine>,
    ): JournalEntry {
        val step = smallestAmount(currency)
        val totals = lines.groupBy { it.account }
            .mapValues { (_, same) -> same.sumOf { it.amount }.roundTo(step) }
        // Rounding each line to what the currency can express can leave a difference
        val rounding = (totals[LedgerAccount.Rounding] ?: 0L) - totals.values.sum()
        val balanced = (totals + (LedgerAccount.Rounding to rounding))
            .filterValues { it != 0L }
            .map { (account, amount) -> LedgerLine(account, amount) }
            .sortedBy { order(it.account) }
        return JournalEntry(firstDay, lastDay, currency, balanced)
    }

    /** In hundredths: 1 for most currencies, 100 for those without decimals, such as the yen. */
    internal fun smallestAmount(currency: String): Long {
        val digits = runCatching { Currency.getInstance(currency).defaultFractionDigits }.getOrNull()
        return if (digits == 0) 100L else 1L
    }

    private fun Long.roundTo(step: Long): Long =
        if (step == 1L) this else Math.floorDiv(this + step / 2, step) * step

    private fun order(account: LedgerAccount): Int = when (account) {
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
        val day: LedgerDay,
        val currency: String,
        val lines: List<LedgerLine>,
    )
}
