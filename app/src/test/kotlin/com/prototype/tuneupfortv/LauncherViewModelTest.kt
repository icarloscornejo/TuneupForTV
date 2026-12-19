package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.LauncherApk
import com.prototype.tuneupfortv.device.LauncherRelease
import com.prototype.tuneupfortv.device.PackageState
import com.prototype.tuneupfortv.safety.InMemorySwapRecordStore
import com.prototype.tuneupfortv.safety.LauncherPackages
import com.prototype.tuneupfortv.safety.LauncherSwapRunner
import com.prototype.tuneupfortv.safety.SwapOutcome
import com.prototype.tuneupfortv.safety.SwapPreview
import com.prototype.tuneupfortv.safety.SwapRefusal
import com.prototype.tuneupfortv.safety.SwapStep
import com.prototype.tuneupfortv.safety.SwapStepStatus
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.ui.DebloatWizard
import com.prototype.tuneupfortv.ui.Screen
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class LauncherViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val fake: FakeAdbClient = FakeAdbClient(FixtureSnapshot::read)
    private val records: InMemorySwapRecordStore = InMemorySwapRecordStore()
    private var release: LauncherRelease? = LauncherRelease("1.0.1", 10001L, "https://example.test/l.apk", "https://example.test/l.apk.sha256", "0".repeat(64))
    private var apk: LauncherApk? = LauncherApk(ByteArray(8), "1.0.1", 10001L)
    private var lookups: Int = 0
    private var downloads: Int = 0

    private fun viewModel(): AppViewModel =
        AppViewModel(
            settingsStorage = MemorySettings(),
            session = DeviceSession(
                openGateway = { AdbDeviceGateway(fake, Dispatchers.Unconfined, { fake.advance(it) }, { fake.clockSeconds * 1000 }) },
                journalStore = MemoryJournalStore(),
                classificationStorage = MemoryClassificationStorage(),
                ownPackage = ExecutorHarness.OWN_PACKAGE,
                ioDispatcher = Dispatchers.Unconfined,
                computeDispatcher = Dispatchers.Unconfined,
                closeInBackground = { it.run() },
                swapStore = records,
            ),
            ioDispatcher = Dispatchers.Unconfined,
            fetchLauncherRelease = { lookups++; release },
            downloadLauncher = { downloads++; apk },
        ).also { viewModel -> viewModel.uiState.await("connected") { it.session is SessionState.Connected } }

    /** Opens the Debloat and moves the assistant on to its last step, the launcher, which is how that step is reached. */
    private fun AppViewModel.openLauncherTab() {
        openDebloat()
        nextDebloat()
        uiState.await("looked") { it.launcher.loaded }
    }

    private fun AppViewModel.runEnded() {
        uiState.await("the run ends") { it.launcher.outcome != null && !it.launcher.running }
    }

    @Test
    fun nothingIsLookedUpUntilTheLauncherStepIsOpenedAndThenItShowsWhatTheSwapWouldDoWithoutChangingAnything() {
        val viewModel = viewModel()
        assertEquals(0, lookups)
        assertFalse(viewModel.uiState.value.launcher.loaded)
        viewModel.openLauncherTab()
        assertEquals(1, lookups)
        assertEquals("1.0.1", viewModel.uiState.value.launcher.availableVersion)
        // The launcher is the last, optional step of the debloat assistant, not a screen of its own.
        assertEquals(Screen.DEBLOAT, viewModel.uiState.value.screen)
        assertEquals(DebloatWizard.LAUNCHER, viewModel.uiState.value.debloat.wizard)
        val preview = viewModel.uiState.value.launcher.preview as SwapPreview.Ready
        assertTrue(SwapStep.HOME in preview.plan.steps)
        assertTrue(fake.mutations.isEmpty())
    }

    @Test
    fun noReleaseMeansNothingCanStartUntilTryingAgainFindsItAndAFailedDownloadSendsNothing() {
        release = null
        val viewModel = viewModel()
        viewModel.openLauncherTab()
        assertNull(viewModel.uiState.value.launcher.availableVersion)
        assertNull(viewModel.uiState.value.launcher.preview)
        viewModel.askLauncher()
        viewModel.startLauncher()
        assertFalse(viewModel.uiState.value.launcher.confirming)
        assertFalse(viewModel.uiState.value.launcher.running)
        assertEquals(0, downloads)

        release = LauncherRelease("1.0.1", 10001L, "https://example.test/l.apk", "https://example.test/l.apk.sha256", "0".repeat(64))
        apk = null
        viewModel.retryLauncher()
        viewModel.uiState.await("looked again") { it.launcher.loaded && it.launcher.availableVersion != null }
        assertTrue(viewModel.uiState.value.launcher.preview is SwapPreview.Ready)
        viewModel.askLauncher()
        viewModel.startLauncher()
        viewModel.runEnded()
        val outcome = viewModel.uiState.value.launcher.outcome as SwapOutcome.Refused
        assertEquals(SwapRefusal.DownloadFailed, outcome.refusal)
        assertTrue(fake.mutations.isEmpty())
    }

    @Test
    fun askingThenConfirmingRunsTheSwapOnceAndTheScreenKeepsTheReport() {
        val viewModel = viewModel()
        viewModel.openLauncherTab()
        viewModel.askLauncher()
        assertTrue(viewModel.uiState.value.launcher.confirming)
        viewModel.cancelLauncher()
        assertFalse(viewModel.uiState.value.launcher.confirming)
        assertTrue(fake.mutations.isEmpty())
        viewModel.askLauncher()
        viewModel.startLauncher()
        viewModel.startLauncher()
        viewModel.runEnded()
        val ui = viewModel.uiState.value.launcher
        assertTrue(ui.outcome is SwapOutcome.Done)
        assertEquals(LauncherPackages.LIGHT, fake.home)
        assertTrue(ui.statuses.values.all { it == SwapStepStatus.DONE })
        assertEquals("pressing start twice sends one install", 1, fake.mutations.count { it.startsWith("install ") })
        // The screen now offers the way back, and the TV's own list caught up.
        assertNotNull(ui.record)
        assertTrue(ui.record is LauncherSwapRunner.RecordState.Present)
    }

    @Test
    fun theUndoPutsTheTvBackAndTheScreenSaysSo() {
        val viewModel = viewModel()
        viewModel.openLauncherTab()
        viewModel.startLauncher()
        viewModel.runEnded()
        viewModel.undoLauncher()
        viewModel.uiState.await("undo done") { it.launcher.undoing && !it.launcher.running && it.launcher.outcome is SwapOutcome.Done }
        assertEquals(FakeAdbClient.HOME_PACKAGE, fake.home)
        assertTrue(viewModel.uiState.value.launcher.record is LauncherSwapRunner.RecordState.None)
        listOf(LauncherPackages.SETUPWRAITH, FakeAdbClient.HOME_PACKAGE, LauncherPackages.DREAMX).forEach { assertEquals(it, 0, fake.state(it).enabled) }
    }

    @Test
    fun aTvOutsideTheScopeShowsWhyAndNothingStarts() {
        fake.addPackage("com.duokan.factorytest", PackageState(true, 0, false))
        fake.homeCapable += "com.duokan.factorytest"
        val viewModel = viewModel()
        viewModel.openLauncherTab()
        val preview = viewModel.uiState.value.launcher.preview as SwapPreview.Refused
        assertTrue(preview.refusal is SwapRefusal.Scope)
        viewModel.askLauncher()
        assertFalse(viewModel.uiState.value.launcher.confirming)
        assertTrue(fake.mutations.isEmpty())
    }
}
