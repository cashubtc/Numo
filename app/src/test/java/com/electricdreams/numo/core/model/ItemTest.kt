package com.electricdreams.numo.core.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class ItemTest {

    @Test
    fun `net and gross price with VAT disabled`() {
        val item = Item(
            id = "1",
            name = "Test",
            price = 10.0,
            priceType = PriceType.FIAT,
            vatEnabled = false,
            vatRate = 0,
        )

        assertEquals(10.0, item.getNetPrice(), 0.0001)
        assertEquals(0.0, item.getVatAmount(), 0.0001)
        assertEquals(10.0, item.getGrossPrice(), 0.0001)
    }

    @Test
    fun `net and gross price with VAT enabled`() {
        val item = Item(
            id = "1",
            name = "Test",
            price = 100.0,
            priceType = PriceType.FIAT,
            vatEnabled = true,
            vatRate = 20,
        )

        assertEquals(100.0, item.getNetPrice(), 0.0001)
        assertEquals(20.0, item.getVatAmount(), 0.0001)
        assertEquals(120.0, item.getGrossPrice(), 0.0001)
    }

    @Test
    fun `sats pricing net and gross`() {
        val item = Item(
            id = "s1",
            name = "Sats item",
            priceType = PriceType.SATS,
            priceSats = 10_000L,
            vatEnabled = true,
            vatRate = 10,
        )

        assertEquals(0.0, item.getNetPrice(), 0.0001)
        assertEquals(10_000L, item.getNetSats())
        assertEquals(1_000L, item.getVatSats())
        assertEquals(11_000L, item.getGrossSats())
    }

    @Test
    fun `displayName combines name and variation`() {
        val item = Item(
            name = "Coffee",
            variationName = "Large",
        )

        assertEquals("Coffee - Large", item.displayName)

        val noVariation = Item(name = "Coffee", variationName = null)
        assertEquals("Coffee", noVariation.displayName)
    }

    @Test
    fun `calculateNetFromGross and calculateGrossFromNet are inverses`() {
        val gross = 119.0
        val vatRate = 19.0

        val net = Item.calculateNetFromGross(gross, vatRate)
        val backToGross = Item.calculateGrossFromNet(net, vatRate)

        assertEquals(gross, backToGross, 0.0001)
    }

    @Test
    fun `getFormattedPrice displays sats items in sats when standard sat unit is active`() {
        val pint = Item(
            id = "s1",
            name = "Pint",
            priceType = PriceType.SATS,
            priceSats = 2L,
        )
        val softDrink = Item(
            id = "s2",
            name = "Soft Drink",
            priceType = PriceType.SATS,
            priceSats = 1_000L,
        )

        assertEquals("2 sat", pint.getFormattedPrice("GBP", isCustomUnit = false))
        assertEquals("2 sat", pint.getFormattedPrice("GBP"))
        assertEquals("2 sat", pint.getFormattedPrice("USD", isCustomUnit = false))
        assertEquals("1,000 sat", softDrink.getFormattedPrice("EUR", isCustomUnit = false))
    }

    @Test
    fun `getFormattedPrice displays fiat items in active currency including VAT`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)

            val pint = Item(
                id = "f1",
                name = "Pint",
                price = 2.0,
                priceType = PriceType.FIAT,
            )
            val taxed = Item(
                id = "f2",
                name = "Taxed",
                price = 10.0,
                priceType = PriceType.FIAT,
                vatEnabled = true,
                vatRate = 20,
            )
            val yenItem = Item(
                id = "f3",
                name = "Ramen",
                price = 420.0,
                priceType = PriceType.FIAT,
            )

            assertEquals("£2.00", pint.getFormattedPrice("GBP", isCustomUnit = false))
            assertEquals("£12.00", taxed.getFormattedPrice("GBP", isCustomUnit = false))
            assertEquals("¥420", yenItem.getFormattedPrice("JPY", isCustomUnit = false))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun `getFormattedPrice formats items in custom unit when custom unit is active`() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)

            val satsItem = Item(
                id = "c1",
                name = "Pint",
                priceType = PriceType.SATS,
                priceSats = 2L,
            )
            val fiatItem = Item(
                id = "c2",
                name = "Coffee",
                price = 4.20,
                priceType = PriceType.FIAT,
            )

            assertEquals("$2.00", satsItem.getFormattedPrice("USD", isCustomUnit = true))
            assertEquals("$4.20", fiatItem.getFormattedPrice("USD", isCustomUnit = true))
            assertEquals("POINTS2", satsItem.getFormattedPrice("POINTS", isCustomUnit = true))
        } finally {
            Locale.setDefault(originalLocale)
        }
    }
}

