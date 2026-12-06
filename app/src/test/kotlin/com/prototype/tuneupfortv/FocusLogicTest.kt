package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.safety.ActionKind
import com.prototype.tuneupfortv.ui.ImeWatch
import com.prototype.tuneupfortv.ui.firstHarmlessAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusLogicTest {
    @Test
    fun theKeyboardClosingIsReportedOnceWhenItGoesFromShownToHidden() {
        val watch = ImeWatch()

        val reports: List<Boolean> = listOf(false, true, true, false, false).map { visible -> watch.onVisible(visible) }

        assertEquals(listOf(false, false, false, true, false), reports)
    }

    @Test
    fun aKeyboardThatNeverShowedIsNeverReportedClosed() {
        val watch = ImeWatch()

        assertFalse(watch.onVisible(false))
        assertFalse(watch.onVisible(false))
    }

    @Test
    fun theKeyboardOpeningAgainAfterItClosedIsWatchedAgain() {
        val watch = ImeWatch()
        watch.onVisible(true)
        assertTrue(watch.onVisible(false))

        watch.onVisible(true)

        assertTrue(watch.onVisible(false))
    }

    @Test
    fun theDestructiveActionsNeverTakeTheFirstFocus() {
        assertNull(firstHarmlessAction(listOf(ActionKind.DISABLE)))
        assertNull(firstHarmlessAction(listOf(ActionKind.UNINSTALL, ActionKind.DISABLE)))
        assertNull(firstHarmlessAction(emptyList()))
    }

    @Test
    fun theFirstActionThatChangesNothingTakesTheFocus() {
        assertEquals(1, firstHarmlessAction(listOf(ActionKind.DISABLE, ActionKind.FORCE_STOP)))
        assertEquals(0, firstHarmlessAction(listOf(ActionKind.FORCE_STOP, ActionKind.DISABLE)))
        assertEquals(1, firstHarmlessAction(listOf(ActionKind.DISABLE, ActionKind.RESTORE)))
    }
}
