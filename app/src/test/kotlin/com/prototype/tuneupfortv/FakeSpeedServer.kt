package com.prototype.tuneupfortv

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Just enough HTTP/1.1 to stand in for the speed test server, on 127.0.0.1 only.
 * The handler answers each request through the [Exchange] and so can also misbehave: stall, drop or stop reading.
 */
class FakeSpeedServer(
    receiveBufferBytes: Int? = null,
    private val handler: Exchange.() -> Unit,
) : Closeable {
    class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val connectionId: Int,
    ) {
        val contentLength: Long = headers["content-length"]?.toLong() ?: 0L
        val isUpload: Boolean = method == "POST" && path.startsWith("/__up")
        val downloadSize: Int = path.substringAfter("bytes=", "0").substringBefore('&').toInt()
        val isLatency: Boolean = method == "GET" && path.startsWith("/__down") && downloadSize == 0
        val isDownload: Boolean = method == "GET" && path.startsWith("/__down") && downloadSize > 0
    }

    inner class Exchange(
        val request: Request,
        private val socket: Socket,
        private val input: InputStream,
        private val output: OutputStream,
    ) {
        var closeConnection: Boolean = false
            private set
        private var bodyRemaining: Long = request.contentLength

        fun sendHead(status: Int, contentLength: Long, extraHeaders: Map<String, String> = emptyMap()) {
            val head = StringBuilder("HTTP/1.1 $status Fake\r\nContent-Length: $contentLength\r\nConnection: keep-alive\r\n")
            extraHeaders.forEach { (name, value) -> head.append("$name: $value\r\n") }
            head.append("\r\n")
            output.write(head.toString().toByteArray())
            output.flush()
        }

        fun sendBytes(count: Int) {
            output.write(ByteArray(count))
            output.flush()
        }

        /** A body of [total] bytes sent in chunks, pausing after each one to hold the rate down. */
        fun sendBody(total: Int, chunkBytes: Int = 16 * 1024, pauseMillis: () -> Long = { 5L }) {
            var sent = 0
            while (sent < total) {
                val size: Int = minOf(chunkBytes, total - sent)
                sendBytes(size)
                sent += size
                val pause: Long = pauseMillis()
                pacer.pause(pause)
            }
        }

        /** A timed wait that closing the server cuts short. */
        fun pause(millis: Long) = pacer.pause(millis)

        private var continueSent: Boolean = false

        /** A client that asked for it holds the body back until told to go on. */
        fun sendContinue() {
            if (continueSent || !request.headers["expect"].equals("100-continue", ignoreCase = true)) return
            continueSent = true
            output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
            output.flush()
        }

        /** Reads up to [limit] bytes of the request body and returns how many arrived. */
        fun readBody(limit: Long = Long.MAX_VALUE, pauseMillis: Long = 0): Long {
            sendContinue()
            val buffer = ByteArray(16 * 1024)
            var received = 0L
            while (bodyRemaining > 0 && received < limit) {
                val count: Int = input.read(buffer, 0, minOf(buffer.size.toLong(), bodyRemaining, limit - received).toInt())
                if (count < 0) break
                received += count
                bodyRemaining -= count
                pacer.pause(pauseMillis)
            }
            return received
        }

        /** The healthy answer: latency at once, downloads and uploads at a modest rate so streams overlap. */
        fun answerNormally() {
            if (request.isUpload) {
                val received: Long = readBody(pauseMillis = 5)
                if (received == request.contentLength) {
                    completedUploadSizes += received
                    sendHead(200, 0)
                } else {
                    drop()
                }
            } else {
                sendHead(200, request.downloadSize.toLong())
                sendBody(request.downloadSize)
            }
        }

        fun respond(status: Int, extraHeaders: Map<String, String> = emptyMap()) {
            readBody()
            sendHead(status, 0, extraHeaders)
        }

        fun drop() {
            closeConnection = true
        }

        /**
         * Blocks until the client closes this connection, discarding whatever it still sends.
         * Counts the close in [closedByClient] and returns the number of bytes discarded.
         */
        fun awaitClientClose(): Long {
            var discarded = 0L
            val buffer = ByteArray(64 * 1024)
            try {
                while (true) {
                    val count: Int = input.read(buffer)
                    if (count < 0) break
                    discarded += count
                }
            } catch (_: IOException) {
                // A reset is also the client closing.
            }
            if (!closing) {
                closedByClient.incrementAndGet()
                closeSignal.release()
            }
            closeConnection = true
            return discarded
        }

        /** Parks the handler until [gate] opens or the server shuts down. */
        fun park(gate: CountDownLatch) {
            while (!closing && !gate.await(20, TimeUnit.MILLISECONDS)) Unit
        }

        fun halfClose() = socket.shutdownOutput()
    }

    val requests: MutableList<Request> = CopyOnWriteArrayList()
    val completedUploadSizes: MutableList<Long> = CopyOnWriteArrayList()
    val closedByClient: AtomicInteger = AtomicInteger()
    private val closeSignal = Semaphore(0)
    private val pacer = Pacer()

    /** Waits, woken by each close, until the client has closed [expected] connections; false when it never did in time. */
    fun awaitClosedByClient(expected: Int, timeoutMillis: Long): Boolean = closeSignal.tryAcquire(expected, timeoutMillis, TimeUnit.MILLISECONDS)

    val maxConcurrentDownloads: AtomicInteger = AtomicInteger()
    val maxConcurrentUploads: AtomicInteger = AtomicInteger()
    private val downloadsInFlight = AtomicInteger()
    private val uploadsInFlight = AtomicInteger()
    private val connectionCount = AtomicInteger()
    private val sockets: MutableList<Socket> = Collections.synchronizedList(mutableListOf<Socket>())
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @Volatile
    private var closing: Boolean = false

    private val serverSocket: ServerSocket = ServerSocket().apply {
        // Must be set before bind for accepted sockets to inherit it.
        if (receiveBufferBytes != null) receiveBufferSize = receiveBufferBytes
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }

    val port: Int = serverSocket.localPort
    val baseUrl: String = "http://127.0.0.1:$port"

    init {
        threads += thread(isDaemon = true) {
            try {
                while (true) {
                    val socket: Socket = serverSocket.accept()
                    sockets += socket
                    val connectionId: Int = connectionCount.incrementAndGet()
                    threads += thread(isDaemon = true) { serve(socket, connectionId) }
                }
            } catch (_: IOException) {
                // close() closed the server socket.
            }
        }
    }

    private fun serve(socket: Socket, connectionId: Int) {
        try {
            socket.use {
                val input: InputStream = BufferedInputStream(socket.getInputStream())
                val output: OutputStream = socket.getOutputStream()
                while (!closing) {
                    val request: Request = readRequest(input, connectionId) ?: break
                    requests += request
                    val inFlight: AtomicInteger? = when {
                        request.isDownload -> downloadsInFlight
                        request.isUpload -> uploadsInFlight
                        else -> null
                    }
                    val maximum: AtomicInteger = if (request.isUpload) maxConcurrentUploads else maxConcurrentDownloads
                    if (inFlight != null) maximum.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                    val exchange = Exchange(request, socket, input, output)
                    try {
                        exchange.handler()
                    } finally {
                        inFlight?.decrementAndGet()
                    }
                    if (exchange.closeConnection) break
                }
            }
        } catch (_: IOException) {
            // The client went away mid-exchange, which several tests do on purpose.
        } catch (_: InterruptedException) {
            // close() interrupted a paced response.
        }
    }

    private fun readRequest(input: InputStream, connectionId: Int): Request? {
        input.mark(1)
        val firstByte: Int = input.read()
        // 0x16 opens a TLS handshake: this server speaks plain HTTP only, so hang up.
        if (firstByte < 0 || firstByte == 0x16) return null
        input.reset()
        val requestLine: List<String> = readLine(input)?.split(' ') ?: return null
        if (requestLine.size < 2) return null
        val headers: MutableMap<String, String> = mutableMapOf()
        while (true) {
            val line: String = readLine(input) ?: return null
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        return Request(requestLine[0], requestLine[1], headers, connectionId)
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val next: Int = input.read()
            if (next < 0) return null
            if (next == '\n'.code) return line.toString().trimEnd('\r')
            line.append(next.toChar())
        }
    }

    override fun close() {
        closing = true
        pacer.stop()
        serverSocket.close()
        synchronized(sockets) { sockets.forEach { it.close() } }
        threads.forEach { it.interrupt() }
        threads.forEach { it.join(2000) }
    }
}
