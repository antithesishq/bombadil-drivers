package me.uzaaft.bombadil.android

import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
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
    private val screenshots = HelperScreenshotClient { forward("$SOCKET-screenshot") }
    private val wakeLock = Any()
    private var wakePort: Int? = null
    private var wakeSocket: Socket? = null

    /**
     * Sends a 1-byte wake signal to `@bombadil-helper-wake` so an in-flight
     * `next()` call breaks out of `frameTimeoutMs` immediately (e.g. when
     * `ActivityController` blocks a foreign intent). Best-effort; never throws.
     */
    fun wake() {
        if (!connected) return
        synchronized(wakeLock) {
            for (attempt in 0..1) {
                val reused = wakeSocket != null
                try {
                    val sock = wakeSocket ?: run {
                        val port = wakePort ?: forward("$SOCKET-wake").also { wakePort = it }
                        Socket().apply {
                            connect(InetSocketAddress("127.0.0.1", port), 1_000)
                            soTimeout = 1_000
                            tcpNoDelay = true
                        }.also { wakeSocket = it }
                    }
                    sock.getOutputStream().apply {
                        write(1)
                        flush()
                    }
                    return
                } catch (_: IOException) {
                    closeWakeSocket()
                    if (reused && attempt == 0) continue
                    return
                } catch (_: Exception) {
                    closeWakeSocket()
                    return
                }
            }
        }
    }

    private fun closeWakeSocket() {
        runCatching { wakeSocket?.close() }
        wakeSocket = null
    }

    /** Starts an asynchronous JPEG capture request so on-device capture overlaps host state serialization. */
    fun beginScreenshotJpeg(usePrefetch: Boolean = false) {
        if (!connected) return
        screenshots.beginJpeg(usePrefetch)
    }

    /** Captures a JPEG on-device through the helper's persistent screenshot socket; null requests fallback. */
    fun screenshotJpeg(usePrefetch: Boolean = false): ByteArray? =
        screenshots.captureJpeg(connected, usePrefetch)

    /** Captures raw RGBA through the helper and encodes PNG on the host; null requests native fallback. */
    fun screenshotPng(): ByteArray? =
        screenshots.capturePng(connected)

    override fun close() {
        synchronized(wakeLock) {
            closeWakeSocket()
            wakePort = null
        }
        screenshots.close()
        super.close()
    }

    override fun cancel() {
        runCatching { wakeSocket?.close() }
        screenshots.cancel()
        super.cancel()
    }

    /** Connects to the helper, installing and starting it first if needed. */
    fun connect() {
        if (open(forward()) && runCatching { ping() }.getOrNull() == apkSha256 && !needsForceQueryableUpgrade()) return
        close()
        install()
        // `am instrument -w` holds the UiAutomation connection, so it must
        // outlive this command. It does under `adb shell`, not `exec-out`.
        adb.run("shell", "nohup am instrument -w $PACKAGE/.Helper >/dev/null 2>&1 &")
        await(30_000, "the helper") { ping() == apkSha256 }
    }

    private fun needsForceQueryableUpgrade(): Boolean {
        val dump = runCatching { adb.shell("dumpsys package $PACKAGE", timeoutSeconds = 5) }.getOrNull() ?: return false
        return "forceQueryable=false" in dump || ("Package [$PACKAGE]" in dump && "forceQueryable=true" !in dump)
    }

    private fun ping() = request("ping")["apkSha256"]?.jsonPrimitive?.content

    private fun install() {
        val file = File.createTempFile("bombadil-helper", ".apk")
        try {
            file.writeBytes(apk)
            try {
                // `--force-queryable` is required on Android 11+ so target apps'
                // GraphicsEnvironment can resolve `gpu_debug_layer_app=me.uzaaft.bombadil.helper`.
                adb.run("install", "-r", "--force-queryable", file.path, timeoutSeconds = 120)
            } catch (e: IllegalStateException) {
                // Signed with another build's key: start over.
                if ("INSTALL_FAILED_UPDATE_INCOMPATIBLE" !in e.message.orEmpty()) throw e
                adb.run("uninstall", PACKAGE)
                adb.run("install", "--force-queryable", file.path, timeoutSeconds = 120)
            }
        } finally {
            file.delete()
        }
    }

    companion object {
        const val PACKAGE = "me.uzaaft.bombadil.helper"
        const val SOCKET = "bombadil-helper"

        val apk: ByteArray by lazy {
            AndroidHelper::class.java.getResourceAsStream("bombadil-helper.apk")?.use { it.readBytes() }
                ?: error("bombadil-helper.apk is missing from the classpath; build with `gradle installDist`")
        }

        val apkSha256: String by lazy {
            MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        }
    }
}
