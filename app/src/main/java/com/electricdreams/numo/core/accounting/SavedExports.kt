package com.electricdreams.numo.core.accounting

/** One file the merchant saved before: which days it held, and when it was saved. */
data class SavedExport(
    val firstDay: LedgerDay,
    val lastDay: LedgerDay,
    val currency: String,
    val savedAt: Long,
) {
    /** Whether every day of [days] was already in this file */
    fun covers(days: ClosedRange<LedgerDay>): Boolean =
        firstDay <= days.start && lastDay >= days.endInclusive

    fun overlaps(days: ClosedRange<LedgerDay>): Boolean =
        firstDay <= days.endInclusive && lastDay >= days.start
}

/**
 * The saved files of one accounting program. Importing the same days twice counts their sales
 * twice, and only Numo can tell which days were saved before.
 */
object SavedExports {

    /** The saved file to warn about for [days]: the latest that holds them all, or else some. */
    fun conflict(
        saved: List<SavedExport>,
        days: ClosedRange<LedgerDay>,
        currency: String?,
    ): SavedExport? {
        val overlapping = saved
            .filter { it.currency == currency && it.overlaps(days) }
            .sortedByDescending { it.savedAt }
        return overlapping.firstOrNull { it.covers(days) } ?: overlapping.firstOrNull()
    }
}
