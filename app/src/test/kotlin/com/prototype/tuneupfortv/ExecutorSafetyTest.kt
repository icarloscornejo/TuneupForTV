package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.DISABLED_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.PERSISTENT
import com.prototype.tuneupfortv.ExecutorHarness.Companion.SECOND_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.Commands
import com.prototype.tuneupfortv.adb.Section
import com.prototype.tuneupfortv.device.DeviceFailure
import com.prototype.tuneupfortv.device.DeviceSerial
import com.prototype.tuneupfortv.device.PackageName
import com.prototype.tuneupfortv.safety.ActionKind
import com.prototype.tuneupfortv.safety.ActionOutcome
import com.prototype.tuneupfortv.safety.EntryStatus
import com.prototype.tuneupfortv.safety.Journal
import com.prototype.tuneupfortv.safety.Operation
import com.prototype.tuneupfortv.safety.RejectReason
import com.prototype.tuneupfortv.safety.WatchState
import com.prototype.tuneupfortv.store.JsonJournalStore
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The guard and the happy paths: what is refused, with zero commands sent, and what goes through. */
class ExecutorSafetyTest {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private fun harness(): ExecutorHarness = ExecutorHarness(File(folder.newFolder(), "journal"))

    private fun ExecutorHarness.perform(packageId: String, kind: ActionKind): ActionOutcome = runBlocking { executor.perform(packageId, kind) }

    private fun ExecutorHarness.assertNothingWasSent() {
        assertTrue("mutations: ${fake.mutations}", fake.mutations.isEmpty())
        assertFalse("a mutating command was sent", fake.sent.any { it.startsWith("if [") })
        assertTrue("the journal must stay empty", journal.entries.isEmpty())
    }

    private fun ExecutorHarness.assertRejected(reason: RejectReason, packageId: String, vararg kinds: ActionKind) {
        kinds.forEach { assertEquals("$it $packageId", ActionOutcome.Rejected(reason), perform(packageId, it)) }
        assertNothingWasSent()
    }

    @Test
    fun whatMustNotBeChangedIsRejectedBeforeAnyCommandIsSent() {
        val protectedOnes = harness()
        protectedOnes.assertRejected(RejectReason.ESSENTIAL, PERSISTENT, ActionKind.DISABLE, ActionKind.FORCE_STOP, ActionKind.UNINSTALL)
        protectedOnes.assertRejected(RejectReason.NOT_CHANGEABLE_FROM_SHELL, "com.sony.dtv.my5launcher", ActionKind.DISABLE, ActionKind.RESTORE)
        protectedOnes.assertRejected(RejectReason.NOT_INSTALLED, "com.sony.dtv.smarthelp", ActionKind.DISABLE, ActionKind.FORCE_STOP)
        protectedOnes.assertRejected(RejectReason.NOTHING_TO_RESTORE, USER_APP, ActionKind.RESTORE)

        // A fixture package plays the role of this app.
        val thisApp = ExecutorHarness(File(folder.newFolder(), "journal"), ownPackage = USER_APP)
        thisApp.assertRejected(RejectReason.THIS_APP, USER_APP, *ActionKind.entries.toTypedArray())

        val home = harness()
        home.fake.home = USER_APP // the user installed a launcher and made it Home
        home.assertRejected(RejectReason.ESSENTIAL, USER_APP, ActionKind.DISABLE)
    }

    @Test
    fun aLiveReadThatCannotBeTrustedRejectsEverythingWithoutSendingAnything() {
        val unreadable = listOf(
            "" to 0,
            "Packages:\n  Package [$USER_APP] (1):\n" to 0, // cut off: no flags, no state
            "Packages:\n" to 0,
            "anything" to 1, // the command itself failed
        )
        unreadable.forEach { (output, exit) ->
            val harness = harness()
            harness.fake.sectionOutputOverrides[Section.PACKAGE] = output
            harness.fake.sectionExitOverrides[Section.PACKAGE] = exit
            harness.assertRejected(RejectReason.UNREADABLE, USER_APP, *ActionKind.entries.toTypedArray())
        }
        listOf(Section.ROLES, Section.HOME, Section.IME).forEach { section ->
            val harness = harness()
            harness.fake.sectionExitOverrides[section] = 1
            harness.assertRejected(RejectReason.UNREADABLE, USER_APP, ActionKind.DISABLE)
        }
        val invalid = harness()
        assertEquals(ActionOutcome.Rejected(RejectReason.UNREADABLE), invalid.perform("com.example; rm -rf /", ActionKind.DISABLE))
        assertTrue(invalid.fake.sent.isEmpty())
    }

    @Test
    fun aDeadOrAnotherDeviceIsADeviceErrorAndTheDeviceSideFenceRefusesAnotherSerial() {
        val dead = harness()
        dead.fake.failure = DeviceFailure.Unreachable
        assertEquals(ActionOutcome.DeviceError(DeviceFailure.Unreachable), dead.perform(USER_APP, ActionKind.DISABLE))
        assertTrue(dead.journal.entries.isEmpty())

        val other = harness()
        other.fake.observedSerialOverride = "SOMEONE-ELSE"
        val outcome = other.perform(USER_APP, ActionKind.DISABLE)
        assertTrue("$outcome", outcome is ActionOutcome.DeviceError && outcome.failure is DeviceFailure.IdentityMismatch)
        other.assertNothingWasSent()

        val fenced = harness()
        val result = runBlocking { fenced.fake.shell(Commands.disableUser(PackageName(USER_APP), DeviceSerial("OTHER-BOX"))) }
        assertEquals(Commands.IDENTITY_MISMATCH_EXIT, result.exitCode)
        assertTrue(fenced.fake.mutations.isEmpty())
        fenced.expectState(USER_APP, installed = true, enabled = 0)
    }

    @Test
    fun disablingANormalAppIsJournaledOnDiskBeforeTheCommandWithItsPreviousStateTheIdentityFenceAndUserZero() {
        val journalDir = File(folder.newFolder(), "journal")
        val harness = ExecutorHarness(journalDir)
        harness.expectState(USER_APP, installed = true, enabled = 0)
        var seenPendingOnDisk = false
        harness.fake.onMutation = { packageId, _ ->
            // The entry written before sending, read back from the file by a second journal object.
            val onDisk = Journal(JsonJournalStore(journalDir)).entries
            seenPendingOnDisk = onDisk.any { it.packageId == packageId && it.status == EntryStatus.PENDING && it.uncertainSend }
        }
        val outcome = harness.perform(USER_APP, ActionKind.DISABLE) as ActionOutcome.Finished
        assertTrue(seenPendingOnDisk)
        assertEquals(EntryStatus.DONE, outcome.entry.status)
        assertEquals(WatchState.OK, outcome.entry.watch?.state)
        assertEquals(0, outcome.entry.previous.enabled)
        assertEquals(3, outcome.entry.target?.enabled)
        assertEquals(listOf("disable-user $USER_APP"), harness.fake.mutations)
        assertEquals(3, harness.fake.state(USER_APP).enabled)
        assertTrue(harness.journal.blocking().isEmpty())
        val mutation = harness.fake.sent.single { it.startsWith("if [") }
        assertTrue(mutation, mutation.contains("--user 0 $USER_APP"))
        assertTrue(mutation, mutation.contains("= \"FAKE0001\""))
        assertTrue(mutation, mutation.endsWith("else exit 97; fi"))
    }

    @Test
    fun uninstallingANormalAppIsJournaledAndFinalCanBeRestoredAndAnAppRemovedForGoodIsDone() {
        val harness = harness()
        val entry = (harness.perform(USER_APP, ActionKind.UNINSTALL) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(true, entry.previous.installed)
        assertEquals(false, entry.target?.installed)
        assertFalse(harness.fake.state(USER_APP).installed)
        val sent = harness.fake.sent.single { it.startsWith("if [") }
        assertTrue(sent, sent.contains("pm uninstall --user 0 $USER_APP") && !sent.contains("pm uninstall -k"))

        val restored = (harness.perform(USER_APP, ActionKind.RESTORE) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.DONE, restored.status)
        assertTrue(harness.fake.state(USER_APP).installed)
        assertEquals(listOf("uninstall $USER_APP", "install-existing $USER_APP"), harness.fake.mutations)

        val forGood = harness()
        forGood.fake.removeOnUninstall = true
        val removed = (forGood.perform(USER_APP, ActionKind.UNINSTALL) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.DONE, removed.status)
        assertTrue(forGood.journal.blocking().none { it.status == EntryStatus.NEEDS_REVIEW })
    }

    @Test
    fun anUncertainUninstallThatRemovedTheAppForGoodIsSettledByTheNextRead() {
        val harness = harness()
        harness.fake.removeOnUninstall = true
        harness.fake.timeoutAfterApply = true
        val outcome = harness.perform(USER_APP, ActionKind.UNINSTALL) as ActionOutcome.Finished
        assertEquals(EntryStatus.PENDING, outcome.entry.status)
        harness.fake.timeoutAfterApply = false
        harness.reconcile()
        assertEquals(EntryStatus.DONE, harness.journal.entries.single().status)
    }

    @Test
    fun anOpenEntryHoldsBackOtherDisablesButNotAnUnwatchedUninstallOrAForceStop() {
        val harness = harness()
        // A disable that shook the system leaves an open entry: it holds back every other disable.
        harness.fake.onMutation = { _, _ -> harness.fake.pids["com.sony.dtv.sonysystemservice"] = listOf(4242) }
        harness.perform(USER_APP, ActionKind.DISABLE)
        harness.fake.onMutation = null
        assertTrue(harness.journal.blocking().isNotEmpty())
        assertTrue(harness.perform(SECOND_USER_APP, ActionKind.DISABLE) is ActionOutcome.Blocked)
        assertEquals(ActionOutcome.ForceStopped, harness.perform(SECOND_USER_APP, ActionKind.FORCE_STOP))

        val entry = (harness.perform(SECOND_USER_APP, ActionKind.UNINSTALL) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.DONE, entry.status)
        assertNull(entry.watch)
        assertFalse("an unwatched uninstall leaves nothing to decide", entry.isBlocking)
    }

    @Test
    fun forceStopHasNoJournalBarrierOrWatchSaysWhetherTheAppStayedClosedAndReportsAFailure() {
        val harness = harness()
        val fake = harness.fake
        fake.pids.remove("com.sony.dtv.airplayapp") // a watch would have refused: a force stop does not need one
        assertEquals(ActionOutcome.ForceStopped, harness.perform(USER_APP, ActionKind.FORCE_STOP))
        assertEquals(listOf("force-stop $USER_APP"), fake.mutations)
        assertTrue(harness.journal.entries.isEmpty())
        assertTrue(fake.sent.none { it.contains("logcat") || it.contains("for n in") })

        // The app dies and stays dead.
        fake.pids[USER_APP] = listOf(100)
        fake.onMutation = { id, _ -> fake.pids.remove(id) }
        assertEquals(ActionOutcome.ForceStopped, harness.perform(USER_APP, ActionKind.FORCE_STOP))
        // Something starts it again right away: a new pid.
        fake.pids[USER_APP] = listOf(100)
        fake.onMutation = { id, _ -> fake.pids[id] = listOf(200) }
        assertEquals(ActionOutcome.ForceStopRelaunched, harness.perform(USER_APP, ActionKind.FORCE_STOP))
        // The command said yes and the very same process is still there.
        fake.pids[USER_APP] = listOf(100)
        fake.onMutation = null
        assertEquals(ActionOutcome.ForceStopStillRunning, harness.perform(USER_APP, ActionKind.FORCE_STOP))

        fake.exitCodeOverrides[Commands.forceStop(PackageName(USER_APP), DeviceSerial(fake.identity.serial)).line] = 1
        assertEquals(ActionOutcome.ForceStopFailed(1), harness.perform(USER_APP, ActionKind.FORCE_STOP))
    }

    @Test
    fun aCommandThatFailsIsAFailedEntryThatKeepsWhatTheTvPrintedNotADoneOne() {
        val harness = harness()
        val line = Commands.disableUser(PackageName(USER_APP), DeviceSerial(harness.fake.identity.serial)).line
        harness.fake.exitCodeOverrides[line] = 255
        harness.fake.stderrOverrides[line] = "SecurityException: not allowed"
        val entry = (harness.perform(USER_APP, ActionKind.DISABLE) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.FAILED, entry.status)
        assertEquals("exit 255: SecurityException: not allowed", entry.failureDetail)
        assertFalse(entry.uncertainSend)
        assertTrue(harness.journal.blocking().isEmpty())
        harness.expectState(USER_APP, installed = true, enabled = 0)
    }

    @Test
    fun restoringGoesBackToTheDefaultStateInstallsWhatWasUninstalledAndNeverUninstallsAnything() {
        val disabled = harness()
        disabled.expectState(DISABLED_USER_APP, installed = true, enabled = 3)
        val entry = (disabled.perform(DISABLED_USER_APP, ActionKind.RESTORE) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.DONE, entry.status)
        assertEquals(listOf("default-state $DISABLED_USER_APP"), disabled.fake.mutations)
        assertEquals(0, disabled.fake.state(DISABLED_USER_APP).enabled)

        val uninstalled = harness()
        uninstalled.expectState("com.sony.dtv.smarthelp", installed = false, enabled = 0)
        (uninstalled.perform("com.sony.dtv.smarthelp", ActionKind.RESTORE) as ActionOutcome.Finished)
        assertEquals(listOf("install-existing com.sony.dtv.smarthelp"), uninstalled.fake.mutations)
        assertTrue(uninstalled.fake.state("com.sony.dtv.smarthelp").installed)

        val both = harness()
        both.setState("com.sony.dtv.smarthelp", installed = false, enabled = 3)
        val twoSteps = (both.perform("com.sony.dtv.smarthelp", ActionKind.RESTORE) as ActionOutcome.Finished).entry
        assertEquals(listOf("install-existing com.sony.dtv.smarthelp", "default-state com.sony.dtv.smarthelp"), both.fake.mutations)
        assertEquals(2, twoSteps.stepsDone)
        assertEquals(EntryStatus.DONE, twoSteps.status)

        val sounds = harness()
        sounds.expectState("com.sony.dtv.soundslauncher", installed = false, enabled = 2)
        val soundsEntry = (sounds.perform("com.sony.dtv.soundslauncher", ActionKind.RESTORE) as ActionOutcome.Finished).entry
        assertEquals(listOf("install-existing com.sony.dtv.soundslauncher"), sounds.fake.mutations)
        sounds.expectState("com.sony.dtv.soundslauncher", installed = true, enabled = 2)
        assertEquals(EntryStatus.DONE, soundsEntry.status)
    }

    @Test
    fun theDeviceReadAfterEveryChangeStaysConsistentAndShowsTheNewState() {
        // After each action the app reads the whole device again: that read must not be rejected, and must show the change.
        val harness = harness()
        harness.perform(USER_APP, ActionKind.DISABLE)
        assertEquals(3, harness.snapshot().packages.first { it.id == USER_APP }.state?.enabled)
        harness.perform(USER_APP, ActionKind.RESTORE)
        assertEquals(0, harness.snapshot().packages.first { it.id == USER_APP }.state?.enabled)
        harness.perform("com.sony.dtv.smarthelp", ActionKind.RESTORE)
        val snapshot = harness.snapshot()
        assertFalse("com.sony.dtv.smarthelp" in snapshot.uninstalledForUser0)
        assertEquals(true, snapshot.packages.first { it.id == "com.sony.dtv.smarthelp" }.state?.installed)
    }

    @Test
    fun theOnlyOperationThatRemovesAPackageIsTheUserZeroUninstall() {
        // Disable, never delete, except for the one removal the user asks for by name.
        val removing = Operation.entries.filter { it.name.contains("UNINSTALL") }
        assertEquals(listOf(Operation.UNINSTALL_USER), removing)
    }
}
