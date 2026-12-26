package com.electricdreams.numo.core.data.model

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A saved sale is one moment, whatever the phone's time zone, language or clock setting */
class PaymentHistoryJsonTest {

    private val savedZone = TimeZone.getDefault()
    private val savedLocale = Locale.getDefault()

    /** 23 December 2025, 2:26:40 PM in New York */
    private val sold = Date(1_766_518_000_000L)

    @Before
    fun setUp() = phoneIn("America/New_York")

    @After
    fun tearDown() {
        TimeZone.setDefault(savedZone)
        Locale.setDefault(savedLocale)
    }

    @Test
    fun `a sale keeps its moment when the phone changes time zone`() {
        val json = PaymentHistoryJson.write(listOf(sale(sold)))
        assertTrue(json, json.contains("\"date\":\"2025-12-23T19:26:40.000Z\""))

        phoneIn("Europe/Vienna")

        assertEquals(sold, PaymentHistoryJson.read(json).single().date)
    }

    @Test
    fun `sales an hour apart stay apart when the clocks go back`() {
        phoneIn("Europe/Vienna")
        // 2:30 in summer time, then 2:30 again in winter time, on 25 October 2026
        val first = Date(1_792_888_200_000L)
        val second = Date(first.time + 3_600_000L)

        val read = PaymentHistoryJson.read(PaymentHistoryJson.write(listOf(sale(first), sale(second))))

        assertEquals(listOf(first, second), read.map { it.date })
    }

    @Test
    fun `text saved by earlier versions is read by the clock it was written with`() {
        listOf(
            "Dec 23, 2025 2:26:40 PM",
            "Dec 23, 2025, 2:26:40 PM",
            "Dec 23, 2025 2:26:40 PM",
            "Dec 23, 2025 14:26:40",
            "Dec 23, 2025, 14:26:40",
        ).forEach { text ->
            assertEquals(text, sold, PaymentHistoryJson.read(savedAs(text)).single().date)
        }
        val justAfterMidnight = Date(sold.time - (14 * 3600 + 21 * 60 + 40) * 1000L)
        assertEquals(
            justAfterMidnight,
            PaymentHistoryJson.read(savedAs("Dec 23, 2025 12:05:00 AM")).single().date,
        )
    }

    @Test
    fun `earlier text reads the same on a phone in another language`() {
        Locale.setDefault(Locale.GERMANY)

        assertEquals(sold, PaymentHistoryJson.read(savedAs("Dec 23, 2025 2:26:40 PM")).single().date)
    }

    @Test
    fun `earlier text is saved as UTC from then on`() {
        val upgraded = PaymentHistoryJson.write(PaymentHistoryJson.read(savedAs("Dec 23, 2025 2:26:40 PM")))

        phoneIn("Asia/Tokyo")

        assertEquals(sold, PaymentHistoryJson.read(upgraded).single().date)
    }

    @Test
    fun `other ISO dates are read too`() {
        listOf("2025-12-23T19:26:40Z", "2025-12-23T20:26:40+01:00").forEach { text ->
            assertEquals(text, sold, PaymentHistoryJson.read(savedAs(text)).single().date)
        }
    }

    @Test
    fun `going back to an earlier version still opens the history`() {
        val json = PaymentHistoryJson.write(listOf(sale(sold).copy(paidAt = sold)))

        // How versions before this one read it
        val type = object : TypeToken<ArrayList<PaymentHistoryEntry>>() {}.type
        val read: List<PaymentHistoryEntry> = Gson().fromJson(json, type)

        assertEquals(sold, read.single().date)
    }

    @Test
    fun `facts an earlier version did not save stay unknown`() {
        val entry = PaymentHistoryJson.read(savedAs("Dec 23, 2025 2:26:40 PM")).single()

        assertNull(entry.paidAt)
        assertNull(entry.bitcoinPriceCurrency)
    }

    @Test
    fun `an empty history reads as empty`() {
        assertEquals(emptyList<PaymentHistoryEntry>(), PaymentHistoryJson.read("[]"))
        assertEquals(emptyList<PaymentHistoryEntry>(), PaymentHistoryJson.read(null))
    }

    private fun phoneIn(zone: String) = TimeZone.setDefault(TimeZone.getTimeZone(zone))

    private fun sale(date: Date) =
        PaymentHistoryEntry(id = "sale", token = "", amount = 1_000, date = date, enteredAmount = 1_000)

    /** The history as an earlier version left it, with [date] in its own words */
    private fun savedAs(date: String): String {
        val history = JsonParser.parseString(PaymentHistoryJson.write(listOf(sale(sold)))).asJsonArray
        (history.single() as JsonObject).addProperty("date", date)
        return history.toString()
    }
}
