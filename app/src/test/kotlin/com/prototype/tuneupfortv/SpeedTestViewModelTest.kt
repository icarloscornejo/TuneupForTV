package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.adb.AdbDeviceGateway
import com.prototype.tuneupfortv.adb.FakeAdbClient
import com.prototype.tuneupfortv.device.DeviceFailure
import com.prototype.tuneupfortv.session.DeviceSession
import com.prototype.tuneupfortv.session.SessionState
import com.prototype.tuneupfortv.speedtest.LinkInfo
import com.prototype.tuneupfortv.speedtest.LinkKind
import com.prototype.tuneupfortv.speedtest.SizeRate
import com.prototype.tuneupfortv.speedtest.SpeedTestBackend
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.CLOUDFLARE
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.FAST
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId.MLAB
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestException
import com.prototype.tuneupfortv.speedtest.SpeedTestPhase
import com.prototype.tuneupfortv.speedtest.SpeedTestProgress
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import com.prototype.tuneupfortv.store.AppSettings
import com.prototype.tuneupfortv.store.SettingsStorage
import com.prototype.tuneupfortv.ui.AppLanguage
import com.prototype.tuneupfortv.ui.ConsentPrompt
import com.prototype.tuneupfortv.ui.Screen
import com.prototype.tuneupfortv.ui.SpeedTestUi
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SpeedTestViewModelTest {
    @get:Rule
    val main = MainDispatcherRule()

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

    /** Saves wait for [release], so the test decides what happens while one is in flight. */
    private class HeldSettings(var settings: AppSettings) : SettingsStorage {
        val release = CountDownLatch(1)

        override fun load(): AppSettings = settings

        override fun save(settings: AppSettings) {
            check(release.await(10, TimeUnit.SECONDS)) { "the save was never released" }
            this.settings = settings
        }
    }

    private val saveThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    @After
    fun closeSaveThread() = saveThread.close()

    private val accepted = AppSettings(noticeAccepted = true, mlabConsent = true)

    private fun heldViewModel(settings: HeldSettings): AppViewModel =
        viewModel(settings = settings, ioDispatcher = saveThread).apply { open(Screen.SPEED_TEST) }

    /** Releases the held saves and waits until they and what follows them are done. */
    private fun finishSaves(settings: HeldSettings) {
        settings.release.countDown()
        // Two rounds: a queued save reaches the thread only after the one before it finished.
        repeat(2) { runBlocking { withContext(saveThread) {} } }
    }

    private fun viewModel(
        // Never completes unless a test asks: loading a snapshot leaves work on Dispatchers.Default that can
        // outlive the test and touch Dispatchers.Main while the next one replaces it.
        gatewayGate: CompletableDeferred<Unit> = CompletableDeferred(),
        settings: SettingsStorage = MemorySettings(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        fastComAvailable: Boolean = false,
        link: LinkInfo? = null,
    ): AppViewModel =
        AppViewModel(
            settingsStorage = settings,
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
            ioDispatcher = ioDispatcher,
            speedTestBackends = listOf(cloudflare, mlab),
            fastComAvailable = fastComAvailable,
            linkInfo = { link },
        )

    private val AppViewModel.speedTest: SpeedTestUi get() = uiState.value.speedTest

    private fun running(): AppViewModel = viewModel().apply {
        open(Screen.SPEED_TEST)
        startSpeedTest(CLOUDFLARE)
    }

    private fun assertIdle(ui: SpeedTestUi) {
        assertFalse("$ui", ui.running || ui.finished)
        assertTrue(
            "$ui",
            listOf(ui.phase, ui.pingMillis, ui.jitterMillis, ui.downloadMbps, ui.uploadMbps, ui.error, ui.offer).all { it == null },
        )
    }

    @Test
    fun aFinishedRunShowsTheResultAndItsBackendAndACutShortOneShowsTheLinkWithNoOffer() {
        val viewModel = running()
        cloudflare.runs.single().outcome.complete(result)
        val ui = viewModel.speedTest
        assertTrue("$ui", ui.finished && !ui.running)
        assertEquals(CLOUDFLARE, ui.backend)
        assertEquals(listOf(12.0, 3.0, 80.0, 20.0), listOf(ui.pingMillis, ui.jitterMillis, ui.downloadMbps, ui.uploadMbps))
        assertNull(ui.error)
        assertNull(ui.offer)

        val link = LinkInfo(LinkKind.ETHERNET, 100)
        val cut = viewModel(link = link)
        cut.open(Screen.SPEED_TEST)
        cut.startSpeedTest(CLOUDFLARE)
        val partial = result.copy(
            uploadMbps = null,
            downloadSizes = listOf(SizeRate(1_000_000, 70.0)),
            cutShort = SpeedTestError.RateLimited(3600),
        )
        cloudflare.runs.last().onProgress(SpeedTestProgress.Upload(9.0))
        cloudflare.runs.last().outcome.complete(partial)
        val shown = cut.speedTest
        assertTrue("$shown", shown.finished && !shown.running)
        assertNull(shown.error)
        assertNull(shown.offer)
        assertNull(shown.uploadMbps)
        assertEquals(partial.cutShort, shown.cutShort)
        assertEquals(partial.downloadSizes, shown.downloadSizes)
        assertEquals(link, shown.link)
    }

    @Test
    fun theStartedPhaseShowsBeforeAnyValueValuesFollowLiveAndAMissingLatencyValueKeepsTheOneShown() {
        val viewModel = running()
        val run = cloudflare.runs.single()

        run.onProgress(SpeedTestProgress.Started(SpeedTestPhase.LATENCY))
        assertEquals(SpeedTestPhase.LATENCY, viewModel.speedTest.phase)
        assertNull(viewModel.speedTest.pingMillis)

        run.onProgress(SpeedTestProgress.Latency(12.0, null))
        assertEquals(12.0, viewModel.speedTest.pingMillis)
        assertNull(viewModel.speedTest.jitterMillis)
        run.onProgress(SpeedTestProgress.Latency(null, 2.0))
        assertEquals(12.0, viewModel.speedTest.pingMillis)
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
    fun aSecondStartWhileRunningIsIgnoredCancelStopsTheBackendAndBackCancelsAndLeaves() {
        val viewModel = running()
        viewModel.startSpeedTest(CLOUDFLARE)
        viewModel.startSpeedTest(MLAB)
        assertEquals(1, cloudflare.runs.size)
        assertTrue(mlab.runs.isEmpty())
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)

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
        viewModel.onBack()
        assertTrue(cloudflare.runs.last().job.isCancelled)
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
    fun aCancelledOrLeftOrFinishedRunCannotTouchTheNextOne() {
        val viewModel = running()
        val cancelled = cloudflare.runs.single()
        viewModel.cancelSpeedTest()
        viewModel.startSpeedTest(CLOUDFLARE)
        assertTrue(cancelled.job.isCancelled)
        assertLateDeliveriesChangeNothing(viewModel, cancelled)

        val left = cloudflare.runs.last()
        viewModel.onBack()
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)
        assertTrue(left.job.isCancelled)
        assertLateDeliveriesChangeNothing(viewModel, left)

        val finished = cloudflare.runs.last()
        finished.outcome.complete(result)
        val finishedRunId: Int = viewModel.speedTest.runId
        viewModel.startSpeedTest(CLOUDFLARE)
        val before: SpeedTestUi = viewModel.speedTest
        finished.onProgress(SpeedTestProgress.Download(999.0))
        assertTrue(before.runId > finishedRunId)
        assertEquals(before, viewModel.speedTest)
    }

    @Test
    fun aFailureOffersTheNextBackendAndRunsItOnlyWhenAcceptedAndTheLastOneFailingHasNoOffer() {
        val viewModel = viewModel(settings = MemorySettings(accepted))
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)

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

        mlab.runs.single().outcome.completeExceptionally(IOException("lost"))
        assertEquals(SpeedTestError.Interrupted, viewModel.speedTest.error)
        assertNull(viewModel.speedTest.offer)
        viewModel.onBack()
        viewModel.open(Screen.SPEED_TEST)
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)
        assertIdle(viewModel.speedTest)
    }

    // M-Lab consent

    private fun prompted(settings: SettingsStorage = MemorySettings()): AppViewModel =
        viewModel(settings = settings).apply {
            open(Screen.SPEED_TEST)
            startSpeedTest(MLAB)
        }

    @Test
    fun withoutConsentTheOfferAsksFirstBackClosesThePromptAndDecliningRunsNothingAndIsAskedAgain() {
        val offered = running()
        cloudflare.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))
        assertEquals(MLAB, offered.speedTest.offer)
        offered.startSpeedTest(MLAB)
        assertTrue(mlab.runs.isEmpty())
        assertEquals(ConsentPrompt.FOR_RUN, offered.speedTest.consent)
        assertEquals(MLAB, offered.speedTest.backend)
        assertIdle(offered.speedTest)

        val settings = MemorySettings()
        val viewModel = prompted(settings)
        assertEquals(ConsentPrompt.FOR_RUN, viewModel.speedTest.consent)
        val runId: Int = viewModel.speedTest.runId
        viewModel.onBack()
        assertNull(viewModel.speedTest.consent)
        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        assertEquals(runId + 1, viewModel.speedTest.runId)

        viewModel.startSpeedTest(MLAB)
        viewModel.answerMlabConsent(false)
        assertTrue(mlab.runs.isEmpty())
        assertNull(viewModel.speedTest.consent)
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)
        assertEquals(false, settings.settings.mlabConsent)
        assertEquals(false, viewModel.uiState.value.settings.mlabConsent)
        assertIdle(viewModel.speedTest)

        viewModel.startSpeedTest(MLAB)
        assertEquals("a stored no is asked again on an explicit start", ConsentPrompt.FOR_RUN, viewModel.speedTest.consent)
        assertTrue(mlab.runs.isEmpty())
    }

    @Test
    fun acceptingAPromptFromAStartRunsOnceAndSurvivesANewViewModelWhileAskingOnlyForTheAnswerRunsNothing() {
        val settings = MemorySettings()
        val viewModel = prompted(settings)
        viewModel.answerMlabConsent(true)
        viewModel.answerMlabConsent(true)
        assertEquals(1, mlab.runs.size)
        assertEquals(MLAB, viewModel.speedTest.backend)
        assertTrue(viewModel.speedTest.running)
        assertNull(viewModel.speedTest.consent)
        assertEquals(true, settings.settings.mlabConsent)

        prompted(settings)
        assertEquals("the answer survives a new view model", 2, mlab.runs.size)

        val askedOnly = viewModel(settings = MemorySettings())
        askedOnly.open(Screen.SPEED_TEST)
        askedOnly.askMlabConsent()
        assertEquals(ConsentPrompt.FOR_ANSWER_ONLY, askedOnly.speedTest.consent)
        askedOnly.answerMlabConsent(true)
        assertNull(askedOnly.speedTest.consent)
        assertEquals(2, mlab.runs.size)
    }

    @Test
    fun anAnswerThatCannotBeSavedIsNoConsentAndANoThatCannotBeStoredStillBlocksTheOlderYes() {
        val failing = MemorySettings().apply { failOnSave = true }
        val viewModel = prompted(failing)
        viewModel.answerMlabConsent(true)
        assertEquals(ConsentPrompt.FOR_RUN, viewModel.speedTest.consent)
        assertTrue(viewModel.speedTest.consentSaveFailed)
        assertTrue(mlab.runs.isEmpty())
        viewModel.startSpeedTest(MLAB)
        assertTrue("an unsaved answer is no consent", mlab.runs.isEmpty())

        val settings = MemorySettings(accepted)
        val revoking = viewModel(settings = settings)
        revoking.open(Screen.SPEED_TEST)
        revoking.askMlabConsent()
        settings.failOnSave = true
        revoking.answerMlabConsent(false)
        revoking.onBack()
        revoking.startSpeedTest(MLAB)
        assertEquals(ConsentPrompt.FOR_RUN, revoking.speedTest.consent)
        assertTrue(mlab.runs.isEmpty())
    }

    @Test
    fun backWhileTheAnswerIsBeingSavedNeverRuns() {
        val settings = HeldSettings(AppSettings(noticeAccepted = true))
        val viewModel = heldViewModel(settings)
        viewModel.startSpeedTest(MLAB)
        viewModel.answerMlabConsent(true)

        viewModel.onBack()
        finishSaves(settings)

        assertEquals(true, settings.settings.mlabConsent)
        assertTrue(mlab.runs.isEmpty())
        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        assertIdle(viewModel.speedTest)
    }

    @Test
    fun mlabCannotStartWhileADeclineIsBeingSavedAndAnotherSettingSavedMeanwhileKeepsTheNo() {
        val settings = HeldSettings(accepted)
        val viewModel = heldViewModel(settings)
        viewModel.askMlabConsent()
        viewModel.answerMlabConsent(false)

        viewModel.onBack()
        viewModel.startSpeedTest(MLAB)
        assertTrue(mlab.runs.isEmpty())
        viewModel.setLanguage(AppLanguage.SPANISH)
        finishSaves(settings)

        viewModel.uiState.await("both saved") { it.settings.language == AppLanguage.SPANISH.tag }
        assertTrue(mlab.runs.isEmpty())
        assertEquals(false, settings.settings.mlabConsent)
        assertEquals(AppLanguage.SPANISH.tag, settings.settings.language)
        assertEquals(false, viewModel.uiState.value.settings.mlabConsent)
    }

    private fun withFastCom(settings: SettingsStorage = MemorySettings()): AppViewModel =
        viewModel(settings = settings, fastComAvailable = true).apply { open(Screen.SPEED_TEST) }

    private fun fastComOpen(): AppViewModel = withFastCom().apply { startSpeedTest(FAST) }

    @Test
    fun pickingCyclesTheBackendsWithACleanScreenAndFastComIsTheLastChoiceOnlyWhenTheDeviceCanShowIt() {
        val viewModel = running()
        viewModel.pickSpeedTestBackend()
        assertEquals("not while running", CLOUDFLARE, viewModel.speedTest.backend)
        cloudflare.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))
        val runId: Int = viewModel.speedTest.runId

        viewModel.pickSpeedTestBackend()

        assertEquals(listOf(CLOUDFLARE, MLAB), viewModel.uiState.value.speedTestChoices)
        assertEquals(MLAB, viewModel.speedTest.backend)
        assertEquals(runId + 1, viewModel.speedTest.runId)
        assertIdle(viewModel.speedTest)
        viewModel.pickSpeedTestBackend()
        assertEquals(CLOUDFLARE, viewModel.speedTest.backend)
        assertTrue(mlab.runs.isEmpty())

        val withFast = withFastCom()
        assertEquals(listOf(CLOUDFLARE, MLAB, FAST), withFast.uiState.value.speedTestChoices)
        repeat(2) { withFast.pickSpeedTestBackend() }
        assertEquals(FAST, withFast.speedTest.backend)
        withFast.pickSpeedTestBackend()
        assertEquals(CLOUDFLARE, withFast.speedTest.backend)
    }

    @Test
    fun startingFastComOpensItsPageWithoutARunOrAQuestionAndBackOrLeavingTheAppClosesIt() {
        val viewModel = fastComOpen()
        assertTrue(viewModel.speedTest.webOpen)
        assertFalse(viewModel.speedTest.running)
        assertNull(viewModel.speedTest.consent)
        assertEquals(FAST, viewModel.speedTest.backend)
        assertTrue(cloudflare.runs.isEmpty() && mlab.runs.isEmpty())

        val backStack = viewModel.uiState.value.backStack
        viewModel.onBack()
        assertFalse(viewModel.speedTest.webOpen)
        assertEquals(FAST, viewModel.speedTest.backend)
        assertEquals("one back only closes the page", backStack, viewModel.uiState.value.backStack)
        assertNull("fast.com picked by hand offers nothing on the way back", viewModel.speedTest.offer)

        viewModel.startSpeedTest(FAST)
        viewModel.closeFastCom()
        assertFalse(viewModel.speedTest.webOpen)
        val runId: Int = viewModel.speedTest.runId
        viewModel.closeFastCom()
        assertEquals(runId, viewModel.speedTest.runId)
    }

    @Test
    fun theOfferChainFollowsTheFailureAMlabFailureOffersFastComAndARateLimitedCloudflareOffersItFirst() {
        val viewModel = withFastCom(MemorySettings().apply { save(accepted) })
        viewModel.startSpeedTest(CLOUDFLARE)
        cloudflare.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))
        assertEquals(MLAB, viewModel.speedTest.offer)
        viewModel.startSpeedTest(MLAB)
        mlab.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))
        assertEquals(FAST, viewModel.speedTest.offer)
        viewModel.startSpeedTest(FAST)
        assertTrue(viewModel.speedTest.webOpen)

        val limited = withFastCom(MemorySettings().apply { save(accepted) })
        limited.startSpeedTest(CLOUDFLARE)
        cloudflare.runs.last().outcome.completeExceptionally(SpeedTestException(SpeedTestError.RateLimited(3600)))
        assertEquals(FAST, limited.speedTest.offer)
        limited.startSpeedTest(FAST)
        assertTrue(limited.speedTest.webOpen)
        limited.onBack()
        assertEquals(MLAB, limited.speedTest.offer)
        assertEquals("not started by itself", 1, mlab.runs.size)
    }

    @Test
    fun withoutAWebViewARateLimitedCloudflareOffersMlabAndFastComIsNeitherOfferedNorOpened() {
        val viewModel = running()
        cloudflare.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.RateLimited(null)))
        assertEquals(MLAB, viewModel.speedTest.offer)

        val noWeb = viewModel(settings = MemorySettings().apply { save(accepted) }).apply { open(Screen.SPEED_TEST) }
        noWeb.startSpeedTest(MLAB)
        mlab.runs.single().outcome.completeExceptionally(SpeedTestException(SpeedTestError.NoNetwork))
        assertNull(noWeb.speedTest.offer)
        val before: SpeedTestUi = noWeb.speedTest
        noWeb.startSpeedTest(FAST)
        assertEquals(before, noWeb.speedTest)
    }

    @Test
    fun aConnectionThatFinishesDuringARunKeepsTheScreenAndTheRunAndTheTestRunsWhenTheSessionFailed() {
        val gatewayGate = CompletableDeferred<Unit>()
        val viewModel = viewModel(gatewayGate)
        viewModel.open(Screen.SPEED_TEST)
        viewModel.startSpeedTest(CLOUDFLARE)
        gatewayGate.complete(Unit)
        viewModel.uiState.await("connected") { it.session is SessionState.Connected }
        assertEquals(Screen.SPEED_TEST, viewModel.uiState.value.screen)
        assertTrue(viewModel.speedTest.running)
        assertFalse(cloudflare.runs.single().job.isCancelled)

        fake.failure = DeviceFailure.Unreachable
        val failed = viewModel(CompletableDeferred(Unit))
        failed.uiState.await("failed") { it.session is SessionState.Failed }
        failed.open(Screen.SPEED_TEST)
        failed.startSpeedTest(CLOUDFLARE)
        cloudflare.runs.last().outcome.complete(result)
        assertEquals(Screen.SPEED_TEST, failed.uiState.value.screen)
        assertTrue(failed.speedTest.finished)
    }
}
