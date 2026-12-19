package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.device.DebloatList
import com.prototype.tuneupfortv.device.DebloatLists
import com.prototype.tuneupfortv.device.DeviceIdentity
import com.prototype.tuneupfortv.safety.DebloatEntryState
import com.prototype.tuneupfortv.safety.RejectReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebloatListTest {
    private fun parse(text: String): DebloatList = checkNotNull(DebloatLists.parse("test", text)) { "list was discarded" }

    private fun entry(list: DebloatList, packageId: String) = list.entries.single { it.packageId == packageId }

    private fun list(fileName: String, title: String): DebloatList =
        parse("# $title\ncom.example.app\n").copy(fileName = fileName)

    @Test
    fun aListIsReadIntoItsTitleGroupsAndEntriesWithTheirMarkersAndNotes() {
        val result = parse("# BRAVIA_BF1_4K_A\n#\n# Demo\ncom.sony.dtv.demosupport\n")
        assertEquals("BRAVIA_BF1_4K_A", result.title)
        assertEquals(listOf("Demo"), result.groups.map { it.name })

        // A comment that names a package is text, not an entry.
        val comment = parse("# Title\n\n# Keep\n# com.google.android.katniss voice, kept\ncom.example.app\n")
        assertEquals(listOf("com.example.app"), comment.entries.map { it.packageId })

        val optional = parse("# Title\n\n# Tuners\n#? com.x.tuner   # only without an antenna\ncom.y.other   # explains why\n")
        assertFalse(entry(optional, "com.x.tuner").suggested)
        assertEquals("only without an antenna", entry(optional, "com.x.tuner").note)
        assertTrue(entry(optional, "com.y.other").suggested)
        assertEquals("explains why", entry(optional, "com.y.other").note)

        val screenReader = entry(parse("# Title\ncom.google.android.marvin.talkback\ncom.x.app\n"), "com.google.android.marvin.talkback")
        assertFalse(screenReader.suggested)
        assertEquals(DebloatLists.NEVER_SUGGESTED_NOTE, screenReader.note)

        val windows = parse("\uFEFF# Title\r\n\r\n# Group\r\ncom.x.app\r\ncom.x.app\r\n")
        assertEquals("Title", windows.title)
        assertEquals("a repeated package counts once", listOf("com.x.app"), windows.entries.map { it.packageId })
        assertEquals("Group", windows.groups.single().name)
    }

    @Test
    fun aListWithALineThatIsNotAPackageOrWithoutPackagesIsDiscarded() {
        assertNull(DebloatLists.parse("test", "# Title\ncom.x.app\nMIT License\n"))
        assertNull(DebloatLists.parse("test", "# Title\nnodots\n"))
        assertNull(DebloatLists.parse("test", "# Title\n# only comments\n"))
    }

    @Test
    fun theRankPutsTheOwnListFirstOnAVerifiedBraviaAndOtherwiseOnlyTheSameBrandFirst() {
        val lists = listOf(
            list("xiaomi-mi-tv-4a", "Xiaomi"),
            list("sony-bravia-ae2", "Sony BRAVIA AE2"),
            list("sony-bravia-bf1", "Sony BRAVIA BF1"),
            list(DebloatLists.OWN_BF1, "Mine"),
        )
        val ranked = DebloatLists.rank(DeviceIdentity("Sony", "BRAVIA BF1", "SERIAL123", 31), lists)
        assertEquals(DebloatLists.OWN_BF1, ranked.recommended?.fileName)
        assertEquals(listOf("sony-bravia-bf1", "sony-bravia-ae2"), ranked.sameBrand.map { it.fileName })
        assertEquals(listOf("xiaomi-mi-tv-4a"), ranked.others.map { it.fileName })

        val sony = listOf(list(DebloatLists.OWN_BF1, "Mine"), list("sony-kd-55x85j", "Sony KD"), list("hisense-a4", "Hisense"))
        val untested = DebloatLists.rank(DeviceIdentity("Sony", "BRAVIA XR", "SERIAL123", 33), sony)
        assertNull(untested.recommended)
        assertTrue(untested.sameBrand.any { it.fileName == "sony-kd-55x85j" })
        assertTrue(untested.others.any { it.fileName == "hisense-a4" })

        val hisense = DebloatLists.rank(DeviceIdentity("Hisense", "A4", "SERIAL123", 30), listOf(list("sony-bravia-bf1", "Sony"), list("hisense-a4", "Hisense")))
        assertNull(hisense.recommended)
        assertEquals(listOf("hisense-a4"), hisense.sameBrand.map { it.fileName })
        assertEquals(listOf("sony-bravia-bf1"), hisense.others.map { it.fileName })
    }

    private fun groupName(text: String): String = parse(text).groups.single().name

    @Test
    fun aGroupTitleIsTheCommentLinesGluedToThePackageRestartedByABlankLineOrABareHashAndCutAtTwoHundredCharacters() {
        assertEquals(
            "The next four are modules: worked here, re-enable if the Play Store or Assistant misbehave.",
            groupName("# Title\n\n# The next four are modules: worked here, re-enable if\n# the Play Store or Assistant misbehave.\ncom.a.b\n"),
        )
        assertEquals("Second", groupName("# Title\n\n# First\n\n# Second\ncom.a.b\n"))
        assertEquals("Second", groupName("# Title\n\n# First\n#\n# Second\ncom.a.b\n"))
        // A commented-out package ends the title.
        assertEquals("Heading", groupName("# Title\n\n# Heading\n# com.x.off   # kept on purpose\n# more text about it\ncom.a.b\n"))

        val block = "# Privacy Sandbox / federated learning. ${"Then a long explanation of why. ".repeat(8)}\n# and one more line\n"
        assertEquals("Privacy Sandbox / federated learning.", groupName("# Title\n\n${block}com.a.b\n"))

        val title = groupName("# Title\n\n# ${"word ".repeat(80).trim()}\ncom.a.b\n")
        assertTrue(title.endsWith("…"))
        assertTrue(title.length <= 200)
        assertFalse(title.dropLast(1).endsWith(" "))
    }

    @Test
    fun theEntryStateFollowsTheRejectReason() {
        assertEquals(DebloatEntryState.WILL_DISABLE, DebloatEntryState.from(null))
        assertEquals(DebloatEntryState.ALREADY_DISABLED, DebloatEntryState.from(RejectReason.ALREADY_DISABLED))
        assertEquals(DebloatEntryState.ALREADY_DISABLED, DebloatEntryState.from(RejectReason.NOT_CHANGEABLE_FROM_SHELL))
        assertEquals(DebloatEntryState.NOT_ON_TV, DebloatEntryState.from(RejectReason.UNREADABLE))
        assertEquals(DebloatEntryState.NOT_ON_TV, DebloatEntryState.from(RejectReason.NOT_INSTALLED))
        assertEquals(DebloatEntryState.PROTECTED, DebloatEntryState.from(RejectReason.ESSENTIAL))
        assertEquals(DebloatEntryState.PROTECTED, DebloatEntryState.from(RejectReason.THIS_APP))
        assertNotNull(DebloatEntryState.from(RejectReason.UNRELIABLE_DEVICE))
    }
}
