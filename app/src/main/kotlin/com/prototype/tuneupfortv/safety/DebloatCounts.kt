package com.prototype.tuneupfortv.safety

import com.prototype.tuneupfortv.device.DebloatEntry

/** The numbers and rules of the Debloat screen that are not drawing. */
object DebloatCounts {
    /** How many entries the list suggests and the TV can disable: the number Home shows. */
    fun suggested(entries: List<DebloatEntry>, states: Map<String, DebloatEntryState>): Int =
        entries.count { it.suggested && states[it.packageId] == DebloatEntryState.WILL_DISABLE }

    /** A row that can be disabled only says "Will disable" when it is ticked. */
    fun showsWillDisable(state: DebloatEntryState, ticked: Boolean): Boolean = state == DebloatEntryState.WILL_DISABLE && ticked

    /** The first [limit] items and how many were left out. */
    fun <T> preview(items: List<T>, limit: Int): Pair<List<T>, Int> = items.take(limit) to (items.size - limit).coerceAtLeast(0)
}
