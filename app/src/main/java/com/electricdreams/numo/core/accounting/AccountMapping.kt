package com.electricdreams.numo.core.accounting

import java.math.BigDecimal
import java.math.RoundingMode

/** The accounting programs Numo writes files for. [maxRows] is what one import accepts. */
enum class AccountingProgram(val key: String, val displayName: String, val maxRows: Int) {
    XERO("xero", "Xero", 300),
    QUICKBOOKS("quickbooks", "QuickBooks", 1_000);

    /** The lines of [entry] as the file for this program has them. */
    fun linesFor(entry: JournalEntry): List<LedgerLine> =
        if (this == XERO) xeroLines(entry) else entry.lines

    /**
     * Xero works out the VAT itself, from the tax rate on a sales line, and adds it on top. An
     * imported draft is always "Tax exclusive", so sales go in without VAT. Not every price can be
     * split into whole pennies that add up again, so what is missing goes to the rounding line.
     */
    private fun xeroLines(entry: JournalEntry): List<LedgerLine> {
        var vatAdded = 0L
        val lines = entry.lines.mapNotNull { line ->
            when (val account = line.account) {
                is LedgerAccount.Sales -> {
                    val step = LedgerBuilder.smallestAmount(entry.currency)
                    val gross = line.amount + entry.amountOf(LedgerAccount.OutputVat(account.vatRate))
                    val net = share(gross, 100, 100 + account.vatRate, step)
                    vatAdded += share(net, account.vatRate, 100, step)
                    line.copy(amount = net)
                }
                is LedgerAccount.OutputVat, LedgerAccount.Rounding -> null
                else -> line
            }
        }
        val rounding = -(lines.sumOf { it.amount } + vatAdded)
        return if (rounding == 0L) lines else lines + LedgerLine(LedgerAccount.Rounding, rounding)
    }

    /** [amount] * [part] / [whole], with halves rounded away from zero as Xero does. */
    private fun share(amount: Long, part: Int, whole: Int, step: Long): Long =
        BigDecimal.valueOf(amount).multiply(BigDecimal.valueOf(part.toLong()))
            .divide(BigDecimal.valueOf(whole * step), 0, RoundingMode.HALF_UP)
            .toLong() * step
}

/** The order of day and month in a file, which has to match the merchant's accounting program. */
enum class FileDateFormat(val key: String) {
    DAY_FIRST("dmy"),
    MONTH_FIRST("mdy");

    fun format(day: LedgerDay): String {
        val (year, month, date) = day.iso.split("-")
        return if (this == DAY_FIRST) "$date/$month/$year" else "$month/$date/$year"
    }

    companion object {
        /**
         * What accounting programs use where [currency] is spent. The phone's language says
         * nothing about that: a British shop's phone is often set to American English, and a file
         * with the days and months swapped still imports, into the wrong months.
         */
        fun forCurrency(currency: String): FileDateFormat =
            if (currency.equals("USD", ignoreCase = true)) MONTH_FIRST else DAY_FIRST
    }
}

/** One thing the merchant fills in: an account, or the name of a tax rate in Xero. */
sealed interface MappingField {
    val key: String

    data class Account(val account: LedgerAccount) : MappingField {
        override val key: String = "account_" + when (account) {
            LedgerAccount.BitcoinReceived -> "bitcoin"
            LedgerAccount.CardClearing -> "card"
            is LedgerAccount.Sales -> "sales_${account.vatRate}"
            LedgerAccount.SalesWithoutVatDetails -> "sales_other"
            is LedgerAccount.OutputVat -> "vat_${account.vatRate}"
            LedgerAccount.Tips -> "tips"
            LedgerAccount.Rounding -> "rounding"
        }
    }

    data class TaxRate(val vatRate: Int) : MappingField {
        override val key: String = "tax_rate_$vatRate"
    }

    /** The rate for lines Numo can't state VAT for; Xero wants one on every line. */
    data object NoTaxRate : MappingField {
        override val key: String = "tax_rate_none"
    }
}

/** What the merchant filled in for one program. Numo never guesses an account. */
class AccountMapping(
    val program: AccountingProgram,
    val dateFormat: FileDateFormat,
    private val values: Map<String, String>,
) {
    operator fun get(field: MappingField): String? =
        values[field.key]?.trim()?.takeIf { it.isNotEmpty() }

    fun account(account: LedgerAccount): String? = get(MappingField.Account(account))

    /** Everything that has to be filled in before [ledger] can be written. */
    fun neededFor(ledger: Ledger): Set<MappingField> = ledger.entries
        .flatMap(program::linesFor)
        .flatMapTo(linkedSetOf()) { fieldsFor(it.account) }

    /** What is still empty of [neededFor]. */
    fun missingFor(ledger: Ledger): Set<MappingField> =
        neededFor(ledger).filterTo(linkedSetOf()) { get(it) == null }

    private fun fieldsFor(account: LedgerAccount): List<MappingField> = when (program) {
        AccountingProgram.QUICKBOOKS -> listOf(MappingField.Account(account))
        AccountingProgram.XERO -> when (account) {
            is LedgerAccount.Sales ->
                listOf(MappingField.Account(account), MappingField.TaxRate(account.vatRate))
            is LedgerAccount.OutputVat -> emptyList()
            else -> listOf(MappingField.Account(account), MappingField.NoTaxRate)
        }
    }

    companion object {
        /** Everything to fill in for [program], for a shop that charges [vatRates]. */
        fun allFields(program: AccountingProgram, vatRates: List<Int>): List<MappingField> =
            buildList {
                add(MappingField.Account(LedgerAccount.BitcoinReceived))
                add(MappingField.Account(LedgerAccount.CardClearing))
                add(MappingField.Account(LedgerAccount.SalesWithoutVatDetails))
                add(MappingField.Account(LedgerAccount.Tips))
                add(MappingField.Account(LedgerAccount.Rounding))
                if (program == AccountingProgram.XERO) add(MappingField.NoTaxRate)
                vatRates.forEach { rate ->
                    add(MappingField.Account(LedgerAccount.Sales(rate)))
                    add(
                        if (program == AccountingProgram.XERO) {
                            MappingField.TaxRate(rate)
                        } else {
                            MappingField.Account(LedgerAccount.OutputVat(rate))
                        }
                    )
                }
            }
    }
}
