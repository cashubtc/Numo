package com.electricdreams.numo.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

class BasketPricingEngineTest {
    private val sat = AssetId.global(UnitId.SAT)
    private val usd = AssetId.global(UnitId.of("usd"))

    private fun normalize(
        lines: List<AtomicAmount>,
        target: AssetId,
        rates: List<UnitConversionRate> = emptyList(),
        nowMillis: Long = System.currentTimeMillis(),
    ) = BasketPricingEngine(rates, nowMillis).normalize(lines, target)

    @Test
    fun `single unit mixed directional multi-hop and grouped rounding conversions are exact`() {
        val points = AssetId.mintScoped(UnitId.of("points"), "https://mint.example")
        val sameAsset = normalize(listOf(AtomicAmount(40L, points), AtomicAmount(2L, points)), points) as BasketNormalizationResult.Chargeable
        assertEquals(AtomicAmount(42L, points), sameAsset.amount)

        val btcRates = UnitConversionRate.fromBitcoinPrice(UnitId.of("usd"), BigDecimal("50000"))
        val mixed = listOf(AtomicAmount(5_000L, usd), AtomicAmount(100_000L, sat))
        assertEquals(200_000L, (normalize(mixed, sat, btcRates) as BasketNormalizationResult.Chargeable).amount.value)
        assertEquals(10_000L, (normalize(mixed, usd, btcRates) as BasketNormalizationResult.Chargeable).amount.value)

        val token = AssetId.global(UnitId.of("token"))
        val grouped = normalize(listOf(AtomicAmount(1L, sat), AtomicAmount(1L, sat)), token, listOf(UnitConversionRate(sat, token, BigDecimal("0.5"))))
            as BasketNormalizationResult.Chargeable
        assertEquals(1L, grouped.amount.value)

        val eur = AssetId.global(UnitId.of("eur"))
        val multiHop = normalize(
            listOf(AtomicAmount(5L, sat)), eur,
            listOf(UnitConversionRate(sat, usd, BigDecimal("2")), UnitConversionRate(usd, eur, BigDecimal("3"))),
        ) as BasketNormalizationResult.Chargeable
        assertEquals(30L, multiHop.amount.value)
    }

    @Test
    fun `missing stale cross-issuer and overflowing baskets report explicit failure reasons`() {
        val points = AssetId.global(UnitId.of("points"))
        val missing = normalize(listOf(AtomicAmount(10L, points), AtomicAmount(10L, sat)), points) as BasketNormalizationResult.Unsupported
        assertEquals(BasketNormalizationFailureReason.MISSING_CONVERSION, missing.failures.single().reason)
        assertEquals(sat, missing.failures.single().source)

        val expired = UnitConversionRate(sat, usd, BigDecimal.ONE, expiresAtMillis = 99L)
        val stale = normalize(listOf(AtomicAmount(10L, sat)), usd, listOf(expired), nowMillis = 100L) as BasketNormalizationResult.Unsupported
        assertEquals(BasketNormalizationFailureReason.STALE_CONVERSION, stale.failures.single().reason)

        val issuerA = AssetId.mintScoped(UnitId.of("points"), "https://a.example")
        val issuerB = AssetId.mintScoped(UnitId.of("points"), "https://b.example")
        assertTrue(normalize(listOf(AtomicAmount(10L, issuerA)), issuerB) is BasketNormalizationResult.Unsupported)

        val overflow = normalize(listOf(AtomicAmount(Long.MAX_VALUE, sat), AtomicAmount(1L, sat)), sat)
        assertTrue(overflow is BasketNormalizationResult.ArithmeticFailure)
    }
}
