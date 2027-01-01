package com.electricdreams.numo.core.accounting

/**
 * Where a company in Xero is, which decides what its tax rates are called. Read from Xero's own
 * demo companies. [OTHER] is what Xero calls Global.
 */
enum class XeroCountry(
    /** ISO 3166, to show the country's name in the phone's language */
    val code: String?,
    private val currency: String?,
    internal val noTaxRate: String,
    internal val taxRates: Map<Int, String> = emptyMap(),
) {
    AUSTRALIA("AU", "AUD", "BAS Excluded", mapOf(10 to "GST on Income")),
    NEW_ZEALAND("NZ", "NZD", "No GST", mapOf(15 to "15% GST on Income")),
    UNITED_KINGDOM(
        "GB", "GBP", "No VAT", mapOf(20 to "20% (VAT on Income)", 5 to "5% (VAT on Income)"),
    ),
    UNITED_STATES("US", "USD", "Tax Exempt"),
    OTHER(null, null, "Tax Exempt");

    companion object {
        /** A company in Xero keeps its books in the currency of its country. */
        fun forCurrency(currency: String): XeroCountry =
            entries.firstOrNull { it.currency.equals(currency, ignoreCase = true) } ?: OTHER
    }
}

/**
 * What to fill in before the merchant has changed anything. Null where that can't be known.
 *
 * The accounts are Numo's own, for the merchant to add once. What a company calls its accounts
 * depends on its country and its accountant: 200 is Sales in one and Accounts Payable in another,
 * and a file with the wrong one is accepted without a word. These names mean the same everywhere,
 * and a file that comes before them can't be posted.
 */
object StandardAccounts {

    fun forXero(country: XeroCountry, field: MappingField): String? = when (field) {
        // Ten characters at most, and the same in every language: they have to match
        is MappingField.Account -> when (field.account) {
            LedgerAccount.BitcoinReceived -> "NUMOBTC"
            LedgerAccount.CardClearing -> "NUMOCARD"
            LedgerAccount.Tips -> "NUMOTIPS"
            is LedgerAccount.Sales, LedgerAccount.SalesWithoutVatDetails,
            LedgerAccount.Rounding -> "NUMOSALES"
            is LedgerAccount.OutputVat -> null
        }
        is MappingField.TaxRate -> country.taxRates[field.vatRate]
        MappingField.NoTaxRate -> country.noTaxRate
    }

    fun forQuickBooks(currency: String, field: MappingField): String? =
        when (val account = (field as? MappingField.Account)?.account) {
            null -> null
            is LedgerAccount.OutputVat ->
                "VAT Control".takeIf { currency.equals("GBP", ignoreCase = true) }
            else -> nameOf(account)
        }

    /** What to call an account Numo needs. */
    fun nameOf(account: LedgerAccount): String? = when (account) {
        LedgerAccount.BitcoinReceived -> "Numo bitcoin"
        LedgerAccount.CardClearing -> "Numo card"
        LedgerAccount.Tips -> "Numo tips"
        is LedgerAccount.Sales, LedgerAccount.SalesWithoutVatDetails,
        LedgerAccount.Rounding -> "Numo sales"
        is LedgerAccount.OutputVat -> null
    }
}
