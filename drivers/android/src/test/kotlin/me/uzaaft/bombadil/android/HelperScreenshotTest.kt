package me.uzaaft.bombadil.android

import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelperScreenshotTest {
    @Test
    fun persistentConnectionReusesUnchangedPngAndHandlesUnsupportedFallback() = withHelper { helper, server ->
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // 1. Raw frame (status 2), deliberately fragmented byte-by-byte.
                assertEquals(1, input.read())
                val first = framedRaw(1, 1, 1, byteArrayOf(0x12, 0x34, 0x56, -1))
                first.forEach { output.write(it.toInt()) }
                output.flush()
                // 2. Unchanged frame (status 1) reuses cached PNG on the same socket.
                assertEquals(1, input.read())
                output.write(1)
                output.flush()
                // 3. Unsupported format (status 0) requests native fallback without dropping socket.
                assertEquals(1, input.read())
                output.write(0)
                output.flush()
                // 4. Subsequent raw frame on the same socket succeeds.
                assertEquals(1, input.read())
                output.write(framedRaw(1, 1, 1, byteArrayOf(0x65, 0x43, 0x21, -1)))
                output.flush()
            }
        }
        val first = helper.screenshotPng()!!
        assertEquals(0xff123456.toInt(), ImageIO.read(first.inputStream()).getRGB(0, 0))
        val unchanged = helper.screenshotPng()!!
        assertContentEquals(first, unchanged)
        assertNull(helper.screenshotPng())
        val next = helper.screenshotPng()!!
        assertEquals(0xff654321.toInt(), ImageIO.read(next.inputStream()).getRGB(0, 0))
        assertEquals(true, helper.request("ping")["ok"].toString().toBoolean())
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun stalePersistentSocketReconnectsOnceAutomatically() = withHelper { helper, server ->
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                socket.getOutputStream().write(framedRaw(1, 1, 1, byteArrayOf(0x11, 0x22, 0x33, -1)))
                socket.getOutputStream().flush()
                // Close after serving one frame to simulate a dropped connection.
                assertEquals(1, socket.getInputStream().read())
            }
            server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                socket.getOutputStream().write(framedRaw(1, 1, 1, byteArrayOf(0x44, 0x55, 0x66, -1)))
                socket.getOutputStream().flush()
            }
        }
        assertEquals(0xff112233.toInt(), ImageIO.read(helper.screenshotPng()!!.inputStream()).getRGB(0, 0))
        assertEquals(0xff445566.toInt(), ImageIO.read(helper.screenshotPng()!!.inputStream()).getRGB(0, 0))
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun cancellationClosesBlockedTransferAndNeverRequestsFallback() = withHelper { helper, server ->
        val accepted = CountDownLatch(1)
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                accepted.countDown()
                assertEquals(-1, socket.getInputStream().read())
            }
        }
        val pending = CompletableFuture.supplyAsync { runCatching { helper.screenshotPng() } }
        assertTrue(accepted.await(3, TimeUnit.SECONDS))
        helper.cancel()
        assertTrue(pending.get(3, TimeUnit.SECONDS).isFailure)
        assertFailsWith<IllegalStateException> { helper.screenshotPng() }
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun persistentJpegCaptureAndFallback() = withHelper { helper, server ->
        val sampleJpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0xff.toByte(), 0xd9.toByte())
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // 1. Valid JPEG (status 3 + 4B LE len + payload).
                assertEquals(2, input.read())
                val frame = ByteBuffer.allocate(5 + sampleJpeg.size).order(ByteOrder.LITTLE_ENDIAN)
                    .put(3.toByte()).putInt(sampleJpeg.size).put(sampleJpeg).array()
                output.write(frame)
                output.flush()
                // 2. Unsupported/failed (status 0) keeps socket open.
                assertEquals(2, input.read())
                output.write(0)
                output.flush()
                // 3. Subsequent JPEG on the same socket succeeds.
                assertEquals(2, input.read())
                output.write(frame)
                output.flush()
            }
        }
        assertContentEquals(sampleJpeg, helper.screenshotJpeg())
        assertNull(helper.screenshotJpeg())
        assertContentEquals(sampleJpeg, helper.screenshotJpeg())
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun beginScreenshotJpegOverlapsRequestAndConsumesSingleReply() = withHelper { helper, server ->
        val sampleJpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0xff.toByte(), 0xd9.toByte())
        val requestReceived = CountDownLatch(1)
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                // Prefetched request byte (3) arrives as soon as beginScreenshotJpeg is called.
                assertEquals(3, input.read())
                requestReceived.countDown()
                val frame = ByteBuffer.allocate(5 + sampleJpeg.size).order(ByteOrder.LITTLE_ENDIAN)
                    .put(3.toByte()).putInt(sampleJpeg.size).put(sampleJpeg).array()
                output.write(frame)
                output.flush()
                // Next non-prefetched request sends byte 2.
                assertEquals(2, input.read())
                output.write(frame)
                output.flush()
            }
        }
        helper.beginScreenshotJpeg(usePrefetch = true)
        assertTrue(requestReceived.await(3, TimeUnit.SECONDS))
        assertContentEquals(sampleJpeg, helper.screenshotJpeg(usePrefetch = true))
        assertContentEquals(sampleJpeg, helper.screenshotJpeg(usePrefetch = false))
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun truncatedAndUnavailableCaptureRequestNativeFallback() = withHelper { helper, server ->
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                socket.getOutputStream().write(byteArrayOf(2, 1, 2, 3))
            }
        }
        assertNull(helper.screenshotPng())
        peer.get(3, TimeUnit.SECONDS)
        server.close()
        assertNull(helper.screenshotPng())
    }

    private fun framedRaw(width: Int, height: Int, format: Int, pixels: ByteArray): ByteArray =
        ByteBuffer.allocate(17 + pixels.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(2.toByte())
            .putInt(width).putInt(height).putInt(format).putInt(1)
            .put(pixels).array()

    private fun withHelper(block: (AndroidHelper, ServerSocket) -> Unit) {
        val directory = Files.createTempDirectory("helper-screenshot").toFile()
        try {
            ServerSocket(0).use { control ->
                ServerSocket(0).use { screenshots ->
                    val fake = directory.resolve("adb").apply {
                        writeText("""#!/bin/sh
                            |printf '%s\n' 'test tcp:${control.localPort} localabstract:bombadil-helper' 'test tcp:${screenshots.localPort} localabstract:bombadil-helper-screenshot'
                            |""".trimMargin())
                        setExecutable(true)
                    }
                    val helper = AndroidHelper(Adb("test", adb = fake.path))
                    val controlPeer = CompletableFuture.runAsync {
                        control.accept().use { socket ->
                            val input = socket.getInputStream().bufferedReader()
                            val output = socket.getOutputStream().bufferedWriter()
                            while (input.readLine() != null) {
                                output.write("""{"ok":true,"apkSha256":"${AndroidHelper.apkSha256}"}""")
                                output.newLine(); output.flush()
                            }
                        }
                    }
                    try {
                        helper.connect()
                        block(helper, screenshots)
                    } finally {
                        helper.cancel()
                        controlPeer.get(3, TimeUnit.SECONDS)
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
