package com.electricdreams.numo.core.dev

import android.app.Application
import android.content.Context
import com.electricdreams.numo.AppGlobals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The wallet log is written in the middle of payments, so nothing in it may stop one */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WalletLogStoreTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val prefs = context.getSharedPreferences("WalletActivityLogs", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        AppGlobals.init(context)
        WalletLogStore.clearAll()
    }

    @Test
    fun `entries saved on a 24-hour phone and a 12-hour phone are both read`() {
        prefs.edit().putString("logs", "[${saved("Dec 23, 2025 14:26:40")},${saved("Dec 23, 2025 2:26:41 PM")}]").commit()

        WalletLogger.log("OUT", 21, "https://mint.example", "newest")

        val entries = WalletLogStore.getAllEntries()
        assertEquals(listOf("newest", "Dec 23, 2025 2:26:41 PM", "Dec 23, 2025 14:26:40"), entries.map { it.message })
        assertEquals(1_000L, entries[1].timestamp.time - entries[2].timestamp.time)
    }

    @Test
    fun `an unreadable log does not reach the payment that writes to it`() {
        prefs.edit().putString("logs", "[${saved("not a date")}]").commit()

        WalletLogger.log("IN", 21, "https://mint.example", "Payment received")
    }

    private fun saved(date: String) =
        """{"id":"$date","timestamp":"$date","direction":"IN","amount":1,"mintUrl":"m","message":"$date"}"""
}
