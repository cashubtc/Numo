package com.electricdreams.numo.core.model

import java.math.BigDecimal
import java.net.URI
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale

/** Formats atomic values without assuming every non-Bitcoin unit has two decimals. */
object UnitAmountFormatter {

    fun formatAtomic(
        value: Long,
        descriptor: UnitDescriptor,
        locale: Locale = Locale.getDefault(),
    ): String {
        require(value >= 0) { "Atomic amount cannot be negative" }
        val majorValue = BigDecimal.valueOf(value).movePointLeft(descriptor.fractionDigits)
        if (descriptor.kind == UnitKind.ISO_4217) {
            runCatching { Currency.getInstance(descriptor.unit.value.uppercase(Locale.ROOT)) }
                .getOrNull()?.let { currency ->
                    return NumberFormat.getCurrencyInstance(locale).apply {
                        this.currency = currency
                        minimumFractionDigits = descriptor.fractionDigits
                        maximumFractionDigits = descriptor.fractionDigits
                    }.format(majorValue)
                }
        }
        val number = NumberFormat.getNumberInstance(locale).apply {
            minimumFractionDigits = descriptor.fractionDigits
            maximumFractionDigits = descriptor.fractionDigits
            isGroupingUsed = true
        }.format(majorValue)
        return "$number ${descriptor.displayCode}"
    }

    fun formatAtomic(value: Long, unit: UnitId, locale: Locale = Locale.getDefault()): String =
        formatAtomic(value, UnitDescriptor.defaultFor(unit, locale), locale)

    fun format(
        amount: AtomicAmount,
        descriptor: UnitDescriptor,
        locale: Locale = Locale.getDefault(),
    ): String {
        require(amount.unit == descriptor.unit) {
            "Descriptor unit ${descriptor.unit} does not match amount unit ${amount.unit}"
        }
        return formatAtomic(amount.value, descriptor, locale)
    }

    fun format(amount: AtomicAmount, locale: Locale = Locale.getDefault()): String =
        formatAtomic(amount.value, amount.unit, locale)

    fun formatAsset(amount: AtomicAmount, locale: Locale = Locale.getDefault()): String {
        val formatted = formatAtomic(amount.value, amount.unit, locale)
        return amount.asset.issuerScope?.let { "$formatted · ${issuerLabel(it)}" } ?: formatted
    }

    fun assetLabel(asset: AssetId): String {
        val code = UnitDescriptor.defaultFor(asset.unit).displayCode
        return asset.issuerScope?.let { "$code · ${issuerLabel(it)}" } ?: code
    }

    fun issuerLabel(issuerScope: String): String {
        val normalized = issuerScope.trim()
        if (normalized.isEmpty()) return issuerScope
        return runCatching { URI(normalized).host }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: normalized.removePrefix("https://").removePrefix("http://").substringBefore('/')
    }

    /** Custom balances belong to their issuers and must never be summed across mints. */
    fun formatBalances(
        balances: Map<String, Long>,
        unit: UnitId,
        locale: Locale = Locale.getDefault(),
    ): String {
        val descriptor = UnitDescriptor.defaultFor(unit, locale)
        if (descriptor.requiresIssuerScope && balances.isNotEmpty()) {
            return balances.toSortedMap().entries.joinToString(" + ") { (mint, value) ->
                formatAsset(AtomicAmount(value, AssetId.mintScoped(unit, mint)), locale)
            }
        }
        return formatAtomic(balances.values.fold(0L, Math::addExact), descriptor, locale)
    }
}
