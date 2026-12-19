package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.PERSISTENT
import com.prototype.tuneupfortv.ExecutorHarness.Companion.SECOND_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.Commands
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.DebloatEntry
import com.prototype.tuneupfortv.device.DebloatGroup
import com.prototype.tuneupfortv.device.DebloatList
import com.prototype.tuneupfortv.device.DeviceSerial
import com.prototype.tuneupfortv.device.PackageName
import com.prototype.tuneupfortv.safety.ActionOutcome
import com.prototype.tuneupfortv.safety.RejectReason
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.store.AppSettings
import com.prototype.tuneupfortv.ui.Screen
import com.prototype.tuneupfortv.ui.StepStatus
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class DebloatTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val fake: FakeAdbClient = FakeAdbClient(FixtureSnapshot::read)

    private val testList: DebloatList = DebloatList(
        fileName = "sony-test-list",
        title = "Test list",
        groups = listOf(
            DebloatGroup(
                "Group",
                listOf(
                    DebloatEntry(USER_APP, null, suggested = true),
                    DebloatEntry(SECOND_USER_APP, null, suggested = true),
                    DebloatEntry(PERSISTENT, null, suggested = false),
                    DebloatEntry(ExecutorHarness.DISABLED_USER_APP, null, suggested = true),
                ),
            ),
        ),
    )

    private fun viewModel(): AppViewModel {
        val viewModel = AppViewModel(
            settingsStorage = MemorySettings(AppSettings(noticeAccepted = true)),
            session = DeviceSession(
                openGateway = { AdbDeviceGateway(fake, Dispatchers.Unconfined, { fake.advance(it) }, { fake.clockSeconds * 1000 }) },
                journalStore = MemoryJournalStore(),
                classificationStorage = MemoryClassificationStorage(),
                ownPackage = ExecutorHarness.OWN_PACKAGE,
                ioDispatcher = Dispatchers.Unconfined,
                computeDispatcher = Dispatchers.Unconfined,
                closeInBackground = { it.run() },
            ),
            ioDispatcher = Dispatchers.Unconfined,
            loadDebloatLists = { listOf(testList) },
        )
        viewModel.uiState.await("connected") { it.session !is SessionState.Connecting }
        viewModel.uiState.await("lists read") { it.debloat.lists != null }
        viewModel.openDebloat()
        assertEquals(Screen.DEBLOAT, viewModel.uiState.value.screen)
        assertEquals(testList.fileName, viewModel.uiState.value.debloat.openList)
        return viewModel
    }

    private fun AppViewModel.settled() {
        uiState.await("the run is over") { it.debloat.running.not() && it.connected?.refreshing == false }
    }

    private fun shakeTheSystemOnTheNextChange() {
        fake.onMutation = { _, _ -> fake.pids["com.sony.dtv.sonysystemservice"] = listOf(4242) }
    }

    @Test
    fun onlyWhatAppliesStartsTickedAndAProtectedPackageIsSkippedWhenForced() {
        val viewModel = viewModel()
        assertEquals(setOf(USER_APP, SECOND_USER_APP), viewModel.uiState.value.debloat.chosen)
        viewModel.toggleDebloatEntry(PERSISTENT)
        viewModel.askDebloat()
        assertTrue(viewModel.uiState.value.debloat.confirming)
        assertTrue("nothing is sent before the confirmation", fake.mutations.isEmpty())
        viewModel.startDebloat()
        viewModel.settled()
        val ui = viewModel.uiState.value.debloat
        assertEquals(StepStatus.Done, ui.statuses[USER_APP])
        assertEquals(StepStatus.Done, ui.statuses[SECOND_USER_APP])
        assertEquals(StepStatus.Skipped(RejectReason.ESSENTIAL), ui.statuses[PERSISTENT])
        assertEquals(listOf(USER_APP, SECOND_USER_APP), ui.toRestore)
        assertEquals(listOf("disable-user $USER_APP", "disable-user $SECOND_USER_APP").sorted(), fake.mutations.sorted())
    }

    @Test
    fun aRunThatShakesTheSystemStopsAndNothingNewStartsUntilTheCulpritIsRestored() {
        val viewModel = viewModel()
        shakeTheSystemOnTheNextChange()
        viewModel.askDebloat()
        viewModel.startDebloat()
        viewModel.settled()
        val stopped = viewModel.uiState.value.debloat
        assertTrue(stopped.statuses[USER_APP] is StepStatus.Failed)
        assertEquals(StepStatus.Untried, stopped.statuses[SECOND_USER_APP])
        assertEquals("the package that stopped the run can be restored", listOf(USER_APP), stopped.toRestore)
        assertTrue(stopped.stopOutcome is ActionOutcome.Finished)

        fake.onMutation = null
        val sent = fake.mutations.size
        viewModel.askDebloat()
        viewModel.startDebloat()
        assertEquals("nothing starts while a change waits for a decision", sent, fake.mutations.size)

        viewModel.restoreDebloat()
        viewModel.settled()
        val restored = viewModel.uiState.value.debloat
        assertTrue("after undoing everything the screen starts over", restored.statuses.isEmpty() && restored.stopOutcome == null)
        assertTrue(restored.toRestore.isEmpty())
        assertEquals("default-state $USER_APP", fake.mutations.last())
    }

    @Test
    fun aDisableThatCanStillLandStaysOnTheRestoreList() {
        val viewModel = viewModel()
        fake.landLater = true
        viewModel.askDebloat()
        viewModel.startDebloat()
        viewModel.settled()
        fake.landLater = false
        assertEquals(USER_APP, viewModel.uiState.value.debloat.toRestore.first())

        // The TV still reads it as enabled, so there is nothing to undo yet, but the disable can arrive.
        viewModel.restoreDebloat()
        viewModel.settled()
        assertEquals(StepStatus.MayLand, viewModel.uiState.value.debloat.statuses[USER_APP])
        assertTrue(USER_APP in viewModel.uiState.value.debloat.toRestore)

        fake.landPendingMutations()
        viewModel.refresh()
        viewModel.settled()
        viewModel.restoreDebloat()
        viewModel.settled()
        assertTrue(viewModel.uiState.value.debloat.statuses.isEmpty() && viewModel.uiState.value.debloat.toRestore.isEmpty())
        assertEquals("default-state $USER_APP", fake.mutations.last())
    }

    @Test
    fun aPackageTheTvRefusesIsSkippedWithItsErrorAndTheRunGoesOn() {
        val viewModel = viewModel()
        val line = Commands.disableUser(PackageName(USER_APP), DeviceSerial(fake.identity.serial)).line
        fake.exitCodeOverrides[line] = 255
        fake.stderrOverrides[line] = "SecurityException: Shell cannot change component state"
        viewModel.askDebloat()
        viewModel.startDebloat()
        viewModel.settled()
        val ui = viewModel.uiState.value.debloat
        assertTrue(ui.statuses[USER_APP] is StepStatus.Failed)
        assertEquals(StepStatus.Done, ui.statuses[SECOND_USER_APP])
        assertNull("a refusal does not stop the run", ui.stopOutcome)
        assertEquals("what the TV refused has nothing to undo", listOf(SECOND_USER_APP), ui.toRestore)
        val entry = viewModel.uiState.value.connected!!.journalEntries.first { it.packageId == USER_APP }
        assertTrue(entry.failureDetail!!.contains("SecurityException: Shell cannot change component state"))
    }

    @Test
    fun undoingTheFailedOneClosesTheStopAndContinueDisablesTheRest() {
        val viewModel = viewModel()
        shakeTheSystemOnTheNextChange()
        viewModel.askDebloat()
        viewModel.startDebloat()
        viewModel.settled()
        fake.onMutation = null
        assertEquals(StepStatus.Untried, viewModel.uiState.value.debloat.statuses[SECOND_USER_APP])

        viewModel.restoreFailedDebloat()
        viewModel.settled()
        viewModel.uiState.await("the stop is closed") { it.connected?.openEntries.orEmpty().isEmpty() }
        val afterUndo = viewModel.uiState.value.debloat
        assertEquals(StepStatus.Restored, afterUndo.statuses[USER_APP])
        assertNull(afterUndo.stopOutcome)
        assertEquals("the pending package is kept to continue with", StepStatus.Untried, afterUndo.statuses[SECOND_USER_APP])

        viewModel.continueDebloat()
        viewModel.settled()
        val afterContinue = viewModel.uiState.value.debloat
        assertEquals(StepStatus.Done, afterContinue.statuses[SECOND_USER_APP])
        assertEquals(StepStatus.Restored, afterContinue.statuses[USER_APP])
        assertEquals(listOf(SECOND_USER_APP), afterContinue.toRestore)
    }

    @Test
    fun anAlreadyDisabledPackageCanBeSwitchedBackOnFromTheList() {
        val viewModel = viewModel()
        val disabled = ExecutorHarness.DISABLED_USER_APP
        // It is not in the "to disable" ticks: it is already off.
        assertTrue(disabled !in viewModel.uiState.value.debloat.chosen)
        viewModel.toggleDebloatEnable(disabled)
        viewModel.enableDebloat()
        viewModel.settled()
        assertEquals("default-state $disabled", fake.mutations.single())
        val ui = viewModel.uiState.value.debloat
        assertTrue("the screen shows the real state again", ui.statuses.isEmpty() && ui.chosenEnable.isEmpty() && !ui.running)
        assertEquals("nothing was disabled by this", emptyList<String>(), ui.toRestore)
    }
}
