package me.uzaaft.bombadil.android

import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class ScreenshotFormat(val mediaType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
    ;

    companion object {
        fun parse(value: String): ScreenshotFormat = when (value.lowercase()) {
            "jpeg", "jpg" -> JPEG
            "png" -> PNG
            else -> throw IllegalArgumentException("unknown --screenshot-format `$value` (expected `jpeg` or `png`)")
        }
    }
}

/** Persistent host client for the on-device `ScreenshotServer`. */
internal class HelperScreenshotClient(private val forwardPort: () -> Int) : AutoCloseable {
    private var port: Int? = null
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null
    private var lastPng: ByteArray? = null
    private var pngEncoder: PngEncoder? = null
    private var inFlightJpegRequest = 0
    @Volatile private var cancelled = false

    fun beginJpeg(usePrefetch: Boolean = false) {
        if (cancelled || inFlightJpegRequest != 0) return
        val req = if (usePrefetch) REQ_JPEG_PREFETCHED else REQ_JPEG
        try {
            val (_, out) = ensureSocket()
            out.write(req); out.flush()
            inFlightJpegRequest = req
        } catch (_: Exception) {
            closeSocket()
        }
    }

    fun captureJpeg(connected: Boolean, usePrefetch: Boolean = false): ByteArray? {
        check(!cancelled) { "cancelled" }
        if (!connected) return null
        val defaultReq = if (usePrefetch) REQ_JPEG_PREFETCHED else REQ_JPEG
        val lenBuf = ByteArray(4)
        return exchange(send = { out ->
            val pending = inFlightJpegRequest
            inFlightJpegRequest = 0
            if (pending == 0) { out.write(defaultReq); out.flush() }
        }) { status, stream ->
            when (status) {
                REPLY_UNSUPPORTED -> { lastPng = null; null }
                REPLY_JPEG -> {
                    val length = if (readFully(stream, lenBuf, 4)) ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int else -1
                    val jpeg = if (length in 1..MAX_JPEG_BYTES) ByteArray(length) else null
                    if (jpeg == null || !readFully(stream, jpeg, length) || !isValidJpeg(jpeg)) { closeSocket(); null }
                    else { check(!cancelled) { "cancelled" }; lastPng = null; jpeg }
                }
                else -> { closeSocket(); null }
            }
        }
    }

    fun capturePng(connected: Boolean): ByteArray? {
        check(!cancelled) { "cancelled" }
        if (!connected) return null
        if (inFlightJpegRequest != 0) closeSocket()
        return exchange(send = { out -> out.write(REQ_RAW); out.flush() }) { status, stream ->
            when (status) {
                REPLY_UNSUPPORTED -> { lastPng = null; null }
                REPLY_UNCHANGED -> lastPng ?: run { closeSocket(); RETRY }
                REPLY_RAW -> {
                    val png = (pngEncoder ?: PngEncoder().also { pngEncoder = it }).encode(stream, expectEof = false)
                    check(!cancelled) { "cancelled" }
                    if (png == null) { closeSocket(); null } else { lastPng = png; png }
                }
                else -> { closeSocket(); null }
            }
        }
    }

    override fun close() {
        closeSocket()
        port = null
        pngEncoder?.close(); pngEncoder = null
    }

    fun cancel() {
        synchronized(this) { cancelled = true; runCatching { socket?.close() } }
    }

    private fun exchange(send: (OutputStream) -> Unit, decode: (Int, BufferedInputStream) -> ByteArray?): ByteArray? {
        check(!cancelled) { "cancelled" }
        for (attempt in 0..1) {
            val reused = socket != null
            try {
                val (stream, out) = ensureSocket()
                send(out)
                val status = stream.read()
                check(!cancelled) { "cancelled" }
                if (status == -1) {
                    closeSocket()
                    if (reused && attempt == 0) continue
                    return null
                }
                val result = decode(status, stream)
                if (result === RETRY) { if (attempt == 0) continue else return null }
                return result
            } catch (e: IOException) {
                check(!cancelled) { "cancelled" }
                closeSocket()
                if (reused && attempt == 0) continue
                System.err.println("[bombadil-helper] screenshot unavailable, using screencap: ${e.message}")
                return null
            }
        }
        return null
    }

    private fun ensureSocket(): Pair<BufferedInputStream, OutputStream> {
        if (socket != null && input != null && output != null) return input!! to output!!
        val localPort = port ?: forwardPort().also { port = it }
        val fresh = synchronized(this) { check(!cancelled) { "cancelled" }; Socket().also { socket = it } }
        try {
            fresh.connect(InetSocketAddress("127.0.0.1", localPort), SOCKET_TIMEOUT_MS)
            fresh.soTimeout = SOCKET_TIMEOUT_MS
            fresh.tcpNoDelay = true
            val stream = BufferedInputStream(fresh.getInputStream(), READ_BUFFER_BYTES)
            val out = fresh.getOutputStream()
            input = stream; output = out
            return stream to out
        } catch (e: IOException) {
            closeSocket()
            port = null
            throw e
        }
    }

    private fun closeSocket() {
        val open = synchronized(this) { socket.also { socket = null } }
        runCatching { open?.close() }
        input = null; output = null; inFlightJpegRequest = 0; lastPng = null
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 10_000
        const val READ_BUFFER_BYTES = 65536
        const val MAX_JPEG_BYTES = 64 * 1024 * 1024
        const val REQ_RAW = 1; const val REQ_JPEG = 2; const val REQ_JPEG_PREFETCHED = 3
        const val REPLY_UNSUPPORTED = 0; const val REPLY_UNCHANGED = 1; const val REPLY_RAW = 2; const val REPLY_JPEG = 3
        val RETRY = ByteArray(0)

        fun isValidJpeg(bytes: ByteArray): Boolean =
            bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    }
}
