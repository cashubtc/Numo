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

    /**
     * Sales include their VAT here, and Xero takes it out again at the line's tax rate. That needs
     * the draft set to "Tax inclusive". On "Tax exclusive" Xero adds VAT on top, the journal no
     * longer balances and Xero won't post it, so the mistake can't reach the books unseen.
     */
    private fun xeroRows(entry: JournalEntry): List<List<String>> = entry.lines
        .filter { it.account !is LedgerAccount.OutputVat }
        .map { line ->
            val sales = line.account as? LedgerAccount.Sales
            val vat = sales?.let { entry.amountOf(LedgerAccount.OutputVat(it.vatRate)) } ?: 0L
            val taxRate = sales?.let { MappingField.TaxRate(it.vatRate) } ?: MappingField.NoTaxRate
            Triple(line.account, taxRate, line.amount + vat)
        }
        .mapIndexed { index, (account, taxRate, amount) ->
            // Rows without a narration and date belong to the journal above them
            listOf(
                if (index == 0) "Numo ${entry.firstDay.iso} to ${entry.lastDay.iso}" else "",
                if (index == 0) mapping.dateFormat.format(entry.lastDay) else "",
                describe(account),
                accountOf(account),
                requireNotNull(mapping[taxRate]) { "No tax rate for $taxRate" },
                money(amount, entry.currency),
            )
        }

    private fun quickBooksRows(entry: JournalEntry): List<List<String>> = entry.lines.map { line ->
        listOf(
            // The same period always gets the same number, so QuickBooks can warn about a repeat
            "NUMO-" + entry.lastDay.iso.replace("-", ""),
            mapping.dateFormat.format(entry.lastDay),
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
