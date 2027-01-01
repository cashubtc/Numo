package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.accounting.LedgerAccount.BitcoinReceived
import com.electricdreams.numo.core.accounting.LedgerAccount.CardClearing
import com.electricdreams.numo.core.accounting.LedgerAccount.OutputVat
import com.electricdreams.numo.core.accounting.LedgerAccount.Rounding
import com.electricdreams.numo.core.accounting.LedgerAccount.Sales
import com.electricdreams.numo.core.accounting.LedgerAccount.SalesWithoutVatDetails
import com.electricdreams.numo.core.accounting.LedgerAccount.Tips
import java.math.BigDecimal
import java.math.RoundingMode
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
    fun `Xero sales leave out their VAT and carry the tax rate`() {
        val rows = rows(mapping(AccountingProgram.XERO))

        assertEquals(
            listOf("*Narration", "*Date", "Description", "*AccountCode", "*TaxRate", "*Amount"),
            rows[0],
        )
        assertEquals(
            listOf("Numo 2026-03-01 to 2026-03-31", "2026-03-31", "line", "620", "No VAT", "12.07"),
            rows[1],
        )
        assertEquals(listOf("", "", "line", "200", "20% (VAT on Income)", "-10.00"), rows[3])
        // Six lines for March, as Xero posts the VAT itself; then the next journal starts
        assertEquals("Numo 2026-04-01 to 2026-04-05", rows[7][0])
        assertEquals("2026-04-05", rows[7][1])
        assertEquals(9, rows.size)
    }

    /** As seen in a Xero demo company: each line's VAT comes on top, with half pennies rounded up. */
    private fun vatXeroAdds(amount: BigDecimal, rate: Int): BigDecimal =
        amount.multiply(BigDecimal(rate)).divide(BigDecimal(100)).setScale(2, RoundingMode.HALF_UP)

    @Test
    fun `a Xero journal balances once Xero has added the VAT, whatever the price`() {
        for (rate in listOf(5, 7, 19, 20, 21)) {
            for (gross in 1L..2_500L) {
                val vat = Math.round(gross * rate / (100.0 + rate))
                val entry = JournalEntry(
                    LedgerDay(2026, 3, 1), LedgerDay(2026, 3, 31), "GBP",
                    listOf(
                        LedgerLine(BitcoinReceived, gross), LedgerLine(Sales(rate), vat - gross),
                        LedgerLine(OutputVat(rate), -vat),
                    ),
                )
                val lines = AccountingProgram.XERO.linesFor(entry)
                val inBooks = lines.fold(BigDecimal.ZERO) { sum, line ->
                    val amount = BigDecimal.valueOf(line.amount, 2)
                    val added = if (line.account is Sales) vatXeroAdds(amount, rate) else BigDecimal.ZERO
                    sum + amount + added
                }

                assertEquals("$gross at $rate%", 0, inBooks.signum())
                val rounding = lines.filter { it.account == Rounding }.sumOf { it.amount }
                assertTrue("$gross at $rate% is off by $rounding", rounding in -1L..1L)
            }
        }
    }

    @Test
    fun `Xero needs a rounding account when a price can't be split into whole pennies`() {
        val entry = JournalEntry(
            LedgerDay(2026, 3, 1), LedgerDay(2026, 3, 31), "GBP",
            listOf(
                LedgerLine(BitcoinReceived, 1_005), LedgerLine(Sales(20), -837),
                LedgerLine(OutputVat(20), -168),
            ),
        )
        val sale = ledger.copy(entries = listOf(entry))
        val withoutRounding = accounts - "account_rounding"

        // 8.38 and the 1.68 Xero adds make 10.06
        val rows = rows(mapping(AccountingProgram.XERO), sale)
        assertEquals(listOf("10.05", "-8.38", "0.01"), rows.drop(1).map { it[5] })
        assertEquals(listOf("860", "No VAT"), rows.last().subList(3, 5))
        assertEquals(
            listOf("account_rounding"),
            mapping(AccountingProgram.XERO, withoutRounding).missingFor(sale).map { it.key },
        )
        assertTrue(mapping(AccountingProgram.QUICKBOOKS, withoutRounding).missingFor(sale).isEmpty())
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
    fun `Xero dates are the same whichever order was chosen`() {
        val mapping = mapping(AccountingProgram.XERO, dates = FileDateFormat.MONTH_FIRST)

        assertEquals("2026-04-05", rows(mapping)[7][1])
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
