package com.electricdreams.numo.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.util.Currency
import java.util.Locale

class UnitModelTest {
    private val sat = AssetId.global(UnitId.SAT)
    private val usd = AssetId.global(UnitId.of("usd"))
    private val points = UnitId.of("points")
    private val mintA = "https://mint-a.example"
    private val mintB = "https://mint-b.example"

    private fun fmt(value: Long, unit: String) =
        UnitAmountFormatter.formatAtomic(value, UnitDescriptor.defaultFor(UnitId.of(unit), Locale.US), Locale.US)

    @Test
    fun `unit identifiers canonicalize independently of locale and reject invalid values`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertEquals("usd", UnitId.of(" USD ").value)
            assertEquals("points", UnitId.of("POINTS").value)
        } finally {
            Locale.setDefault(originalLocale)
        }
        assertEquals(UnitId.SAT, UnitId.of("sats"))
        listOf(" ", "loyalty points", "poi\nnts").forEach { raw ->
            assertThrows(IllegalArgumentException::class.java) { UnitId.of(raw) }
        }
        assertNull(UnitId.ofOrNull(null))
    }

    @Test
    fun `permissive Android currency lookup cannot give custom units fiat precision`() {
        val knownCurrencies = Currency.getAvailableCurrencies()
        val unknown = mock<Currency>()
        whenever(unknown.currencyCode).thenReturn("BUX")
        whenever(unknown.defaultFractionDigits).thenReturn(2)
        whenever(unknown.getSymbol(Locale.US)).thenReturn("BUX")
        mockStatic(Currency::class.java).use { currencies ->
            currencies.`when`<Currency> { Currency.getInstance("BUX") }.thenReturn(unknown)
            currencies.`when`<Set<Currency>> { Currency.getAvailableCurrencies() }.thenReturn(knownCurrencies)
            val descriptor = UnitDescriptor.defaultFor(UnitId.of("bux"), Locale.US)
            assertEquals(UnitKind.CUSTOM, descriptor.kind)
            assertEquals(0, descriptor.fractionDigits)
            assertEquals("25 BUX", UnitAmountFormatter.formatAtomic(25, descriptor, Locale.US))
            assertTrue(Amount.Currency.fromCode("BUX").isZeroDecimal())
        }
    }

    @Test
    fun `ISO standardized and custom descriptors enforce their precision rules`() {
        mapOf(
            "usd" to 2, "jpy" to 0, "kwd" to 3, "btc" to 8, "sat" to 0, "msat" to 0,
            "usdt" to 2, "usdc" to 2, "eurc" to 2, "gyen" to 0,
        ).forEach { (code, digits) ->
            assertEquals(code, digits, UnitDescriptor.defaultFor(UnitId.of(code)).fractionDigits)
        }
        val descriptor = UnitDescriptor.custom(points, displayCode = "Points", symbol = "P")
        assertEquals(0, descriptor.fractionDigits)
        assertEquals("25 Points", UnitAmountFormatter.formatAtomic(25, descriptor, Locale.US))
        assertThrows(IllegalArgumentException::class.java) { descriptor.copy(fractionDigits = 2) }
        assertThrows(IllegalArgumentException::class.java) { UnitDescriptor(points, "Points", "P", 3, UnitKind.CUSTOM) }
    }

    @Test
    fun `atomic arithmetic checks asset equality issuer isolation underflow and overflow`() {
        assertEquals(AtomicAmount(7, sat), AtomicAmount(3, sat) + AtomicAmount(4, sat))
        assertEquals(AtomicAmount(8, sat), AtomicAmount(10, sat) - AtomicAmount(2, sat))
        assertEquals(AtomicAmount(12, sat), AtomicAmount(3, sat) * 4)
        assertThrows(IllegalArgumentException::class.java) { AtomicAmount(1, sat) + AtomicAmount(1, usd) }
        assertThrows(IllegalArgumentException::class.java) {
            AtomicAmount(10, AssetId.mintScoped(points, mintA)) + AtomicAmount(10, AssetId.mintScoped(points, mintB))
        }
        assertThrows(IllegalArgumentException::class.java) { AtomicAmount(1, sat) - AtomicAmount(2, sat) }
        assertThrows(ArithmeticException::class.java) { AtomicAmount(Long.MAX_VALUE, sat) + AtomicAmount(1, sat) }
        assertThrows(ArithmeticException::class.java) { AtomicAmount(Long.MAX_VALUE, sat) * 2 }
    }

    @Test
    fun `major unit conversion honors precision and rejects fractional custom amounts`() {
        listOf(
            Triple("jpy", "12", 12L),
            Triple("usd", "12.34", 1234L),
            Triple("bhd", "1.234", 1234L),
            Triple("btc", "0.00000001", 1L),
        ).forEach { (code, major, expected) ->
            val unit = UnitId.of(code)
            val asset = AssetId.global(unit)
            val descriptor = UnitDescriptor.defaultFor(unit, Locale.US)
            assertEquals(AtomicAmount(expected, asset), AtomicAmount.fromMajorUnits(BigDecimal(major), asset, descriptor))
        }
        val customAsset = AssetId.mintScoped(points, "https://mint.example")
        val customDesc = UnitDescriptor.defaultFor(points)
        assertEquals(UnitKind.CUSTOM, customDesc.kind)
        assertEquals(0, customDesc.fractionDigits)
        assertThrows(ArithmeticException::class.java) {
            AtomicAmount.fromMajorUnits(BigDecimal("1.5"), customAsset, customDesc)
        }
        assertEquals(AtomicAmount(1500, customAsset), AtomicAmount.fromMajorUnits(BigDecimal("1500"), customAsset, customDesc))
        assertEquals(BigDecimal("1500"), AtomicAmount(1500, customAsset).toMajorUnits(customDesc))
    }

    @Test
    fun `formatter handles ISO precision custom units issuer labels and multi-mint balances`() {
        assertEquals("$12.34", fmt(1234, "usd"))
        val bhd = fmt(1234, "bhd")
        assertTrue(bhd.contains("BHD") && bhd.endsWith("1.234"))
        val jpy = fmt(12, "jpy")
        assertTrue(jpy.contains("12") && !jpy.contains('.'))
        assertEquals("1,234 POINTS", fmt(1234, "points"))
        assertEquals(
            "42 POINTS · mint.example",
            UnitAmountFormatter.formatAsset(AtomicAmount(42, AssetId.mintScoped(points, "https://mint.example/path")), Locale.US),
        )
        assertEquals("42 POINTS", UnitAmountFormatter.formatAsset(AtomicAmount(42, AssetId.global(points)), Locale.US))
        val balances = mapOf(mintB to 7L, mintA to 25L)
        assertEquals(
            "25 POINTS · mint-a.example + 7 POINTS · mint-b.example",
            UnitAmountFormatter.formatBalances(balances, points, Locale.US),
        )
        assertEquals("$0.32", UnitAmountFormatter.formatBalances(balances, UnitId.of("usd"), Locale.US))
    }

    @Test
    fun `payment asset resolver enforces custom issuer scoping and rejects invalid units`() {
        val customSupported = listOf(AssetId.mintScoped(points, mintA), AssetId.mintScoped(points, mintB))
        assertEquals(
            PaymentAssetResolver.Result.Resolved(AssetId.mintScoped(points, mintA)),
            PaymentAssetResolver.resolve("POINTS", mintA, customSupported),
        )
        assertEquals(
            PaymentAssetResolver.Result.Resolved(usd),
            PaymentAssetResolver.resolve("USD", mintA, listOf(usd)),
        )
        listOf(
            Triple("points", null, PaymentAssetResolver.RejectionReason.MISSING_CUSTOM_ISSUER),
            Triple("points", "https://other.example", PaymentAssetResolver.RejectionReason.UNSUPPORTED_ASSET),
        ).forEach { (raw, issuer, reason) ->
            assertEquals(PaymentAssetResolver.Result.Rejected(reason), PaymentAssetResolver.resolve(raw, issuer, customSupported))
        }
        assertTrue(PaymentAssetResolver.resolve("points", mintB, listOf(AssetId.mintScoped(points, mintA))) is PaymentAssetResolver.Result.Rejected)
        listOf(
            "bad unit" to PaymentAssetResolver.RejectionReason.INVALID_UNIT,
            "auth" to PaymentAssetResolver.RejectionReason.RESERVED_UNIT,
            "eur" to PaymentAssetResolver.RejectionReason.UNSUPPORTED_ASSET,
        ).forEach { (raw, reason) ->
            assertEquals(PaymentAssetResolver.Result.Rejected(reason), PaymentAssetResolver.resolve(raw, null, listOf(sat)))
        }
    }

    @Test
    fun `tip amount calculator preserves rounding and prevents overflow`() {
        assertEquals(15L, TipAmountCalculator.percentageTip(101L, 15))
        assertEquals(922_337_203_685_477_580L, TipAmountCalculator.percentageTip(Long.MAX_VALUE, 10))
        assertThrows(ArithmeticException::class.java) { TipAmountCalculator.total(Long.MAX_VALUE, 1L) }
    }
}
