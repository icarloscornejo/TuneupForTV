package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.DISABLED_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.SECOND_USER_APP
import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.DebloatEntry
import com.prototype.tuneupfortv.device.DebloatGroup
import com.prototype.tuneupfortv.device.DebloatList
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.store.AppSettings
import com.prototype.tuneupfortv.ui.DebloatWizard
import com.prototype.tuneupfortv.ui.Screen
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Debloat leads the first time as an assistant (choose, confirm, run, result, launcher) and then shows its tabs. */
class DebloatWizardTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val fake: FakeAdbClient = FakeAdbClient(FixtureSnapshot::read)
    private val settings: MemorySettings = MemorySettings(AppSettings(noticeAccepted = true))

    private fun debloatList(vararg entries: DebloatEntry): DebloatList = DebloatList("sony-test-list", "Test list", listOf(DebloatGroup("Group", entries.toList())))

    private fun viewModel(list: DebloatList): AppViewModel {
        val viewModel = AppViewModel(
            settingsStorage = settings,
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
            loadDebloatLists = { listOf(list) },
        )
        viewModel.uiState.await("connected") { it.session !is SessionState.Connecting }
        viewModel.uiState.await("lists read") { it.debloat.lists != null }
        return viewModel
    }

    private val cleanable = debloatList(DebloatEntry(USER_APP, null, true), DebloatEntry(SECOND_USER_APP, null, true))

    private fun AppViewModel.settled() {
        uiState.await("the run is over") { it.debloat.running.not() && it.connected?.refreshing == false }
    }

    @Test
    fun theFirstTimeTheAssistantLeadsAndOnceFinishedItOpensOnItsTabsAndCanBeStartedAgain() {
        val viewModel = viewModel(cleanable)
        viewModel.openDebloat()
        assertEquals(DebloatWizard.PICK, viewModel.uiState.value.debloat.wizard)
        assertFalse(settings.settings.debloatWizardDone)

        settings.settings = AppSettings(noticeAccepted = true, debloatWizardDone = true)
        val again = viewModel(cleanable)
        again.openDebloat()
        assertNull(again.uiState.value.debloat.wizard)
        again.restartDebloatWizard()
        assertEquals(DebloatWizard.PICK, again.uiState.value.debloat.wizard)
        assertEquals(setOf(USER_APP, SECOND_USER_APP), again.uiState.value.debloat.chosen)
        assertTrue(settings.settings.debloatWizardDone)
    }

    @Test
    fun theConfirmationIsAStepOfItsOwnAndBackGoesOneStepAtATimeAndOnlyLeavesFromTheTabs() {
        val viewModel = viewModel(cleanable)
        viewModel.openDebloat()
        viewModel.askDebloat()
        assertTrue(viewModel.uiState.value.debloat.confirming)
        viewModel.onBack()
        assertFalse(viewModel.uiState.value.debloat.confirming)
        assertEquals(DebloatWizard.PICK, viewModel.uiState.value.debloat.wizard)
        assertTrue("going back sends nothing", fake.mutations.isEmpty())

        viewModel.nextDebloat()
        viewModel.onBack()
        assertEquals(DebloatWizard.PICK, viewModel.uiState.value.debloat.wizard)
        viewModel.onBack()
        assertNull(viewModel.uiState.value.debloat.wizard)
        assertEquals(Screen.DEBLOAT, viewModel.uiState.value.screen)
        viewModel.onBack()
        assertEquals(Screen.HOME, viewModel.uiState.value.screen)
    }

    @Test
    fun finishingTheAssistantAfterARunShowsTheTabsRemembersItAndClosesTheReport() {
        val viewModel = viewModel(cleanable)
        viewModel.openDebloat()
        viewModel.askDebloat()
        viewModel.startDebloat()
        viewModel.settled()
        assertTrue(viewModel.uiState.value.debloat.toRestore.isNotEmpty())
        viewModel.nextDebloat()
        assertEquals(DebloatWizard.LAUNCHER, viewModel.uiState.value.debloat.wizard)
        viewModel.onBack()
        assertEquals("back from the launcher shows the report", DebloatWizard.PICK, viewModel.uiState.value.debloat.wizard)
        assertTrue(viewModel.uiState.value.debloat.toRestore.isNotEmpty())
        viewModel.nextDebloat()
        viewModel.finishDebloat()
        val ui = viewModel.uiState.value.debloat
        assertNull(ui.wizard)
        assertTrue("the report is closed with the assistant", ui.statuses.isEmpty() && ui.toRestore.isEmpty() && ui.stopOutcome == null)
        assertTrue(settings.settings.debloatWizardDone)
    }

    @Test
    fun skippingTheCleaningOrHavingNothingToCleanGoesStraightToTheLauncherAndSendsNothing() {
        val viewModel = viewModel(cleanable)
        viewModel.openDebloat()
        viewModel.nextDebloat()
        assertEquals(DebloatWizard.LAUNCHER, viewModel.uiState.value.debloat.wizard)
        assertTrue(fake.mutations.isEmpty())

        val clean = viewModel(debloatList(DebloatEntry(DISABLED_USER_APP, null, true)))
        clean.openDebloat()
        assertTrue(clean.uiState.value.debloat.chosen.isEmpty())
        assertEquals(DebloatWizard.LAUNCHER, clean.uiState.value.debloat.wizard)
    }

    @Test
    fun leavingMidwayAndComingBackResumesWhereItWas() {
        val viewModel = viewModel(cleanable)
        viewModel.openDebloat()
        viewModel.nextDebloat()
        viewModel.back()
        viewModel.openDebloat()
        assertEquals(DebloatWizard.LAUNCHER, viewModel.uiState.value.debloat.wizard)
    }
}
