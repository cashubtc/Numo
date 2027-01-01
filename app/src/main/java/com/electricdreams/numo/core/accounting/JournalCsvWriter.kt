package com.electricdreams.numo.core.accounting

import java.math.BigDecimal

/** Writes a [Ledger] as the journal file one accounting program imports. */
class JournalCsvWriter(
    private val mapping: AccountMapping,
    /** The text on a line, in the merchant's language */
    private val describe: (LedgerAccount) -> String,
) {

    /** Header and lines. Only call this once [AccountMapping.missingFor] is empty. */
    fun rows(ledger: Ledger): List<List<String>> = when (mapping.program) {
        AccountingProgram.XERO -> listOf(XERO_HEADER) + ledger.entries.flatMap(::xeroRows)
        AccountingProgram.QUICKBOOKS ->
            listOf(QUICKBOOKS_HEADER) + ledger.entries.flatMap(::quickBooksRows)
    }

    fun write(ledger: Ledger): String =
        rows(ledger).joinToString("") { row -> row.joinToString(",", transform = ::field) + "\r\n" }

    private fun xeroRows(entry: JournalEntry): List<List<String>> =
        mapping.program.linesFor(entry).mapIndexed { index, (account, amount) ->
            val taxRate = (account as? LedgerAccount.Sales)
                ?.let { MappingField.TaxRate(it.vatRate) } ?: MappingField.NoTaxRate
            // Rows without a narration and date belong to the journal above them
            listOf(
                if (index == 0) "Numo ${entry.month.firstDay.iso} to ${entry.month.lastDay.iso}" else "",
                // Year first reads the same in every country's Xero. Days and months don't.
                if (index == 0) entry.month.lastDay.iso else "",
                describe(account),
                accountOf(account),
                requireNotNull(mapping[taxRate]) { "No tax rate for $taxRate" },
                money(amount, entry.currency),
            )
        }

    private fun quickBooksRows(entry: JournalEntry): List<List<String>> = entry.lines.map { line ->
        listOf(
            // The same month always gets the same number, so QuickBooks can warn about a repeat
            "NUMO-" + entry.month.lastDay.iso.replace("-", ""),
            mapping.dateFormat.format(entry.month.lastDay),
            accountOf(line.account),
            describe(line.account),
            if (line.amount > 0) money(line.amount, entry.currency) else "",
            if (line.amount < 0) money(-line.amount, entry.currency) else "",
        )
    }

    private fun accountOf(account: LedgerAccount): String =
        requireNotNull(mapping.account(account)) { "No account for $account" }

    private fun money(hundredths: Long, currency: String): String {
        val decimals = if (LedgerBuilder.smallestAmount(currency) == 1L) 2 else 0
        return BigDecimal.valueOf(hundredths, 2).setScale(decimals).toPlainString()
    }

    private fun field(value: String): String =
        if (value.any { it in ",\"\r\n" }) "\"${value.replace("\"", "\"\"")}\"" else value

    private companion object {
        val XERO_HEADER = listOf(
            "*Narration", "*Date", "Description", "*AccountCode", "*TaxRate", "*Amount",
        )
        val QUICKBOOKS_HEADER = listOf(
            "Journal No.", "Journal Date", "Account Name", "Description", "Debits", "Credits",
        )
    }
}
