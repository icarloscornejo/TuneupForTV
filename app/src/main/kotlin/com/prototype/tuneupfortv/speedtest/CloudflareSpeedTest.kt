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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private const val BUFFER_BYTES = 64 * 1024
private const val MAX_CONSECUTIVE_FAILURES = 3

/** Measures ping, jitter, download and upload against Cloudflare's speed test endpoints. */
class CloudflareSpeedTest(private val config: SpeedTestConfig = SpeedTestConfig()) : SpeedTestBackend {
    private val executor: Executor = Dispatchers.IO.asExecutor()

    override val id: SpeedTestBackendId = SpeedTestBackendId.CLOUDFLARE

    override suspend fun run(onProgress: (SpeedTestProgress) -> Unit): SpeedTestResult = withContext(Dispatchers.IO) {
        onProgress(SpeedTestProgress.Started(SpeedTestPhase.LATENCY))
        val latencies: List<Double> = measureLatencies(onProgress)
        onProgress(SpeedTestProgress.Started(SpeedTestPhase.DOWNLOAD))
        val downloadMbps: Double = measureThroughput(::download) { onProgress(SpeedTestProgress.Download(it)) }
        onProgress(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        val uploadMbps: Double = measureThroughput(::upload) { onProgress(SpeedTestProgress.Upload(it)) }
        SpeedTestResult(median(latencies), jitter(latencies), downloadMbps, uploadMbps)
    }

    private fun median(values: List<Double>): Double {
        val sorted: List<Double> = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
    }

    private fun jitter(latencies: List<Double>): Double = latencies.zipWithNext { previous, next -> abs(next - previous) }.average()

    private suspend fun measureLatencies(onProgress: (SpeedTestProgress) -> Unit): List<Double> {
        val kept = mutableListOf<Double>()
        // One extra sample, because the first also pays for the handshake.
        repeat(config.latencySamples + 1) { index ->
            val sample: Double = try {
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
            if (index > 0) {
                kept += sample
                onProgress(SpeedTestProgress.Latency(median(kept), if (kept.size > 1) jitter(kept) else null))
            }
        }
        return kept
    }

    /** Bytes transferred as of one instant. */
    private class Mark(val bytes: Long, val nanos: Long)

    private suspend fun measureThroughput(
        transfer: suspend (AtomicLong) -> Unit,
        onRate: (Double) -> Unit,
    ): Double = coroutineScope {
        val transferredBytes = AtomicLong()
        val phaseStart = Mark(0, System.nanoTime())
        val warmupEnd = AtomicReference<Mark?>()
        val streams = List(config.streams) {
            launch { repeatTransfer { transfer(transferredBytes) } }
        }
        val reporter = launch {
            while (true) {
                delay(config.progressMillis)
                val mark: Mark? = warmupEnd.get()
                val nowNanos: Long = System.nanoTime()
                // Right after the warmup the divisor is tiny and would show a spike, so the phase start is used a bit longer.
                val since: Mark = mark?.takeIf { nowNanos - it.nanos >= config.progressMillis * 1_000_000 } ?: phaseStart
                onRate(mbps(transferredBytes.get() - since.bytes, nowNanos - since.nanos))
            }
        }
        delay(config.warmupMillis)
        val startBytes: Long = transferredBytes.get()
        val startNanos: Long = System.nanoTime()
        warmupEnd.set(Mark(startBytes, startNanos))
        // A blocked upload write never times out, so a stall of every stream only shows as a counter that stopped.
        val stallWindowMillis: Long = minOf(config.readTimeoutMillis.toLong(), config.measureMillis)
        delay(config.measureMillis - stallWindowMillis)
        val bytesBeforeStallWindow: Long = transferredBytes.get()
        delay(stallWindowMillis)
        val endBytes: Long = transferredBytes.get()
        val elapsedNanos: Long = System.nanoTime() - startNanos
        streams.forEach { it.cancel() }
        // Joined so that no rate of this phase arrives once the next one has started.
        reporter.cancelAndJoin()
        if (endBytes == bytesBeforeStallWindow) throw SpeedTestException(SpeedTestError.Interrupted)
        mbps(endBytes - startBytes, elapsedNanos)
    }

    // bits per nanosecond is Gbps, hence the factor to Mbps.
    private fun mbps(bytes: Long, nanos: Long): Double = bytes * 8.0 * 1000 / nanos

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
