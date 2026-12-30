package com.electricdreams.numo.core.accounting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SavedExportsTest {

    private fun november(first: Int, last: Int) =
        LedgerDay(2026, 11, first)..LedgerDay(2026, 11, last)

    private fun saved(first: Int, last: Int, at: Long, currency: String = "GBP") =
        SavedExport(LedgerDay(2026, 11, first), LedgerDay(2026, 11, last), currency, at)

    @Test
    fun `days that were never saved don't warn`() {
        val exports = listOf(saved(1, 10, at = 1), saved(1, 30, at = 2, currency = "EUR"))

        assertNull(SavedExports.conflict(exports, november(11, 30), "GBP"))
        assertNull(SavedExports.conflict(emptyList(), november(1, 30), "GBP"))
    }

    @Test
    fun `one shared day is enough to warn`() {
        val export = saved(1, 10, at = 1)

        assertEquals(export, SavedExports.conflict(listOf(export), november(10, 30), "GBP"))
        assertFalse(export.covers(november(10, 30)))
    }

    @Test
    fun `a file with all the days comes before a later one with some`() {
        val month = saved(1, 30, at = 1)
        val week = saved(1, 7, at = 2)

        val conflict = SavedExports.conflict(listOf(month, week), november(1, 30), "GBP")

        assertEquals(month, conflict)
        assertTrue(month.covers(november(1, 30)))
    }
}
