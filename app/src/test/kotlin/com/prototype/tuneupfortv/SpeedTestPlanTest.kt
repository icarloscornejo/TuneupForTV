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

    private var server: FakeSpeedServer? = null

    @After
    fun closeTheServer() {
        server?.close()
    }

    private fun serve(handler: FakeSpeedServer.Exchange.() -> Unit): FakeSpeedServer = FakeSpeedServer(null, handler).also { server = it }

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

    // Request plan

    @Test
    fun theDefaultPlanBoundsRequestsAndBytes() {
        val config = SpeedTestConfig()
        val megabyte = 1_000_000

        assertEquals(listOf(1, 1, 1, 1, 10, 10, 10, 10, 25, 25, 25, 25) + List(8) { 50 }, config.downloadPlan.map { it / megabyte })
        assertEquals(listOf(1, 1, 1, 1, 10, 10, 10, 10, 25, 25, 25, 25), config.uploadPlan.map { it / megabyte })
        assertEquals(4, config.streams)
        assertEquals(8, config.latencySamples)
        // Cloudflare answers 403 from 100 MB on.
        assertTrue(config.downloadPlan.all { it < 100 * megabyte })
    }

    @Test
    fun onlyThePlannedRequestsAreSentInPlanOrderAndThePhaseEndsWithThem() {
        val fake = serve { answerNormally() }
        val config = config(fake.baseUrl).copy(streams = 1)

        val startNanos: Long = System.nanoTime()
        run(config)
        val elapsedMillis: Long = (System.nanoTime() - startNanos) / 1_000_000

        assertEquals(config.downloadPlan, fake.requests.filter { it.isDownload }.map { it.downloadSize })
        assertEquals(config.uploadPlan.map { it.toLong() }, fake.requests.filter { it.isUpload }.map { it.contentLength })
        assertTrue("an empty plan ends its phase, took $elapsedMillis ms", elapsedMillis < config.measureMillis)
    }

    @Test
    fun parallelStreamsShareOnePlan() {
        val fake = serve { answerNormally() }
        val config = config(fake.baseUrl)

        run(config)

        assertTrue(fake.requests.count { it.isDownload } <= config.downloadPlan.size)
        assertTrue(fake.requests.count { it.isUpload } <= config.uploadPlan.size)
    }

    @Test
    fun everySizeGetsItsOwnRate() {
        val fake = serve { answerNormally() }

        val result: SpeedTestResult = run(config(fake.baseUrl))

        assertEquals(listOf(50_000, 100_000, 200_000), result.downloadSizes.map { it.bytes })
        assertEquals(listOf(50_000, 100_000), result.uploadSizes.map { it.bytes })
        assertTrue("$result", (result.downloadSizes + result.uploadSizes).all { it.mbps > 0 && it.mbps < 5000 })
        assertNull(result.cutShort)
    }

    @Test
    fun aPlanThatEndsInsideTheWarmupStillGivesARate() {
        val fake = serve { answerNormally() }

        val result: SpeedTestResult = run(config(fake.baseUrl).copy(warmupMillis = 3000))

        assertTrue("$result", result.downloadMbps > 0 && result.uploadMbps!! > 0)
    }

    @Test
    fun aSizeWhoseRequestsNeverFinishIsStillListed() {
        val fake = serve {
            if (request.isDownload && request.downloadSize == 5_000_000) {
                sendHead(200, request.downloadSize.toLong())
                sendBody(request.downloadSize, chunkBytes = 4 * 1024) { 20L }
            } else {
                answerNormally()
            }
        }
        val config = config(fake.baseUrl).copy(measureMillis = 1200, downloadPlan = listOf(50_000, 5_000_000, 5_000_000, 5_000_000))

        val result: SpeedTestResult = run(config)

        assertEquals(listOf(50_000, 5_000_000), result.downloadSizes.map { it.bytes })
    }

    @Test
    fun anUploadSizeIsRatedByWhatTheServerAnsweredNotByWhatWasOnlyWritten() {
        val fake = serve {
            if (request.isUpload) {
                readBody()
                Thread.sleep(300)
                sendHead(200, 0)
            } else {
                answerNormally()
            }
        }

        val result: SpeedTestResult = run(config(fake.baseUrl).copy(streams = 1, uploadPlan = listOf(100_000, 100_000)))

        // 100 000 bytes take at least 300 ms to be answered: under 2.7 Mbps.
        assertTrue("$result", result.uploadSizes.single().mbps < 4)
    }

    // Partial result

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
    fun aLimitAfterEnoughSamplesKeepsWhatWasMeasuredAndSkipsTheUpload() {
        val fake = limitingAfter(10)

        val result: SpeedTestResult = run(config(fake.baseUrl).copy(downloadPlan = List(40) { 100_000 }))

        assertTrue("$result", result.downloadMbps > 0)
        assertNull(result.uploadMbps)
        assertEquals(SpeedTestError.RateLimited(3600), result.cutShort)
        assertTrue(fake.requests.none { it.isUpload })
    }

    @Test
    fun aLimitBeforeAnythingUsableIsAFailure() {
        val fake = limitingAfter(0)

        val failure: Throwable? = runCatching { run(config(fake.baseUrl)) }.exceptionOrNull()

        assertEquals(SpeedTestError.RateLimited(3600), (failure as SpeedTestException).error)
    }

    @Test
    fun aLimitInTheUploadKeepsTheDownload() {
        val fake = serve { if (request.isUpload) respond(429) else answerNormally() }

        val result: SpeedTestResult = run(config(fake.baseUrl))

        assertTrue("$result", result.downloadMbps > 0)
        assertNull(result.uploadMbps)
        assertNotNull(result.cutShort)
    }

    // Wait

    @Test
    fun theWaitIsShownInMinutesOrHoursRoundedUp() {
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
}
