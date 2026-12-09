package me.uzaaft.bombadil.android

import java.io.BufferedInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Encoding format for Android screenshots sent to Bombadil. */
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

/**
 * Host-side persistent client for the on-device `ScreenshotServer`.
 *
 * Keeps one forwarded TCP connection open across steps, handles framed replies
 * (`0` = unsupported, `1` = unchanged PNG, `2` = raw RGBA, `3` = JPEG), supports
 * overlapping request dispatch via [beginJpeg], and retries once on a stale EOF.
 */
internal class HelperScreenshotClient(
    private val forwardPort: () -> Int,
) : AutoCloseable {
    private var port: Int? = null
    private var socket: Socket? = null
    private var input: BufferedInputStream? = null
    private var output: OutputStream? = null
    private var lastPng: ByteArray? = null
    private var pngEncoder: PngEncoder? = null
    private var inFlightJpegRequest = 0
    @Volatile private var cancelled = false

    /** Starts an asynchronous JPEG capture request so on-device capture overlaps host state serialization. */
    fun beginJpeg(usePrefetch: Boolean = false) {
        if (cancelled || inFlightJpegRequest != 0) return
        val req = if (usePrefetch) REQ_JPEG_PREFETCHED else REQ_JPEG
        try {
            val (_, out) = ensureSocket()
            out.write(req)
            out.flush()
            inFlightJpegRequest = req
        } catch (_: Exception) {
            closeSocket()
        }
    }

    /** Captures a JPEG on-device; returns null to request fallback. */
    fun captureJpeg(connected: Boolean, usePrefetch: Boolean = false): ByteArray? {
        check(!cancelled) { "cancelled" }
        if (!connected) return null
        val defaultReq = if (usePrefetch) REQ_JPEG_PREFETCHED else REQ_JPEG
        val lenBuf = ByteArray(4)
        return exchange(send = { out ->
            val pending = inFlightJpegRequest
            inFlightJpegRequest = 0
            if (pending == 0) {
                out.write(defaultReq)
                out.flush()
            }
        }) { status, stream ->
            when (status) {
                REPLY_UNSUPPORTED -> {
                    lastPng = null
                    Reply.Fallback
                }
                REPLY_JPEG -> {
                    if (!readFully(stream, lenBuf, 4)) {
                        closeSocket()
                        return@exchange Reply.Fallback
                    }
                    val length = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
                    if (length <= 0 || length > MAX_JPEG_BYTES) {
                        closeSocket()
                        return@exchange Reply.Fallback
                    }
                    val jpeg = ByteArray(length)
                    if (!readFully(stream, jpeg, length)) {
                        closeSocket()
                        return@exchange Reply.Fallback
                    }
                    check(!cancelled) { "cancelled" }
                    lastPng = null
                    Reply.Success(jpeg)
                }
                else -> {
                    closeSocket()
                    Reply.Fallback
                }
            }
        }
    }

    /** Captures a raw RGBA frame and encodes it to PNG on the host; returns null to request native fallback. */
    fun capturePng(connected: Boolean): ByteArray? {
        check(!cancelled) { "cancelled" }
        if (!connected) return null
        if (inFlightJpegRequest != 0) closeSocket()
        return exchange(send = { out ->
            out.write(REQ_RAW)
            out.flush()
        }) { status, stream ->
            when (status) {
                REPLY_UNSUPPORTED -> {
                    lastPng = null
                    Reply.Fallback
                }
                REPLY_UNCHANGED -> {
                    val cached = lastPng
                    if (cached != null) {
                        Reply.Success(cached)
                    } else {
                        closeSocket()
                        Reply.Retry
                    }
                }
                REPLY_RAW -> {
                    val encoder = pngEncoder ?: PngEncoder().also { pngEncoder = it }
                    val png = encoder.encode(stream, expectEof = false)
                    check(!cancelled) { "cancelled" }
                    if (png == null) {
                        closeSocket()
                        return@exchange Reply.Fallback
                    }
                    lastPng = png
                    Reply.Success(png)
                }
                else -> {
                    closeSocket()
                    Reply.Fallback
                }
            }
        }
    }

    override fun close() {
        closeSocket()
        pngEncoder?.close()
        pngEncoder = null
    }

    fun cancel() {
        synchronized(this) {
            cancelled = true
            runCatching { socket?.close() }
        }
    }

    private sealed interface Reply {
        class Success(val bytes: ByteArray) : Reply
        data object Fallback : Reply
        data object Retry : Reply
    }

    private fun exchange(
        send: (OutputStream) -> Unit,
        decode: (status: Int, input: BufferedInputStream) -> Reply,
    ): ByteArray? {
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
                when (val reply = decode(status, stream)) {
                    is Reply.Success -> return reply.bytes
                    Reply.Fallback -> return null
                    Reply.Retry -> if (attempt == 0) continue else return null
                }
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
        val existingIn = input
        val existingOut = output
        if (socket != null && existingIn != null && existingOut != null) return existingIn to existingOut
        val localPort = port ?: forwardPort().also { port = it }
        val fresh = synchronized(this) {
            check(!cancelled) { "cancelled" }
            Socket().also { socket = it }
        }
        try {
            fresh.connect(InetSocketAddress("127.0.0.1", localPort), SOCKET_TIMEOUT_MS)
            fresh.soTimeout = SOCKET_TIMEOUT_MS
            fresh.tcpNoDelay = true
            val stream = BufferedInputStream(fresh.getInputStream(), READ_BUFFER_BYTES)
            val out = fresh.getOutputStream()
            input = stream
            output = out
            return stream to out
        } catch (e: IOException) {
            closeSocket()
            throw e
        }
    }

    private fun closeSocket() {
        val open = synchronized(this) {
            val s = socket
            socket = null
            s
        }
        runCatching { open?.close() }
        input = null
        output = null
        inFlightJpegRequest = 0
        lastPng = null
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 10_000
        const val READ_BUFFER_BYTES = 65536
        const val MAX_JPEG_BYTES = 64 * 1024 * 1024
        const val REQ_RAW = 1
        const val REQ_JPEG = 2
        const val REQ_JPEG_PREFETCHED = 3
        const val REPLY_UNSUPPORTED = 0
        const val REPLY_UNCHANGED = 1
        const val REPLY_RAW = 2
        const val REPLY_JPEG = 3

        fun readFully(input: BufferedInputStream, dst: ByteArray, length: Int): Boolean {
            var offset = 0
            while (offset < length) {
                val n = input.read(dst, offset, length - offset)
                if (n <= 0) return false
                offset += n
            }
            return true
        }
    }
}
