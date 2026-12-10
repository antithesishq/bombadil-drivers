package me.uzaaft.bombadil.android

import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GpuFrameMonitorTest {
    @Test
    fun parsesHelloAndFrameEventsAndEnvFlags() {
        val hello = assertIs<GpuFrameMonitor.Event.Hello>(
            GpuFrameMonitor.parseEvent("""{"type":"hello","pid":4242,"renderer":"gles","seq":7,"tsNs":123456789}"""),
        )
        assertEquals(4242, hello.pid)
        assertEquals("gles", hello.renderer)
        assertEquals(7L, hello.seq)
        assertEquals(123456789L, hello.tsNs)

        val frame = assertIs<GpuFrameMonitor.Event.Frame>(
            GpuFrameMonitor.parseEvent("""{"type":"frame","renderer":"vulkan","seq":8,"tsNs":223456789}"""),
        )
        assertEquals("vulkan", frame.renderer)
        assertEquals(8L, frame.seq)
        assertEquals(223456789L, frame.tsNs)

        assertNull(GpuFrameMonitor.parseEvent("garbage"))
        assertNull(GpuFrameMonitor.parseEvent("""{"type":"other"}"""))
        assertNull(GpuFrameMonitor.parseEvent("""{"type":"frame","renderer":"gles"}"""))

        assertFalse(GpuFrameMonitor.isDisabledByEnv(null))
        assertFalse(GpuFrameMonitor.isDisabledByEnv("0"))
        assertTrue(GpuFrameMonitor.isDisabledByEnv("1"))
        assertTrue(GpuFrameMonitor.isDisabledByEnv("true"))

        assertEquals(3, GpuFrameMonitor.maxFramesFromEnv(null))
        assertEquals(3, GpuFrameMonitor.maxFramesFromEnv("invalid"))
        assertEquals(1, GpuFrameMonitor.maxFramesFromEnv("0"))
        assertEquals(5, GpuFrameMonitor.maxFramesFromEnv("5"))
    }

    @Test
    fun skipsNonDebuggableReleaseApkCleanlyWithoutTouchingSettings() {
        val dir = Files.createTempDirectory("bombadil-gpu-nondebug").toFile()
        try {
            val commands = File(dir, "commands")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"run-as "*)
                    |    echo "run-as: package not debuggable: com.example.release" >&2
                    |    exit 1
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val monitor = GpuFrameMonitor(Adb("test", adbStub.absolutePath), "com.example.release")
            assertFalse(monitor.prepare())
            assertFalse(monitor.isPrepared)
            assertFalse(monitor.connect(timeoutMs = 100))
            assertFalse(monitor.isConnected)
            monitor.close()

            val ran = commands.readLines()
            assertTrue(ran.none { "settings put" in it || "settings delete" in it })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun settlesSingleFrameCapsContinuousBurstInterruptsImmediatelyAndReconnects() {
        val dir = Files.createTempDirectory("bombadil-gpu-proto").toFile()
        val server1 = MockGpuServer(pid = 4242, renderer = "gles")
        val server2 = MockGpuServer(pid = 5151, renderer = "vulkan")
        try {
            val commands = File(dir, "commands")
            val pidFile = File(dir, "pid").apply { writeText("4242") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"run-as com.example.debug echo debuggable"*)
                    |    echo debuggable
                    |    exit 0
                    |    ;;
                    |  *"pidof com.example.debug"*)
                    |    cat '${pidFile.path}'
                    |    exit 0
                    |    ;;
                    |  *"forward --list"*)
                    |    echo "test tcp:${server1.port} localabstract:bombadil-gles-4242"
                    |    echo "test tcp:${server2.port} localabstract:bombadil-vk-5151"
                    |    exit 0
                    |    ;;
                    |  *"forward tcp:0"*)
                    |    exit 1
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }

            val monitor = GpuFrameMonitor(Adb("test", adbStub.absolutePath), "com.example.debug")
            try {
                assertTrue(monitor.prepare())
                assertTrue(monitor.isPrepared)
                assertTrue(monitor.connect(timeoutMs = 1_000))
                assertTrue(monitor.isConnected)
                assertEquals(4242, monitor.currentPid)
                assertEquals("gles", monitor.activeRenderer())

                // 1) Single-frame burst settles cleanly after quietGapMs.
                val seq1 = monitor.currentSeq()
                thread(isDaemon = true) {
                    Thread.sleep(10)
                    server1.emitFrame(1)
                }
                val r1 = monitor.awaitQuiescence(afterSeq = seq1, firstFrameTimeoutMs = 500, quietGapMs = 30, maxFrames = 3)
                assertTrue(r1.settled)
                assertEquals(1, r1.frames)
                assertEquals("frame", r1.signal)
                assertEquals("gles", r1.renderer)

                // 2) Continuous animation burst hits SETTLE_FRAMES_MAX = 3 immediately with settled = false.
                val seq2 = monitor.currentSeq()
                thread(isDaemon = true) {
                    repeat(5) { i ->
                        Thread.sleep(8)
                        server1.emitFrame((i + 2).toLong())
                    }
                }
                val r2 = monitor.awaitQuiescence(afterSeq = seq2, firstFrameTimeoutMs = 500, quietGapMs = 60, maxFrames = 3)
                assertFalse(r2.settled)
                assertEquals(3, r2.frames)
                assertEquals("frame_cap", r2.signal)
                assertTrue(r2.waitMs < 200.0, "expected fast cap, got ${r2.waitMs}ms")

                // Drain remaining frames from the burst before the next assertion.
                Thread.sleep(50)

                // 3) Immediate blocked_intent interrupt wakes well before firstFrameTimeoutMs.
                val seq3 = monitor.currentSeq()
                val blocked = AtomicBoolean(false)
                thread(isDaemon = true) {
                    Thread.sleep(15)
                    blocked.set(true)
                    monitor.interrupt()
                }
                val r3 = monitor.awaitQuiescence(
                    afterSeq = seq3,
                    firstFrameTimeoutMs = 2_000,
                    quietGapMs = 30,
                    maxFrames = 3,
                    isInterrupted = { blocked.get() },
                )
                assertTrue(r3.settled)
                assertEquals(0, r3.frames)
                assertEquals("blocked_intent", r3.signal)
                assertTrue(r3.waitMs < 250.0, "expected immediate interrupt, got ${r3.waitMs}ms")

                // 4) Timeout when no frame arrives.
                val seq4 = monitor.currentSeq()
                val r4 = monitor.awaitQuiescence(afterSeq = seq4, firstFrameTimeoutMs = 40, quietGapMs = 30, maxFrames = 3)
                assertFalse(r4.settled)
                assertEquals(0, r4.frames)
                assertEquals("timeout", r4.signal)

                // 5) Disconnect + reconnect to new PID / Vulkan renderer after process restart.
                server1.dropClient()
                val disconnectDeadline = System.currentTimeMillis() + 1_000
                while (monitor.isConnected && System.currentTimeMillis() < disconnectDeadline) {
                    Thread.sleep(10)
                }
                assertFalse(monitor.isConnected)

                pidFile.writeText("5151")
                assertTrue(monitor.ensureConnected())
                assertTrue(monitor.isConnected)
                assertEquals(5151, monitor.currentPid)
                assertEquals("vulkan", monitor.activeRenderer())

                val seq5 = monitor.currentSeq()
                thread(isDaemon = true) {
                    Thread.sleep(10)
                    server2.emitFrame(1)
                }
                val r5 = monitor.awaitQuiescence(afterSeq = seq5, firstFrameTimeoutMs = 500, quietGapMs = 25, maxFrames = 3)
                assertTrue(r5.settled)
                assertEquals("vulkan", r5.renderer)
            } finally {
                monitor.close()
            }

            val allCommands = commands.readText()
            assertTrue("enable_gpu_debug_layers 1" in allCommands)
            assertTrue("gpu_debug_app com.example.debug" in allCommands)
            assertTrue("gpu_debug_layer_app me.uzaaft.bombadil.helper" in allCommands)
            assertTrue("gpu_debug_layers_gles libGLES_bombadil.so" in allCommands)
            assertTrue("gpu_debug_layers VK_LAYER_bombadil" in allCommands)
            assertTrue("settings delete global enable_gpu_debug_layers" in allCommands)
            assertTrue("settings delete global gpu_debug_layers" in allCommands)
        } finally {
            server1.close()
            server2.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun logsWarningWhenPreparedTargetNeverOpensGpuSocketAndUpgradesHelperForceQueryable() {
        val dir = Files.createTempDirectory("bombadil-gpu-warn").toFile()
        val helperServer = ServerSocket(0)
        val helperThread = thread(isDaemon = true) {
            runCatching {
                while (!helperServer.isClosed) {
                    helperServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader()
                        val output = sock.getOutputStream().bufferedWriter()
                        while (true) {
                            input.readLine() ?: break
                            output.write("""{"ok":true,"apkSha256":"${AndroidHelper.apkSha256}"}""" + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            val commands = File(dir, "commands")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helperServer.localPort} localabstract:bombadil-helper"
                    |    exit 0
                    |    ;;
                    |  *"dumpsys package me.uzaaft.bombadil.helper"*)
                    |    echo "  Package [me.uzaaft.bombadil.helper] (abc):"
                    |    echo "    forceQueryable=false"
                    |    exit 0
                    |    ;;
                    |  *"run-as com.example.debug echo debuggable"*)
                    |    echo debuggable
                    |    exit 0
                    |    ;;
                    |  *"pidof com.example.debug"*)
                    |    echo 7777
                    |    exit 0
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val adb = Adb("test", adbStub.absolutePath)
            val helper = AndroidHelper(adb)
            try {
                helper.connect()
                assertTrue(
                    commands.readLines().any { "install -r --force-queryable" in it },
                    "expected reinstall with --force-queryable when forceQueryable=false",
                )
            } finally {
                helper.close()
            }

            val logs = mutableListOf<String>()
            val monitor = GpuFrameMonitor(adb, "com.example.debug", log = { logs.add(it) })
            try {
                assertTrue(monitor.prepare())
                assertFalse(monitor.connect(timeoutMs = 80))
                assertTrue(logs.any { "WARNING:" in it && "7777" in it })
            } finally {
                monitor.close()
            }
        } finally {
            runCatching { helperServer.close() }
            helperThread.join(1_000)
            dir.deleteRecursively()
        }
    }

    private class MockGpuServer(
        private val pid: Int,
        private val renderer: String,
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        private val clientSocket = AtomicReference<Socket?>(null)
        private val writer = AtomicReference<BufferedWriter?>(null)
        private val connectedLatch = CountDownLatch(1)

        private val worker = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    val sock = server.accept()
                    val out = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
                    out.write("""{"type":"hello","pid":$pid,"renderer":"$renderer","seq":0,"tsNs":1000}""" + "\n")
                    out.flush()
                    clientSocket.set(sock)
                    writer.set(out)
                    connectedLatch.countDown()
                }
            }
        }

        fun emitFrame(seq: Long) {
            assertTrue(connectedLatch.await(2, TimeUnit.SECONDS))
            val out = writer.get() ?: error("no connected client")
            synchronized(out) {
                out.write("""{"type":"frame","renderer":"$renderer","seq":$seq,"tsNs":${System.nanoTime()}}""" + "\n")
                out.flush()
            }
        }

        fun dropClient() {
            runCatching { clientSocket.getAndSet(null)?.close() }
            writer.set(null)
        }

        override fun close() {
            dropClient()
            runCatching { server.close() }
            worker.join(1_000)
        }
    }
}
