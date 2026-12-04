package com.electricdreams.numo.core.model

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.ArrayDeque

/** A directional conversion rate expressed in atomic source and target denominations. */
data class UnitConversionRate(
    val source: AssetId,
    val target: AssetId,
    val targetAtomicPerSourceAtomic: BigDecimal,
    val expiresAtMillis: Long? = null,
) {
    init {
        require(source != target) { "A conversion rate must change the asset" }
        require(targetAtomicPerSourceAtomic.signum() > 0) { "A conversion rate must be positive" }
    }

    fun isUsableAt(nowMillis: Long): Boolean = expiresAtMillis == null || nowMillis <= expiresAtMillis

    fun inverse(): UnitConversionRate = UnitConversionRate(
        target, source, BigDecimal.ONE.divide(targetAtomicPerSourceAtomic, SCALE, RoundingMode.HALF_EVEN), expiresAtMillis,
    )

    companion object {
        private const val SCALE = 30
        private const val SATS_PER_BTC = 100_000_000L

        fun fromBitcoinPrice(
            fiatUnit: UnitId,
            fiatPerBitcoin: BigDecimal,
            expiresAtMillis: Long? = null,
        ): List<UnitConversionRate> {
            require(fiatPerBitcoin.signum() > 0) { "Bitcoin price must be positive" }
            require(!fiatUnit.isReserved && fiatUnit != UnitId.SAT && fiatUnit != UnitId.MSAT && fiatUnit != UnitId.BTC) {
                "Bitcoin price conversion requires a non-Bitcoin target unit"
            }
            val fiatAtomicPerSat = fiatPerBitcoin
                .movePointRight(UnitDescriptor.defaultFor(fiatUnit).fractionDigits)
                .divide(BigDecimal.valueOf(SATS_PER_BTC), SCALE, RoundingMode.HALF_EVEN)
            val satToFiat = UnitConversionRate(AssetId.global(UnitId.SAT), AssetId.global(fiatUnit), fiatAtomicPerSat, expiresAtMillis)
            return listOf(satToFiat, satToFiat.inverse())
        }
    }
}

enum class BasketNormalizationFailureReason { MISSING_CONVERSION, STALE_CONVERSION }

data class BasketNormalizationFailure(val source: AssetId, val reason: BasketNormalizationFailureReason)

sealed interface BasketNormalizationResult {
    data object Empty : BasketNormalizationResult
    data class Chargeable(val amount: AtomicAmount) : BasketNormalizationResult
    data class Unsupported(val target: AssetId, val failures: List<BasketNormalizationFailure>) : BasketNormalizationResult
    data class ArithmeticFailure(val target: AssetId, val message: String) : BasketNormalizationResult
}

/** Normalizes a basket into a target charge asset, grouping by asset before rounding once per source. */
class BasketPricingEngine(
    private val rates: List<UnitConversionRate>,
    private val nowMillis: Long = System.currentTimeMillis(),
    private val roundingMode: RoundingMode = RoundingMode.HALF_UP,
) {
    fun normalize(lines: List<AtomicAmount>, target: AssetId): BasketNormalizationResult {
        if (lines.isEmpty()) return BasketNormalizationResult.Empty
        val grouped = try {
            linkedMapOf<AssetId, AtomicAmount>().apply {
                lines.forEach { line -> this[line.asset] = (this[line.asset] ?: AtomicAmount.zero(line.asset)) + line }
            }
        } catch (e: ArithmeticException) {
            return BasketNormalizationResult.ArithmeticFailure(target, e.message ?: "Basket amount overflow")
        }

        val usable = rates.filter { it.isUsableAt(nowMillis) }
        val paths = mutableMapOf<AssetId, List<UnitConversionRate>>()
        val failures = grouped.values.mapNotNull { amount ->
            if (amount.asset == target || amount.value == 0L) return@mapNotNull null
            val path = findPath(amount.asset, target, usable)
            if (path != null) { paths[amount.asset] = path; return@mapNotNull null }
            val reason = if (findPath(amount.asset, target, rates) != null)
                BasketNormalizationFailureReason.STALE_CONVERSION else BasketNormalizationFailureReason.MISSING_CONVERSION
            BasketNormalizationFailure(amount.asset, reason)
        }
        if (failures.isNotEmpty()) return BasketNormalizationResult.Unsupported(target, failures)

        return try {
            val total = grouped.values.fold(AtomicAmount.zero(target)) { sum, src ->
                val path = paths[src.asset]
                val converted = if (path == null) src.value else {
                    val rate = path.fold(BigDecimal.ONE) { acc, edge -> acc.multiply(edge.targetAtomicPerSourceAtomic) }
                    BigDecimal.valueOf(src.value).multiply(rate).setScale(0, roundingMode).longValueExact()
                }
                sum + AtomicAmount(converted, target)
            }
            BasketNormalizationResult.Chargeable(total)
        } catch (e: ArithmeticException) {
            BasketNormalizationResult.ArithmeticFailure(target, e.message ?: "Converted amount overflow")
        }
    }

    private fun findPath(source: AssetId, target: AssetId, candidateRates: List<UnitConversionRate>): List<UnitConversionRate>? {
        val outgoing = candidateRates.groupBy { it.source }
        val visited = mutableSetOf(source)
        val queue = ArrayDeque<Pair<AssetId, List<UnitConversionRate>>>().apply { add(source to emptyList()) }
        while (queue.isNotEmpty()) {
            val (asset, path) = queue.removeFirst()
            for (edge in outgoing[asset].orEmpty()) {
                val next = path + edge
                if (edge.target == target) return next
                if (visited.add(edge.target)) queue.add(edge.target to next)
            }
        }
        return null
    }
}
