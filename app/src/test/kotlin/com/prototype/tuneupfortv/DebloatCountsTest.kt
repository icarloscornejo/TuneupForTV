package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.device.DebloatEntry
import com.prototype.tuneupfortv.safety.DebloatCounts
import com.prototype.tuneupfortv.safety.DebloatEntryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebloatCountsTest {
    private fun suggestedEntry(id: String) = DebloatEntry(id, null, suggested = true)

    /** Six suggested rows the TV can disable, one suggested row already off, the screen reader and an optional row. */
    private val entries: List<DebloatEntry> =
        (1..6).map { suggestedEntry("com.x.app$it") } +
            suggestedEntry("com.x.alreadyOff") +
            DebloatEntry("com.google.android.marvin.talkback", "Screen reader", suggested = false) +
            DebloatEntry("com.x.optional", null, suggested = false)

    private val states: Map<String, DebloatEntryState> =
        entries.associate { it.packageId to DebloatEntryState.WILL_DISABLE } + ("com.x.alreadyOff" to DebloatEntryState.ALREADY_DISABLED)

    @Test
    fun suggestedCountsOnlySuggestedRowsTheTvCanDisable() {
        assertEquals(6, DebloatCounts.suggested(entries, states))
    }

    @Test
    fun withOnlyTheScreenReaderAndAnOptionalLeftNothingIsSuggested() {
        val left = entries.filter { !it.suggested }
        assertEquals(0, DebloatCounts.suggested(left, states))
    }

    @Test
    fun aRowOnlySaysWillDisableWhenItIsTicked() {
        assertTrue(DebloatCounts.showsWillDisable(DebloatEntryState.WILL_DISABLE, ticked = true))
        assertFalse(DebloatCounts.showsWillDisable(DebloatEntryState.WILL_DISABLE, ticked = false))
    }

    @Test
    fun previewCapsTheNamesAndCountsTheRest() {
        assertEquals(listOf("a", "b") to 3, DebloatCounts.preview(listOf("a", "b", "c", "d", "e"), 2))
        assertEquals(listOf("a", "b") to 0, DebloatCounts.preview(listOf("a", "b"), 2))
    }
}
