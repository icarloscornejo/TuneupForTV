package com.prototype.tuneupfortv.speedtest

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

private const val MAX_HEADER_BYTES = 16 * 1024
private const val MAX_MESSAGE_BYTES = 1L shl 24
private const val MAX_TEXT_BYTES = 64 * 1024
private const val CHUNK_BYTES = 16 * 1024
private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

private const val CONTINUATION = 0
private const val TEXT = 1
private const val BINARY = 2
private const val CLOSE = 8
private const val PING = 9
private const val PONG = 10

/**
 * The part of a WebSocket client (RFC 6455) that NDT7 needs, because Android ships none. All calls block;
 * [abort] from another thread is what unblocks them.
 */
internal class WebSocket(private val uri: URI, private val subprotocol: String, private val userAgent: String) {
    sealed interface Incoming {
        data class Text(val text: String) : Incoming

        data class Close(val code: Int?) : Incoming
    }

    private val rawSocket = Socket()
    private val random = SecureRandom()
    private lateinit var socket: Socket
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    // Fair, so that an upload writing back to back cannot starve the reader's pongs.
    private val writeLock = ReentrantLock(true)
    private var closeSent = false

    // A text message can be split into fragments with control frames between them.
    private var messageOpcode: Int? = null
    private var messageBytes = 0L
    private val text = ByteArrayOutputStream()
    private val readBuffer = ByteArray(CHUNK_BYTES)

    /** Connects and upgrades. A server that cannot be reached, or does not answer in time, is [SpeedTestError.NoNetwork]. */
    fun open(timeoutMillis: Int, readTimeoutMillis: Int) {
        val secure: Boolean = uri.scheme == "wss"
        val port: Int = if (uri.port >= 0) uri.port else if (secure) 443 else 80
        try {
            rawSocket.connect(InetSocketAddress(uri.host, port), timeoutMillis)
            rawSocket.soTimeout = timeoutMillis
            socket = if (secure) secured(port) else rawSocket
            output = socket.getOutputStream()
            input = DataInputStream(BufferedInputStream(socket.getInputStream(), CHUNK_BYTES))
        } catch (failure: IOException) {
            throw SpeedTestException(SpeedTestError.NoNetwork, failure)
        }
        try {
            upgrade()
            socket.soTimeout = readTimeoutMillis
        } catch (failure: SocketTimeoutException) {
            throw SpeedTestException(SpeedTestError.NoNetwork, failure)
        } catch (failure: IOException) {
            throw SpeedTestException(SpeedTestError.Interrupted, failure)
        }
    }

    fun readTimeout(millis: Int) {
        socket.soTimeout = millis
    }

    // Security: an SSLSocket does not check the host name by itself, so both checks below are required.
    private fun secured(port: Int): SSLSocket {
        val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(rawSocket, uri.host, port, true) as SSLSocket
        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        tls.startHandshake()
        if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(uri.host, tls.session)) {
            throw SSLPeerUnverifiedException("certificate does not match ${uri.host}")
        }
        return tls
    }

    private fun upgrade() {
        val key: String = Base64.getEncoder().encodeToString(ByteArray(16).also(random::nextBytes))
        val target: String = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
        val host: String = if (uri.port >= 0) "${uri.host}:${uri.port}" else uri.host
        output.write(
            (
                "GET $target HTTP/1.1\r\nHost: $host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: $subprotocol\r\n" +
                    "User-Agent: $userAgent\r\n\r\n"
                ).toByteArray(),
        )
        output.flush()
        val lines: List<String> = readHead()
        val status: Int = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not an HTTP response")
        if (status != 101) throw SpeedTestException(SpeedTestError.Refused(status))
        val headers: Map<String, String> = lines.drop(1).associate {
            it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim()
        }
        val digest: ByteArray = MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray())
        val valid: Boolean = headers["upgrade"].equals("websocket", ignoreCase = true) &&
            headers["connection"].orEmpty().split(',').any { it.trim().equals("upgrade", ignoreCase = true) } &&
            headers["sec-websocket-accept"] == Base64.getEncoder().encodeToString(digest) &&
            headers["sec-websocket-protocol"] == subprotocol &&
            "sec-websocket-extensions" !in headers
        if (!valid) throw IOException("invalid WebSocket handshake")
    }

    private fun readHead(): List<String> {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            if (head.length >= MAX_HEADER_BYTES) throw IOException("response headers too long")
            head.append(input.readUnsignedByte().toChar())
        }
        return head.trimEnd().split("\r\n")
    }

    /**
     * Reads up to the next text message or Close, answering pings on the way. Binary payload is only counted,
     * through [onBinary] as it arrives, and discarded.
     */
    fun receive(onBinary: (Int) -> Unit): Incoming {
        while (true) {
            val first: Int = input.readUnsignedByte()
            val second: Int = input.readUnsignedByte()
            val fin: Boolean = first and 0x80 != 0
            val opcode: Int = first and 0x0f
            // Reserved bits mean an extension and a mask means a client: neither may come from this server.
            if (first and 0x70 != 0 || second and 0x80 != 0) throw IOException("invalid frame")
            val length: Long = when (val short: Int = second and 0x7f) {
                126 -> input.readUnsignedShort().toLong()
                127 -> input.readLong()
                else -> short.toLong()
            }
            if (opcode >= CLOSE) {
                if (!fin || length !in 0..125) throw IOException("invalid control frame")
                val payload = ByteArray(length.toInt()).also { input.readFully(it) }
                when (opcode) {
                    PING -> send(PONG, payload)
                    PONG -> Unit
                    CLOSE -> return Incoming.Close(
                        if (payload.size < 2) null else (payload[0].toInt() and 0xff shl 8) or (payload[1].toInt() and 0xff),
                    )
                    else -> throw IOException("unknown opcode $opcode")
                }
                continue
            }
            val continuing: Int? = messageOpcode
            val kind: Int = when {
                opcode == CONTINUATION && continuing != null -> continuing
                (opcode == TEXT || opcode == BINARY) && continuing == null -> opcode
                else -> throw IOException("unexpected opcode $opcode")
            }
            val limit: Long = if (kind == TEXT) MAX_TEXT_BYTES.toLong() else MAX_MESSAGE_BYTES
            // Compared this way round so a huge declared length cannot overflow the sum.
            if (length < 0 || length > limit - messageBytes) throw IOException("message too long")
            messageBytes += length
            var remaining: Long = length
            while (remaining > 0) {
                val count: Int = input.read(readBuffer, 0, minOf(remaining, readBuffer.size.toLong()).toInt())
                if (count < 0) throw IOException("connection closed inside a frame")
                if (kind == TEXT) text.write(readBuffer, 0, count) else onBinary(count)
                remaining -= count
            }
            messageOpcode = if (fin) null else kind
            if (!fin) continue
            messageBytes = 0
            if (kind == TEXT) return Incoming.Text(text.toByteArray().decodeToString()).also { text.reset() }
        }
    }

    /** [onWritten] reports the payload as it goes out, so a long message on a slow link does not look stalled. */
    fun sendBinary(payload: ByteArray, length: Int, onWritten: (Int) -> Unit) = send(BINARY, payload, length, onWritten)

    /** Sends a normal Close, once. */
    fun sendClose() = writeLock.withLock {
        if (!closeSent) {
            closeSent = true
            send(CLOSE, byteArrayOf(0x03, 0xE8.toByte()))
        }
    }

    // Client frames must be masked. The lock keeps a pong from landing inside a message being written.
    private fun send(opcode: Int, payload: ByteArray, length: Int = payload.size, onWritten: (Int) -> Unit = {}): Unit = writeLock.withLock {
        // Nothing may follow our Close.
        if (closeSent && opcode == PONG) return
        val mask = ByteArray(4).also(random::nextBytes)
        val head = ByteArrayOutputStream()
        head.write(0x80 or opcode)
        val extendedBytes: Int = when {
            length < 126 -> 0
            length < 65536 -> 2
            else -> 8
        }
        head.write(0x80 or if (extendedBytes == 0) length else if (extendedBytes == 2) 126 else 127)
        for (index in extendedBytes - 1 downTo 0) head.write((length.toLong() ushr (8 * index)).toInt())
        head.write(mask)
        output.write(head.toByteArray())
        val chunk = ByteArray(minOf(length, CHUNK_BYTES))
        var offset = 0
        while (offset < length) {
            val count: Int = minOf(chunk.size, length - offset)
            for (i in 0 until count) chunk[i] = (payload[offset + i].toInt() xor mask[(offset + i) and 3].toInt()).toByte()
            output.write(chunk, 0, count)
            offset += count
            onWritten(count)
        }
        output.flush()
    }

    /** Closes the TCP socket underneath, which never blocks and fails whatever is blocked on it, also a later connect. */
    fun abort() {
        try {
            rawSocket.close()
        } catch (_: IOException) {
            // Nothing to do: the socket is being thrown away.
        }
    }
}
