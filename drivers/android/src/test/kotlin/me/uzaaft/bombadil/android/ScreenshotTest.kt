package me.uzaaft.bombadil.android

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.imageio.metadata.IIOMetadataNode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ScreenshotTest {
    @Test
    fun directCapturePreservesPixelsAndDrainsBeforeNativeFallback() {
        val pixels = IntArray(257 * 257) { 0xff000000.toInt() or (it * 7919 and 0xffffff) }
        val native = ByteArrayOutputStream().also { output ->
            val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(0, 0, 0x80102030.toInt())
            ImageIO.write(image, "png", output)
        }.toByteArray()
        val captures = listOf(false to rawScreenshot(257, 257, pixels)) + listOf(
            rawScreenshot(257, 257, pixels, format = 2),
            rawScreenshot(257, 257, pixels, colorspace = 2),
            rawScreenshot(257, 257, pixels.copyOf().apply { this[lastIndex] = 0x80102030.toInt() }),
            byteArrayOf(), rawScreenshot(257, 257, pixels).dropLast(1).toByteArray(),
        ).flatMap { listOf(false to it, true to native) }
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                for ((png, bytes) in captures) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    fun request(): String {
                        val length = input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16)
                        return input.readNBytes(length).toString(Charsets.UTF_8)
                    }
                    assertEquals("host:transport:test", request())
                    output.write("OKAY".toByteArray())
                    assertEquals(if (png) "shell,v2,raw:screencap -p" else "shell,v2,raw:screencap", request())
                    output.write("OKAY".toByteArray())
                    output.write(shellPacket(1, bytes))
                    output.write(shellPacket(3, byteArrayOf(0)))
                }
            }
            val driver = AdbAppDriver(Adb("test", server = InetSocketAddress("127.0.0.1", server.localPort)), "app")
            val decoded = ImageIO.read(driver.screenshotPng()!!.inputStream())
            assertContentEquals(pixels, decoded.getRGB(0, 0, 257, 257, null, 0, 257))
            repeat(5) {
                val actual = driver.screenshotPng()!!
                assertContentEquals(native, actual)
                assertEquals(0x80102030.toInt(), ImageIO.read(actual.inputStream()).getRGB(0, 0))
            }
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun screenshotPreservesEveryPixelAndSrgbWithoutNativeEncoding() {
        val pixels = intArrayOf(
            0xff0180fe.toInt(), 0xfffa027f.toInt(), 0xff443322.toInt(),
            0xffef1003.toInt(), 0xff00ff80.toInt(), 0xff998877.toInt(),
        )
        withScreenshotDriver(rawScreenshot(3, 2, pixels)) { driver, commands, _ ->
            val png = driver.screenshotPng()!!
            val image = ImageIO.read(png.inputStream())
            assertEquals(3, image.width)
            assertEquals(2, image.height)
            assertContentEquals(pixels, image.getRGB(0, 0, 3, 2, null, 0, 3))
            assertTrue(image.colorModel.colorSpace.isCS_sRGB)
            ImageIO.createImageInputStream(png.inputStream()).use { input ->
                val reader = ImageIO.getImageReaders(input).next()
                try {
                    reader.input = input
                    val metadata = reader.getImageMetadata(0).getAsTree("javax_imageio_png_1.0") as IIOMetadataNode
                    val srgb = metadata.getElementsByTagName("sRGB")
                    assertEquals(1, srgb.length)
                    assertEquals("Perceptual", (srgb.item(0) as IIOMetadataNode).getAttribute("renderingIntent"))
                } finally {
                    reader.dispose()
                }
            }
            assertEquals(listOf("-s test exec-out screencap"), commands.readLines())
        }
    }

    @Test
    fun screenshotPreservesRowsAcrossReadAndCompressionBoundaries() {
        val width = 2053
        val height = 31
        val pixels = IntArray(width * height) { i ->
            0xff000000.toInt() or (((i * 37) and 255) shl 16) or (((i * 11) and 255) shl 8) or (i / width)
        }
        withScreenshotDriver(rawScreenshot(width, height, pixels)) { driver, _, _ ->
            val image = ImageIO.read(driver.screenshotPng()!!.inputStream())
            assertEquals(width, image.width)
            assertEquals(height, image.height)
            assertContentEquals(pixels, image.getRGB(0, 0, width, height, null, 0, width))
        }
    }

    @Test
    fun failedCaptureDoesNotReturnAnImageEvenWithCompletePixels() {
        withScreenshotDriver(rawScreenshot(1, 1, intArrayOf(-1))) { driver, commands, _ ->
            File(commands.parentFile, "adb").appendText("exit 7\n")
            val error = assertFailsWith<IllegalStateException> { driver.screenshotPng() }
            assertTrue(error.message.orEmpty().contains("exited with 7"))
        }
    }

    @Test
    fun unsupportedFormatsColorspacesAndAlphaReturnNativePngUnchanged() {
        val opaque = intArrayOf(0xff102030.toInt())
        for (raw in listOf(
            rawScreenshot(1, 1, opaque, format = 2), // RGBX, even though the alpha byte looks opaque.
            rawScreenshot(1, 1, opaque, format = 4), // RGB565.
            rawScreenshot(1, 1, opaque, colorspace = 0),
            rawScreenshot(1, 1, opaque, colorspace = 2), // Display P3 must not be labeled sRGB.
            rawScreenshot(1, 1, opaque, colorspace = 142671872), // Android Dataspace, not screencap's enum.
            rawScreenshot(1, 1, intArrayOf(0x80102030.toInt())),
            rawScreenshot(1, 1, intArrayOf(0x00102030)),
            // Early rejection must drain more than a pipe buffer before awaiting adb's exit.
            rawScreenshot(257, 257, IntArray(257 * 257) { -1 }, format = 2),
            // Reject transparency even after earlier rows have already been compressed.
            rawScreenshot(257, 257, IntArray(257 * 257) { if (it == 257 * 257 - 1) 0x80102030.toInt() else -1 }),
        )) {
            withScreenshotDriver(raw) { driver, commands, native ->
                val png = driver.screenshotPng()!!
                assertContentEquals(native, png)
                assertEquals(0x80102030.toInt(), ImageIO.read(png.inputStream()).getRGB(0, 0))
                assertEquals(listOf("-s test exec-out screencap", "-s test exec-out screencap -p"), commands.readLines())
            }
        }
    }

    @Test
    fun malformedHeadersAndPayloadsFallBackRatherThanEncodingCorruptPixels() {
        val valid = rawScreenshot(1, 1, intArrayOf(-1))
        for (raw in listOf(
            byteArrayOf(), valid.copyOf(15), valid.copyOf(19), valid + byteArrayOf(0),
            valid.copyOfRange(0, 12) + valid.copyOfRange(16, 20), // Old 12-byte header.
            rawScreenshot(0, 1, intArrayOf(-1)),
            rawScreenshot(-1, 1, intArrayOf(-1)),
            rawScreenshot(1, 2, intArrayOf(-1)),
            rawScreenshot(Int.MAX_VALUE, Int.MAX_VALUE, intArrayOf(-1)),
            rawScreenshot(Int.MAX_VALUE / 4 - 4, 1, intArrayOf(-1)), // Do not allocate a row from this truncated header.
            valid + ByteArray(256 * 1024), // Drain trailing output before native fallback.
            ByteBuffer.allocate(20).putInt(1).putInt(1).putInt(1).putInt(1).putInt(-1).array(), // Big endian.
        )) {
            withScreenshotDriver(raw) { driver, commands, native ->
                assertContentEquals(native, driver.screenshotPng())
                assertEquals(2, commands.readLines().size)
            }
        }
    }

    @Test
    fun pngEncoderReusesBuffersAcrossChangingDimensions() {
        val firstPixels = IntArray(7 * 5) { i -> 0xff000000.toInt() or ((i * 53) and 0xffffff) }
        val secondPixels = IntArray(13 * 9) { i -> 0xff000000.toInt() or ((i * 197 + 17) and 0xffffff) }
        val thirdPixels = IntArray(7 * 5) { i -> 0xff000000.toInt() or ((i * 97 + 3) and 0xffffff) }
        val stream = (
            rawScreenshot(7, 5, firstPixels) +
                rawScreenshot(13, 9, secondPixels) +
                rawScreenshot(7, 5, thirdPixels)
            ).inputStream()
        PngEncoder().use { encoder ->
            for ((dims, expected) in listOf(
                (7 to 5) to firstPixels,
                (13 to 9) to secondPixels,
                (7 to 5) to thirdPixels,
            )) {
                val (w, h) = dims
                val png = encoder.encode(stream, expectEof = false)!!
                val image = ImageIO.read(png.inputStream())
                assertEquals(w, image.width)
                assertEquals(h, image.height)
                assertContentEquals(expected, image.getRGB(0, 0, w, h, null, 0, w))
            }
            assertEquals(-1, stream.read())
        }
    }

    @Test
    fun disabledScreenshotsSkipCaptureWithoutInvokingAdb() {
        val driver = AdbAppDriver(Adb("test", adb = "/nonexistent/adb"), "app", screenshots = false)
        assertNull(driver.screenshotPng())
    }
}

private fun rawScreenshot(width: Int, height: Int, pixels: IntArray, format: Int = 1, colorspace: Int = 1): ByteArray {
    val raw = ByteBuffer.allocate(16 + pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    raw.putInt(width).putInt(height).putInt(format).putInt(colorspace)
    for (pixel in pixels) {
        raw.put((pixel ushr 16).toByte()).put((pixel ushr 8).toByte()).put(pixel.toByte()).put((pixel ushr 24).toByte())
    }
    return raw.array()
}

/** Exercise screenshotPng through its public API and an adb process, without a device or driver session. */
private fun withScreenshotDriver(raw: ByteArray, test: (AdbAppDriver, File, ByteArray) -> Unit) {
    val directory = Files.createTempDirectory("bombadil-screenshot-test").toFile()
    try {
        File(directory, "raw").writeBytes(raw)
        val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, 0x80102030.toInt())
        val native = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        File(directory, "native.png").writeBytes(native)
        val commands = File(directory, "commands")
        val adb = File(directory, "adb").apply {
            writeText("""
                |#!/bin/sh
                |dir=${'$'}{0%/*}
                |printf '%s\n' "${'$'}*" >> "${'$'}dir/commands"
                |case "${'$'}*" in
                |  '-s test exec-out screencap') cat "${'$'}dir/raw" ;;
                |  '-s test exec-out screencap -p') cat "${'$'}dir/native.png" ;;
                |  *) exit 1 ;;
                |esac
            """.trimMargin() + "\n")
            setExecutable(true)
        }
        test(AdbAppDriver(Adb("test", adb.absolutePath), "app"), commands, native)
    } finally {
        directory.deleteRecursively()
    }
}
