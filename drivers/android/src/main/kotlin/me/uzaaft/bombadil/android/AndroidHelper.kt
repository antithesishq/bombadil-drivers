package me.uzaaft.bombadil.android

import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** Host client for the on-device `android-helper/` UiAutomation instrumentation (`@bombadil-helper`). */
class AndroidHelper(adb: Adb) : DeviceSocket(adb, SOCKET) {
    private val screenshots = HelperScreenshotClient { forward("$SOCKET-screenshot") }
    private val wakeLock = Any()
    private var wakePort: Int? = null
    @Volatile private var wakeSocket: Socket? = null

    /** Sends a 1-byte wake signal to `@bombadil-helper-wake` to interrupt an in-flight `next()`. */
    fun wake() {
        if (!connected) return
        synchronized(wakeLock) {
            for (attempt in 0..1) {
                val reused = wakeSocket != null
                try {
                    val sock = wakeSocket ?: Socket().apply {
                        val port = wakePort ?: forward("$SOCKET-wake").also { wakePort = it }
                        connect(InetSocketAddress("127.0.0.1", port), 1_000)
                        soTimeout = 1_000
                        tcpNoDelay = true
                    }.also { wakeSocket = it }
                    sock.getOutputStream().apply { write(1); flush() }
                    return
                } catch (_: IOException) {
                    closeWakeSocket()
                    if (!reused || attempt > 0) return
                } catch (_: Exception) {
                    closeWakeSocket()
                    return
                }
            }
        }
    }

    private fun closeWakeSocket() {
        val open = wakeSocket
        wakeSocket = null
        runCatching { open?.close() }
    }

    fun beginScreenshotJpeg(usePrefetch: Boolean = false) {
        if (connected) screenshots.beginJpeg(usePrefetch)
    }

    fun screenshotJpeg(usePrefetch: Boolean = false): ByteArray? = screenshots.captureJpeg(connected, usePrefetch)

    fun screenshotPng(): ByteArray? = screenshots.capturePng(connected)

    override fun close() {
        synchronized(wakeLock) { closeWakeSocket(); wakePort = null }
        screenshots.close()
        super.close()
    }

    override fun cancel() {
        val open = wakeSocket
        runCatching { open?.close() }
        screenshots.cancel()
        super.cancel()
    }

    fun connect() {
        if (open(forward()) && runCatching { ping() }.getOrNull() == apkSha256) return
        close()
        install()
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

        val apk: ByteArray by lazy {
            AndroidHelper::class.java.getResourceAsStream("bombadil-helper.apk")?.use { it.readBytes() }
                ?: error("bombadil-helper.apk is missing from the classpath; build with `gradle installDist`")
        }

        val apkSha256: String by lazy { sha256Hex(apk) }
    }
}
