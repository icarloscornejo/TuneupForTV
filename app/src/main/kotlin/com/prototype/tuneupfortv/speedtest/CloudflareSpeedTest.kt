package com.prototype.tuneupfortv.speedtest

import java.io.IOException
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
        val download: Phase = measureThroughput(config.downloadPlan, ::download, ratedByAnswers = false) { onProgress(SpeedTestProgress.Download(it)) }
        // Only a limit leaves a phase without a rate.
        val downloadMbps: Double = download.mbps ?: throw SpeedTestException(download.limit!!)
        // A server that is limiting the download would refuse the upload too.
        val upload: Phase? = if (download.limit != null) {
            null
        } else {
            onProgress(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
            measureThroughput(config.uploadPlan, ::upload, ratedByAnswers = true) { onProgress(SpeedTestProgress.Upload(it)) }
        }
        SpeedTestResult(
            median(latencies),
            jitter(latencies),
            downloadMbps,
            upload?.mbps,
            download.sizes,
            upload?.sizes.orEmpty(),
            download.limit ?: upload?.limit,
        )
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

    /** [mbps] is null only when [limit] cut the phase before it had measured enough. */
    private class Phase(val mbps: Double?, val sizes: List<SizeRate>, val limit: SpeedTestError.RateLimited?)

    /** What the requests of one size moved, finished or not. */
    private inner class SizeMeter {
        private var bytes = 0L
        private var startNanos = 0L
        private var lastNanos = 0L
        private var top = 0.0
        private var answeredBytes = 0L
        private var answeredNanos = 0L

        /**
         * A whole upload request the server has answered. Written bytes only reached a buffer, so they can read far
         * above the line; an answered request cannot.
         */
        @Synchronized
        fun answered(count: Int) {
            answeredBytes += count
            answeredNanos = System.nanoTime()
        }

        @Synchronized
        fun begin() {
            if (startNanos == 0L) startNanos = System.nanoTime()
        }

        @Synchronized
        fun add(count: Int) {
            bytes += count
            lastNanos = System.nanoTime()
            if (lastNanos - startNanos >= config.minPeakMillis * 1_000_000) top = maxOf(top, mbps(bytes, lastNanos - startNanos))
        }

        /**
         * What was answered, if anything; else the top running rate, or the average of a size that never moved long
         * enough to have one.
         */
        @Synchronized
        fun rate(): Double? = when {
            answeredBytes > 0 -> mbps(answeredBytes, answeredNanos - startNanos)
            bytes == 0L -> null
            top > 0 -> top
            else -> mbps(bytes, maxOf(lastNanos - startNanos, 1))
        }
    }

    private suspend fun measureThroughput(
        plan: List<Int>,
        transfer: suspend (size: Int, onBytes: (Int) -> Unit) -> Unit,
        /** Whether a size is rated by the requests the server answered: an upload is. */
        ratedByAnswers: Boolean,
        onRate: (Double) -> Unit,
    ): Phase = coroutineScope {
        val transferredBytes = AtomicLong()
        val phaseStart = Mark(0, System.nanoTime())
        val warmupEnd = AtomicReference<Mark?>()
        val meters: Map<Int, SizeMeter> = plan.distinct().associateWith { SizeMeter() }
        val nextRequest = AtomicInteger()
        val limit = AtomicReference<SpeedTestError.RateLimited?>()
        // Completed when the plan runs out or the server starts limiting, either of which ends the phase early.
        val over = CompletableDeferred<Unit>()
        val streams = List(config.streams) {
            launch {
                try {
                    while (true) {
                        // The first stream left without a request ends the phase, before the others taper off.
                        val size: Int = plan.getOrNull(nextRequest.getAndIncrement()) ?: break
                        val meter: SizeMeter = meters.getValue(size)
                        meter.begin()
                        retrying {
                            transfer(size) { count ->
                                transferredBytes.addAndGet(count.toLong())
                                meter.add(count)
                            }
                        }
                        if (ratedByAnswers) meter.answered(size)
                    }
                } catch (failure: SpeedTestException) {
                    limit.set(failure.error as? SpeedTestError.RateLimited ?: throw failure)
                }
                over.complete(Unit)
            }
        }
        val warmup = launch {
            delay(config.warmupMillis)
            warmupEnd.set(Mark(transferredBytes.get(), System.nanoTime()))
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
        // A blocked upload write never times out, so a stall of every stream only shows as a counter that stopped.
        val stallWindowMillis: Long = minOf(config.readTimeoutMillis.toLong(), config.measureMillis)
        var endedEarly: Boolean = withTimeoutOrNull(config.warmupMillis + config.measureMillis - stallWindowMillis) { over.await() } != null
        var stalled = false
        if (!endedEarly) {
            val bytesBeforeStallWindow: Long = transferredBytes.get()
            endedEarly = withTimeoutOrNull(stallWindowMillis) { over.await() } != null
            stalled = !endedEarly && transferredBytes.get() == bytesBeforeStallWindow
        }
        val endBytes: Long = transferredBytes.get()
        val endNanos: Long = System.nanoTime()
        streams.forEach { it.cancel() }
        warmup.cancel()
        // Joined so that no rate of this phase arrives once the next one has started.
        reporter.cancelAndJoin()
        if (stalled) throw SpeedTestException(SpeedTestError.Interrupted)
        val limited: SpeedTestError.RateLimited? = limit.get()
        val usable: Boolean = limited == null ||
            (endBytes > 0 && endNanos - phaseStart.nanos >= config.minPartialMillis * 1_000_000)
        val since: Mark = warmupEnd.get()?.takeIf { endNanos - it.nanos >= config.minWindowMillis * 1_000_000 } ?: phaseStart
        Phase(
            if (usable) mbps(endBytes - since.bytes, endNanos - since.nanos) else null,
            meters.mapNotNull { (size, meter) -> meter.rate()?.let { SizeRate(size, it) } },
            limited,
        )
    }

    // bits per nanosecond is Gbps, hence the factor to Mbps.
    private fun mbps(bytes: Long, nanos: Long): Double = bytes * 8.0 * 1000 / nanos

    /** One request of the plan, sent again if the connection fails it. */
    private suspend fun retrying(transfer: suspend () -> Unit) {
        var consecutiveFailures = 0
        while (true) {
            try {
                transfer()
                return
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

    private suspend fun download(size: Int, onBytes: (Int) -> Unit) {
        request("/__down?bytes=$size") { connection, isActive ->
            checkStatus(connection)
            drain(connection, isActive, onBytes)
        }
    }

    private suspend fun upload(size: Int, onBytes: (Int) -> Unit) {
        request("/__up") { connection, isActive ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            // Without a fixed length the whole body would be buffered and counted before it is sent.
            connection.setFixedLengthStreamingMode(size)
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
            var remaining: Int = size
            while (remaining > 0) {
                // Not closed on cancel: closing a short body throws, and disconnect() already handles it.
                if (!isActive()) return@request
                val count: Int = minOf(remaining, buffer.size)
                output.write(buffer, 0, count)
                onBytes(count)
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
