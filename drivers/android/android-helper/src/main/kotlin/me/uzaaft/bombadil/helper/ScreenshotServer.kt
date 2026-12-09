package me.uzaaft.bombadil.helper

import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.util.Log
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Serves full-display screenshots over an abstract [LocalServerSocket] so
 * binary image transfers stay off the JSON control connection and can be
 * cancelled independently of actions.
 *
 * Persistent framed protocol:
 * - Request `1` (raw RGBA for host PNG): replies `0` = unsupported,
 *   `1` = unchanged (host reuses cached PNG), or `2` + 16-byte LE header + RGBA pixels.
 * - Request `2` (fresh JPEG q50): replies `0` = unsupported, or
 *   `3` + 4-byte LE length + JPEG bytes.
 * - Request `3` (prefetched JPEG if ready, else fresh): same reply framing as `2`.
 */
internal class ScreenshotServer(
    private val ui: UiAutomation,
    private val socketName: String,
) {
    private val captureLock = Any()
    private val jpegOut = ByteArrayOutputStream(128 * 1024)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bombadil-screenshot-worker").apply { isDaemon = true }
    }
    private val prefetchLock = Any()
    private var prefetchedJpeg: Future<ByteArray?>? = null

    /** Starts accepting persistent screenshot connections on a background daemon thread. */
    fun start() {
        val serverSocket = LocalServerSocket(socketName)
        Thread({
            serverSocket.use { server ->
                while (true) {
                    try {
                        server.accept().use { serve(it) }
                    } catch (e: Exception) {
                        Log.w(TAG, "screenshot connection ended", e)
                    }
                }
            }
        }, "bombadil-screenshot").apply { isDaemon = true; start() }
    }

    /** Discards any previously prefetched JPEG (called before starting a new action). */
    fun clearPrefetch() {
        val old = synchronized(prefetchLock) {
            val prev = prefetchedJpeg
            prefetchedJpeg = null
            prev
        }
        old?.cancel(false)
    }

    /** Launches an asynchronous JPEG capture to overlap with tree extraction. */
    fun prefetchJpeg() {
        publishPrefetch(submitJpeg())
    }

    /** Creates a speculative capture tracker for a single `next()` settle loop. */
    fun newSpeculativeCapture(): SpeculativeCapture = SpeculativeCapture()

    /**
     * Tracks a speculative JPEG capture started during the quiet tail of `next()`,
     * committing it only if no newer frame or accessibility event arrived.
     */
    inner class SpeculativeCapture {
        private var quietSince = Long.MIN_VALUE
        private var future: Future<ByteArray?>? = null

        fun maybeCapture(currentQuietSince: Long) {
            if (quietSince == currentQuietSince) return
            future?.cancel(false)
            quietSince = currentQuietSince
            future = submitJpeg()
        }

        fun commit(expectedQuietSince: Long?) {
            val matched = future?.takeIf {
                expectedQuietSince != null && quietSince != Long.MIN_VALUE && quietSince == expectedQuietSince
            }
            if (matched != null) {
                publishPrefetch(matched)
            } else {
                future?.cancel(false)
                prefetchJpeg()
            }
            future = null
            quietSince = Long.MIN_VALUE
        }

        fun discard() {
            future?.cancel(false)
            future = null
            quietSince = Long.MIN_VALUE
            clearPrefetch()
        }
    }

    private fun submitJpeg(): Future<ByteArray?> = worker.submit(Callable { captureJpeg() })

    private fun publishPrefetch(future: Future<ByteArray?>) {
        val old = synchronized(prefetchLock) {
            val prev = prefetchedJpeg
            prefetchedJpeg = future
            prev
        }
        if (old !== future) old?.cancel(false)
    }

    private fun takePrefetch(): Future<ByteArray?>? = synchronized(prefetchLock) {
        val pending = prefetchedJpeg
        prefetchedJpeg = null
        pending
    }

    /** Captures and compresses a JPEG on-device; serialized so prefetches never overlap `takeScreenshot()`. */
    private fun captureJpeg(): ByteArray? = synchronized(captureLock) {
        val bitmap = ui.takeScreenshot() ?: return null
        try {
            jpegOut.reset()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegOut) || jpegOut.size() <= 0) {
                return null
            }
            return jpegOut.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun serve(socket: LocalSocket) {
        val input = socket.inputStream
        val output = socket.outputStream
        var current = ByteArray(0)
        var previous = ByteArray(0)
        var hasPrevious = false
        var previousWidth = 0
        var previousHeight = 0
        val rawHeader = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
        val jpegHeader = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)

        while (true) {
            // Wait for an explicit request: adb forward may probe a listening socket.
            val req = input.read()
            when (req) {
                REQ_JPEG, REQ_JPEG_PREFETCHED -> {
                    hasPrevious = false
                    val jpeg = if (req == REQ_JPEG_PREFETCHED) {
                        val pending = takePrefetch()
                        if (pending != null) runCatching { pending.get() }.getOrNull() ?: captureJpeg() else captureJpeg()
                    } else {
                        clearPrefetch()
                        captureJpeg()
                    }
                    if (jpeg == null) {
                        output.write(REPLY_UNSUPPORTED)
                        output.flush()
                    } else {
                        jpegHeader.clear()
                        jpegHeader.put(REPLY_JPEG.toByte())
                        jpegHeader.putInt(jpeg.size)
                        output.write(jpegHeader.array())
                        output.write(jpeg)
                        output.flush()
                    }
                }
                REQ_RAW -> {
                    val bitmap = synchronized(captureLock) { ui.takeScreenshot() }
                    if (bitmap == null) {
                        hasPrevious = false
                        output.write(REPLY_UNSUPPORTED)
                        output.flush()
                        continue
                    }
                    try {
                        // Leave color/alpha conversion and unsupported formats to native screencap.
                        if (bitmap.config != Bitmap.Config.ARGB_8888 ||
                            bitmap.colorSpace != ColorSpace.get(ColorSpace.Named.SRGB) || bitmap.hasAlpha() ||
                            bitmap.width <= 0 || bitmap.height <= 0 || bitmap.rowBytes != bitmap.width * 4) {
                            hasPrevious = false
                            output.write(REPLY_UNSUPPORTED)
                            output.flush()
                            continue
                        }
                        val byteCount = bitmap.byteCount
                        if (current.size != byteCount) {
                            current = ByteArray(byteCount)
                            previous = ByteArray(byteCount)
                            hasPrevious = false
                        }
                        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(current))
                        if (hasPrevious && bitmap.width == previousWidth && bitmap.height == previousHeight &&
                            Arrays.equals(current, previous)) {
                            output.write(REPLY_UNCHANGED)
                            output.flush()
                            continue
                        }
                        rawHeader.clear()
                        rawHeader.put(REPLY_RAW.toByte())
                        rawHeader.putInt(bitmap.width)
                        rawHeader.putInt(bitmap.height)
                        rawHeader.putInt(1)
                        rawHeader.putInt(1)
                        output.write(rawHeader.array())
                        output.write(current)
                        output.flush()
                        val tmp = previous
                        previous = current
                        current = tmp
                        previousWidth = bitmap.width
                        previousHeight = bitmap.height
                        hasPrevious = true
                    } finally {
                        bitmap.recycle()
                    }
                }
                else -> return
            }
        }
    }

    private companion object {
        const val TAG = "BombadilScreenshot"
        const val JPEG_QUALITY = 50
        const val REQ_RAW = 1
        const val REQ_JPEG = 2
        const val REQ_JPEG_PREFETCHED = 3
        const val REPLY_UNSUPPORTED = 0
        const val REPLY_UNCHANGED = 1
        const val REPLY_RAW = 2
        const val REPLY_JPEG = 3
    }
}
