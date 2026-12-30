package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.accounting.LedgerAccount.BitcoinReceived
import com.electricdreams.numo.core.accounting.LedgerAccount.CardClearing
import com.electricdreams.numo.core.accounting.LedgerAccount.OutputVat
import com.electricdreams.numo.core.accounting.LedgerAccount.Rounding
import com.electricdreams.numo.core.accounting.LedgerAccount.Sales
import com.electricdreams.numo.core.accounting.LedgerAccount.SalesWithoutVatDetails
import com.electricdreams.numo.core.accounting.LedgerAccount.Tips
import java.math.BigDecimal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalCsvWriterTest {

    private val ledger = Ledger(
        currency = "GBP",
        entries = listOf(
            JournalEntry(
                LedgerDay(2026, 3, 1), LedgerDay(2026, 3, 31), "GBP",
                listOf(
                    LedgerLine(BitcoinReceived, 1_207), LedgerLine(CardClearing, 600),
                    LedgerLine(Sales(20), -1_000), LedgerLine(SalesWithoutVatDetails, -500),
                    LedgerLine(OutputVat(20), -200), LedgerLine(Tips, -100),
                    LedgerLine(Rounding, -7),
                ),
            ),
            JournalEntry(
                LedgerDay(2026, 4, 1), LedgerDay(2026, 4, 5), "GBP",
                listOf(LedgerLine(BitcoinReceived, 500), LedgerLine(SalesWithoutVatDetails, -500)),
            ),
        ),
        saleCount = 3,
        leftOut = emptyList(),
        currencies = listOf("GBP"),
    )

    private val accounts = mapOf(
        "account_bitcoin" to "620", "account_card" to "Card, clearing", "account_sales_20" to "200",
        "account_sales_other" to "Café \"övrigt\"", "account_vat_20" to "VAT Control",
        "account_tips" to " 825 ", "account_rounding" to "860",
        "tax_rate_20" to "20% (VAT on Income)", "tax_rate_none" to "No VAT",
    )

    private fun mapping(
        program: AccountingProgram,
        values: Map<String, String> = accounts,
        dates: FileDateFormat = FileDateFormat.DAY_FIRST,
    ) = AccountMapping(program, dates, values)

    private fun rows(mapping: AccountMapping, ledger: Ledger = this.ledger) =
        JournalCsvWriter(mapping) { "line" }.rows(ledger)

    @Test
    fun `Xero sales include their VAT and carry the tax rate`() {
        val rows = rows(mapping(AccountingProgram.XERO))

        assertEquals(
            listOf("*Narration", "*Date", "Description", "*AccountCode", "*TaxRate", "*Amount"),
            rows[0],
        )
        assertEquals(
            listOf("Numo 2026-03-01 to 2026-03-31", "31/03/2026", "line", "620", "No VAT", "12.07"),
            rows[1],
        )
        assertEquals(listOf("", "", "line", "200", "20% (VAT on Income)", "-12.00"), rows[3])
        // Six lines for March, as Xero posts the VAT itself; then the next journal starts
        assertEquals("Numo 2026-04-01 to 2026-04-05", rows[7][0])
        assertEquals("05/04/2026", rows[7][1])
        assertEquals(9, rows.size)
    }

    @Test
    fun `every Xero journal adds up to zero`() {
        val amounts = rows(mapping(AccountingProgram.XERO)).drop(1).map { BigDecimal(it[5]) }

        assertEquals(0, amounts.take(6).reduce(BigDecimal::add).signum())
        assertEquals(0, amounts.drop(6).reduce(BigDecimal::add).signum())
    }

    @Test
    fun `QuickBooks debits equal credits and VAT has its own line`() {
        val rows = rows(mapping(AccountingProgram.QUICKBOOKS))

        assertEquals(
            listOf("Journal No.", "Journal Date", "Account Name", "Description", "Debits", "Credits"),
            rows[0],
        )
        assertEquals(listOf("NUMO-20260331", "31/03/2026", "620", "line", "12.07", ""), rows[1])
        assertEquals(listOf("NUMO-20260331", "31/03/2026", "VAT Control", "line", "", "2.00"), rows[5])
        fun total(column: Int) = rows.drop(1).mapNotNull { it[column].toBigDecimalOrNull() }
            .reduce(BigDecimal::add)
        assertEquals(total(4), total(5))
    }

    @Test
    fun `month can come first`() {
        val mapping = mapping(AccountingProgram.QUICKBOOKS, dates = FileDateFormat.MONTH_FIRST)

        assertEquals("03/31/2026", rows(mapping)[1][1])
    }

    @Test
    fun `the date order follows the shop's currency`() {
        assertEquals(FileDateFormat.MONTH_FIRST, FileDateFormat.forCurrency("USD"))
        assertEquals(FileDateFormat.DAY_FIRST, FileDateFormat.forCurrency("GBP"))
        assertEquals(FileDateFormat.DAY_FIRST, FileDateFormat.forCurrency("EUR"))
    }

    @Test
    fun `yen have no decimals`() {
        val yen = ledger.copy(
            entries = listOf(
                JournalEntry(
                    LedgerDay(2026, 3, 1), LedgerDay(2026, 3, 31), "JPY",
                    listOf(LedgerLine(BitcoinReceived, 10_900), LedgerLine(Tips, -10_900)),
                ),
            ),
        )

        assertEquals("109", rows(mapping(AccountingProgram.QUICKBOOKS), yen)[1][4])
    }

    @Test
    fun `names with commas, quotes and accents survive`() {
        val csv = JournalCsvWriter(mapping(AccountingProgram.QUICKBOOKS)) { "Kort, dricks" }.write(ledger)

        assertTrue(csv.contains("\"Card, clearing\",\"Kort, dricks\""))
        assertTrue(csv.contains("\"Café \"\"övrigt\"\"\""))
        assertTrue(csv.endsWith("\r\n"))
    }

    @Test
    fun `only what the period uses has to be filled in`() {
        val partial = accounts - "account_tips" - "account_vat_20" - "tax_rate_20" + ("account_card" to " ")

        assertEquals(
            setOf("account_card", "account_tips", "account_vat_20"),
            mapping(AccountingProgram.QUICKBOOKS, partial).missingFor(ledger).map { it.key }.toSet(),
        )
        assertEquals(
            setOf("account_card", "account_tips", "tax_rate_20"),
            mapping(AccountingProgram.XERO, partial).missingFor(ledger).map { it.key }.toSet(),
        )
        assertTrue(mapping(AccountingProgram.XERO).missingFor(ledger).isEmpty())
    }
}
