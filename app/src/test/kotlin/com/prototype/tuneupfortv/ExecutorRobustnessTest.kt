package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.Commands
import com.prototype.tuneupfortv.device.DeviceFailure
import com.prototype.tuneupfortv.device.DeviceSerial
import com.prototype.tuneupfortv.device.PackageName
import com.prototype.tuneupfortv.safety.AcceptResult
import com.prototype.tuneupfortv.safety.ActionKind
import com.prototype.tuneupfortv.safety.ActionOutcome
import com.prototype.tuneupfortv.safety.EntryStatus
import com.prototype.tuneupfortv.safety.JournalStoreException
import com.prototype.tuneupfortv.safety.RejectReason
import com.prototype.tuneupfortv.safety.WatchState
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What the executor does when the disk, the identity or a half-finished restore does not cooperate. */
class ExecutorRobustnessTest {
    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private fun harness(store: MemoryJournalStore = MemoryJournalStore()): ExecutorHarness =
        ExecutorHarness(File(folder.root, "unused"), journalStoreFactory = { store })

    private fun ExecutorHarness.perform(packageId: String, kind: ActionKind): ActionOutcome = runBlocking { executor.perform(packageId, kind) }

    private fun noCommandWasSent(harness: ExecutorHarness) {
        assertTrue("mutations: ${harness.fake.mutations}", harness.fake.mutations.isEmpty())
        assertTrue("a mutating command was sent", harness.fake.sent.none { it.startsWith("if [") })
    }

    @Test
    fun whenTheJournalCannotBeWrittenBeforeSendingNothingIsSentAndAFailureAfterwardsDoesNotHideWhatHappened() {
        val unwritable = MemoryJournalStore().apply { savesLeft = 0 }
        val first = harness(unwritable)
        assertTrue(first.perform(USER_APP, ActionKind.DISABLE) is ActionOutcome.JournalFailed)
        noCommandWasSent(first)
        assertTrue(first.journal.entries.isEmpty())
        assertTrue("the problem must be published", first.journal.problem.value != null)

        // The PENDING entry is written; the "about to send" mark is not.
        val noMark = harness(MemoryJournalStore().apply { savesLeft = 1 })
        assertTrue(noMark.perform(USER_APP, ActionKind.DISABLE) is ActionOutcome.JournalFailed)
        noCommandWasSent(noMark)
        noMark.expectState(USER_APP, installed = true, enabled = 0)

        // PENDING and the "about to send" mark succeed; everything after fails.
        val late = harness(MemoryJournalStore().apply { savesLeft = 2 })
        val entry = (late.perform(USER_APP, ActionKind.DISABLE) as ActionOutcome.Finished).entry
        late.expectState(USER_APP, installed = true, enabled = 3)
        assertEquals("memory must say what really happened", EntryStatus.DONE, late.journal.entry(entry.id)?.status)
        assertTrue(late.journal.problem.value != null)
    }

    @Test
    fun aJournalThatCannotBeReadIsAnErrorNeverAnEmptyJournalAndAGenericSerialStaysReadOnly() {
        val unreadable = MemoryJournalStore().apply { failOnLoad = true }
        val error = runCatching { ExecutorHarness(File(folder.root, "unused"), journalStoreFactory = { unreadable }) }.exceptionOrNull()
        assertTrue(error is JournalStoreException)

        val harness = harness()
        harness.fake.identity = harness.fake.identity.copy(serial = "0123456789ABCDEF")
        harness.restartApp()
        assertEquals(ActionOutcome.Rejected(RejectReason.UNRELIABLE_DEVICE), harness.perform(USER_APP, ActionKind.DISABLE))
        noCommandWasSent(harness)
    }

    @Test
    fun aRestoreWhoseSecondStepFailsNeedsReviewAndIsNotClosedAsFailed() {
        val harness = harness()
        harness.setState("com.sony.dtv.smarthelp", installed = false, enabled = 3)
        val secondStep = Commands.defaultState(PackageName("com.sony.dtv.smarthelp"), DeviceSerial(harness.fake.identity.serial)).line
        harness.fake.exitCodeOverrides[secondStep] = 1
        val entry = (harness.perform("com.sony.dtv.smarthelp", ActionKind.RESTORE) as ActionOutcome.Finished).entry
        assertEquals(EntryStatus.NEEDS_REVIEW, entry.status)
        assertEquals(1, entry.stepsDone)
        assertEquals(WatchState.INCONCLUSIVE, entry.watch?.state)
        assertTrue("it must block new disables", entry.isBlocking)
    }

    @Test
    fun acceptingRecordsTheStateTheUserSawAndRefusesWhenTheDeviceCannotBeReadOrTheEntryIsUnknown() {
        val harness = harness()
        assertEquals(AcceptResult.NOT_FOUND, runBlocking { harness.executor.accept("nope") })

        val entry = (harness.perform(USER_APP, ActionKind.DISABLE) as ActionOutcome.Finished).entry
        harness.fake.failure = DeviceFailure.Unreachable
        assertEquals(AcceptResult.DEVICE_UNREADABLE, runBlocking { harness.executor.accept(entry.id) })
        assertTrue("the entry must not be closed", harness.journal.entry(entry.id)?.status != EntryStatus.ACCEPTED)

        harness.fake.failure = null
        assertEquals(AcceptResult.ACCEPTED, runBlocking { harness.executor.accept(entry.id) })
        assertEquals(EntryStatus.ACCEPTED, harness.journal.entry(entry.id)?.status)
        assertEquals(3, harness.journal.entry(entry.id)?.acceptedState?.enabled)
    }
}
