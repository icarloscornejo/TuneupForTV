package com.prototype.tuneupfortv

import com.prototype.tuneupfortv.FakeNdt7Server.Companion.BINARY
import com.prototype.tuneupfortv.FakeNdt7Server.Companion.CONTINUATION
import com.prototype.tuneupfortv.FakeNdt7Server.Companion.PING
import com.prototype.tuneupfortv.FakeNdt7Server.Companion.PONG
import com.prototype.tuneupfortv.FakeNdt7Server.Companion.TEXT
import com.prototype.tuneupfortv.FakeNdt7Server.Companion.measurement
import com.prototype.tuneupfortv.speedtest.Ndt7Config
import com.prototype.tuneupfortv.speedtest.Ndt7SpeedTest
import com.prototype.tuneupfortv.speedtest.SpeedTestBackendId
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

/** The NDT7 engine against a fake Locate and NDT7 server on the loopback interface, never the real network. */
class Ndt7SpeedTestTest {
    @get:Rule
    val overallTimeout: Timeout = Timeout.seconds(30)

    private val servers: MutableList<FakeNdt7Server> = mutableListOf()

    @After
    fun closeTheServers() {
        servers.forEach { it.close() }
    }

    private fun serve(receiveBufferBytes: Int? = null, handler: FakeNdt7Server.Connection.() -> Unit): FakeNdt7Server =
        FakeNdt7Server(receiveBufferBytes, handler).also { servers += it }

    /** A server that is healthy everywhere the given handlers do not say otherwise. */
    private fun serveWith(
        receiveBufferBytes: Int? = null,
        locate: FakeNdt7Server.Connection.() -> Unit = { answerLocate() },
        download: FakeNdt7Server.Connection.() -> Unit = { download() },
        upload: FakeNdt7Server.Connection.() -> Unit = { upload() },
    ): FakeNdt7Server = serve(receiveBufferBytes) {
        when {
            isLocate -> locate()
            // Passing the connection picks these parameters over the Connection members of the same name.
            isDownload -> download(this)
            else -> upload(this)
        }
    }

    private fun quickConfig(locateUrl: String): Ndt7Config = Ndt7Config(
        locateUrl = locateUrl,
        connectTimeoutMillis = 2000,
        readTimeoutMillis = 500,
        durationMillis = 700,
        maxDurationMillis = 1500,
        progressMillis = 100,
    )

    private fun run(
        fake: FakeNdt7Server,
        config: Ndt7Config = quickConfig(fake.locateUrl),
        onProgress: (SpeedTestProgress) -> Unit = {},
    ): SpeedTestResult = runBlocking { Ndt7SpeedTest(config).run(onProgress) }

    private fun errorOf(config: Ndt7Config): SpeedTestError {
        try {
            val result: SpeedTestResult = runBlocking { Ndt7SpeedTest(config).run() }
            throw AssertionError("expected a SpeedTestException, got $result")
        } catch (failure: SpeedTestException) {
            return failure.error
        }
    }

    private fun errorOf(fake: FakeNdt7Server): SpeedTestError = errorOf(quickConfig(fake.locateUrl))

    // The healthy run

    @Test
    fun downloadAndUploadAreMeasuredWithTheServersTcpInfoAndProgressFollowsThePhases() {
        val fake = serveWith()
        val events = CopyOnWriteArrayList<SpeedTestProgress>()

        val result: SpeedTestResult = run(fake) { events += it }

        assertEquals(SpeedTestBackendId.MLAB, Ndt7SpeedTest().id)
        // Microseconds to milliseconds, and the last message wins.
        assertEquals(12.0, result.pingMillis!!, 0.0001)
        assertEquals(3.0, result.jitterMillis!!, 0.0001)
        // 1 000 000 bytes in 1 000 000 microseconds.
        assertEquals(8.0, result.uploadMbps!!, 0.0001)
        assertTrue("$result", result.downloadMbps > 0.5 && result.downloadMbps < 20)
        assertEquals(
            listOf(
                "/v2/nearest/ndt/ndt7?client_name=tuneup-for-tv",
                "/ndt/v7/download?access_token=secret-download",
                "/ndt/v7/upload?access_token=secret-upload",
            ),
            fake.requests.map { it.path },
        )
        assertTrue(fake.requests.all { it.headers["user-agent"] == "TuneupForTV" })
        assertTrue(fake.requests.drop(1).all { it.headers["sec-websocket-protocol"] == FakeNdt7Server.SUBPROTOCOL })
        assertEquals(0, fake.unmaskedFrames.get())
        assertTrue("${fake.uploadedMessageSizes.distinct()}", fake.uploadedMessageSizes.first() == 8192)
        assertTrue(fake.uploadedMessageSizes.all { it in 8192..(1 shl 20) })

        assertEquals(
            listOf(SpeedTestPhase.DOWNLOAD, SpeedTestPhase.UPLOAD),
            events.filterIsInstance<SpeedTestProgress.Started>().map { it.phase },
        )
        val uploadStart: Int = events.indexOf(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        assertTrue("$events", events.indices.all { events[it] !is SpeedTestProgress.Download || it < uploadStart })
        assertTrue("$events", events.indices.all { events[it] !is SpeedTestProgress.Upload || it > uploadStart })
        assertTrue("$events", events.filterIsInstance<SpeedTestProgress.Download>().any { it.mbps > 0 })
        assertTrue("$events", events.filterIsInstance<SpeedTestProgress.Upload>().any { it.mbps > 0 })
        assertTrue("$events", SpeedTestProgress.Latency(15.0, 4.0) in events)
    }

    @Test
    fun aPingIsAnsweredWithItsPayloadAndFragmentedMessagesAreReassembled() {
        val pong = AtomicReference<String?>()
        val text: ByteArray = measurement(minRtt = 7_000, rttVar = 1_000).toByteArray()
        val fake = serveWith(
            download = {
                upgrade()
                sendFrame(PING, "alive?".toByteArray())
                val reply = readFrame()
                if (reply?.opcode == PONG) pong.set(String(reply.payload))
                repeat(30) {
                    sendFrame(BINARY, ByteArray(4096), fin = false)
                    sendFrame(PING, ByteArray(0))
                    sendFrame(CONTINUATION, ByteArray(4096))
                    pause(22)
                }
                sendFrame(TEXT, text.copyOfRange(0, 10), fin = false)
                sendFrame(CONTINUATION, text.copyOfRange(10, text.size))
                sendClose(null)
                awaitClientClose()
            },
            upload = { upload(measurement = null) },
        )

        val result: SpeedTestResult = run(fake)

        assertEquals("alive?", pong.get())
        assertEquals(7.0, result.pingMillis!!, 0.0001)
        assertEquals(1.0, result.jitterMillis!!, 0.0001)
    }

    @Test
    fun aMeasurementWithOnlyRttVarGivesJitterWithoutPing() {
        val onlyJitter: String = measurement(rttVar = 2_000)
        val fake = serveWith(download = { download(measurement = onlyJitter) }, upload = { upload(measurement = onlyJitter) })
        val events = CopyOnWriteArrayList<SpeedTestProgress>()

        val result: SpeedTestResult = run(fake) { events += it }

        assertNull(result.pingMillis)
        assertEquals(2.0, result.jitterMillis!!, 0.0001)
        assertTrue("$events", SpeedTestProgress.Latency(null, 2.0) in events)
    }

    @Test
    fun anUploadToAServerThatSaysNothingStillSucceedsAndADownloadThatNeverEndsIsStoppedAtTheMaximum() {
        val silentUpload = serveWith(upload = {
            upgrade()
            while (readFrame() != null) pause(2)
        })
        val result: SpeedTestResult = run(silentUpload)
        assertTrue("$result", result.uploadMbps!! > 0)
        assertEquals(15.0, result.pingMillis!!, 0.0001)

        val endless = serveWith(download = {
            upgrade()
            stream(20_000)
        })
        val capped: SpeedTestResult = run(endless)
        assertTrue("$capped", capped.downloadMbps > 0)
    }

    // Locate

    @Test
    fun aLocateThatGivesNoServerNoJsonOrNoUsablePairIsRefusedOrInterruptedAndARateLimitCarriesItsWait() {
        assertEquals(SpeedTestError.Refused(204), errorOf(serveWith(locate = { respond(204) })))
        assertEquals(
            SpeedTestError.RateLimited(17),
            errorOf(serveWith(locate = { respond(429, extraHeaders = mapOf("Retry-After" to "17")) })),
        )
        assertEquals(SpeedTestError.Interrupted, errorOf(serveWith(locate = { respond(200, "<html>") })))
        val noPair = "{\"results\":[{\"urls\":{\"ws:///ndt/v7/download\":\"ws://127.0.0.1:1/ndt/v7/download\"}}]}"
        assertEquals(SpeedTestError.Interrupted, errorOf(serveWith(locate = { respond(200, noPair) })))
    }

    @Test
    fun aClosedPortAnUnfinishedLocateBodyAndAnOpeningThatNeverCompletesAreNoNetwork() {
        val closedPort: Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig("http://127.0.0.1:$closedPort/v2/nearest/ndt/ndt7")))

        // Bytes keep coming, so no read ever times out: only the caller's bound ends it.
        val dripping = serveWith(locate = {
            sendRaw("HTTP/1.1 200 OK\r\nContent-Length: 100000\r\n\r\n".toByteArray())
            while (true) {
                sendRaw(" ".toByteArray())
                pause(50)
            }
        })
        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig(dripping.locateUrl).copy(connectTimeoutMillis = 600)))

        val neverOpens = serveWith(download = { awaitClientClose() })
        assertEquals(SpeedTestError.NoNetwork, errorOf(quickConfig(neverOpens.locateUrl).copy(connectTimeoutMillis = 500)))
    }

    // Opening

    @Test
    fun aRefusedUpgradeCarriesItsStatusAWrongAcceptKeyOrSubprotocolIsInterruptedAndARefusedUploadFailsTheTest() {
        assertEquals(SpeedTestError.Refused(403), errorOf(serveWith(download = { respond(403) })))
        val wrongKey = serveWith(download = {
            upgrade(accept = "bm90IHRoZSBrZXk=")
            stream(700)
            sendClose()
        })
        assertEquals(SpeedTestError.Interrupted, errorOf(wrongKey))
        val wrongProtocol = serveWith(download = {
            upgrade(protocol = "chat")
            stream(700)
            sendClose()
        })
        assertEquals(SpeedTestError.Interrupted, errorOf(wrongProtocol))
        assertEquals(SpeedTestError.Refused(503), errorOf(serveWith(upload = { respond(503) })))
    }

    @Test
    fun aRefusedCandidateIsFollowedByTheNextOneForBothPhasesAndWhenEveryCandidateFailsTheLastErrorIsReported() {
        val fake = serveWith(
            locate = { answerLocate("/busy", "/free") },
            download = { if (path.startsWith("/busy")) respond(503) else download() },
        )

        run(fake)

        assertEquals(
            listOf("/busy/ndt/v7/download", "/free/ndt/v7/download", "/free/ndt/v7/upload"),
            fake.requests.drop(1).map { it.path.substringBefore('?') },
        )

        val allFail = serveWith(
            locate = { answerLocate("/first", "/second") },
            download = { respond(if (path.startsWith("/first")) 503 else 403) },
        )
        assertEquals(SpeedTestError.Refused(403), errorOf(allFail))
    }

    // The end of a phase

    @Test
    fun aDownloadThatEndsBadlyIsInterrupted() {
        val onlyText = serveWith(download = {
            upgrade()
            repeat(35) {
                sendText(measurement(minRtt = 1_000))
                pause(20)
            }
            sendClose()
            awaitClientClose()
        })
        assertEquals("only text", SpeedTestError.Interrupted, errorOf(onlyText))

        val errorClose = serveWith(download = {
            upgrade()
            stream(700)
            sendClose(1011)
            awaitClientClose()
        })
        assertEquals("an error close", SpeedTestError.Interrupted, errorOf(errorClose))

        val earlyClose = serveWith(download = {
            upgrade()
            stream(150)
            sendClose(1001)
            awaitClientClose()
        })
        assertEquals("a close that is too early", SpeedTestError.Interrupted, errorOf(earlyClose))

        val stall = serveWith(download = {
            upgrade()
            stream(200)
            awaitClientClose()
        })
        assertEquals("a burst, then a stall", SpeedTestError.Interrupted, errorOf(stall))

        val oversized = serveWith(download = {
            upgrade()
            // A binary frame declaring 2^40 bytes, then data that would otherwise count as its payload.
            sendRaw(byteArrayOf(0x82.toByte(), 127, 0, 0, 1, 0, 0, 0, 0, 0))
            repeat(35) {
                sendRaw(ByteArray(8192))
                pause(20)
            }
        })
        assertEquals("an oversized message", SpeedTestError.Interrupted, errorOf(oversized))
    }

    @Test
    fun anUploadThatEndsBadlyIsInterrupted() {
        val stopsReading = serveWith(receiveBufferBytes = 64 * 1024, upload = {
            upgrade()
            park()
        })
        assertEquals("a server that stops reading", SpeedTestError.Interrupted, errorOf(stopsReading))
        assertEquals("an error close answering ours", SpeedTestError.Interrupted, errorOf(serveWith(upload = { upload(closeCode = 1011) })))
    }

    // Cancellation

    /** Cancels once [reached] opens and checks that the run ends quickly, closing its socket. */
    private fun cancelOnceReached(fake: FakeNdt7Server, reached: CountDownLatch) = runBlocking {
        val result = AtomicReference<SpeedTestResult?>()
        val thrown = AtomicReference<Throwable?>()
        val config: Ndt7Config = quickConfig(fake.locateUrl).copy(connectTimeoutMillis = 8000, readTimeoutMillis = 5000)
        val job = launch(Dispatchers.Default) {
            try {
                result.set(Ndt7SpeedTest(config).run())
            } catch (failure: Throwable) {
                thrown.set(failure)
                throw failure
            }
        }
        assertTrue("never reached: ${thrown.get()}", reached.await(10, TimeUnit.SECONDS))

        withTimeout(1000) { job.cancelAndJoin() }

        assertNull(result.get())
        assertTrue("${thrown.get()}", thrown.get() is CancellationException)
    }

    @Test
    fun cancellingDuringLocateOrUploadStopsPromptlyAndClosesTheSocket() {
        val locating = CountDownLatch(1)
        val duringLocate = serve {
            locating.countDown()
            awaitClientClose()
        }
        cancelOnceReached(duringLocate, locating)
        assertTrue("the locate socket was not closed", duringLocate.awaitClosedByClient(1, 3000))

        val uploading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val duringUpload = serveWith(upload = {
            upgrade()
            readFrame()
            uploading.countDown()
            while (readFrame() != null) pause(2)
            closed.countDown()
        })
        cancelOnceReached(duringUpload, uploading)
        assertTrue("the upload socket was not closed", closed.await(3, TimeUnit.SECONDS))
    }
}
