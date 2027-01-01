package com.electricdreams.numo.core.accounting

/**
 * The accounts every new Xero company starts with, which depend on its country. Read from Xero's
 * own demo companies. [OTHER] is what Xero calls Global.
 */
enum class XeroCountry(
    /** ISO 3166, to show the country's name in the phone's language */
    val code: String?,
    private val currency: String?,
    internal val sales: String,
    internal val otherRevenue: String,
    internal val rounding: String,
    internal val noTaxRate: String,
    internal val taxRates: Map<Int, String> = emptyMap(),
) {
    UNITED_KINGDOM(
        "GB", "GBP", "200", "260", "860", "No VAT",
        mapOf(20 to "20% (VAT on Income)", 5 to "5% (VAT on Income)"),
    ),
    UNITED_STATES("US", "USD", "400", "460", "260", "Tax Exempt"),
    AUSTRALIA("AU", "AUD", "200", "260", "860", "BAS Excluded", mapOf(10 to "GST on Income")),
    NEW_ZEALAND("NZ", "NZD", "200", "260", "860", "No GST", mapOf(15 to "15% GST on Income")),
    OTHER(null, null, "200", "260", "860", "Tax Exempt");

    /** Xero's own name for a standard account, so that a code says something. */
    fun nameOf(accountCode: String): String? = when (accountCode) {
        sales -> "Sales"
        otherRevenue -> "Other Revenue"
        rounding -> "Rounding"
        else -> null
    }

    companion object {
        /** A company in Xero keeps its books in the currency of its country. */
        fun forCurrency(currency: String): XeroCountry =
            entries.firstOrNull { it.currency.equals(currency, ignoreCase = true) } ?: OTHER
    }
}

/** What to fill in before the merchant has changed anything. Null where there is no standard. */
object StandardAccounts {

    fun forXero(country: XeroCountry, field: MappingField): String? = when (field) {
        is MappingField.Account -> when (field.account) {
            // For the merchant to add. These codes are free in every country's standard accounts.
            LedgerAccount.BitcoinReceived -> "613"
            LedgerAccount.CardClearing -> "614"
            is LedgerAccount.Sales, LedgerAccount.SalesWithoutVatDetails -> country.sales
            LedgerAccount.Tips -> country.otherRevenue
            LedgerAccount.Rounding -> country.rounding
            is LedgerAccount.OutputVat -> null
        }
        is MappingField.TaxRate -> country.taxRates[field.vatRate]
        MappingField.NoTaxRate -> country.noTaxRate
    }

    /** In English whatever the phone's language: the file has to match the name in QuickBooks. */
    fun forQuickBooks(currency: String, field: MappingField): String? =
        when ((field as? MappingField.Account)?.account) {
            LedgerAccount.BitcoinReceived -> "Bitcoin received"
            LedgerAccount.CardClearing -> "Card payments"
            is LedgerAccount.Sales, LedgerAccount.SalesWithoutVatDetails -> "Sales of Product Income"
            is LedgerAccount.OutputVat ->
                "VAT Control".takeIf { currency.equals("GBP", ignoreCase = true) }
            LedgerAccount.Tips -> "Tips"
            LedgerAccount.Rounding -> "Rounding differences"
            null -> null
        }
}
