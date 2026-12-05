package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.DeviceFailure
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.speedtest.SpeedTestBackend
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.CLOUDFLARE
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.MLAB
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestException
import com.prototype.tuneupfortv.speedtest.SpeedTestPhase
import com.prototype.tuneupfortv.speedtest.SpeedTestProgress
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import com.prototype.tuneupfortv.ui.Screen
import com.prototype.tuneupfortv.ui.SpeedTestUi
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeedTestViewModelTest {
    /** One call to a backend: the test reports progress and ends it whenever it likes, even after a cancel. */
    private class Run(val job: Job, val onProgress: (SpeedTestProgress) -> Unit) {
        val outcome: CompletableDeferred<SpeedTestResult> = CompletableDeferred()
    }

    private class FakeBackend(override val id: SpeedTestBackendId) : SpeedTestBackend {
        val runs: MutableList<Run> = mutableListOf()

        override suspend fun run(onProgress: (SpeedTestProgress) -> Unit): SpeedTestResult {
            val run = Run(currentCoroutineContext().job, onProgress)
            runs += run
            // Ignores the cancel on purpose, so late results and failures really reach the view model.
            return withContext(NonCancellable) { run.outcome.await() }
        }
    }

    private val fake: FakeAdbClient = FakeAdbClient(FixtureSnapshot::read)
    private val cloudflare = FakeBackend(CLOUDFLARE)
    private val mlab = FakeBackend(MLAB)
    private val result = SpeedTestResult(pingMillis = 12.0, jitterMillis = 3.0, downloadMbps = 80.0, uploadMbps = 20.0)

    @Before
    fun useTestMain() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMain() = Dispatchers.resetMain()

    private fun viewModel(gatewayGate: CompletableDeferred<Unit> = CompletableDeferred(Unit)): AppViewModel =
        AppViewModel(
            settingsStorage = MemorySettings(),
            session = DeviceSession(
                openGateway = {
                    gatewayGate.await()
                    AdbDeviceGateway(fake, Dispatchers.Unconfined, { fake.advance(it) }, { fake.clockSeconds * 1000 })
                },
                journalStore = MemoryJournalStore(),
                classificationStorage = MemoryClassificationStorage(),
                ownPackage = ExecutorHarness.OWN_PACKAGE,
                ioDispatcher = Dispatchers.Unconfined,
                computeDispatcher = Dispatchers.Unconfined,
                closeInBackground = { it.run() },
            ),
            ioDispatcher = Dispatchers.Unconfined,
            speedTestBackends = listOf(cloudflare, mlab),
        )

    private fun eventually(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for: $description" }
            Thread.sleep(5)
        }
    }

    private val AppViewModel.speedTest: SpeedTestUi get() = uiState.value.speedTest

    private fun running(): AppViewModel = viewModel().apply {
        open(Screen.SPEED_TEST)
        startSpeedTest(CLOUDFLARE)
    }

    @Test
    fun theStartedPhaseShowsBeforeAnyValueAndValuesFollowLive() {
        val viewModel = running()
        val run = cloudflare.runs.single()

        run.onProgress(SpeedTestProgress.Started(SpeedTestPhase.LATENCY))
        assertEquals(SpeedTestPhase.LATENCY, viewModel.speedTest.phase)
        assertNull(viewModel.speedTest.pingMillis)

        run.onProgress(SpeedTestProgress.Latency(12.0, null))
        assertEquals(12.0, viewModel.speedTest.pingMillis)
        assertNull(viewModel.speedTest.jitterMillis)
        run.onProgress(SpeedTestProgress.Latency(11.0, 2.0))
        assertEquals(2.0, viewModel.speedTest.jitterMillis)

        run.onProgress(SpeedTestProgress.Started(SpeedTestPhase.DOWNLOAD))
        run.onProgress(SpeedTestProgress.Download(55.0))
        assertEquals(SpeedTestPhase.DOWNLOAD, viewModel.speedTest.phase)
        assertEquals(55.0, viewModel.speedTest.downloadMbps)

        run.onProgress(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        run.onProgress(SpeedTestProgress.Upload(9.0))
        assertEquals(9.0, viewModel.speedTest.uploadMbps)
        assertTrue(viewModel.speedTest.running)
        assertFalse(viewModel.speedTest.finished)
    }

    @Test
    fun aFinishedRunShowsTheResultAndItsBackend() {
        val viewModel = running()

        cloudflare.runs.single().outcome.complete(result)

        val ui = viewModel.speedTest
        assertTrue("$ui", ui.finished && !ui.running)
        assertEquals(CLOUDFLARE, ui.backend)
        assertEquals(listOf(12.0, 3.0, 80.0, 20.0), listOf(ui.pingMillis, ui.jitterMillis, ui.downloadMbps, ui.uploadMbps))
        assertNull(ui.error)
        assertNull(ui.offer)
    }

    @Test
    fun aSecondStartWhileRunningIsIgnored() {
        val viewModel = running()

        viewModel.startSpeedTest(CLOUDFLARE)
        viewModel.startSpeedTest(MLAB)

        assertEquals(1, cloudflare.runs.size)
        assertTrue(mlab.runs.isEmpty())
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)
    }

    private fun assertIdle(ui: SpeedTestUi) {
        assertFalse("$ui", ui.running || ui.finished)
        assertTrue(
            "$ui",
            listOf(ui.phase, ui.pingMillis, ui.jitterMillis, ui.downloadMbps, ui.uploadMbps, ui.error, ui.offer).all { it == null },
        )
    }

    @Test
    fun cancelStopsTheBackendAndIgnoresWhatArrivesLate() {
        val viewModel = running()
        val run = cloudflare.runs.single()
        run.onProgress(SpeedTestProgress.Download(55.0))

        viewModel.cancelSpeedTest()
        assertTrue(run.job.isCancelled)
        run.onProgress(SpeedTestProgress.Download(60.0))
        run.outcome.complete(result)

        assertIdle(viewModel.speedTest)
        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        viewModel.startSpeedTest(CLOUDFLARE)
        assertEquals(2, cloudflare.runs.size)
        assertTrue(viewModel.speedTest.running)
    }

    @Test
    fun backCancelsTheRunAndLeaves() {
        val viewModel = running()

        viewModel.onBack()

        assertTrue(cloudflare.runs.single().job.isCancelled)
        assertEquals(Screen.HOME, viewModel.uiState.value.screen)
        assertIdle(viewModel.speedTest)
    }

    private fun assertLateDeliveriesChangeNothing(viewModel: AppViewModel, old: Run) {
        val before: SpeedTestUi = viewModel.speedTest

        old.onProgress(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        old.onProgress(SpeedTestProgress.Download(999.0))
        old.outcome.completeExceptionally(SpeedTestException(SpeedTestError.Interrupted))

        assertEquals(before, viewModel.speedTest)
        assertTrue(viewModel.speedTest.running)
    }

    @Test
    fun aCancelledRunCannotTouchTheNextOne() {
        val viewModel = running()
        val old = cloudflare.runs.single()
        viewModel.cancelSpeedTest()
        viewModel.startSpeedTest(CLOUDFLARE)

        assertTrue(old.job.isCancelled)
        assertLateDeliveriesChangeNothing(viewModel, old)
    }

    @Test
    fun aRunLeftWithBackCannotTouchTheOneAfterReopening() {
        val viewModel = running()
        val old = cloudflare.runs.single()
        viewModel.onBack()
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)

        assertTrue(old.job.isCancelled)
        assertLateDeliveriesChangeNothing(viewModel, old)
    }

    @Test
    fun lateProgressFromAFinishedRunCannotTouchTheNextOne() {
        val viewModel = running()
        val old = cloudflare.runs.single()
        old.outcome.complete(result)
        val oldRunId: Int = viewModel.speedTest.runId
        viewModel.startSpeedTest(CLOUDFLARE)
        val before: SpeedTestUi = viewModel.speedTest

        old.onProgress(SpeedTestProgress.Download(999.0))

        assertTrue(before.runId > oldRunId)
        assertEquals(before, viewModel.speedTest)
    }

    @Test
    fun aFailureOffersTheNextBackendAndRunsItOnlyWhenAccepted() {
        val viewModel = running()

        cloudflare.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))

        assertFalse(viewModel.speedTest.running || viewModel.speedTest.finished)
        assertEquals(SpeedTestError.NoNetwork, viewModel.speedTest.error)
        assertEquals(MLAB, viewModel.speedTest.offer)
        assertTrue("not started by itself", mlab.runs.isEmpty())

        viewModel.startSpeedTest(MLAB)

        assertEquals(1, mlab.runs.size)
        assertEquals(MLAB, viewModel.speedTest.backend)
        assertTrue(viewModel.speedTest.running)
        assertNull(viewModel.speedTest.error)
        assertNull(viewModel.speedTest.offer)
    }

    @Test
    fun theLastBackendFailingHasNoOfferAndANewVisitStartsFromTheFirst() {
        val viewModel = viewModel()
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(MLAB)

        mlab.runs.single().outcome.completeExceptionally(IOException("lost"))

        assertEquals(SpeedTestError.Interrupted, viewModel.speedTest.error)
        assertNull(viewModel.speedTest.offer)
        viewModel.onBack()
        viewModel.open(Screen.SPEED_TEST)
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)
        assertIdle(viewModel.speedTest)
    }

    @Test
    fun aConnectionThatFinishesDuringARunKeepsTheScreenAndTheRun() {
        val gatewayGate = CompletableDeferred<Unit>()
        val viewModel = viewModel(gatewayGate)
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)

        gatewayGate.complete(Unit)
        eventually("connected") { viewModel.uiState.value.session is SessionState.Connected }

        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        assertTrue(viewModel.speedTest.running)
        assertFalse(cloudflare.runs.single().job.isCancelled)
    }

    @Test
    fun theTestRunsWhenTheSessionFailed() {
        fake.failure = DeviceFailure.Unreachable
        val viewModel = viewModel()
        eventually("failed") { viewModel.uiState.value.session is SessionState.Failed }

        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)
        cloudflare.runs.single().outcome.complete(result)

        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        assertTrue(viewModel.speedTest.finished)
    }
}
