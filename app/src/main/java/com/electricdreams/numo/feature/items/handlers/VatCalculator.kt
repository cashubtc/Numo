package com.electricdreams.numo.feature.items.handlers

import com.electricdreams.numo.core.model.Amount
import com.electricdreams.numo.core.model.AtomicAmount
import com.electricdreams.numo.core.model.Item
import com.electricdreams.numo.core.model.UnitAmountFormatter
import com.electricdreams.numo.core.model.UnitDescriptor
import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Handles VAT calculations for both fiat and Bitcoin prices.
 * Provides methods for computing net, gross, and VAT amounts.
 */
object VatCalculator {

    data class AtomicVatAmounts(val net: AtomicAmount, val vat: AtomicAmount, val gross: AtomicAmount)

    /**
     * Data class representing the results of a VAT calculation.
     */
    data class VatBreakdown(
        val netPrice: String,
        val vatLabel: String,
        val vatAmount: String,
        val grossPrice: String
    )

    /** Calculate VAT in atomic units with explicit rounding, returning both net and gross. */
    fun calculateAtomicAmounts(enteredAmount: AtomicAmount, vatRate: Int, priceIncludesVat: Boolean): AtomicVatAmounts {
        require(vatRate >= 0) { "VAT rate cannot be negative" }
        if (vatRate == 0) return AtomicVatAmounts(enteredAmount, AtomicAmount.zero(enteredAmount.asset), enteredAmount)

        val entered = BigDecimal.valueOf(enteredAmount.value)
        val rateBase = BigDecimal.valueOf(100L + vatRate.toLong())
        val hundred = BigDecimal.valueOf(100L)
        val (netValue, grossValue) = if (priceIncludesVat) {
            entered.multiply(hundred).divide(rateBase, 0, RoundingMode.HALF_UP).longValueExact() to enteredAmount.value
        } else {
            enteredAmount.value to entered.multiply(rateBase).divide(hundred, 0, RoundingMode.HALF_UP).longValueExact()
        }
        val a = enteredAmount.asset
        return AtomicVatAmounts(AtomicAmount(netValue, a), AtomicAmount(Math.subtractExact(grossValue, netValue), a), AtomicAmount(grossValue, a))
    }

    fun calculateAtomicBreakdown(
        enteredAmount: AtomicAmount, descriptor: UnitDescriptor, vatRate: Int, priceIncludesVat: Boolean,
    ): VatBreakdown {
        val amounts = calculateAtomicAmounts(enteredAmount, vatRate, priceIncludesVat)
        return VatBreakdown(
            UnitAmountFormatter.format(amounts.net, descriptor), "VAT ($vatRate%)",
            UnitAmountFormatter.format(amounts.vat, descriptor), UnitAmountFormatter.format(amounts.gross, descriptor),
        )
    }

    /**
     * Calculates VAT breakdown for a fiat price.
     * @param enteredPrice The price entered by the user
     * @param vatRate The VAT rate as an integer (e.g., 19 for 19%)
     * @param priceIncludesVat Whether the entered price includes VAT
     * @param currency The currency code
     * @return VatBreakdown containing formatted price strings
     */
    fun calculateFiatBreakdown(
        enteredPrice: Double,
        vatRate: Int,
        priceIncludesVat: Boolean,
        currency: String
    ): VatBreakdown {
        val netPrice: Double
        val grossPrice: Double
        val vatAmount: Double

        if (priceIncludesVat) {
            // Entered price is gross (includes VAT) - need to calculate net
            grossPrice = enteredPrice
            netPrice = Item.calculateNetFromGross(grossPrice, vatRate.toDouble())
            vatAmount = grossPrice - netPrice
        } else {
            // Entered price is net (excludes VAT) - need to calculate gross
            netPrice = enteredPrice
            grossPrice = Item.calculateGrossFromNet(netPrice, vatRate.toDouble())
            vatAmount = grossPrice - netPrice
        }

        // Format and display in fiat currency
        val currencyObj = Amount.Currency.fromCode(currency)
        return VatBreakdown(
            netPrice = Amount.fromMajorUnits(netPrice, currencyObj).toString(),
            vatLabel = "VAT ($vatRate%)",
            vatAmount = Amount.fromMajorUnits(vatAmount, currencyObj).toString(),
            grossPrice = Amount.fromMajorUnits(grossPrice, currencyObj).toString()
        )
    }

    /**
     * Calculates VAT breakdown for a Bitcoin/sats price.
     * @param enteredSats The price in sats entered by the user
     * @param vatRate The VAT rate as an integer (e.g., 19 for 19%)
     * @param priceIncludesVat Whether the entered price includes VAT
     * @return VatBreakdown containing formatted price strings
     */
    fun calculateSatsBreakdown(
        enteredSats: Long,
        vatRate: Int,
        priceIncludesVat: Boolean
    ): VatBreakdown {
        val netSats: Long
        val grossSats: Long
        val vatSats: Long

        if (priceIncludesVat) {
            // Entered price is gross (includes VAT) - need to calculate net
            grossSats = enteredSats
            netSats = kotlin.math.round(Item.calculateNetFromGross(grossSats.toDouble(), vatRate.toDouble())).toLong()
            vatSats = grossSats - netSats
        } else {
            // Entered price is net (excludes VAT) - need to calculate gross
            netSats = enteredSats
            grossSats = kotlin.math.round(Item.calculateGrossFromNet(netSats.toDouble(), vatRate.toDouble())).toLong()
            vatSats = grossSats - netSats
        }

        // Format and display in sats
        return VatBreakdown(
            netPrice = Amount(netSats, Amount.Currency.BTC).toString(),
            vatLabel = "VAT ($vatRate%)",
            vatAmount = Amount(vatSats, Amount.Currency.BTC).toString(),
            grossPrice = Amount(grossSats, Amount.Currency.BTC).toString()
        )
    }

    /**
     * Calculates the net price from an entered price, considering VAT settings.
     * @param enteredPrice The price entered by the user (fiat)
     * @param vatEnabled Whether VAT is enabled
     * @param priceIncludesVat Whether the entered price includes VAT
     * @param vatRate The VAT rate as an integer
     * @return The net price (excluding VAT) to be stored
     */
    fun calculateNetPriceForStorage(
        enteredPrice: Double,
        vatEnabled: Boolean,
        priceIncludesVat: Boolean,
        vatRate: Int
    ): Double {
        return if (vatEnabled && priceIncludesVat) {
            // Entered price includes VAT - calculate net price
            Item.calculateNetFromGross(enteredPrice, vatRate.toDouble())
        } else {
            // Entered price is net price (or no VAT)
            enteredPrice
        }
    }
}
