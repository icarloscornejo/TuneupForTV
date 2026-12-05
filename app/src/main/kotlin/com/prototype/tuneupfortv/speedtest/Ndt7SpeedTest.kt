package com.prototype.tuneupfortv.speedtest

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

private const val SUBPROTOCOL = "net.measurementlab.ndt.v7"
private const val MAX_LOCATE_BYTES = 256 * 1024
private const val FIRST_MESSAGE_BYTES = 8 * 1024
private const val MAX_MESSAGE_BYTES = 1 shl 20

data class Ndt7Config(
    val locateUrl: String = "https://locate.measurementlab.net/v2/nearest/ndt/ndt7",
    val userAgent: String = "TuneupForTV",
    /** Bounds the Locate request and each connection opening, as a whole. */
    val connectTimeoutMillis: Int = 10_000,
    val readTimeoutMillis: Int = 4_000,
    /** How long the upload sends; a download is ended by the server after about as long. */
    val durationMillis: Long = 10_000,
    val maxDurationMillis: Long = 13_000,
    val progressMillis: Long = 500,
)

/** Measures download and upload against the nearest M-Lab NDT7 server. Ping and jitter are the server's TCP figures. */
class Ndt7SpeedTest(private val config: Ndt7Config = Ndt7Config()) : SpeedTestBackend {
    private val executor: Executor = Dispatchers.IO.asExecutor()

    override val id: SpeedTestBackendId = SpeedTestBackendId.MLAB

    private class Server(val download: URI, val upload: URI)

    /** The latest TCPInfo figures the server sent. */
    private class TcpInfo(private val onProgress: (SpeedTestProgress) -> Unit) {
        @Volatile
        var pingMillis: Double? = null

        @Volatile
        var jitterMillis: Double? = null

        /** Bytes the server received and the microseconds that took. */
        @Volatile
        var received: Pair<Long, Long>? = null

        fun read(message: String) {
            val root: JsonElement = try {
                Json.parseToJsonElement(message)
            } catch (_: IllegalArgumentException) {
                // Measurements are informative: one that cannot be read is skipped.
                return
            }
            val info: JsonObject = (root as? JsonObject)?.get("TCPInfo") as? JsonObject ?: return
            fun number(name: String): Long? = (info[name] as? JsonPrimitive)?.longOrNull
            val ping: Double? = number("MinRTT")?.let { it / 1000.0 }
            val jitter: Double? = number("RTTVar")?.let { it / 1000.0 }
            ping?.let { pingMillis = it }
            jitter?.let { jitterMillis = it }
            val bytes: Long = number("BytesReceived") ?: 0
            val micros: Long = number("ElapsedTime") ?: 0
            if (bytes > 0 && micros > 0) received = bytes to micros
            if (ping != null || jitter != null) onProgress(SpeedTestProgress.Latency(ping, jitter))
        }
    }

    /** What one transfer did, to tell whether its rate means anything. */
    private class Transfer {
        val bytes = AtomicLong()
        val startNanos: Long = System.nanoTime()

        @Volatile
        var lastPayloadNanos: Long = startNanos

        /** A Close that reports an error. */
        @Volatile
        var failedClose: Boolean = false

        fun add(count: Int) {
            bytes.addAndGet(count.toLong())
            lastPayloadNanos = System.nanoTime()
        }

        fun closed(code: Int?) {
            if (code != null && code != 1000 && code != 1001) failedClose = true
        }
    }

    override suspend fun run(onProgress: (SpeedTestProgress) -> Unit): SpeedTestResult = withContext(Dispatchers.IO) {
        val servers: List<Server> = locate()
        val tcpInfo = TcpInfo(onProgress)
        onProgress(SpeedTestProgress.Started(SpeedTestPhase.DOWNLOAD))
        val (server: Server, socket: WebSocket) = openDownload(servers)
        val downloadMbps: Double = download(socket, tcpInfo, onProgress)
        onProgress(SpeedTestProgress.Started(SpeedTestPhase.UPLOAD))
        val uploadMbps: Double = upload(open(server.upload), tcpInfo, onProgress)
        SpeedTestResult(tcpInfo.pingMillis, tcpInfo.jitterMillis, downloadMbps, uploadMbps)
    }

    /**
     * Runs the blocking [work] on another thread for at most the connect timeout. Name resolution and a trickling
     * body ignore every socket timeout, so the caller stops waiting and [abort] discards what is left.
     */
    private suspend fun <T : Any> bounded(abort: () -> Unit, work: () -> T): T {
        var completed = false
        try {
            val value: T = withTimeoutOrNull(config.connectTimeoutMillis.toLong()) { blocking(work) }
                ?: throw SpeedTestException(SpeedTestError.NoNetwork)
            completed = true
            return value
        } finally {
            // Also on cancel. disconnect() can itself block, so it must not run on this thread.
            if (!completed) executor.execute(abort)
        }
    }

    private suspend fun <T> blocking(work: () -> T): T = suspendCancellableCoroutine { continuation ->
        executor.execute { continuation.resumeWith(runCatching(work)) }
    }

    /** Like [blocking], for work on an open socket: a cancel closes it, which is what ends the blocked call. */
    private suspend fun <T> onSocket(socket: WebSocket, work: () -> T): T = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { socket.abort() }
        executor.execute { continuation.resumeWith(runCatching(work)) }
    }

    private suspend fun locate(): List<Server> {
        val separator: String = if ('?' in config.locateUrl) "&" else "?"
        val connection = URL("${config.locateUrl}${separator}client_name=tuneup-for-tv").openConnection() as HttpURLConnection
        connection.connectTimeout = config.connectTimeoutMillis
        connection.readTimeout = config.readTimeoutMillis
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", config.userAgent)
        val body: String = bounded(connection::disconnect) {
            try {
                readLocate(connection)
            } catch (failure: IOException) {
                throw SpeedTestException(SpeedTestError.NoNetwork, failure)
            } finally {
                connection.disconnect()
            }
        }
        return servers(body).ifEmpty { throw SpeedTestException(SpeedTestError.Interrupted) }
    }

    private fun readLocate(connection: HttpURLConnection): String {
        val status: Int = connection.responseCode
        if (status == 429) {
            throw SpeedTestException(SpeedTestError.RateLimited(connection.getHeaderField("Retry-After")?.trim()?.toLongOrNull()))
        }
        // 204 is Locate saying that no server is available.
        if (status == 204 || status !in 200..299) throw SpeedTestException(SpeedTestError.Refused(status))
        val body = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        connection.inputStream.use { input ->
            while (true) {
                val count: Int = input.read(buffer)
                if (count < 0) break
                body.write(buffer, 0, count)
                if (body.size() > MAX_LOCATE_BYTES) throw SpeedTestException(SpeedTestError.Interrupted)
            }
        }
        return body.toByteArray().decodeToString()
    }

    /** The candidates that offer both directions, in the order Locate prefers them. */
    private fun servers(body: String): List<Server> {
        val root: JsonElement = try {
            Json.parseToJsonElement(body)
        } catch (failure: IllegalArgumentException) {
            throw SpeedTestException(SpeedTestError.Interrupted, failure)
        }
        // Security: plain ws is accepted only when Locate itself was plain, which only tests do.
        val scheme: String = if (config.locateUrl.startsWith("http:")) "ws" else "wss"
        val results: JsonArray = (root as? JsonObject)?.get("results") as? JsonArray ?: return emptyList()
        return results.mapNotNull { result ->
            val urls: JsonObject = (result as? JsonObject)?.get("urls") as? JsonObject ?: return@mapNotNull null
            fun url(direction: String): URI? {
                val value: String = (urls["$scheme:///ndt/v7/$direction"] as? JsonPrimitive)?.content ?: return null
                // The URL is used exactly as sent: its query carries the access token.
                val uri: URI = try {
                    URI(value)
                } catch (_: URISyntaxException) {
                    return null
                }
                return uri.takeIf { it.scheme == scheme && it.host != null && it.port <= 65535 }
            }
            Server(url("download") ?: return@mapNotNull null, url("upload") ?: return@mapNotNull null)
        }
    }

    private suspend fun open(uri: URI): WebSocket {
        val socket = WebSocket(uri, SUBPROTOCOL, config.userAgent)
        var opened = false
        try {
            bounded(socket::abort) { socket.open(config.connectTimeoutMillis, config.readTimeoutMillis) }
            opened = true
            return socket
        } finally {
            if (!opened) socket.abort()
        }
    }

    /** The first candidate whose download opens, or the error of the last one. */
    private suspend fun openDownload(servers: List<Server>): Pair<Server, WebSocket> {
        var lastFailure: SpeedTestException? = null
        for (server in servers) {
            try {
                return server to open(server.download)
            } catch (failure: SpeedTestException) {
                lastFailure = failure
            }
        }
        throw lastFailure ?: SpeedTestException(SpeedTestError.Interrupted)
    }

    private fun CoroutineScope.report(transfer: Transfer, onRate: (Double) -> Unit): Job = launch {
        while (true) {
            delay(config.progressMillis)
            onRate(mbps(transfer.bytes.get(), System.nanoTime() - transfer.startNanos))
        }
    }

    private fun CoroutineScope.abortAtMaximum(socket: WebSocket): Job = launch {
        delay(config.maxDurationMillis)
        socket.abort()
    }

    private suspend fun download(socket: WebSocket, tcpInfo: TcpInfo, onProgress: (SpeedTestProgress) -> Unit): Double = try {
        coroutineScope {
            val transfer = Transfer()
            val reporter: Job = report(transfer) { onProgress(SpeedTestProgress.Download(it)) }
            val watchdog: Job = abortAtMaximum(socket)
            var timedOut = false
            var endNanos = 0L
            onSocket(socket) {
                try {
                    while (true) {
                        when (val message = socket.receive(transfer::add)) {
                            is WebSocket.Incoming.Text -> tcpInfo.read(message.text)
                            is WebSocket.Incoming.Close -> {
                                transfer.closed(message.code)
                                break
                            }
                        }
                    }
                    endNanos = System.nanoTime()
                    socket.sendClose()
                } catch (failure: IOException) {
                    // Any end is judged by what had arrived. A read timeout is a stall by definition.
                    if (endNanos == 0L) {
                        endNanos = System.nanoTime()
                        timedOut = failure is SocketTimeoutException
                    }
                }
            }
            watchdog.cancel()
            // Joined so that no rate of this phase arrives once the next one has started.
            reporter.cancelAndJoin()
            if (timedOut) throw SpeedTestException(SpeedTestError.Interrupted)
            checkSuccess(transfer, endNanos)
            mbps(transfer.bytes.get(), endNanos - transfer.startNanos)
        }
    } finally {
        socket.abort()
    }

    private suspend fun upload(socket: WebSocket, tcpInfo: TcpInfo, onProgress: (SpeedTestProgress) -> Unit): Double = try {
        coroutineScope {
            val transfer = Transfer()
            val closedByServer = AtomicBoolean()
            val reporter: Job = report(transfer) { onProgress(SpeedTestProgress.Upload(it)) }
            val watchdog: Job = abortAtMaximum(socket)
            tcpInfo.received = null
            val reader = async {
                onSocket(socket) { readUpload(socket, transfer, tcpInfo, closedByServer) }
            }
            val endNanos: Long = onSocket(socket) { writeUpload(socket, transfer, closedByServer) }
            // The answer to our Close can still report an error; a server that stays silent is not waited for.
            withTimeoutOrNull(config.readTimeoutMillis.toLong()) { reader.join() }
            socket.abort()
            reader.join()
            watchdog.cancel()
            reporter.cancelAndJoin()
            checkSuccess(transfer, endNanos)
            tcpInfo.received?.let { (bytes, micros) -> bytes * 8.0 / micros }
                ?: mbps(transfer.bytes.get(), endNanos - transfer.startNanos)
        }
    } finally {
        socket.abort()
    }

    private fun readUpload(
        socket: WebSocket,
        transfer: Transfer,
        tcpInfo: TcpInfo,
        closedByServer: AtomicBoolean,
    ) {
        try {
            // A server need not say anything while it receives, so only the watchdog ends a silent one.
            socket.readTimeout(config.maxDurationMillis.toInt())
            while (true) {
                when (val message = socket.receive {}) {
                    is WebSocket.Incoming.Text -> tcpInfo.read(message.text)
                    is WebSocket.Incoming.Close -> {
                        transfer.closed(message.code)
                        closedByServer.set(true)
                        socket.sendClose()
                        return
                    }
                }
            }
        } catch (_: IOException) {
            // The writer sees a broken connection by itself, and success is judged by what it sent.
        }
    }

    /** Sends for the test's duration and returns the instant the sending stopped. */
    private fun writeUpload(
        socket: WebSocket,
        transfer: Transfer,
        closedByServer: AtomicBoolean,
    ): Long {
        val payload: ByteArray = Random.nextBytes(MAX_MESSAGE_BYTES)
        var size = FIRST_MESSAGE_BYTES
        val deadline: Long = transfer.startNanos + config.durationMillis * 1_000_000
        try {
            while (System.nanoTime() < deadline && !closedByServer.get()) {
                socket.sendBinary(payload, size, transfer::add)
                // Messages grow with what has been sent, so a slow link keeps small ones.
                if (size < MAX_MESSAGE_BYTES && size < transfer.bytes.get() / 16) size *= 2
            }
        } catch (_: IOException) {
            return System.nanoTime()
        }
        val endNanos: Long = System.nanoTime()
        try {
            socket.sendClose()
        } catch (_: IOException) {
            // The transfer had already ended.
        }
        return endNanos
    }

    /**
     * One rule for both directions: payload moved, still did shortly before the end, for most of the test's duration,
     * and no error was reported.
     */
    private fun checkSuccess(transfer: Transfer, endNanos: Long) {
        val stallWindowNanos: Long = minOf(config.readTimeoutMillis.toLong(), config.durationMillis) * 1_000_000
        val succeeded: Boolean = transfer.bytes.get() > 0 &&
            endNanos - transfer.lastPayloadNanos < stallWindowNanos &&
            endNanos - transfer.startNanos >= config.durationMillis * 1_000_000 * 8 / 10 &&
            !transfer.failedClose
        if (!succeeded) throw SpeedTestException(SpeedTestError.Interrupted)
    }

    // bits per nanosecond is Gbps, hence the factor to Mbps.
    private fun mbps(bytes: Long, nanos: Long): Double = bytes * 8.0 * 1000 / nanos
}
