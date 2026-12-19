package com.prototype.tuneupfortv

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Just enough of the Locate API and of an NDT7 WebSocket server to stand in for M-Lab, on 127.0.0.1 only.
 * The handler gets one [Connection] per socket and so can also misbehave: stall, drop or answer wrongly.
 */
class FakeNdt7Server(
    receiveBufferBytes: Int? = null,
    private val handler: Connection.() -> Unit,
) : Closeable {
    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray, val masked: Boolean) {
        val closeCode: Int? get() = if (payload.size < 2) null else (payload[0].toInt() and 0xff shl 8) or (payload[1].toInt() and 0xff)
    }

    inner class Connection(
        val path: String,
        val headers: Map<String, String>,
        private val input: DataInputStream,
        private val output: OutputStream,
    ) {
        val isLocate: Boolean = path.startsWith("/v2/")
        val isDownload: Boolean = "/ndt/v7/download" in path
        val isUpload: Boolean = "/ndt/v7/upload" in path

        fun respond(status: Int, body: String = "", extraHeaders: Map<String, String> = emptyMap()) {
            val head = StringBuilder("HTTP/1.1 $status Fake\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\n")
            extraHeaders.forEach { (name, value) -> head.append("$name: $value\r\n") }
            output.write((head.toString() + "\r\n" + body).toByteArray())
            output.flush()
        }

        /** One candidate per prefix: its URLs live under that prefix, with a token that must come back. */
        fun answerLocate(vararg prefixes: String = arrayOf("")) {
            val results: String = prefixes.joinToString(",") { prefix ->
                val urls: String = listOf("download", "upload").joinToString(",") { direction ->
                    "\"ws:///ndt/v7/$direction\":\"ws://127.0.0.1:$port$prefix/ndt/v7/$direction?access_token=secret-$direction\""
                }
                "{\"urls\":{$urls}}"
            }
            respond(200, "{\"results\":[$results]}")
        }

        fun upgrade(accept: String? = null, protocol: String = SUBPROTOCOL) {
            val key: String = headers.getValue("sec-websocket-key")
            val digest: ByteArray = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
            val head: String = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${accept ?: Base64.getEncoder().encodeToString(digest)}\r\n" +
                "Sec-WebSocket-Protocol: $protocol\r\n\r\n"
            output.write(head.toByteArray())
            output.flush()
        }

        fun sendRaw(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        @Synchronized
        fun sendFrame(opcode: Int, payload: ByteArray, fin: Boolean = true) {
            val head: MutableList<Int> = mutableListOf((if (fin) 0x80 else 0) or opcode)
            when {
                payload.size < 126 -> head += payload.size
                payload.size < 65536 -> head += listOf(126, payload.size shr 8, payload.size and 0xff)
                else -> head += listOf(127, 0, 0, 0, 0, payload.size ushr 24, payload.size shr 16 and 0xff, payload.size shr 8 and 0xff, payload.size and 0xff)
            }
            output.write(ByteArray(head.size) { head[it].toByte() })
            output.write(payload)
            output.flush()
        }

        fun sendBinary(size: Int = 8 * 1024) = sendFrame(BINARY, ByteArray(size))

        fun sendText(text: String) = sendFrame(TEXT, text.toByteArray())

        fun sendClose(code: Int? = 1000) =
            sendFrame(CLOSE, if (code == null) ByteArray(0) else byteArrayOf((code shr 8).toByte(), code.toByte()))

        /** Binary messages every [pauseMillis] for [millis]. */
        fun stream(millis: Long, pauseMillis: Long = 20) {
            val end: Long = System.nanoTime() + millis * 1_000_000
            while (!closing && System.nanoTime() < end) {
                sendBinary()
                pause(pauseMillis)
            }
        }

        /** A timed wait that closing the server cuts short. */
        fun pause(millis: Long) = pacer.pause(millis)

        /** Null once the client is gone. */
        fun readFrame(): Frame? = try {
            val first: Int = input.readUnsignedByte()
            val second: Int = input.readUnsignedByte()
            var length: Long = (second and 0x7f).toLong()
            if (length == 126L) length = input.readUnsignedShort().toLong() else if (length == 127L) length = input.readLong()
            val masked: Boolean = second and 0x80 != 0
            val mask = ByteArray(4)
            if (masked) input.readFully(mask) else unmaskedFrames.incrementAndGet()
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            Frame(first and 0x80 != 0, first and 0x0f, payload, masked)
        } catch (_: IOException) {
            null
        }

        /** Blocks until the client closes, discarding whatever it still sends. */
        fun awaitClientClose() {
            val buffer = ByteArray(64 * 1024)
            try {
                while (input.read(buffer) >= 0) Unit
            } catch (_: IOException) {
                // A reset is also the client closing.
            }
            if (!closing) {
                closedByClient.incrementAndGet()
                closeSignal.release()
            }
        }

        /** Keeps the socket open and unread until the server shuts down. */
        fun park() {
            shutdown.await()
        }

        /** A healthy download: data for [millis], one measurement, a normal close. */
        fun download(millis: Long = 700, measurement: String? = measurement(minRtt = 15_000, rttVar = 4_000)) {
            upgrade()
            stream(millis)
            measurement?.let { sendText(it) }
            sendClose()
            awaitClientClose()
        }

        /** A healthy upload: reads everything, reports now and then, and answers the client's close. */
        fun upload(measurement: String? = measurement(12_000, 3_000, 1_000_000, 1_000_000), closeCode: Int = 1000) {
            upgrade()
            var received = 0
            while (true) {
                val frame: Frame = readFrame() ?: return
                if (frame.opcode == CLOSE) break
                if (frame.opcode == BINARY) {
                    uploadedMessageSizes += frame.payload.size
                    if (measurement != null && received++ % 50 == 0) sendText(measurement)
                }
                // Slow enough that the client does not push hundreds of megabytes over loopback.
                pause(2)
            }
            sendClose(closeCode)
            awaitClientClose()
        }
    }

    val requests: MutableList<Connection> = CopyOnWriteArrayList()
    val uploadedMessageSizes: MutableList<Int> = CopyOnWriteArrayList()
    val unmaskedFrames: AtomicInteger = AtomicInteger()
    val closedByClient: AtomicInteger = AtomicInteger()
    private val closeSignal = Semaphore(0)
    private val pacer = Pacer()
    private val shutdown = CountDownLatch(1)

    /** Waits, woken by each close, until the client has closed [expected] connections; false when it never did in time. */
    fun awaitClosedByClient(expected: Int, timeoutMillis: Long): Boolean = closeSignal.tryAcquire(expected, timeoutMillis, TimeUnit.MILLISECONDS)

    private val sockets: MutableList<Socket> = CopyOnWriteArrayList()
    private val threads: MutableList<Thread> = CopyOnWriteArrayList()

    @Volatile
    private var closing: Boolean = false

    private val serverSocket: ServerSocket = ServerSocket().apply {
        // Must be set before bind for accepted sockets to inherit it.
        if (receiveBufferBytes != null) receiveBufferSize = receiveBufferBytes
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }

    val port: Int = serverSocket.localPort
    val locateUrl: String = "http://127.0.0.1:$port/v2/nearest/ndt/ndt7"

    init {
        threads += thread(isDaemon = true) {
            try {
                while (true) {
                    val socket: Socket = serverSocket.accept()
                    sockets += socket
                    threads += thread(isDaemon = true) { serve(socket) }
                }
            } catch (_: IOException) {
                // close() closed the server socket.
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.use {
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val lines: MutableList<String> = mutableListOf()
                val line = StringBuilder()
                while (true) {
                    val next: Int = input.read()
                    if (next < 0) return
                    if (next != '\n'.code) {
                        line.append(next.toChar())
                        continue
                    }
                    val text: String = line.toString().trimEnd('\r')
                    line.clear()
                    if (text.isEmpty()) break
                    lines += text
                }
                val headers: Map<String, String> = lines.drop(1).associate {
                    it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
                }
                val connection = Connection(lines.first().split(' ')[1], headers, input, socket.getOutputStream())
                requests += connection
                connection.handler()
            }
        } catch (_: IOException) {
            // The client went away mid-exchange, which several tests do on purpose.
        } catch (_: InterruptedException) {
            // close() interrupted a paced response.
        }
    }

    override fun close() {
        closing = true
        pacer.stop()
        shutdown.countDown()
        serverSocket.close()
        sockets.forEach { it.close() }
        threads.forEach { it.interrupt() }
        threads.forEach { it.join(2000) }
    }

    companion object {
        const val SUBPROTOCOL: String = "net.measurementlab.ndt.v7"
        const val CONTINUATION: Int = 0
        const val TEXT: Int = 1
        const val BINARY: Int = 2
        const val CLOSE: Int = 8
        const val PING: Int = 9
        const val PONG: Int = 10

        fun measurement(minRtt: Long? = null, rttVar: Long? = null, bytesReceived: Long? = null, elapsed: Long? = null): String {
            val fields: String = listOf("MinRTT" to minRtt, "RTTVar" to rttVar, "BytesReceived" to bytesReceived, "ElapsedTime" to elapsed)
                .filter { it.second != null }
                .joinToString(",") { "\"${it.first}\":${it.second}" }
            return "{\"TCPInfo\":{$fields}}"
        }
    }
}
