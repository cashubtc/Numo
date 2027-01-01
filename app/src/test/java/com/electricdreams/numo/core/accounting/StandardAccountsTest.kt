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

    private fun xero(country: XeroCountry, account: LedgerAccount) =
        StandardAccounts.forXero(country, MappingField.Account(account))

    /** From the chart of accounts in each of Xero's demo companies, read on 1 January 2027. */
    private val taken = mapOf(
        XeroCountry.UNITED_KINGDOM to setOf("200", "260", "610", "611", "620", "630", "860"),
        XeroCountry.UNITED_STATES to setOf("200", "260", "400", "460", "608", "612", "620", "624"),
        XeroCountry.AUSTRALIA to setOf("200", "260", "610", "860"),
        XeroCountry.NEW_ZEALAND to setOf("200", "260", "610", "611", "860"),
        XeroCountry.OTHER to setOf("200", "260", "610", "620", "630", "860"),
    )

    @Test
    fun `the accounts to add are free in every country, and the others exist`() {
        XeroCountry.entries.forEach { country ->
            val codes = taken.getValue(country)
            listOf(BitcoinReceived, CardClearing).forEach {
                assertTrue("$it in $country", xero(country, it) !in codes)
            }
            listOf(Sales(20), SalesWithoutVatDetails, Tips, Rounding).forEach {
                assertTrue("$it in $country", xero(country, it) in codes)
            }
        }
    }

    @Test
    fun `sales in the US don't go to Accounts Payable`() {
        // 200 is Sales everywhere else
        assertEquals("200", xero(XeroCountry.UNITED_KINGDOM, SalesWithoutVatDetails))
        assertEquals("400", xero(XeroCountry.UNITED_STATES, SalesWithoutVatDetails))
        assertEquals("Sales", XeroCountry.UNITED_STATES.nameOf("400"))
        assertNull(XeroCountry.UNITED_STATES.nameOf("200"))
    }

    @Test
    fun `tax rates have Xero's names, and unknown ones stay empty`() {
        fun rate(country: XeroCountry, vat: Int) =
            StandardAccounts.forXero(country, MappingField.TaxRate(vat))

        assertEquals("20% (VAT on Income)", rate(XeroCountry.UNITED_KINGDOM, 20))
        assertEquals("15% GST on Income", rate(XeroCountry.NEW_ZEALAND, 15))
        assertNull(rate(XeroCountry.UNITED_KINGDOM, 19))
        assertNull(rate(XeroCountry.UNITED_STATES, 20))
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
