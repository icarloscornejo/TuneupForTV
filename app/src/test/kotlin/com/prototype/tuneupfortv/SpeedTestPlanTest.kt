package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.speedtest.CloudflareSpeedTest
import com.prototype.tuneupfortv.speedtest.SpeedTestConfig
import com.prototype.tuneupfortv.speedtest.SpeedTestError
import com.prototype.tuneupfortv.speedtest.SpeedTestException
import com.prototype.tuneupfortv.speedtest.SpeedTestResult
import com.prototype.tuneupfortv.speedtest.Wait
import com.prototype.tuneupfortv.speedtest.WaitUnit
import com.prototype.tuneupfortv.speedtest.waitFor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** The request plan, the partial result and the wait after a 429, against the fake server. */
class SpeedTestPlanTest {
    @get:Rule
    val overallTimeout: Timeout = Timeout.seconds(30)

    private val servers = mutableListOf<FakeSpeedServer>()

    @After
    fun closeTheServers() {
        servers.forEach { it.close() }
    }

    private fun serve(handler: FakeSpeedServer.Exchange.() -> Unit): FakeSpeedServer = FakeSpeedServer(null, handler).also { servers += it }

    private fun config(baseUrl: String): SpeedTestConfig = SpeedTestConfig(
        baseUrl = baseUrl,
        streams = 2,
        warmupMillis = 100,
        measureMillis = 4000,
        latencySamples = 2,
        connectTimeoutMillis = 2000,
        readTimeoutMillis = 1000,
        downloadPlan = listOf(50_000, 50_000, 100_000, 100_000, 200_000, 200_000),
        uploadPlan = listOf(50_000, 100_000),
        minWindowMillis = 100,
        minPeakMillis = 20,
        minPartialMillis = 300,
        progressMillis = 100,
    )

    private fun run(config: SpeedTestConfig): SpeedTestResult = runBlocking { CloudflareSpeedTest(config).run() }

    @Test
    fun theDefaultPlanBoundsRequestsAndBytesAndTheWaitIsShownInMinutesOrHoursRoundedUp() {
        val config = SpeedTestConfig()
        val megabyte = 1_000_000

        assertEquals(listOf(1, 1, 1, 1, 10, 10, 10, 10, 25, 25, 25, 25) + List(8) { 50 }, config.downloadPlan.map { it / megabyte })
        assertEquals(listOf(1, 1, 1, 1, 10, 10, 10, 10, 25, 25, 25, 25), config.uploadPlan.map { it / megabyte })
        assertEquals(4, config.streams)
        assertEquals(8, config.latencySamples)
        // Cloudflare answers 403 from 100 MB on.
        assertTrue(config.downloadPlan.all { it < 100 * megabyte })

        for (seconds in listOf(null, -1L, 0L)) assertNull("$seconds", waitFor(seconds))
        val expected: Map<Long, Wait> = mapOf(
            1L to Wait(1, WaitUnit.MINUTES),
            59L to Wait(1, WaitUnit.MINUTES),
            60L to Wait(1, WaitUnit.MINUTES),
            2356L to Wait(40, WaitUnit.MINUTES),
            3540L to Wait(59, WaitUnit.MINUTES),
            3541L to Wait(1, WaitUnit.HOURS),
            3600L to Wait(1, WaitUnit.HOURS),
            3601L to Wait(2, WaitUnit.HOURS),
        )
        expected.forEach { (seconds, wait) -> assertEquals("$seconds", wait, waitFor(seconds)) }
    }

    @Test
    fun onlyThePlannedRequestsAreSentInPlanOrderParallelStreamsShareOnePlanAndThePhaseEndsWithThem() {
        val fake = serve { answerNormally() }
        val config = config(fake.baseUrl).copy(streams = 1)

        val startNanos: Long = System.nanoTime()
        run(config)
        val elapsedMillis: Long = (System.nanoTime() - startNanos) / 1_000_000

        assertEquals(config.downloadPlan, fake.requests.filter { it.isDownload }.map { it.downloadSize })
        assertEquals(config.uploadPlan.map { it.toLong() }, fake.requests.filter { it.isUpload }.map { it.contentLength })
        assertTrue("an empty plan ends its phase, took $elapsedMillis ms", elapsedMillis < config.measureMillis)

        val shared = serve { answerNormally() }
        val parallel = config(shared.baseUrl)
        run(parallel)
        assertTrue(shared.requests.count { it.isDownload } <= parallel.downloadPlan.size)
        assertTrue(shared.requests.count { it.isUpload } <= parallel.uploadPlan.size)
    }

    @Test
    fun everySizeGetsItsOwnRateEvenWhenItsRequestsNeverFinishOrOnlyTheServerAnswerCountsForAnUpload() {
        val fake = serve { answerNormally() }
        val result: SpeedTestResult = run(config(fake.baseUrl))
        assertEquals(listOf(50_000, 100_000, 200_000), result.downloadSizes.map { it.bytes })
        assertEquals(listOf(50_000, 100_000), result.uploadSizes.map { it.bytes })
        assertTrue("$result", (result.downloadSizes + result.uploadSizes).all { it.mbps > 0 && it.mbps < 5000 })
        assertNull(result.cutShort)

        // A plan that ends inside the warmup still gives a rate.
        val warm: SpeedTestResult = run(config(fake.baseUrl).copy(warmupMillis = 3000))
        assertTrue("$warm", warm.downloadMbps > 0 && warm.uploadMbps!! > 0)

        val stuck = serve {
            if (request.isDownload && request.downloadSize == 5_000_000) {
                sendHead(200, request.downloadSize.toLong())
                sendBody(request.downloadSize, chunkBytes = 4 * 1024) { 20L }
            } else {
                answerNormally()
            }
        }
        val unfinished: SpeedTestResult =
            run(config(stuck.baseUrl).copy(measureMillis = 1200, downloadPlan = listOf(50_000, 5_000_000, 5_000_000, 5_000_000)))
        assertEquals(listOf(50_000, 5_000_000), unfinished.downloadSizes.map { it.bytes })

        val slowAnswer = serve {
            if (request.isUpload) {
                readBody()
                pause(300)
                sendHead(200, 0)
            } else {
                answerNormally()
            }
        }
        val rated: SpeedTestResult = run(config(slowAnswer.baseUrl).copy(streams = 1, uploadPlan = listOf(100_000, 100_000)))
        // 100 000 bytes take at least 300 ms to be answered: under 2.7 Mbps.
        assertTrue("$rated", rated.uploadSizes.single().mbps < 4)
    }

    /** Answers [served] downloads slowly and refuses every one after them. */
    private fun limitingAfter(served: Int): FakeSpeedServer {
        val downloads = AtomicInteger()
        return serve {
            if (request.isDownload && downloads.getAndIncrement() >= served) {
                respond(429, mapOf("Retry-After" to "3600"))
            } else if (request.isDownload) {
                sendHead(200, request.downloadSize.toLong())
                sendBody(request.downloadSize, chunkBytes = 8 * 1024) { 20L }
            } else {
                answerNormally()
            }
        }
    }

    @Test
    fun aLimitKeepsWhatWasMeasuredOnceThereAreEnoughSamplesAndIsAFailureBeforeThat() {
        val after = limitingAfter(10)
        val result: SpeedTestResult = run(config(after.baseUrl).copy(downloadPlan = List(40) { 100_000 }))
        assertTrue("$result", result.downloadMbps > 0)
        assertNull(result.uploadMbps)
        assertEquals(SpeedTestError.RateLimited(3600), result.cutShort)
        assertTrue(after.requests.none { it.isUpload })

        val before = limitingAfter(0)
        val failure: Throwable? = runCatching { run(config(before.baseUrl)) }.exceptionOrNull()
        assertEquals(SpeedTestError.RateLimited(3600), (failure as SpeedTestException).error)

        val upload = serve { if (request.isUpload) respond(429) else answerNormally() }
        val kept: SpeedTestResult = run(config(upload.baseUrl))
        assertTrue("$kept", kept.downloadMbps > 0)
        assertNull(kept.uploadMbps)
        assertNotNull(kept.cutShort)
    }
}
