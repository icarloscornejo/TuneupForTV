package com.prototype.tuneupfortv.ui

import com.prototype.tuneupfortv.safety.ActionKind

/** The cards of Home. The one opened last is remembered so Back returns the focus to it. */
enum class HomeDestination { PACKAGES, PROCESSES, SPEED_TEST, HEALTH, DEBLOAT, SETTINGS }

/**
 * Tells when the on-screen keyboard has just closed. Back closes the keyboard without the app seeing the key, so the
 * search box would stay in edit mode: this is the signal to leave it.
 */
class ImeWatch {
    private var shown = false

    /** Feed it the keyboard's visibility on every change; true exactly once when it goes from shown to hidden. */
    fun onVisible(visible: Boolean): Boolean {
        val justClosed = shown && !visible
        shown = visible
        return justClosed
    }
}

/** Index of the first action that does not change the TV (Restore, Force stop), or null when every action is destructive. */
fun firstHarmlessAction(allowed: List<ActionKind>): Int? =
    allowed.indexOfFirst { it != ActionKind.DISABLE && it != ActionKind.UNINSTALL }.takeIf { it >= 0 }
