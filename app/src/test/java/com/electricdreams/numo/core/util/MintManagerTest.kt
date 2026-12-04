package com.electricdreams.numo.core.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.electricdreams.numo.core.cashu.CashuWalletManager
import com.electricdreams.numo.core.model.AssetId
import com.electricdreams.numo.core.model.UnitId
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
class MintManagerTest {

    private lateinit var context: Context
    private lateinit var mintManager: MintManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("MintPreferences", Context.MODE_PRIVATE)
            .edit().clear().commit()
        resetSingleton()
        mintManager = MintManager.getInstance(context)
    }

    private fun resetSingleton() {
        ReflectionHelpers.setStaticField(MintManager::class.java, "instance", null)
    }

    @Test
    fun `fresh install uses public mints and prefers Minibits`() {
        assertTrue(mintManager.hasAnyMints())
        val mints = mintManager.getAllowedMints()
        assertFalse(mints.isEmpty())
        assertEquals(
            setOf(
                "https://mint.minibits.cash/Bitcoin",
                "https://mint.macadamia.cash",
                "https://antifiat.cash",
                "https://mint.cubabitcoin.org",
            ),
            mints.toSet()
        )
        assertEquals("https://mint.minibits.cash/Bitcoin", mintManager.getPreferredLightningMint())
    }

    @Test
    fun `reset restores public defaults after mint customization`() {
        mintManager.getAllowedMints().forEach { mintManager.removeMint(it) }
        mintManager.addMint("https://custom.mint")

        mintManager.resetToDefaults()

        assertEquals(MintManager.DEFAULT_MINTS, mintManager.getAllowedMints().toSet())
        assertEquals("https://mint.minibits.cash/Bitcoin", mintManager.getPreferredLightningMint())
    }

    @Test
    fun `fresh install enables swaps from unknown mints`() {
        assertTrue(mintManager.isSwapFromUnknownMintsEnabled())
    }

    @Test
    fun `saved mints and disabled swaps survive reinitialization`() {
        mintManager.getAllowedMints().forEach { mintManager.removeMint(it) }
        val customMint = "http://127.0.0.1:3339"
        mintManager.addMint(customMint)
        mintManager.setSwapFromUnknownMintsEnabled(false)

        resetSingleton()
        mintManager = MintManager.getInstance(context)

        assertEquals(listOf(customMint), mintManager.getAllowedMints())
        assertEquals(customMint, mintManager.getPreferredLightningMint())
        assertFalse(mintManager.isSwapFromUnknownMintsEnabled())
    }

    @Test
    fun `restore commits selected and preferred mints without requesting a rebuild`() {
        var notified = false
        mintManager.setMintChangeListener(object : MintManager.MintChangeListener {
            override fun onMintsChanged(newMints: List<String>) {
                notified = true
            }
        })
        val selected = listOf("https://first.mint", "https://preferred.mint")
        mintManager.commitRestoredMints(selected, selected.last()) { }

        assertEquals(selected.toSet(), mintManager.getAllowedMints().toSet())
        assertEquals(selected.last(), mintManager.getPreferredLightningMint())
        assertFalse(notified)
        resetSingleton()
        val reloaded = MintManager.getInstance(context)
        assertEquals(selected.toSet(), reloaded.getAllowedMints().toSet())
        assertEquals(selected.last(), reloaded.getPreferredLightningMint())
    }

    @Test
    fun `failed wallet commit rolls back mint configuration in memory and on disk`() {
        val originalMints = mintManager.getAllowedMints().toSet()
        val originalPreferred = mintManager.getPreferredLightningMint()
        val failure = IllegalStateException("Could not save restored wallet")

        try {
            mintManager.commitRestoredMints(listOf("https://new.mint"), null) {
                throw failure
            }
            fail("Restore must fail")
        } catch (exception: IllegalStateException) {
            assertSame(failure, exception)
        }

        assertEquals(originalMints, mintManager.getAllowedMints().toSet())
        assertEquals(originalPreferred, mintManager.getPreferredLightningMint())
        resetSingleton()
        val reloaded = MintManager.getInstance(context)
        assertEquals(originalMints, reloaded.getAllowedMints().toSet())
        assertEquals(originalPreferred, reloaded.getPreferredLightningMint())
    }

    @Test
    fun testAddMint() {
        val newMint = "https://test.mint.url"
        assertTrue(mintManager.addMint(newMint))
        assertTrue(mintManager.isMintAllowed(newMint))
        assertTrue(mintManager.getAllowedMints().contains(newMint))
    }

    @Test
    fun testAddDuplicateMint() {
        val newMint = "https://test.mint.url"
        mintManager.addMint(newMint)
        assertFalse(mintManager.addMint(newMint)) // Should return false
    }

    @Test
    fun testRemoveMint() {
        val mint = "https://mint.minibits.cash/Bitcoin"
        assertTrue(mintManager.isMintAllowed(mint))
        assertTrue(mintManager.removeMint(mint))
        assertFalse(mintManager.isMintAllowed(mint))
    }

    @Test
    fun testPreferredLightningMint() {
        val mint1 = "https://mint.1"
        val mint2 = "https://mint.2"
        
        mintManager.resetToDefaults()
        // Clear defaults for cleaner test?
        // getAllowedMints().forEach { mintManager.removeMint(it) } 
        // Iterate copy to avoid concurrent mod
        ArrayList(mintManager.getAllowedMints()).forEach { mintManager.removeMint(it) }
        
        mintManager.addMint(mint1)
        // First added should be preferred
        assertEquals(mint1, mintManager.getPreferredLightningMint())
        
        mintManager.addMint(mint2)
        // Preferred shouldn't change
        assertEquals(mint1, mintManager.getPreferredLightningMint())
        
        // Change preferred
        mintManager.setPreferredLightningMint(mint2)
        assertEquals(mint2, mintManager.getPreferredLightningMint())
        
        // Remove preferred
        mintManager.removeMint(mint2)
        // Should revert to other available
        assertEquals(mint1, mintManager.getPreferredLightningMint())
    }

    @Test
    fun `selecting mint for saved sats checkout leaves dollar preference unchanged`() {
        mintManager.getAllowedMints().forEach { mintManager.removeMint(it) }
        val mint = "https://mint.minibits.cash/Bitcoin"
        mintManager.addMint(mint)
        mintManager.setMintInfo(mint, """
            {"nuts":{"4":{"methods":[{"method":"bolt11","unit":"sat"}],"disabled":false}}}
        """.trimIndent())
        val previousUnit = mintManager.getPreferredUnit()
        try {
            mintManager.setPreferredUnit("usd")
            assertEquals(mint, mintManager.getPreferredLightningMint("sat"))
            assertEquals(null, mintManager.getPreferredLightningMint())
            assertEquals("usd", mintManager.getPreferredUnit())
        } finally {
            mintManager.setPreferredUnit(previousUnit)
        }
    }

    @Test
    fun testNormalization() {
        val raw = "  mint.test.com/  "
        mintManager.addMint(raw)
        assertTrue(mintManager.isMintAllowed("https://mint.test.com"))
    }

    @Test
    fun `supported units aggregate across mints and honor legacy sat and explicit empty metadata`() {
        val mintA = "https://mint-a.example"
        val mintB = "https://mint-b.example"
        mintManager.addMint(mintA)
        mintManager.addMint(mintB)
        assertTrue(mintManager.mintSupportsUnit(mintA, "sat"))
        assertFalse(mintManager.mintSupportsUnit(mintA, "points"))

        mintManager.setMintUnits(mintA, listOf("points"))
        assertTrue(mintManager.getSupportedUnits().contains(UnitId.SAT))
        assertTrue(mintManager.getSupportedChargeAssets().contains(AssetId.global(UnitId.SAT)))

        mintManager.setMintUnits(mintA, listOf("SAT", "points", "auth"))
        mintManager.setMintUnits(mintB, listOf("usd", "POINTS"))
        assertEquals(listOf("points", "sat", "usd"), mintManager.getSupportedUnits().map { it.value })
        assertEquals(listOf(mintA, mintB), mintManager.getMintsSupportingUnit("points").sorted())
        assertFalse(mintManager.mintSupportsUnit(mintA, "usd"))
        val chargeAssets = mintManager.getSupportedChargeAssets()
        assertTrue(chargeAssets.contains(AssetId.global(UnitId.SAT)))
        assertTrue(chargeAssets.contains(AssetId.mintScoped(UnitId.of("points"), mintA)))
        assertTrue(chargeAssets.contains(AssetId.mintScoped(UnitId.of("points"), mintB)))

        mintManager.getAllowedMints().forEach { mintManager.setMintUnits(it, emptyList()) }
        assertTrue(mintManager.getSupportedUnits().isEmpty())
        assertTrue(mintManager.getSupportedChargeAssets().isEmpty())
    }

    @Test
    fun `capability cache parses melt-only refreshes disabled methods and filters payment mints`() = runTest {
        ReflectionHelpers.setStaticField(CashuWalletManager::class.java, "wallet", null)
        mintManager.setMintChangeListener(null)

        val meltOnly = "https://melt-only.example"
        mintManager.setMintInfo(meltOnly, """{"nuts":{"5":{"methods":[{"method":"bolt11","unit":"points","min_amount":null,"max_amount":100}],"disabled":false}}}""")
        val meltCaps = mintManager.getMintCapabilities(meltOnly)
        assertNotNull(meltCaps.find(UnitId.of("points"), MintOperation.MELT, "bolt11"))
        assertNull(meltCaps.find(UnitId.of("points"), MintOperation.MINT, "bolt11"))

        MockWebServer().use { server ->
            server.start()
            val mint = server.url("/").toString().removeSuffix("/")
            mintManager.setMintInfo(mint, """{"nuts":{"4":{"methods":[{"method":"bolt11","unit":"sat"}]}}}""")
            server.enqueue(MockResponse().setBody("""{"nuts":{"4":{"disabled":true,"methods":[]}}}"""))
            server.enqueue(MockResponse().setBody("""{"keysets":[{"unit":"sat"}]}"""))
            val limits = mintManager.getMintLimits(mint, context, forceRefresh = true)
            assertNotNull(limits)
            assertNull(MintCapabilities(mint, limits).find(UnitId.SAT, MintOperation.MINT, "bolt11"))
            assertNull(mintManager.getCachedCapabilities(mint).find(UnitId.SAT, MintOperation.MINT, "bolt11"))
        }

        val preferred = "https://preferred.example"
        val destination = "https://destination.example"
        mintManager.setMintInfo(preferred, """{"nuts":{"4":{"methods":[{"method":"bolt12","unit":"usd"}]},"5":{"methods":[{"method":"bolt11","unit":"usd"}]}}}""")
        mintManager.setMintInfo(destination, """{"nuts":{"4":{"methods":[{"method":"bolt11","unit":"usd"}]}}}""")
        val usd = UnitId.of("usd")
        assertEquals(destination, mintManager.findPaymentMint(usd, MintOperation.MINT, "bolt11", listOf(preferred, destination), preferred)?.mintUrl)
        assertNull(mintManager.findPaymentMint(usd, MintOperation.MINT, "bolt11", listOf(preferred), preferred))
    }
}
