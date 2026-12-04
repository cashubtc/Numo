package com.electricdreams.numo.core.model

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.util.Currency
import java.util.Locale

/** Canonical lowercase Cashu unit identifier used at protocol and persistence boundaries. */
@JvmInline
value class UnitId private constructor(val value: String) {
    val isSat: Boolean get() = this == SAT
    val isReserved: Boolean get() = this == AUTH
    override fun toString(): String = value

    companion object {
        val SAT = UnitId("sat")
        val MSAT = UnitId("msat")
        val BTC = UnitId("btc")
        val AUTH = UnitId("auth")

        fun of(rawValue: String): UnitId {
            val trimmed = rawValue.trim()
            require(trimmed.isNotEmpty()) { "Unit identifier cannot be blank" }
            require(trimmed.none { it.isWhitespace() || it.isISOControl() }) {
                "Unit identifier cannot contain whitespace or control characters"
            }
            return when (val canonical = trimmed.lowercase(Locale.ROOT)) {
                "sat", "sats" -> SAT
                "msat" -> MSAT
                "btc" -> BTC
                "auth" -> AUTH
                else -> UnitId(canonical)
            }
        }

        fun ofOrNull(rawValue: String?): UnitId? = rawValue?.let { runCatching { of(it) }.getOrNull() }
        fun ofUsableOrNull(rawValue: String?): UnitId? = ofOrNull(rawValue)?.takeUnless { it.isReserved }
        fun ofUsable(rawValue: String): UnitId = of(rawValue).also {
            require(!it.isReserved) { "Reserved unit cannot be used for payments" }
        }
    }
}

enum class UnitKind { BITCOIN, ISO_4217, STABLECOIN, CUSTOM, RESERVED }

/** Display metadata for an atomic Cashu unit; never participates in amount equality. */
data class UnitDescriptor(
    val unit: UnitId,
    val displayCode: String,
    val symbol: String,
    val fractionDigits: Int,
    val kind: UnitKind,
) {
    init {
        require(displayCode.isNotBlank()) { "Display code cannot be blank" }
        require(fractionDigits in 0..18) { "Fraction digits must be between 0 and 18" }
        require(kind != UnitKind.CUSTOM || fractionDigits == 0) {
            "Custom units must use whole numbers until standardized unit metadata is supported"
        }
    }

    val requiresIssuerScope: Boolean get() = kind == UnitKind.CUSTOM

    companion object {
        private val isoCurrencies by lazy {
            Currency.getAvailableCurrencies().associateBy { it.currencyCode }
        }
        private val stablecoinDigits = mapOf("usdt" to 2, "usdc" to 2, "eurc" to 2, "gyen" to 0)

        fun defaultFor(unit: UnitId, locale: Locale = Locale.getDefault()): UnitDescriptor = when (unit) {
            UnitId.SAT -> UnitDescriptor(unit, "sat", "sat", 0, UnitKind.BITCOIN)
            UnitId.MSAT -> UnitDescriptor(unit, "msat", "msat", 0, UnitKind.BITCOIN)
            UnitId.BTC -> UnitDescriptor(unit, "BTC", "BTC", 8, UnitKind.BITCOIN)
            UnitId.AUTH -> UnitDescriptor(unit, "auth", "auth", 0, UnitKind.RESERVED)
            else -> stablecoinDigits[unit.value]?.let { digits ->
                val code = unit.value.uppercase(Locale.ROOT)
                UnitDescriptor(unit, code, code, digits, UnitKind.STABLECOIN)
            } ?: isoCurrencies[unit.value.uppercase(Locale.ROOT)]?.let { c ->
                c.defaultFractionDigits.takeIf { it >= 0 }?.let {
                    UnitDescriptor(unit, c.currencyCode, c.getSymbol(locale), it, UnitKind.ISO_4217)
                }
            } ?: custom(unit)
        }

        fun custom(
            unit: UnitId,
            displayCode: String = unit.value.uppercase(Locale.ROOT),
            symbol: String = displayCode,
        ): UnitDescriptor = UnitDescriptor(unit, displayCode, symbol, 0, UnitKind.CUSTOM)
    }
}

/** Economic identity of a unit; custom units scope to their issuer so matching names never alias. */
data class AssetId(val unit: UnitId, val issuerScope: String? = null) {
    init {
        require(issuerScope == null || issuerScope.isNotBlank()) { "Issuer scope cannot be blank" }
    }

    companion object {
        fun global(unit: UnitId): AssetId = AssetId(unit)

        fun mintScoped(unit: UnitId, canonicalMintUrl: String): AssetId =
            AssetId(unit, canonicalMintUrl.trim().also { require(it.isNotEmpty()) { "Mint URL cannot be blank" } })

        fun forUnit(unit: UnitId, rawIssuerScope: String?): AssetId {
            val issuer = rawIssuerScope?.trim()?.takeIf {
                it.isNotEmpty() && UnitDescriptor.defaultFor(unit).requiresIssuerScope
            }
            return issuer?.let { mintScoped(unit, it) } ?: global(unit)
        }
    }
}

/** Non-negative quantity in the atomic denomination of [asset] with checked arithmetic. */
data class AtomicAmount(val value: Long, val asset: AssetId) : Comparable<AtomicAmount> {
    init {
        require(value >= 0) { "Atomic amount cannot be negative" }
    }

    val unit: UnitId get() = asset.unit

    operator fun plus(other: AtomicAmount): AtomicAmount =
        sameAsset(other).let { copy(value = Math.addExact(value, other.value)) }

    operator fun minus(other: AtomicAmount): AtomicAmount {
        sameAsset(other)
        require(value >= other.value) { "Atomic amount cannot become negative" }
        return copy(value = Math.subtractExact(value, other.value))
    }

    operator fun times(quantity: Int): AtomicAmount {
        require(quantity >= 0) { "Quantity cannot be negative" }
        return copy(value = Math.multiplyExact(value, quantity.toLong()))
    }

    override fun compareTo(other: AtomicAmount): Int =
        sameAsset(other).let { value.compareTo(other.value) }

    fun toMajorUnits(descriptor: UnitDescriptor): BigDecimal {
        require(unit == descriptor.unit) { "Descriptor unit ${descriptor.unit} does not match amount unit $unit" }
        return BigDecimal.valueOf(value).movePointLeft(descriptor.fractionDigits)
    }

    private fun sameAsset(other: AtomicAmount) {
        require(asset == other.asset) { "Cannot combine amounts in $asset and ${other.asset}" }
    }

    companion object {
        fun zero(asset: AssetId): AtomicAmount = AtomicAmount(0, asset)

        fun fromMajorUnits(value: BigDecimal, asset: AssetId, descriptor: UnitDescriptor): AtomicAmount {
            require(value.signum() >= 0) { "Amount cannot be negative" }
            require(asset.unit == descriptor.unit) {
                "Descriptor unit ${descriptor.unit} does not match asset unit ${asset.unit}"
            }
            val atomic = value.movePointRight(descriptor.fractionDigits)
                .setScale(0, RoundingMode.UNNECESSARY).longValueExact()
            return AtomicAmount(atomic, asset)
        }
    }
}

/** Resolves an immutable charge asset at the boundary of the payment flow. */
object PaymentAssetResolver {
    sealed class Result {
        data class Resolved(val asset: AssetId) : Result()
        data class Rejected(val reason: RejectionReason) : Result()
    }

    enum class RejectionReason { INVALID_UNIT, RESERVED_UNIT, MISSING_CUSTOM_ISSUER, UNSUPPORTED_ASSET }

    fun resolve(rawUnit: String?, rawIssuerScope: String?, supportedAssets: Collection<AssetId>): Result {
        val unit = UnitId.ofOrNull(rawUnit) ?: return Result.Rejected(RejectionReason.INVALID_UNIT)
        if (unit.isReserved) return Result.Rejected(RejectionReason.RESERVED_UNIT)
        val asset = if (UnitDescriptor.defaultFor(unit).requiresIssuerScope) {
            val issuer = rawIssuerScope?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Result.Rejected(RejectionReason.MISSING_CUSTOM_ISSUER)
            AssetId.mintScoped(unit, issuer)
        } else {
            AssetId.global(unit)
        }
        return if (asset in supportedAssets) Result.Resolved(asset)
        else Result.Rejected(RejectionReason.UNSUPPORTED_ASSET)
    }
}

/** Checked arithmetic for percentage and total amounts in an atomic denomination. */
object TipAmountCalculator {
    fun percentageTip(baseAmount: Long, percentage: Int): Long {
        require(baseAmount >= 0L && percentage >= 0) { "Base amount and percentage cannot be negative" }
        return BigInteger.valueOf(baseAmount)
            .multiply(BigInteger.valueOf(percentage.toLong()))
            .divide(BigInteger.valueOf(100L)).longValueExact()
    }

    fun total(baseAmount: Long, tipAmount: Long): Long {
        require(baseAmount >= 0L && tipAmount >= 0L) { "Base and tip amounts cannot be negative" }
        return Math.addExact(baseAmount, tipAmount)
    }
}

internal fun ULong.toLongExactAmount(): Long {
    require(this <= Long.MAX_VALUE.toULong()) { "Amount exceeds Long.MAX_VALUE" }
    return toLong()
}
