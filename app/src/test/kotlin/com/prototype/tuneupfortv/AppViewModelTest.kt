package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.ExecutorHarness.Companion.USER_APP
import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.DeviceFailure
import com.prototype.tuneupfortv.device.ListFilter
import com.prototype.tuneupfortv.safety.ActionKind
import com.prototype.tuneupfortv.safety.ActionOutcome
import com.prototype.tuneupfortv.safety.EntryStatus
import com.prototype.tuneupfortv.safety.ForceCloseAll
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.store.AppSettings
import com.prototype.tuneupfortv.ui.ActionUi
import com.prototype.tuneupfortv.ui.AppLanguage
import com.prototype.tuneupfortv.ui.Screen
import com.prototype.tuneupfortv.ui.ViewMode
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AppViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val fake: FakeAdbClient = FakeAdbClient(FixtureSnapshot::read)
    private val settings: MemorySettings = MemorySettings()

    private fun AppViewModel.awaitConnected() {
        uiState.await("connected or failed") { it.session !is SessionState.Connecting }
    }

    private fun AppViewModel.awaitSettled() {
        uiState.await("no refresh in progress") { it.connected?.refreshing == false && it.action !is ActionUi.Running }
    }

    private fun viewModel(): AppViewModel =
        AppViewModel(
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
        )

    @Test
    fun nothingConnectsBeforeTheNoticeIsAcceptedAndAcceptingSavesItAndConnects() {
        settings.settings = AppSettings(noticeAccepted = false)
        val viewModel = viewModel()
        assertEquals(SessionState.Idle, viewModel.uiState.value.session)
        assertTrue(fake.sent.isEmpty())
        viewModel.acceptNotice()
        viewModel.awaitConnected()
        assertTrue(settings.settings.noticeAccepted)
        assertTrue(viewModel.uiState.value.session is SessionState.Connected)
        assertEquals(listOf(Screen.HOME), viewModel.uiState.value.backStack)
    }

    @Test
    fun retryReconnectsAfterAFailure() {
        fake.failure = DeviceFailure.Unreachable
        val viewModel = viewModel()
        viewModel.awaitConnected()
        assertTrue(viewModel.uiState.value.session is SessionState.Failed)
        fake.failure = null
        viewModel.retry()
        viewModel.awaitConnected()
        assertTrue(viewModel.uiState.value.session is SessionState.Connected)
    }

    @Test
    fun openingProcessesReadsTheTvAgainAndOpeningPackagesDoesNot() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        val afterConnecting = fake.sent.size
        viewModel.open(Screen.PACKAGES)
        assertEquals(afterConnecting, fake.sent.size)
        viewModel.back()
        viewModel.open(Screen.PROCESSES)
        assertTrue("what is running is read again", fake.sent.size > afterConnecting)
    }

    @Test
    fun packagesAndProcessesKeepTheirOwnView() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.open(Screen.PACKAGES)
        viewModel.setViewMode(ViewMode.GRID)
        viewModel.back()
        viewModel.open(Screen.PROCESSES)
        assertEquals("Processes does not follow Packages", ViewMode.LIST, viewModel.uiState.value.viewMode)
        viewModel.back()
        viewModel.open(Screen.PACKAGES)
        assertEquals(ViewMode.GRID, viewModel.uiState.value.viewMode)
        assertEquals(ViewMode.GRID.tag, settings.settings.packagesViewMode)
        assertEquals(ViewMode.LIST.tag, settings.settings.processesViewMode)
    }

    @Test
    fun packagesAndProcessesKeepTheirOwnFiltersAndAListOpenedFromHomeStartsWithoutASearch() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.open(Screen.PACKAGES)
        viewModel.updateFilter { it.copy(query = "sony", showAll = true) }
        viewModel.openPackage(USER_APP)
        viewModel.back()
        assertEquals("coming back from a package keeps the search", "sony", viewModel.uiState.value.filter.query)
        viewModel.back()
        viewModel.open(Screen.PROCESSES)
        assertEquals("Processes does not follow Packages", ListFilter(), viewModel.uiState.value.filter)
        viewModel.updateFilter { it.copy(query = "tv") }
        viewModel.back()
        viewModel.open(Screen.PACKAGES)
        assertEquals("", viewModel.uiState.value.filter.query)
        assertTrue(viewModel.uiState.value.filter.showAll)
    }

    @Test
    fun backLeavesSelectingFirstThenGoesUpAndStopsAtHome() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.open(Screen.PACKAGES)
        viewModel.startSelecting()
        viewModel.onBack()
        assertFalse(viewModel.uiState.value.selecting)
        assertEquals(Screen.PACKAGES, viewModel.uiState.value.screen)
        viewModel.openPackage(USER_APP)
        assertEquals(Screen.PACKAGE_DETAIL, viewModel.uiState.value.screen)
        viewModel.back()
        assertEquals("going back keeps the package", USER_APP, viewModel.uiState.value.selectedPackage)
        viewModel.back()
        viewModel.open(Screen.PACKAGES)
        assertNull("opening a screen forgets it", viewModel.uiState.value.selectedPackage)
        repeat(3) { viewModel.onBack() }
        assertEquals(listOf(Screen.HOME), viewModel.uiState.value.backStack)
    }

    @Test
    fun anActionAsksThenRunsThenReportsAndKeepingTheStateClosesIt() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.askAction(USER_APP, ActionKind.DISABLE)
        assertTrue(viewModel.uiState.value.action is ActionUi.Confirm)
        viewModel.onBack()
        assertEquals("back closes the question", ActionUi.None, viewModel.uiState.value.action)
        viewModel.askAction(USER_APP, ActionKind.DISABLE)
        viewModel.confirmAction()
        viewModel.awaitSettled()
        val action = viewModel.uiState.value.action
        assertTrue("$action", action is ActionUi.Result && action.outcome is ActionOutcome.Finished)
        val connected = viewModel.uiState.value.connected!!
        assertEquals(3, connected.snapshot.packages.single { it.id == USER_APP }.state?.enabled)
        viewModel.acceptEntry(connected.journalEntries.single().id)
        viewModel.awaitSettled()
        assertEquals(ActionUi.None, viewModel.uiState.value.action)
        assertEquals(EntryStatus.ACCEPTED, viewModel.uiState.value.connected!!.journalEntries.single().status)
    }

    @Test
    fun uninstallingFromThePageOfAnAppGoesBackToTheListBeforeTheReportIsClosed() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.open(Screen.PACKAGES)
        viewModel.openPackage(USER_APP)
        viewModel.askAction(USER_APP, ActionKind.UNINSTALL)
        viewModel.confirmAction()
        viewModel.awaitSettled()
        assertTrue(viewModel.uiState.value.action is ActionUi.Result)
        // The page is already left: closing the report shows the list, never the page of the app that is gone.
        assertEquals(Screen.PACKAGES, viewModel.uiState.value.screen)
    }

    @Test
    fun settingsAreSavedAndShownAndOneThatCannotBeSavedIsReportedNotShownAsChanged() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.setLanguage(AppLanguage.SPANISH)
        assertEquals(AppLanguage.SPANISH.tag, settings.settings.language)
        assertEquals(AppLanguage.SPANISH, viewModel.uiState.value.language)
        assertFalse(viewModel.uiState.value.settingsSaveFailed)
        viewModel.dismissUntested("MiTV-AFMU0")
        viewModel.dismissUntested("MiTV-AFMU0")
        assertEquals(setOf("MiTV-AFMU0"), settings.settings.dismissedUntestedModels)
        settings.failOnSave = true
        viewModel.setLanguage(AppLanguage.ENGLISH)
        assertTrue(viewModel.uiState.value.settingsSaveFailed)
        assertEquals(AppLanguage.SPANISH.tag, viewModel.uiState.value.settings.language)
    }

    @Test
    fun forceStopAllAsksFirstThenStopsOnlyWhatTheSearchLeavesOnTheListAndReports() {
        val viewModel = viewModel()
        viewModel.awaitConnected()
        viewModel.open(Screen.PROCESSES)
        val connected = viewModel.uiState.value.connected!!
        val expected = ForceCloseAll.shown(connected.snapshot, connected.classifications, viewModel.uiState.value.filter)
        viewModel.updateFilter { it.copy(query = expected.first()) }
        viewModel.askCloseAll()
        assertEquals(ActionUi.ConfirmCloseAll(listOf(expected.first())), viewModel.uiState.value.action)
        viewModel.onBack()
        viewModel.updateFilter { it.copy(query = "") }
        viewModel.askCloseAll()
        assertEquals(ActionUi.ConfirmCloseAll(expected), viewModel.uiState.value.action)
        assertTrue("nothing is sent before the confirmation", fake.mutations.isEmpty())
        viewModel.confirmCloseAll()
        viewModel.awaitSettled()
        val done = viewModel.uiState.value.action as ActionUi.ClosedAll
        assertEquals(expected.size, done.stopped)
        assertEquals(0, done.failed)
        assertEquals(expected.map { "force-stop $it" }.sorted(), fake.mutations.sorted())
    }
}
