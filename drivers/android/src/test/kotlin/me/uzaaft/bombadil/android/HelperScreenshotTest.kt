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
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelperScreenshotTest {
    @Test
    fun binaryCaptureAndUnsupportedFallbackKeepControlConnectionUsable() = withHelper { helper, server ->
        val peer = CompletableFuture.runAsync {
            for (format in listOf(1, 2)) server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                val raw = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(1).putInt(1).putInt(format).putInt(1)
                    .put(byteArrayOf(0x12, 0x34, 0x56, -1)).array()
                // Deliberately fragment the header and pixels.
                raw.forEach { socket.getOutputStream().write(it.toInt()) }
            }
        }
        val png = helper.screenshotPng()!!
        assertEquals(0xff123456.toInt(), ImageIO.read(png.inputStream()).getRGB(0, 0))
        assertNull(helper.screenshotPng())
        assertEquals(true, helper.request("ping")["ok"].toString().toBoolean())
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
    fun truncatedAndUnavailableCaptureRequestNativeFallback() = withHelper { helper, server ->
        val peer = CompletableFuture.runAsync {
            server.accept().use { socket ->
                assertEquals(1, socket.getInputStream().read())
                socket.getOutputStream().write(byteArrayOf(1, 2, 3))
            }
        }
        assertNull(helper.screenshotPng())
        peer.get(3, TimeUnit.SECONDS)
        server.close()
        assertNull(helper.screenshotPng())
    }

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
