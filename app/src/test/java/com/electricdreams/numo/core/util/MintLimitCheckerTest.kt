package com.electricdreams.numo.core.util

import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.cashu.CashuWalletManager.MintLimits
import com.electricdreams.numo.core.cashu.CashuWalletManager.MintMethodSettings
import com.electricdreams.numo.core.model.UnitId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MintLimitCheckerTest {

    @Test
    fun `given null mintLimits, when checkMintLimits called, then allow but flag bolt11 unsupported`() {
        val result = MintLimitChecker.checkMintLimits(1000, null)
        
        assertTrue(result.isValid)
        assertFalse(result.isBolt11Supported)
        assertNull(result.minAmount)
        assertNull(result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.NONE, result.limitType)
    }

    @Test
    fun `given mintLimits without bolt11 method, when checkMintLimits called, then allow but flag bolt11 unsupported`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "someOtherMethod",
                    unit = "sat",
                    minAmount = 100,
                    maxAmount = 10000,
                    disabled = false
                )
            )
        )

        val result = MintLimitChecker.checkMintLimits(1000, mintLimits)
        
        assertTrue(result.isValid)
        assertFalse(result.isBolt11Supported)
        assertNull(result.minAmount)
        assertNull(result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.NONE, result.limitType)
    }

    @Test
    fun `given mintLimits without bolt11 method, when checkMintLimits called, then reject with DISABLED`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "onchain",
                    unit = "sat",
                    minAmount = null,
                    maxAmount = null
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(1000, mintLimits)
        assertTrue(result.isValid)
        assertFalse(result.isBolt11Supported)
        assertNull(result.minAmount)
        assertNull(result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.NONE, result.limitType)
    }

    @Test
    fun `given amount below minimum, when checkMintLimits called, then reject with MIN limitType`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = 100L,
                    maxAmount = 10000L
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(50, mintLimits)
        assertFalse(result.isValid)
        assertEquals(100L, result.minAmount)
        assertEquals(10000L, result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.MIN, result.limitType)
    }

    @Test
    fun `given amount above maximum, when checkMintLimits called, then reject with MAX limitType`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = 100L,
                    maxAmount = 10000L
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(15000, mintLimits)
        assertFalse(result.isValid)
        assertEquals(100L, result.minAmount)
        assertEquals(10000L, result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.MAX, result.limitType)
    }

    @Test
    fun `given amount within limits, when checkMintLimits called, then allow amount`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = 100L,
                    maxAmount = 10000L
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(5000, mintLimits)
        assertTrue(result.isValid)
        assertEquals(100L, result.minAmount)
        assertEquals(10000L, result.maxAmount)
    }

    @Test
    fun `given mint with disabled true, when checkMintLimits called, then allow but flag bolt11 unsupported`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = 100,
                    maxAmount = 10000,
                    disabled = true
                )
            )
        )

        val result = MintLimitChecker.checkMintLimits(5000, mintLimits)
        
        assertTrue(result.isValid)
        assertFalse(result.isBolt11Supported)
        assertNull(result.minAmount)
        assertNull(result.maxAmount)
        assertEquals(MintLimitChecker.LimitType.NONE, result.limitType)
    }

    @Test
    fun `given amount exactly at minimum, when checkMintLimits called, then allow amount`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = 100,
                    maxAmount = null
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(100, mintLimits)
        assertTrue(result.isValid)
    }

    @Test
    fun `given amount exactly at maximum, when checkMintLimits called, then allow amount`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = null,
                    maxAmount = 10000
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(10000, mintLimits)
        assertTrue(result.isValid)
    }

    @Test
    fun `given no min or max limits, when checkMintLimits called, then allow any amount`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "bolt11",
                    unit = "sat",
                    minAmount = null,
                    maxAmount = null
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(1_000_000, mintLimits)
        assertTrue(result.isValid)
    }

    @Test
    fun `given case insensitive bolt11 method, when checkMintLimits called, then find method`() {
        val mintLimits = CashuWalletManager.MintLimits(
            mintMethods = listOf(
                CashuWalletManager.MintMethodSettings(
                    method = "BOLT11",
                    unit = "SAT",
                    minAmount = 100,
                    maxAmount = 10000
                )
            ),
            meltMethods = emptyList()
        )
        val result = MintLimitChecker.checkMintLimits(5000, mintLimits)
        assertTrue(result.isValid)
    }

    @Test
    fun `canonical aliases tip overflow and reserved units are enforced`() {
        val limits = MintLimits(mintMethods = listOf(
            MintMethodSettings("bolt11", "sats", 1, 10_000),
            MintMethodSettings("bolt11", "points", 500, 600),
            MintMethodSettings("bolt11", "auth", null, null),
        ))
        assertTrue(MintLimitChecker.checkMintLimits(100, limits, "sat").isValid)
        val pointsRes = MintLimitChecker.checkMintLimits(100, limits, "POINTS")
        assertFalse(pointsRes.isValid)
        assertEquals(MintLimitChecker.LimitType.MIN, pointsRes.limitType)

        val overflow = MintLimitChecker.checkMintLimitsWithTip(Long.MAX_VALUE, 1L, limits, "sat")
        assertFalse(overflow.isValid)
        assertTrue(overflow.isBolt11Supported)
        assertEquals(MintLimitChecker.LimitType.MAX, overflow.limitType)

        val reserved = MintLimitChecker.checkMintLimits(1, limits, "auth")
        assertFalse(reserved.isValid)
        assertFalse(reserved.isBolt11Supported)
        assertEquals(MintLimitChecker.LimitType.DISABLED, reserved.limitType)
    }

    @Test
    fun `capabilities distinguish issuer unit operation method legacy cache and disabled entries`() {
        val mint = "https://mint.example"
        val points = UnitId.of("points")
        val caps = MintCapabilities(mint, MintLimits(
            mintMethods = listOf(
                MintMethodSettings("bolt12", "sat", null, null),
                MintMethodSettings("my-bolt11-method", "sat", null, null),
                MintMethodSettings("bolt11", "usd", null, null, disabled = true),
                MintMethodSettings("bolt11", "auth", null, null),
            ),
            meltMethods = listOf(MintMethodSettings("bolt11", "POINTS", 10, 100)),
        ))
        assertNull(caps.find(UnitId.SAT, MintOperation.MINT, "bolt11"))
        assertNotNull(caps.find(UnitId.SAT, MintOperation.MINT, "bolt12"))
        assertNotNull(caps.find(UnitId.SAT, MintOperation.MINT, "my-bolt11-method"))
        assertNull(caps.find(UnitId.of("usd"), MintOperation.MINT, "bolt11"))
        assertNull(caps.find(UnitId.AUTH, MintOperation.MINT, "bolt11"))
        assertNull(caps.find(UnitId.of("eur"), MintOperation.MINT, "bolt11"))
        assertNull(caps.find(points, MintOperation.MINT, "bolt11"))
        assertNull(caps.find(UnitId.SAT, MintOperation.MELT, "bolt11"))
        assertNull(MintCapabilities("https://other.example", null).find(points, MintOperation.MELT, "bolt11"))

        val melt = requireNotNull(caps.find(points, MintOperation.MELT, "bolt11"))
        assertEquals(mint, melt.mintUrl)
        assertFalse(melt.allowsAmount(9))
        assertTrue(melt.allowsAmount(10))
        assertTrue(melt.allowsAmount(100))
        assertFalse(melt.allowsAmount(101))

        val legacy = MintCapabilities(mint, MintLimits(listOf(
            MintMethodSettings("org.cashudevkit.PaymentMethod\$Bolt11@ab12", "sats", null, null),
        )))
        assertNotNull(legacy.find(UnitId.SAT, MintOperation.MINT, "bolt11"))
    }
}
