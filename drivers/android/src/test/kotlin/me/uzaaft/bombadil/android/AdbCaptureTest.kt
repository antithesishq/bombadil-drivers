package me.uzaaft.bombadil.android

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class AdbCaptureTest {
    @Test
    fun captureSelectsExactDeviceAndPreservesBinaryOutput() {
        ServerSocket(0).use { server ->
            val bytes = ByteArray(256 * 1024) { it.toByte() }
            val peer = CompletableFuture.runAsync {
                for (png in listOf(false, true)) server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    fun request(): String {
                        val size = input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16)
                        return input.readNBytes(size).toString(Charsets.UTF_8)
                    }
                    fun okay() { for (byte in "OKAY".toByteArray()) { output.write(byte.toInt()); output.flush() } }
                    assertEquals("host:transport:device:5555", request())
                    okay()
                    assertEquals(if (png) "shell,v2,raw:screencap -p" else "shell,v2,raw:screencap", request())
                    okay()
                    output.write(shellPacket(2, "diagnostic\r\n".toByteArray()))
                    output.write(shellPacket(1, byteArrayOf()))
                    for (part in bytes.asList().chunked(4093)) output.write(shellPacket(1, part.toByteArray()))
                    output.write(shellPacket(3, byteArrayOf(0)))
                }
            }
            val adb = Adb("device:5555", server = InetSocketAddress("127.0.0.1", server.localPort))
            for (png in listOf(false, true)) assertContentEquals(bytes, adb.screencap(png) { it.readBytes() })
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun shellErrorsAndMalformedPacketsAreNotRetriedEvenAfterCompleteStdout() {
        for (packets in listOf(
            shellPacket(1, byteArrayOf(1, 2, 3)) + shellPacket(2, "denied".toByteArray()) + shellPacket(3, byteArrayOf(7)),
            byteArrayOf(), byteArrayOf(1, 0),
            shellPacket(1, byteArrayOf(1, 2)).dropLast(1).toByteArray(),
            shellPacket(2, byteArrayOf(1, 2)).dropLast(1).toByteArray(),
            shellPacket(3, byteArrayOf()), shellPacket(3, byteArrayOf(0, 0)),
            shellPacket(3, byteArrayOf(0)).dropLast(1).toByteArray(),
            shellPacket(4, byteArrayOf()),
            byteArrayOf(1, -1, -1, -1, -1),
            shellPacket(3, byteArrayOf(0)) + byteArrayOf(0),
            shellPacket(1, ByteArray(100000)), // Complete stdout without exit is not success.
        )) {
            ServerSocket(0).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        repeat(2) {
                            input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                            socket.getOutputStream().write("OKAY".toByteArray())
                        }
                        socket.getOutputStream().write(packets)
                    }
                }
                val adb = Adb("test", adb = "/does-not-exist", server = InetSocketAddress("127.0.0.1", server.localPort))
                val failure = assertFails { adb.screencap { it.readBytes() } }
                assertTrue(failure is IllegalStateException, failure.toString())
                if (packets.contains(7)) assertTrue(failure.message.orEmpty().contains("denied"))
                peer.get(5, TimeUnit.SECONDS)
            }
        }
    }

    @Test
    fun earlyConsumerStillDrainsAndChecksExit() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    repeat(2) {
                        input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                        socket.getOutputStream().write("OKAY".toByteArray())
                    }
                    socket.getOutputStream().write(shellPacket(1, ByteArray(256 * 1024)))
                    socket.getOutputStream().write(shellPacket(2, ByteArray(100000) { 65 }))
                    socket.getOutputStream().write(shellPacket(3, byteArrayOf(9)))
                }
            }
            val adb = Adb("test", server = InetSocketAddress("127.0.0.1", server.localPort))
            assertTrue(assertFails { adb.screencap { it.read() } }.message.orEmpty().contains("exited with 9"))
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun serviceRejectionUsesCliWithoutRetryingAnAcceptedCapture() {
        val directory = java.nio.file.Files.createTempDirectory("adb-rejection").toFile()
        try {
            val cli = java.io.File(directory, "adb").apply {
                writeText("#!/bin/sh\nprintf '%s' \"${'$'}*\"\n")
                setExecutable(true)
            }
            ServerSocket(0).use { server ->
                val peer = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                        socket.getOutputStream().write("OKAY".toByteArray())
                        input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                        socket.getOutputStream().write("FAIL000bunsupported".toByteArray())
                        assertEquals(-1, input.read())
                    }
                }
                val adb = Adb("test", adb = cli.absolutePath, server = InetSocketAddress("127.0.0.1", server.localPort))
                assertEquals("-s test exec-out screencap -p", adb.screencap(true) { it.readBytes().toString(Charsets.UTF_8) })
                peer.get(5, TimeUnit.SECONDS)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cancelWhileReadingShellPayloadClosesTheSocket() {
        ServerSocket(0).use { server ->
            val reading = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    repeat(2) {
                        input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                        socket.getOutputStream().write("OKAY".toByteArray())
                    }
                    socket.getOutputStream().write(shellPacket(1, ByteArray(100)).copyOf(6))
                    reading.countDown()
                    assertEquals(-1, input.read())
                }
            }
            val adb = Adb("test", server = InetSocketAddress("127.0.0.1", server.localPort))
            val capture = CompletableFuture.runAsync { assertFails { adb.screencap { it.readBytes() } } }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            adb.cancel()
            capture.get(5, TimeUnit.SECONDS)
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun captureFailureIsNotRetried() {
        ServerSocket(0).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                    socket.getOutputStream().write("FAIL0007offline".toByteArray())
                }
            }
            val adb = Adb("test", server = InetSocketAddress("127.0.0.1", server.localPort))
            assertTrue(assertFails { adb.screencap { it.readBytes() } }.message.orEmpty().contains("offline"))
            peer.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun cancelClosesCaptureAndResumeAllowsAnotherCapture() {
        ServerSocket(0).use { server ->
            val connected = CountDownLatch(1)
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                    connected.countDown()
                    assertEquals(-1, input.read())
                }
            }
            val adb = Adb("test", server = InetSocketAddress("127.0.0.1", server.localPort))
            val capture = CompletableFuture.runAsync { assertFails { adb.screencap { it.readBytes() } } }
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            adb.cancel()
            capture.get(5, TimeUnit.SECONDS)
            peer.get(5, TimeUnit.SECONDS)
            assertFails { adb.screencap { it.readBytes() } }
            adb.resume()
            val next = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    input.readNBytes(input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16))
                    socket.getOutputStream().write("FAIL0007resumed".toByteArray())
                }
            }
            assertTrue(assertFails { adb.screencap { it.readBytes() } }.message.orEmpty().contains("resumed"))
            next.get(5, TimeUnit.SECONDS)
        }
    }
}

internal fun shellPacket(channel: Int, bytes: ByteArray): ByteArray =
    java.nio.ByteBuffer.allocate(5 + bytes.size).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        .put(channel.toByte()).putInt(bytes.size).put(bytes).array()
