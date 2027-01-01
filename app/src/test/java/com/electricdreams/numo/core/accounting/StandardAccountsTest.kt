package com.electricdreams.numo.core.accounting

import com.electricdreams.numo.core.accounting.LedgerAccount.BitcoinReceived
import com.electricdreams.numo.core.accounting.LedgerAccount.CardClearing
import com.electricdreams.numo.core.accounting.LedgerAccount.OutputVat
import com.electricdreams.numo.core.accounting.LedgerAccount.Rounding
import com.electricdreams.numo.core.accounting.LedgerAccount.Sales
import com.electricdreams.numo.core.accounting.LedgerAccount.SalesWithoutVatDetails
import com.electricdreams.numo.core.accounting.LedgerAccount.Tips
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StandardAccountsTest {

    private val accounts =
        listOf(BitcoinReceived, CardClearing, Sales(20), SalesWithoutVatDetails, Tips, Rounding)

    @Test
    fun `accounts are the same in every country, and fit in Xero`() {
        accounts.forEach { account ->
            val codes = XeroCountry.entries
                .map { StandardAccounts.forXero(it, MappingField.Account(account)) }.distinct()

            val code = codes.single().orEmpty()
            assertTrue("$account is $code", code.startsWith("NUMO") && code.length <= 10)
        }
    }

    @Test
    fun `no two kinds of money share an account`() {
        fun codes(of: (MappingField) -> String?) =
            listOf(BitcoinReceived, CardClearing, Tips, SalesWithoutVatDetails)
                .map { of(MappingField.Account(it)) }

        assertEquals(4, codes { StandardAccounts.forXero(XeroCountry.OTHER, it) }.distinct().size)
        assertEquals(4, codes { StandardAccounts.forQuickBooks("EUR", it) }.distinct().size)
    }

    @Test
    fun `tax rates have Xero's names, and unknown ones stay empty`() {
        fun rate(country: XeroCountry, vat: Int) =
            StandardAccounts.forXero(country, MappingField.TaxRate(vat))

        assertEquals("GST on Income", rate(XeroCountry.AUSTRALIA, 10))
        assertEquals("15% GST on Income", rate(XeroCountry.NEW_ZEALAND, 15))
        assertEquals("20% (VAT on Income)", rate(XeroCountry.UNITED_KINGDOM, 20))
        assertNull(rate(XeroCountry.UNITED_STATES, 20))
        assertNull(rate(XeroCountry.OTHER, 19))
        XeroCountry.entries.forEach {
            assertTrue(!StandardAccounts.forXero(it, MappingField.NoTaxRate).isNullOrEmpty())
        }
    }

    @Test
    fun `the country follows the currency`() {
        assertEquals(XeroCountry.UNITED_KINGDOM, XeroCountry.forCurrency("GBP"))
        assertEquals(XeroCountry.UNITED_STATES, XeroCountry.forCurrency("usd"))
        assertEquals(XeroCountry.OTHER, XeroCountry.forCurrency("EUR"))
    }

    @Test
    fun `QuickBooks only has VAT Control in the UK`() {
        val vat = MappingField.Account(OutputVat(20))

        assertEquals("VAT Control", StandardAccounts.forQuickBooks("GBP", vat))
        assertNull(StandardAccounts.forQuickBooks("EUR", vat))
    }
}
