package com.prototype.tuneupfortv.speedtest

import java.io.IOException
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val BUFFER_BYTES = 64 * 1024
private const val MAX_CONSECUTIVE_FAILURES = 3

/** Measures ping, jitter, download and upload against Cloudflare's speed test endpoints. */
class CloudflareSpeedTest(private val config: SpeedTestConfig = SpeedTestConfig()) {
    private val executor: Executor = Dispatchers.IO.asExecutor()

    /** @throws SpeedTestException when the test cannot complete. */
    suspend fun run(): SpeedTestResult = withContext(Dispatchers.IO) {
        val latencies: List<Double> = measureLatencies()
        val sorted: List<Double> = latencies.sorted()
        SpeedTestResult(
            pingMillis = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2,
            jitterMillis = latencies.zipWithNext { previous, next -> abs(next - previous) }.average(),
            downloadMbps = measureThroughput(::download),
            uploadMbps = measureThroughput(::upload),
        )
    }

    private suspend fun measureLatencies(): List<Double> {
        // One extra sample, because the first also pays for the handshake.
        val samples: List<Double> = List(config.latencySamples + 1) { index ->
            try {
                request("/__down?bytes=0") { connection, isActive ->
                    val startNanos: Long = System.nanoTime()
                    checkStatus(connection)
                    val millis: Double = (System.nanoTime() - startNanos) / 1e6
                    // Draining the body lets the next sample reuse the connection.
                    drain(connection, isActive)
                    millis
                }
            } catch (failure: IOException) {
                val error = if (index == 0) SpeedTestError.NoNetwork else SpeedTestError.Interrupted
                throw SpeedTestException(error, failure)
            }
        }
        return samples.drop(1)
    }

    private suspend fun measureThroughput(transfer: suspend (AtomicLong) -> Unit): Double = coroutineScope {
        val transferredBytes = AtomicLong()
        val streams = List(config.streams) {
            launch { repeatTransfer { transfer(transferredBytes) } }
        }
        delay(config.warmupMillis)
        val startBytes: Long = transferredBytes.get()
        val startNanos: Long = System.nanoTime()
        // A blocked upload write never times out, so a stall of every stream only shows as a counter that stopped.
        val stallWindowMillis: Long = minOf(config.readTimeoutMillis.toLong(), config.measureMillis)
        delay(config.measureMillis - stallWindowMillis)
        val bytesBeforeStallWindow: Long = transferredBytes.get()
        delay(stallWindowMillis)
        val endBytes: Long = transferredBytes.get()
        val elapsedNanos: Long = System.nanoTime() - startNanos
        streams.forEach { it.cancel() }
        if (endBytes == bytesBeforeStallWindow) throw SpeedTestException(SpeedTestError.Interrupted)
        val measuredBytes: Long = endBytes - startBytes
        // bits per nanosecond is Gbps, hence the factor to Mbps.
        measuredBytes * 8.0 * 1000 / elapsedNanos
    }

    /** One stream: back to back requests until the phase cancels it. */
    private suspend fun repeatTransfer(transfer: suspend () -> Unit) {
        var consecutiveFailures = 0
        while (true) {
            try {
                transfer()
                consecutiveFailures = 0
            } catch (failure: SocketTimeoutException) {
                // A stall already cost a whole read timeout; retrying would report a silently low number.
                throw SpeedTestException(SpeedTestError.Interrupted, failure)
            } catch (failure: IOException) {
                if (++consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
                    throw SpeedTestException(SpeedTestError.Interrupted, failure)
                }
            }
        }
    }

    private suspend fun download(transferredBytes: AtomicLong) {
        request("/__down?bytes=${config.downloadBytes}") { connection, isActive ->
            checkStatus(connection)
            drain(connection, isActive) { transferredBytes.addAndGet(it.toLong()) }
        }
    }

    private suspend fun upload(transferredBytes: AtomicLong) {
        request("/__up") { connection, isActive ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            // Without a fixed length the whole body would be buffered and counted before it is sent.
            connection.setFixedLengthStreamingMode(config.uploadBytes)
            // A server that refuses can then answer before the body; otherwise its answer is lost to a reset.
            connection.setRequestProperty("Expect", "100-continue")
            val buffer = ByteArray(BUFFER_BYTES)
            if (!isActive()) return@request
            val output = try {
                connection.outputStream
            } catch (failure: IOException) {
                // Any answer other than "100 Continue" surfaces here; its status says why.
                checkStatus(connection)
                throw failure
            }
            var remaining: Int = config.uploadBytes
            while (remaining > 0) {
                // Not closed on cancel: closing a short body throws, and disconnect() already handles it.
                if (!isActive()) return@request
                val count: Int = minOf(remaining, buffer.size)
                output.write(buffer, 0, count)
                transferredBytes.addAndGet(count.toLong())
                remaining -= count
            }
            output.close()
            checkStatus(connection)
            drain(connection, isActive)
        }
    }

    private fun checkStatus(connection: HttpURLConnection) {
        val status: Int = try {
            connection.responseCode
        } catch (failure: HttpRetryException) {
            // A streamed body cannot be replayed, so some statuses (401) arrive as this exception.
            failure.responseCode()
        }
        if (status in 200..299) return
        if (status < 0) throw IOException("not an HTTP response")
        connection.errorStream?.close()
        throw SpeedTestException(
            if (status == 429) {
                SpeedTestError.RateLimited(connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull())
            } else {
                SpeedTestError.Refused(status)
            },
        )
    }

    private fun drain(connection: HttpURLConnection, isActive: () -> Boolean, onBytes: (Int) -> Unit = {}) {
        val expectedBytes: Long = connection.contentLengthLong
        val input = connection.inputStream
        val buffer = ByteArray(BUFFER_BYTES)
        var receivedBytes = 0L
        while (true) {
            // Not closed on cancel: closing may try to read the rest of the body.
            if (!isActive()) return
            val count: Int = input.read(buffer)
            if (count < 0) break
            receivedBytes += count
            onBytes(count)
        }
        input.close()
        // A connection closed mid-body can look like a normal end of stream.
        if (receivedBytes < expectedBytes) throw IOException("body ended after $receivedBytes of $expectedBytes bytes")
    }

    /**
     * Runs the blocking [work] on another thread. Blocking IO ignores coroutine cancellation, so the caller
     * resumes at once on cancel and never waits for that thread; a late result is discarded.
     */
    private suspend fun <T> request(
        path: String,
        work: (connection: HttpURLConnection, isActive: () -> Boolean) -> T,
    ): T = suspendCancellableCoroutine { continuation ->
        val openConnection = AtomicReference<HttpURLConnection?>()
        continuation.invokeOnCancellation {
            // disconnect() can itself block behind a stalled read, so it must not run on the cancelling thread.
            openConnection.get()?.let { connection -> executor.execute { connection.disconnect() } }
        }
        executor.execute {
            continuation.resumeWith(
                runCatching {
                    val connection = URL(config.baseUrl + path).openConnection() as HttpURLConnection
                    connection.connectTimeout = config.connectTimeoutMillis
                    connection.readTimeout = config.readTimeoutMillis
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.setRequestProperty("User-Agent", config.userAgent)
                    // Transparent gzip (Android's default) would count decompressed bytes, not network bytes.
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    openConnection.set(connection)
                    // Checked after publishing: a cancel before this point found no connection to close.
                    check(continuation.isActive)
                    try {
                        work(connection) { continuation.isActive }
                    } finally {
                        // A cancel during connect disconnects before there is a socket, so close it here.
                        if (!continuation.isActive) connection.disconnect()
                    }
                },
            )
        }
    }
}
