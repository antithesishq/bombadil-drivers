package me.uzaaft.bombadil.android

import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Talks to the on-device helper (`android-helper/`): an instrumentation
 * that keeps a UiAutomation connection open and answers line-delimited
 * JSON requests on the abstract socket `bombadil-helper`, reached through
 * `adb forward`.
 *
 * Requests are objects with a `cmd`; every response has `ok`, and `error`
 * when it's false:
 * - `ping` → `apkSha256` of the running helper.
 * - `tree` → `state` (focused package, activity and window title, and the
 *   pruned node tree of every interactive window), `buildMs`.
 * - `settle` `quietMs` `timeoutMs` → `state`, `stable`, `trees`: waits for
 *   `quietMs` without accessibility events and fetches the tree, until two
 *   trees agree. For a session's first state.
 * - `next` `gapMs` `foreignGapMs` `appPackage` `frameTimeoutMs` `windowTimeoutMs` `drainMaxMs` →
 *   `state`, `signal` (`frame`, `activity`, `window`, `timeout`, `windowCap`,
 *   `drainCap`), `waitMs`, `firstFrameMs`, `frames`, `buildMs`: after an
 *   action, waits for the app's response (frames presented, or an activity or window
 *   change) and returns the tree, best effort.
 * - `await` `fromTop` `gapMs` `windowTimeoutMs` → `state`, `signal`
 *   (`activity`, `windowCap`): after the in-process agent saw the app
 *   start or finish an activity, waits until the top activity is no
 *   longer `fromTop` and its window is active and quiet.
 * - `click`/`longClick` `node`, `setText` `node`? `text` `replace`?,
 *   `scroll` `node` `direction` → `done`, then `via` (`action` or
 *   `input`) or `reason`: an accessibility action on the node from the
 *   last `tree`, falling back to injected touches at its centre.
 * - `tap` `x` `y`, `swipe` `x1` `y1` `x2` `y2` `durationMs`, `key`
 *   `code`, `global` `action` (`back`, `home`).
 *
 * The helper outlives sessions: [connect] reuses one that's running the
 * same APK, and otherwise installs and starts it.
 */
class AndroidHelper(adb: Adb) : DeviceSocket(adb, SOCKET) {
    private var screenshotPort: Int? = null
    private var capture: Socket? = null
    private var captureIn: BufferedInputStream? = null
    private var captureOut: OutputStream? = null
    private var lastPng: ByteArray? = null
    private var pngEncoder: PngEncoder? = null
    private var inFlightJpegRequest: Int = 0
    @Volatile private var captureCancelled = false

    /** Starts an asynchronous JPEG capture request so on-device capture overlaps host state serialization. */
    fun beginScreenshotJpeg(usePrefetch: Boolean = false) {
        if (captureCancelled || !connected || inFlightJpegRequest != 0) return
        val req = if (usePrefetch) 3 else 2
        try {
            val (_, output) = ensureScreenshotSocket()
            output.write(req)
            output.flush()
            inFlightJpegRequest = req
        } catch (_: Exception) {
            closeScreenshotSocket()
        }
    }

    /** Captures a JPEG on-device through the helper's persistent screenshot socket; null requests fallback. */
    fun screenshotJpeg(usePrefetch: Boolean = false): ByteArray? {
        check(!captureCancelled) { "cancelled" }
        if (!connected) return null
        val lenBuf = ByteArray(4)
        val defaultReq = if (usePrefetch) 3 else 2
        for (attempt in 0..1) {
            val pendingReq = inFlightJpegRequest
            inFlightJpegRequest = 0
            val reused = capture != null
            try {
                val (input, output) = ensureScreenshotSocket()
                if (pendingReq == 0) {
                    output.write(defaultReq)
                    output.flush()
                }
                val status = input.read()
                check(!captureCancelled) { "cancelled" }
                when (status) {
                    -1 -> {
                        closeScreenshotSocket()
                        if (reused && attempt == 0) continue
                        return null
                    }
                    0 -> {
                        lastPng = null
                        return null
                    }
                    3 -> {
                        if (!readFully(input, lenBuf, 4)) {
                            closeScreenshotSocket()
                            return null
                        }
                        val length = ByteBuffer.wrap(lenBuf).order(ByteOrder.LITTLE_ENDIAN).int
                        if (length <= 0 || length > MAX_JPEG_BYTES) {
                            closeScreenshotSocket()
                            return null
                        }
                        val jpeg = ByteArray(length)
                        if (!readFully(input, jpeg, length)) {
                            closeScreenshotSocket()
                            return null
                        }
                        check(!captureCancelled) { "cancelled" }
                        lastPng = null
                        return jpeg
                    }
                    else -> {
                        closeScreenshotSocket()
                        return null
                    }
                }
            } catch (e: IOException) {
                check(!captureCancelled) { "cancelled" }
                closeScreenshotSocket()
                if (reused && attempt == 0) continue
                System.err.println("[bombadil-helper] screenshot unavailable, using screencap: ${e.message}")
                return null
            }
        }
        return null
    }

    /** Captures through the existing instrumentation on a persistent socket; null requests native fallback. */
    fun screenshotPng(): ByteArray? {
        check(!captureCancelled) { "cancelled" }
        if (!connected) return null
        if (inFlightJpegRequest != 0) closeScreenshotSocket()
        for (attempt in 0..1) {
            val reused = capture != null
            try {
                val (input, output) = ensureScreenshotSocket()
                output.write(1)
                output.flush()
                val status = input.read()
                check(!captureCancelled) { "cancelled" }
                when (status) {
                    -1 -> {
                        closeScreenshotSocket()
                        if (reused && attempt == 0) continue
                        return null
                    }
                    0 -> {
                        lastPng = null
                        return null
                    }
                    1 -> {
                        val cached = lastPng
                        if (cached != null) return cached
                        closeScreenshotSocket()
                        if (attempt == 0) continue
                        return null
                    }
                    2 -> {
                        val encoder = pngEncoder ?: PngEncoder().also { pngEncoder = it }
                        val png = encoder.encode(input, expectEof = false)
                        check(!captureCancelled) { "cancelled" }
                        if (png == null) {
                            // Stream may have stopped mid-frame on an unsupported pixel/header.
                            closeScreenshotSocket()
                            return null
                        }
                        lastPng = png
                        return png
                    }
                    else -> {
                        closeScreenshotSocket()
                        return null
                    }
                }
            } catch (e: IOException) {
                check(!captureCancelled) { "cancelled" }
                closeScreenshotSocket()
                if (reused && attempt == 0) continue
                System.err.println("[bombadil-helper] screenshot unavailable, using screencap: ${e.message}")
                return null
            }
        }
        return null
    }

    private fun ensureScreenshotSocket(): Pair<BufferedInputStream, OutputStream> {
        val existingIn = captureIn
        val existingOut = captureOut
        if (capture != null && existingIn != null && existingOut != null) return existingIn to existingOut
        val port = screenshotPort ?: forward("$SOCKET-screenshot").also { screenshotPort = it }
        val socket = synchronized(this) {
            check(!captureCancelled) { "cancelled" }
            Socket().also { capture = it }
        }
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 10_000)
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 65536)
            val output = socket.getOutputStream()
            captureIn = input
            captureOut = output
            return input to output
        } catch (e: IOException) {
            closeScreenshotSocket()
            throw e
        }
    }

    private fun closeScreenshotSocket() {
        val socket = synchronized(this) {
            val s = capture
            capture = null
            s
        }
        runCatching { socket?.close() }
        captureIn = null
        captureOut = null
        inFlightJpegRequest = 0
        lastPng = null
    }

    override fun close() {
        closeScreenshotSocket()
        pngEncoder?.close()
        pngEncoder = null
        super.close()
    }

    override fun cancel() {
        synchronized(this) {
            captureCancelled = true
            runCatching { capture?.close() }
        }
        super.cancel()
    }

    /** Connects to the helper, installing and starting it first if needed. */
    fun connect() {
        if (open(forward()) && runCatching { ping() }.getOrNull() == apkSha256) return
        close()
        install()
        // `am instrument -w` holds the UiAutomation connection, so it must
        // outlive this command. It does under `adb shell`, not `exec-out`.
        adb.run("shell", "nohup am instrument -w $PACKAGE/.Helper >/dev/null 2>&1 &")
        await(30_000, "the helper") { ping() == apkSha256 }
    }

    private fun ping() = request("ping")["apkSha256"]?.jsonPrimitive?.content

    private fun install() {
        val file = File.createTempFile("bombadil-helper", ".apk")
        try {
            file.writeBytes(apk)
            try {
                adb.run("install", "-r", file.path, timeoutSeconds = 120)
            } catch (e: IllegalStateException) {
                // Signed with another build's key: start over.
                if ("INSTALL_FAILED_UPDATE_INCOMPATIBLE" !in e.message.orEmpty()) throw e
                adb.run("uninstall", PACKAGE)
                adb.run("install", file.path, timeoutSeconds = 120)
            }
        } finally {
            file.delete()
        }
    }

    companion object {
        const val PACKAGE = "me.uzaaft.bombadil.helper"
        const val SOCKET = "bombadil-helper"
        private const val MAX_JPEG_BYTES = 64 * 1024 * 1024

        private fun readFully(input: BufferedInputStream, dst: ByteArray, length: Int): Boolean {
            var offset = 0
            while (offset < length) {
                val n = input.read(dst, offset, length - offset)
                if (n <= 0) return false
                offset += n
            }
            return true
        }

        val apk: ByteArray by lazy {
            AndroidHelper::class.java.getResourceAsStream("bombadil-helper.apk")?.use { it.readBytes() }
                ?: error("bombadil-helper.apk is missing from the classpath; build with `gradle installDist`")
        }

        val apkSha256: String by lazy {
            MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        }
    }
}
