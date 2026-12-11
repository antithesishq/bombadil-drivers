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

/** Serves full-display screenshots over an abstract [LocalServerSocket] (`1`=raw RGBA, `2`=JPEG, `3`=prefetched JPEG). */
internal class ScreenshotServer(private val ui: UiAutomation, private val socketName: String) {
    private val captureLock = Any()
    private val jpegOut = ByteArrayOutputStream(128 * 1024)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "bombadil-screenshot-worker").apply { isDaemon = true } }
    private val prefetchLock = Any()
    private var prefetchedJpeg: Future<ByteArray?>? = null

    fun start() {
        val serverSocket = LocalServerSocket(socketName)
        Thread({
            serverSocket.use { server ->
                while (true) {
                    try { server.accept().use(::serve) } catch (e: Exception) { Log.w(TAG, "screenshot connection ended", e) }
                }
            }
        }, "bombadil-screenshot").apply { isDaemon = true; start() }
    }

    fun clearPrefetch() {
        synchronized(prefetchLock) { prefetchedJpeg.also { prefetchedJpeg = null } }?.cancel(false)
    }

    fun prefetchJpeg() = publishPrefetch(submitJpeg())
    fun newSpeculativeCapture() = SpeculativeCapture()

    inner class SpeculativeCapture {
        private var quietSince = Long.MIN_VALUE
        private var future: Future<ByteArray?>? = null

        fun maybeCapture(currentQuietSince: Long) {
            if (quietSince == currentQuietSince) return
            future?.cancel(false); quietSince = currentQuietSince; future = submitJpeg()
        }

        fun commit(expectedQuietSince: Long?) {
            val matched = future?.takeIf { expectedQuietSince != null && quietSince == expectedQuietSince }
            if (matched != null) publishPrefetch(matched) else { future?.cancel(false); prefetchJpeg() }
            future = null; quietSince = Long.MIN_VALUE
        }

        fun discard() { future?.cancel(false); future = null; quietSince = Long.MIN_VALUE; clearPrefetch() }
    }

    private fun submitJpeg(): Future<ByteArray?> = worker.submit(Callable(::captureJpeg))

    private fun publishPrefetch(future: Future<ByteArray?>) {
        val old = synchronized(prefetchLock) { prefetchedJpeg.also { prefetchedJpeg = future } }
        if (old !== future) old?.cancel(false)
    }

    private fun captureJpeg(): ByteArray? = synchronized(captureLock) {
        val bitmap = ui.takeScreenshot() ?: return null
        try {
            jpegOut.reset()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegOut) && jpegOut.size() > 0) jpegOut.toByteArray() else null
        } finally {
            bitmap.recycle()
        }
    }

    private fun serve(socket: LocalSocket) {
        val input = socket.inputStream
        val output = socket.outputStream
        var current = ByteArray(0); var previous = ByteArray(0)
        var hasPrevious = false; var prevW = 0; var prevH = 0
        val rawHeader = ByteBuffer.allocate(17).order(ByteOrder.LITTLE_ENDIAN)
        val jpegHeader = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)

        while (true) {
            when (val req = input.read()) {
                REQ_JPEG, REQ_JPEG_PREFETCHED -> {
                    hasPrevious = false
                    val jpeg = if (req == REQ_JPEG_PREFETCHED) {
                        synchronized(prefetchLock) { prefetchedJpeg.also { prefetchedJpeg = null } }
                            ?.let { runCatching { it.get() }.getOrNull() } ?: captureJpeg()
                    } else { clearPrefetch(); captureJpeg() }
                    if (jpeg == null) {
                        output.write(REPLY_UNSUPPORTED); output.flush()
                    } else {
                        jpegHeader.clear(); jpegHeader.put(REPLY_JPEG.toByte()).putInt(jpeg.size)
                        output.write(jpegHeader.array()); output.write(jpeg); output.flush()
                    }
                }
                REQ_RAW -> {
                    val bitmap = synchronized(captureLock) { ui.takeScreenshot() }
                    if (bitmap == null) { hasPrevious = false; output.write(REPLY_UNSUPPORTED); output.flush(); continue }
                    try {
                        if (bitmap.config != Bitmap.Config.ARGB_8888 || bitmap.colorSpace != ColorSpace.get(ColorSpace.Named.SRGB) ||
                            bitmap.hasAlpha() || bitmap.width <= 0 || bitmap.height <= 0 || bitmap.rowBytes != bitmap.width * 4
                        ) {
                            hasPrevious = false; output.write(REPLY_UNSUPPORTED); output.flush(); continue
                        }
                        if (current.size != bitmap.byteCount) {
                            current = ByteArray(bitmap.byteCount); previous = ByteArray(bitmap.byteCount); hasPrevious = false
                        }
                        bitmap.copyPixelsToBuffer(ByteBuffer.wrap(current))
                        if (hasPrevious && bitmap.width == prevW && bitmap.height == prevH && Arrays.equals(current, previous)) {
                            output.write(REPLY_UNCHANGED); output.flush(); continue
                        }
                        rawHeader.clear()
                        rawHeader.put(REPLY_RAW.toByte()).putInt(bitmap.width).putInt(bitmap.height).putInt(1).putInt(1)
                        output.write(rawHeader.array()); output.write(current); output.flush()
                        val tmp = previous; previous = current; current = tmp
                        prevW = bitmap.width; prevH = bitmap.height; hasPrevious = true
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
        const val REQ_RAW = 1; const val REQ_JPEG = 2; const val REQ_JPEG_PREFETCHED = 3
        const val REPLY_UNSUPPORTED = 0; const val REPLY_UNCHANGED = 1; const val REPLY_RAW = 2; const val REPLY_JPEG = 3
    }
}
