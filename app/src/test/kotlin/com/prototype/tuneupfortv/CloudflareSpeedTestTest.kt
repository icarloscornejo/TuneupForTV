package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.CloudflareSpeedTest
import com.prototype.tuneupfortv.speedtest.SpeedTestConfig
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestException
import com.prototype.tuneupfortv.speedtest.SpeedTestPhase
import com.prototype.tuneupfortv.speedtest.SpeedTestProgress
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The speed test engine against a fake server on the loopback interface, never the real network. */
class CloudflareSpeedTestTest {
    @get:Rule
    val overallTimeout: Timeout = Timeout.seconds(30)

    private var server: FakeSpeedServer? = null

    @After
    fun closeTheServer() {
        server?.close()
    }

    private fun serve(receiveBufferBytes: Int? = null, handler: FakeSpeedServer.Exchange.() -> Unit): FakeSpeedServer =
        FakeSpeedServer(receiveBufferBytes, handler).also { server = it }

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
    fun downloadThenUploadAreMeasuredWithParallelStreams() {
        val fake = serve { answerNormally() }
        val config = quickConfig(fake.baseUrl)

        val result: SpeedTestResult = run(config)

        assertTrue("$result", result.downloadMbps > 0.5 && result.downloadMbps < 2000)
        assertTrue("$result", result.uploadMbps!! > 0.5 && result.uploadMbps!! < 2000)
        assertEquals(config.streams, fake.maxConcurrentDownloads.get())
        assertEquals(config.streams, fake.maxConcurrentUploads.get())
        val firstDownload: Int = fake.requests.indexOfFirst { it.isDownload }
        val firstUpload: Int = fake.requests.indexOfFirst { it.isUpload }
        assertTrue("download before upload", firstDownload in 0 until firstUpload)
        assertTrue(fake.requests.filter { it.isDownload }.all { it.downloadSize == config.downloadPlan.first() })
        assertTrue(fake.requests.all { it.headers["user-agent"] == config.userAgent })
    }

    @Test
    fun uploadBodiesArriveWholeWithAFixedLength() {
        val fake = serve { answerNormally() }
        val config = quickConfig(fake.baseUrl)

        run(config)

        val uploads = fake.requests.filter { it.isUpload }
        val uploadBytes: Long = config.uploadPlan.first().toLong()
        assertTrue(uploads.all { it.contentLength == uploadBytes && "transfer-encoding" !in it.headers })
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

    private fun burstConfig(baseUrl: String): SpeedTestConfig =
        quickConfig(baseUrl).copy(streams = 2, warmupMillis = 500, measureMillis = 1000, downloadPlan = endless(20_000_000))

    @Test
    fun theWarmupBurstIsNotCounted() {
        val fake = serveABurstThenSlowDownloads()

        val result: SpeedTestResult = run(burstConfig(fake.baseUrl))

        assertTrue("$result", result.downloadMbps > 1.5 && result.downloadMbps < 15)
    }

    // Progress

    private fun progressConfig(baseUrl: String): SpeedTestConfig = quickConfig(baseUrl).copy(progressMillis = 100)

    private fun progressOf(config: SpeedTestConfig): List<SpeedTestProgress> {
        val events = CopyOnWriteArrayList<SpeedTestProgress>()
        runBlocking { CloudflareSpeedTest(config).run { events += it } }
        return events
    }

    @Test
    fun progressFollowsThePhasesInOrderAndStopsWithTheRun() {
        val fake = serve { answerNormally() }
        val events = CopyOnWriteArrayList<SpeedTestProgress>()

        runBlocking { CloudflareSpeedTest(progressConfig(fake.baseUrl)).run { events += it } }
        val countAtTheEnd: Int = events.size
        Thread.sleep(300)

        assertEquals("nothing after the run ends", countAtTheEnd, events.size)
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

    @Test
    fun provisionalRatesIncludeTheBurstAtFirstAndThenSettleOnTheSlowRate() {
        val fake = serveABurstThenSlowDownloads()

        val rates: List<Double> =
            progressOf(burstConfig(fake.baseUrl).copy(progressMillis = 100)).filterIsInstance<SpeedTestProgress.Download>().map { it.mbps }

        // The first sample can still be 0 on a loaded machine that has not connected yet.
        assertTrue("$rates", rates.first { it > 0 } > 15)
        assertTrue("$rates", rates.last() > 1.5 && rates.last() < 15)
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
        val config = progressConfig(fake.baseUrl).copy(readTimeoutMillis = 5000)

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
    fun theLatencyPhaseIsAnnouncedBeforeTheFirstAnswer() {
        assertAnnouncedWhileHeldBack(SpeedTestPhase.LATENCY) { it.isLatency }
    }

    @Test
    fun theDownloadPhaseIsAnnouncedBeforeAnyData() {
        assertAnnouncedWhileHeldBack(SpeedTestPhase.DOWNLOAD) { it.isDownload }
    }

    @Test
    fun theUploadPhaseIsAnnouncedBeforeTheServerAsksForTheBody() {
        assertAnnouncedWhileHeldBack(SpeedTestPhase.UPLOAD) { it.isUpload }
    }

    @Test
    fun eachPhaseLastsItsFixedTime() {
        val fake = serve { answerNormally() }
        val config = quickConfig(fake.baseUrl)
        val phasesMillis: Long = 2 * (config.warmupMillis + config.measureMillis)

        val startNanos: Long = System.nanoTime()
        run(config)
        val elapsedMillis: Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue("took $elapsedMillis ms", elapsedMillis >= phasesMillis - 100 && elapsedMillis < phasesMillis + 3000)
    }

    // Latency

    @Test
    fun pingAndJitterComeFromTheSamplesAfterTheFirst() {
        val latencyCount = AtomicInteger()
        val fake = serve {
            if (request.isLatency) {
                val index: Int = latencyCount.getAndIncrement()
                // The first is slow like a handshake; if it were kept the jitter would be far too high.
                Thread.sleep(if (index == 0) 450L else if (index % 2 == 1) 20L else 80L)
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
        // Lets the client get from sending the request into the blocking read or write.
        Thread.sleep(200)

        val startNanos: Long = System.nanoTime()
        withTimeout(5000) { job.cancelAndJoin() }
        val elapsedMillis: Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue("cancel took $elapsedMillis ms", elapsedMillis < 2000)
        assertNull(result.get())
        assertTrue("${thrown.get()}", thrown.get() is CancellationException)
    }

    private fun awaitCount(expected: Int, counter: AtomicInteger, timeoutMillis: Long) {
        val deadline: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (counter.get() < expected && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals("sockets closed by the client", expected, counter.get())
    }

    @Test
    fun cancellingDuringLatencyStopsPromptlyAndClosesTheSocket() {
        val inPhase = CountDownLatch(1)
        val fake = serve {
            inPhase.countDown()
            awaitClientClose()
        }

        cancelOnceReached(cancelConfig(fake.baseUrl), inPhase)

        awaitCount(1, fake.closedByClient, 8000)
    }

    @Test
    fun cancellingDuringAStalledDownloadStopsPromptlyAndClosesTheSockets() {
        val streams = 3
        val inPhase = CountDownLatch(streams)
        val fake = serve {
            if (!request.isDownload) {
                answerNormally()
            } else {
                sendHead(200, 2_000_000)
                sendBytes(64 * 1024)
                inPhase.countDown()
                awaitClientClose()
            }
        }

        cancelOnceReached(cancelConfig(fake.baseUrl).copy(streams = streams, downloadPlan = endless(2_000_000)), inPhase)

        awaitCount(streams, fake.closedByClient, 8000)
    }

    @Test
    fun cancellingWhileTheServerStopsReadingAnUploadStopsPromptlyAndClosesTheSockets() {
        val streams = 3
        val uploadBytes = 64_000_000
        val inPhase = CountDownLatch(streams)
        val startReading = CountDownLatch(1)
        val discardedBytes = AtomicLong()
        val fake = serve(receiveBufferBytes = 64 * 1024) {
            if (!request.isUpload) {
                answerNormally()
            } else {
                // Without the go-ahead the client would never get to the blocking write.
                sendContinue()
                inPhase.countDown()
                park(startReading)
                discardedBytes.addAndGet(awaitClientClose())
            }
        }

        cancelOnceReached(cancelConfig(fake.baseUrl).copy(streams = streams, uploadPlan = endless(uploadBytes)), inPhase)
        // A close cannot be seen behind unread data, so the server drains only now.
        startReading.countDown()

        awaitCount(streams, fake.closedByClient, 8000)
        assertTrue("uploads were abandoned, not finished", discardedBytes.get() < streams.toLong() * uploadBytes)
    }

    @Test
    fun aConnectionThatOpensAfterTheCancelIsStillClosed() {
        val fake = serve {
            // A body that never comes, too large for the JDK to try draining it: only a close ends this exchange.
            sendHead(200, 2_000_000)
            awaitClientClose()
        }
        // The JDK asks the proxy selector from inside connect, which makes it the one place to hold a connect open.
        val connecting = CountDownLatch(1)
        val finishConnecting = CountDownLatch(1)
        val originalSelector: ProxySelector? = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> {
                connecting.countDown()
                finishConnecting.await(10, TimeUnit.SECONDS)
                return listOf(Proxy.NO_PROXY)
            }

            override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
        })
        try {
            cancelOnceReached(cancelConfig(fake.baseUrl), connecting)
            // Lets the disconnect submitted by the cancel run first, while there is still nothing to close.
            Thread.sleep(200)
            finishConnecting.countDown()

            awaitCount(1, fake.closedByClient, 3000)
        } finally {
            finishConnecting.countDown()
            ProxySelector.setDefault(originalSelector)
        }
    }

    // Configuration

    @Test(expected = IllegalArgumentException::class)
    fun jitterNeedsAtLeastTwoLatencySamples() {
        SpeedTestConfig(latencySamples = 1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aPhaseNeedsAtLeastOneStream() {
        SpeedTestConfig(streams = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun progressNeedsAPositiveInterval() {
        SpeedTestConfig(progressMillis = 0)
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
    fun rateLimitingAnUploadBeforeReadingItsBodyIsReported() {
        val result: SpeedTestResult = run(configWithUploadsAnsweredUnread(429, mapOf("Retry-After" to "17")))

        assertNull(result.uploadMbps)
        assertEquals(SpeedTestError.RateLimited(17), result.cutShort)
    }

    @Test
    fun refusingAnUploadBeforeReadingItsBodyIsReported() {
        assertEquals(SpeedTestError.Refused(403), errorOf(configWithUploadsAnsweredUnread(403)))
    }

    @Test
    fun uploadsThatAllStallMidPhaseAreInterrupted() {
        val firstUploadNanos = AtomicLong()
        val fake = serve(receiveBufferBytes = 64 * 1024) {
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
        val config = quickConfig(fake.baseUrl).copy(warmupMillis = 200, measureMillis = 1500, uploadPlan = endless(64_000_000))

        assertEquals(SpeedTestError.Interrupted, errorOf(config))
    }

    @Test
    fun aClosedPortIsNoNetwork() {
        val closedPort: Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig("http://127.0.0.1:$closedPort")))
    }

    @Test
    fun aTlsFailureOnTheFirstSampleIsNoNetwork() {
        val fake = serve { answerNormally() }

        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig("https://127.0.0.1:${fake.port}")))
    }

    @Test
    fun aForbiddenAnswerIsRefusedWithItsStatus() {
        val fake = serve { respond(403) }

        assertEquals(SpeedTestError.Refused(403), errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun aRedirectIsRefusedAndNotFollowed() {
        val fake = serve {
            if (request.path.startsWith("/elsewhere")) respond(200) else respond(302, mapOf("Location" to "/elsewhere"))
        }

        assertEquals(SpeedTestError.Refused(302), errorOf(quickConfig(fake.baseUrl)))
        assertTrue(fake.requests.none { it.path.startsWith("/elsewhere") })
    }

    @Test
    fun aRefusalDuringDownloadFailsTheTest() {
        val fake = serve { if (request.isDownload) respond(403) else answerNormally() }

        assertEquals(SpeedTestError.Refused(403), errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun aRefusalDuringUploadFailsTheTest() {
        val fake = serve { if (request.isUpload) respond(503) else answerNormally() }

        assertEquals(SpeedTestError.Refused(503), errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun rateLimitingCarriesRetryAfterSecondsAndIsNotRetried() {
        val fake = serve { respond(429, mapOf("Retry-After" to "17")) }

        assertEquals(SpeedTestError.RateLimited(17), errorOf(quickConfig(fake.baseUrl)))
        assertEquals(1, fake.requests.size)
    }

    @Test
    fun rateLimitingWithoutRetryAfterHasNoWait() {
        val fake = serve { respond(429) }

        assertEquals(SpeedTestError.RateLimited(null), errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun aRetryAfterDateIsIgnored() {
        val fake = serve { respond(429, mapOf("Retry-After" to "Wed, 21 Oct 2026 07:28:00 GMT")) }

        assertEquals(SpeedTestError.RateLimited(null), errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun aLatencySampleThatTimesOutAfterTheServerAnsweredIsInterrupted() {
        val latencyCount = AtomicInteger()
        val fake = serve { if (latencyCount.getAndIncrement() < 2) answerNormally() else awaitClientClose() }

        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(fake.baseUrl)))
    }

    private fun FakeSpeedServer.Exchange.dropMidDownload() {
        sendHead(200, request.downloadSize.toLong())
        sendBytes(1000)
        halfClose()
        drop()
    }

    @Test
    fun downloadsThatKeepDroppingMidBodyAreInterrupted() {
        val fake = serve { if (request.isDownload) dropMidDownload() else answerNormally() }

        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun oneDroppedDownloadIsTolerated() {
        val downloadCount = AtomicInteger()
        val fake = serve {
            if (request.isDownload && downloadCount.getAndIncrement() == 0) dropMidDownload() else answerNormally()
        }

        val result: SpeedTestResult = run(quickConfig(fake.baseUrl))

        assertTrue("$result", result.downloadMbps > 0)
    }

    @Test
    fun uploadsThatKeepDroppingMidBodyAreInterrupted() {
        val fake = serve {
            if (request.isUpload) {
                readBody(limit = 1000)
                drop()
            } else {
                answerNormally()
            }
        }

        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(fake.baseUrl).copy(uploadPlan = endless(4_000_000))))
    }

    @Test
    fun aStalledDownloadIsInterrupted() {
        val fake = serve {
            if (!request.isDownload) {
                answerNormally()
            } else {
                sendHead(200, request.downloadSize.toLong())
                sendBytes(1000)
                awaitClientClose()
            }
        }

        assertEquals(SpeedTestError.Interrupted, errorOf(quickConfig(fake.baseUrl)))
    }

    @Test
    fun oneStalledStreamFailsThePhaseWhileTheOthersFlow() {
        val downloadCount = AtomicInteger()
        val fake = serve {
            // Only the first request stalls, so a retry would succeed and wrongly hide the stall.
            if (request.isDownload && downloadCount.getAndIncrement() == 0) {
                sendHead(200, request.downloadSize.toLong())
                sendBytes(1000)
                awaitClientClose()
            } else {
                answerNormally()
            }
        }
        val config = quickConfig(fake.baseUrl).copy(warmupMillis = 200, measureMillis = 1500)

        assertEquals(SpeedTestError.Interrupted, errorOf(config))
    }
}
