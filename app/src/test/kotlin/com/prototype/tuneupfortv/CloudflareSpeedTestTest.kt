package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.CloudflareSpeedTest
import com.prototype.tuneupfortv.speedtest.SpeedTestConfig
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestException
import com.prototype.tuneupfortv.speedtest.SpeedTestPhase
import com.prototype.tuneupfortv.speedtest.SpeedTestProgress
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The speed test engine against a fake server on the loopback interface, never the real network. */
class CloudflareSpeedTestTest {
    @get:Rule
    val overallTimeout: Timeout = Timeout.seconds(30)

    private val servers: MutableList<FakeSpeedServer> = mutableListOf()

    @After
    fun closeTheServers() {
        servers.forEach { it.close() }
    }

    private fun serve(receiveBufferBytes: Int? = null, handler: FakeSpeedServer.Exchange.() -> Unit): FakeSpeedServer =
        FakeSpeedServer(receiveBufferBytes, handler).also { servers += it }

    private fun quickConfig(baseUrl: String): SpeedTestConfig = SpeedTestConfig(
        baseUrl = baseUrl,
        streams = 3,
        warmupMillis = 300,
        measureMillis = 700,
        latencySamples = 4,
        connectTimeoutMillis = 2000,
        readTimeoutMillis = 500,
        downloadPlan = endless(200_000),
        uploadPlan = endless(200_000),
    )

    /** A plan too long to finish, so the phase runs to its time cap. */
    private fun endless(bytes: Int): List<Int> = List(10_000) { bytes }

    private fun run(config: SpeedTestConfig): SpeedTestResult = runBlocking { CloudflareSpeedTest(config).run() }

    private fun errorOf(config: SpeedTestConfig): SpeedTestError {
        try {
            val result: SpeedTestResult = run(config)
            throw AssertionError("expected a SpeedTestException, got $result")
        } catch (failure: SpeedTestException) {
            return failure.error
        }
    }

    // Throughput

    @Test
    fun downloadThenUploadAreMeasuredWithParallelStreamsEachPhaseLastsItsFixedTimeAndUploadsArriveWhole() {
        val fake = serve { answerNormally() }
        val config = quickConfig(fake.baseUrl)
        val phasesMillis: Long = 2 * (config.warmupMillis + config.measureMillis)

        val startNanos: Long = System.nanoTime()
        val result: SpeedTestResult = run(config)
        val elapsedMillis: Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue("$result", result.downloadMbps > 0.5 && result.downloadMbps < 2000)
        assertTrue("$result", result.uploadMbps!! > 0.5 && result.uploadMbps!! < 2000)
        assertEquals(config.streams, fake.maxConcurrentDownloads.get())
        assertEquals(config.streams, fake.maxConcurrentUploads.get())
        val firstDownload: Int = fake.requests.indexOfFirst { it.isDownload }
        val firstUpload: Int = fake.requests.indexOfFirst { it.isUpload }
        assertTrue("download before upload", firstDownload in 0 until firstUpload)
        assertTrue(fake.requests.filter { it.isDownload }.all { it.downloadSize == config.downloadPlan.first() })
        assertTrue(fake.requests.all { it.headers["user-agent"] == config.userAgent })
        assertTrue("took $elapsedMillis ms", elapsedMillis >= phasesMillis - 100 && elapsedMillis < phasesMillis + 3000)

        val uploadBytes: Long = config.uploadPlan.first().toLong()
        assertTrue(fake.requests.filter { it.isUpload }.all { it.contentLength == uploadBytes && "transfer-encoding" !in it.headers })
        assertTrue("no upload completed", fake.completedUploadSizes.isNotEmpty())
        assertTrue(fake.completedUploadSizes.all { it == uploadBytes })
    }

    private fun serveABurstThenSlowDownloads(): FakeSpeedServer {
        val burstStart = AtomicLong()
        return serve {
            if (!request.isDownload) {
                answerNormally()
            } else {
                burstStart.compareAndSet(0, System.nanoTime())
                sendHead(200, request.downloadSize.toLong())
                // Unthrottled for 100 ms, then 8 KB every 20 ms per stream: at most about 6.5 Mbps for the two of them.
                sendBody(request.downloadSize, chunkBytes = 8 * 1024) {
                    if (System.nanoTime() - burstStart.get() < TimeUnit.MILLISECONDS.toNanos(100)) 0L else 20L
                }
            }
        }
    }

    @Test
    fun theWarmupBurstIsNotCountedAndTheProvisionalRatesIncludeItAtFirstThenSettleOnTheSlowRate() {
        val fake = serveABurstThenSlowDownloads()
        val config = quickConfig(fake.baseUrl).copy(
            streams = 2,
            warmupMillis = 500,
            measureMillis = 1000,
            downloadPlan = endless(20_000_000),
            progressMillis = 100,
        )
        val events = CopyOnWriteArrayList<SpeedTestProgress>()

        val result: SpeedTestResult = runBlocking { CloudflareSpeedTest(config).run { events += it } }

        assertTrue("$result", result.downloadMbps > 1.5 && result.downloadMbps < 15)
        val rates: List<Double> = events.filterIsInstance<SpeedTestProgress.Download>().map { it.mbps }
        // The first sample can still be 0 on a loaded machine that has not connected yet.
        assertTrue("$rates", rates.first { it > 0 } > 15)
        assertTrue("$rates", rates.last() > 1.5 && rates.last() < 15)
    }

    // Progress

    @Test
    fun progressFollowsThePhasesInOrderWithSaneValuesAndEachPhaseIsAnnouncedBeforeItsFirstAnswer() {
        val fake = serve { answerNormally() }
        val events = CopyOnWriteArrayList<SpeedTestProgress>()

        runBlocking { CloudflareSpeedTest(quickConfig(fake.baseUrl).copy(progressMillis = 100)).run { events += it } }

        assertEquals(SpeedTestPhase.entries.toList(), events.filterIsInstance<SpeedTestProgress.Started>().map { it.phase })
        val downloadStart: Int = events.indexOf(SpeedTestProgress.Started(SpeedTestPhase.DOWNLOAD))
        val uploadStart: Int = events.indexOf(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        assertTrue("$events", events.indices.all { events[it] !is SpeedTestProgress.Download || it in downloadStart..uploadStart })
        assertTrue("$events", events.indices.all { events[it] !is SpeedTestProgress.Upload || it > uploadStart })

        val latencies = events.filterIsInstance<SpeedTestProgress.Latency>()
        assertNull("one sample has no jitter", latencies.first().jitterMillis)
        assertTrue("$latencies", latencies.drop(1).isNotEmpty() && latencies.drop(1).all { it.jitterMillis!! >= 0 })
        assertTrue("$latencies", latencies.all { it.pingMillis!! > 0 })

        val downloads: List<Double> = events.filterIsInstance<SpeedTestProgress.Download>().map { it.mbps }
        val uploads: List<Double> = events.filterIsInstance<SpeedTestProgress.Upload>().map { it.mbps }
        // The warmup is a multiple of the interval, so a sample lands next to its end: the worst case for the divisor.
        for (rates in listOf(downloads, uploads)) {
            assertTrue("$rates", rates.any { it > 0 } && rates.all { it >= 0 && it < 2000 })
        }
    }

    /** Holds the matching requests back and checks that the phase is announced before they are released. */
    private fun assertAnnouncedWhileHeldBack(phase: SpeedTestPhase, held: (FakeSpeedServer.Request) -> Boolean) {
        val announced = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fake = serve {
            if (held(request)) park(release)
            answerNormally()
        }
        // Long enough that holding a request back is not taken for a stall.
        val config = quickConfig(fake.baseUrl).copy(progressMillis = 100, readTimeoutMillis = 5000)

        runBlocking {
            val job = launch(Dispatchers.Default) {
                CloudflareSpeedTest(config).run { if (it == SpeedTestProgress.Started(phase)) announced.countDown() }
            }
            val inTime: Boolean = announced.await(3, TimeUnit.SECONDS)
            release.countDown()
            job.cancelAndJoin()
            assertTrue("$phase was not announced while the server held back", inTime)
        }
    }

    @Test
    fun everyPhaseIsAnnouncedBeforeTheServerAnswersItsFirstRequest() {
        assertAnnouncedWhileHeldBack(SpeedTestPhase.LATENCY) { it.isLatency }
        assertAnnouncedWhileHeldBack(SpeedTestPhase.DOWNLOAD) { it.isDownload }
        assertAnnouncedWhileHeldBack(SpeedTestPhase.UPLOAD) { it.isUpload }
    }

    // Latency

    @Test
    fun pingAndJitterComeFromTheSamplesAfterTheFirst() {
        val latencyCount = AtomicInteger()
        val delayer = Pacer()
        val fake = serve {
            if (request.isLatency) {
                val index: Int = latencyCount.getAndIncrement()
                // The first is slow like a handshake; if it were kept the jitter would be far too high.
                delayer.pause(if (index == 0) 450L else if (index % 2 == 1) 20L else 80L)
            }
            answerNormally()
        }
        val config = quickConfig(fake.baseUrl).copy(latencySamples = 10)

        val result: SpeedTestResult = run(config)

        val ping: Double = result.pingMillis!!
        val jitter: Double = result.jitterMillis!!
        assertTrue("$result", ping > 30 && ping < 95)
        assertTrue("$result", jitter > 40 && jitter < 85)
        val latencyRequests = fake.requests.filter { it.isLatency }
        assertEquals(config.latencySamples + 1, latencyRequests.size)
        assertEquals("one reused connection", 1, latencyRequests.map { it.connectionId }.toSet().size)
        delayer.stop()
    }

    // Cancellation

    private fun cancelConfig(baseUrl: String): SpeedTestConfig =
        quickConfig(baseUrl).copy(warmupMillis = 2000, measureMillis = 6000, readTimeoutMillis = 5000)

    /** Cancels once [inPhase] opens and checks that the run ends quickly with nothing but the cancellation. */
    private fun cancelOnceReached(config: SpeedTestConfig, inPhase: CountDownLatch) = runBlocking {
        val result = AtomicReference<SpeedTestResult?>()
        val thrown = AtomicReference<Throwable?>()
        val job = launch(Dispatchers.Default) {
            try {
                result.set(CloudflareSpeedTest(config).run())
            } catch (failure: Throwable) {
                thrown.set(failure)
                throw failure
            }
        }
        assertTrue("the phase was never reached: ${thrown.get()}", inPhase.await(10, TimeUnit.SECONDS))

        val startNanos: Long = System.nanoTime()
        withTimeout(5000) { job.cancelAndJoin() }
        val elapsedMillis: Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue("cancel took $elapsedMillis ms", elapsedMillis < 2000)
        assertNull(result.get())
        assertTrue("${thrown.get()}", thrown.get() is CancellationException)
    }

    private fun assertClosedByClient(fake: FakeSpeedServer, expected: Int) {
        assertTrue("sockets closed by the client", fake.awaitClosedByClient(expected, 8000))
        assertEquals(expected, fake.closedByClient.get())
    }

    @Test
    fun cancellingDuringLatencyADownloadOrAnUploadTheServerStopsReadingStopsPromptlyAndClosesTheSockets() {
        val latencyPhase = CountDownLatch(1)
        val duringLatency = serve {
            latencyPhase.countDown()
            awaitClientClose()
        }
        cancelOnceReached(cancelConfig(duringLatency.baseUrl), latencyPhase)
        assertClosedByClient(duringLatency, 1)

        val streams = 3
        val downloadPhase = CountDownLatch(streams)
        val duringDownload = serve {
            if (!request.isDownload) {
                answerNormally()
            } else {
                sendHead(200, 2_000_000)
                sendBytes(64 * 1024)
                downloadPhase.countDown()
                awaitClientClose()
            }
        }
        cancelOnceReached(cancelConfig(duringDownload.baseUrl).copy(streams = streams, downloadPlan = endless(2_000_000)), downloadPhase)
        assertClosedByClient(duringDownload, streams)

        val uploadBytes = 64_000_000
        val uploadPhase = CountDownLatch(streams)
        val startReading = CountDownLatch(1)
        val discardedBytes = AtomicLong()
        val duringUpload = serve(receiveBufferBytes = 64 * 1024) {
            if (!request.isUpload) {
                answerNormally()
            } else {
                // Without the go-ahead the client would never get to the blocking write.
                sendContinue()
                uploadPhase.countDown()
                park(startReading)
                discardedBytes.addAndGet(awaitClientClose())
            }
        }
        cancelOnceReached(cancelConfig(duringUpload.baseUrl).copy(streams = streams, uploadPlan = endless(uploadBytes)), uploadPhase)
        // A close cannot be seen behind unread data, so the server drains only now.
        startReading.countDown()
        assertClosedByClient(duringUpload, streams)
        assertTrue("uploads were abandoned, not finished", discardedBytes.get() < streams.toLong() * uploadBytes)
    }

    // Configuration

    @Test
    fun aConfigNeedsTwoLatencySamplesOneStreamAndAPositiveProgressInterval() {
        assertThrows(IllegalArgumentException::class.java) { SpeedTestConfig(latencySamples = 1) }
        assertThrows(IllegalArgumentException::class.java) { SpeedTestConfig(streams = 0) }
        assertThrows(IllegalArgumentException::class.java) { SpeedTestConfig(progressMillis = 0) }
    }

    // Failures

    private fun configWithUploadsAnsweredUnread(status: Int, extraHeaders: Map<String, String> = emptyMap()): SpeedTestConfig {
        val fake = serve {
            if (request.isUpload) {
                sendHead(status, 0, extraHeaders)
                drop()
            } else {
                answerNormally()
            }
        }
        return quickConfig(fake.baseUrl).copy(uploadPlan = endless(10_000_000))
    }

    @Test
    fun refusalsAreReportedWithTheirStatusWhereverTheyComeAndARedirectIsNotFollowed() {
        assertEquals(SpeedTestError.Refused(403), errorOf(quickConfig(serve { respond(403) }.baseUrl)))
        assertEquals(SpeedTestError.Refused(403), errorOf(quickConfig(serve { if (request.isDownload) respond(403) else answerNormally() }.baseUrl)))
        assertEquals(SpeedTestError.Refused(503), errorOf(quickConfig(serve { if (request.isUpload) respond(503) else answerNormally() }.baseUrl)))
        assertEquals(SpeedTestError.Refused(403), errorOf(configWithUploadsAnsweredUnread(403)))
        val redirecting = serve {
            if (request.path.startsWith("/elsewhere")) respond(200) else respond(302, mapOf("Location" to "/elsewhere"))
        }
        assertEquals(SpeedTestError.Refused(302), errorOf(quickConfig(redirecting.baseUrl)))
        assertTrue(redirecting.requests.none { it.path.startsWith("/elsewhere") })
    }

    @Test
    fun rateLimitingCarriesRetryAfterSecondsIsNotRetriedAndADateOrNoHeaderMeansNoWait() {
        val limited = serve { respond(429, mapOf("Retry-After" to "17")) }
        assertEquals(SpeedTestError.RateLimited(17), errorOf(quickConfig(limited.baseUrl)))
        assertEquals(1, limited.requests.size)
        assertEquals(SpeedTestError.RateLimited(null), errorOf(quickConfig(serve { respond(429) }.baseUrl)))
        val withDate = serve { respond(429, mapOf("Retry-After" to "Wed, 21 Oct 2026 07:28:00 GMT")) }
        assertEquals(SpeedTestError.RateLimited(null), errorOf(quickConfig(withDate.baseUrl)))

        val result: SpeedTestResult = run(configWithUploadsAnsweredUnread(429, mapOf("Retry-After" to "17")))
        assertNull(result.uploadMbps)
        assertEquals(SpeedTestError.RateLimited(17), result.cutShort)
    }

    @Test
    fun noConnectionAtAllIsNoNetwork() {
        val closedPort: Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig("http://127.0.0.1:$closedPort")))

        val plain = serve { answerNormally() }
        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig("https://127.0.0.1:${plain.port}")))
    }

    private fun FakeSpeedServer.Exchange.dropMidDownload() {
        sendHead(200, request.downloadSize.toLong())
        sendBytes(1000)
        halfClose()
        drop()
    }

    @Test
    fun streamsThatKeepDroppingAreInterruptedAndOneDroppedDownloadIsTolerated() {
        val droppingDownloads = serve { if (request.isDownload) dropMidDownload() else answerNormally() }
        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(droppingDownloads.baseUrl)))

        val droppingUploads = serve {
            if (request.isUpload) {
                readBody(limit = 1000)
                drop()
            } else {
                answerNormally()
            }
        }
        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(droppingUploads.baseUrl).copy(uploadPlan = endless(4_000_000))))

        val downloadCount = AtomicInteger()
        val dropsOne = serve {
            if (request.isDownload && downloadCount.getAndIncrement() == 0) dropMidDownload() else answerNormally()
        }
        val result: SpeedTestResult = run(quickConfig(dropsOne.baseUrl))
        assertTrue("$result", result.downloadMbps > 0)
    }

    @Test
    fun aStalledLatencySampleDownloadOrUploadIsInterrupted() {
        val latencyCount = AtomicInteger()
        val stallingLatency = serve { if (latencyCount.getAndIncrement() < 2) answerNormally() else awaitClientClose() }
        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(stallingLatency.baseUrl)))

        val downloadCount = AtomicInteger()
        val stallingOneDownload = serve {
            // Only the first request stalls, so a retry would succeed and wrongly hide the stall.
            if (request.isDownload && downloadCount.getAndIncrement() == 0) {
                sendHead(200, request.downloadSize.toLong())
                sendBytes(1000)
                awaitClientClose()
            } else {
                answerNormally()
            }
        }
        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(stallingOneDownload.baseUrl).copy(warmupMillis = 200, measureMillis = 1500)))

        val firstUploadNanos = AtomicLong()
        val stallingUploads = serve(receiveBufferBytes = 64 * 1024) {
            if (!request.isUpload) {
                answerNormally()
            } else {
                firstUploadNanos.compareAndSet(0, System.nanoTime())
                // Reads well into the measure window, then never again.
                while (System.nanoTime() - firstUploadNanos.get() < TimeUnit.MILLISECONDS.toNanos(600)) {
                    readBody(limit = 16 * 1024, pauseMillis = 5)
                }
                park(CountDownLatch(1))
            }
        }
        val config = quickConfig(stallingUploads.baseUrl).copy(warmupMillis = 200, measureMillis = 1500, uploadPlan = endless(64_000_000))
        assertEquals(SpeedTestError.Interrupted, errorOf(config))
    }
}
