package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.uzaaft.bombadil.CoverageDelta
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JvmtiMonitorTest {
    @Test
    fun parsesIdleResponseAndEnvDisableFlag() {
        val raw = Json.parseToJsonElement(
            """{"ok":true,"settled":true,"signal":"idle","waitMs":4.5,"frames":1,"renderFenceMs":1.2,"resumed":true,"hasExternalSurface":true,"exceptions":[{"type":"java.lang.IllegalStateException","message":"bad","frame":"App.kt:42","uncaught":false}],"coverage":{"edges":[101,202],"blocks":[303]}}""",
        ).jsonObject
        val parsed = JvmtiMonitor.parseIdleResponse(raw)
        assertTrue(parsed.settled)
        assertEquals("idle", parsed.signal)
        assertEquals(4.5, parsed.waitMs)
        assertEquals(1, parsed.frames)
        assertEquals(1.2, parsed.renderFenceMs)
        assertTrue(parsed.resumed)
        assertTrue(parsed.hasExternalSurface)
        assertEquals(1, parsed.exceptions.size)
        assertEquals(JsonPrimitive("java.lang.IllegalStateException"), parsed.exceptions[0].jsonObject["type"])
        assertEquals(CoverageDelta(edges = listOf(101L, 202L), blocks = listOf(303L)), parsed.coverage)

        val emptyCov = JvmtiMonitor.parseIdleResponse(
            Json.parseToJsonElement("""{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"exceptions":[],"coverage":{"edges":[],"blocks":[]}}""").jsonObject,
        )
        assertNull(emptyCov.coverage)
        assertFalse(emptyCov.hasExternalSurface)

        assertFalse(JvmtiMonitor.isDisabledByEnv(null))
        assertFalse(JvmtiMonitor.isDisabledByEnv("0"))
        assertTrue(JvmtiMonitor.isDisabledByEnv("1"))
        assertTrue(JvmtiMonitor.isDisabledByEnv("true"))

        assertFalse(JvmtiMonitor.isCoverageEnabledByEnv(null))
        assertFalse(JvmtiMonitor.isCoverageEnabledByEnv("0"))
        assertTrue(JvmtiMonitor.isCoverageEnabledByEnv("1"))
        assertTrue(JvmtiMonitor.isCoverageEnabledByEnv("true"))
    }

    @Test
    fun skipsNonDebuggableReleaseApkCleanly() {
        val dir = Files.createTempDirectory("bombadil-jvmti-nondebug").toFile()
        try {
            val commands = File(dir, "commands")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"run-as "*) exit 1 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val monitor = JvmtiMonitor(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.release",
                soProvider = { "elf".toByteArray() },
                dexProvider = { "dex".toByteArray() },
            )
            assertNull(monitor.prepare())
            assertFalse(monitor.isPrepared)
            assertFalse(monitor.connect(timeoutMs = 100))
            assertTrue(monitor.drainExceptions().isEmpty())
            monitor.close()

            val ran = commands.readLines()
            assertTrue(ran.none { "push" in it || "code_cache" in it })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun stagesWithSaferDclPermissionsSpeaksProtocolAndReconnects() {
        val dir = Files.createTempDirectory("bombadil-jvmti-proto").toFile()
        val server1 = MockJvmtiServer(pid = 4040)
        val server2 = MockJvmtiServer(pid = 5050)
        try {
            val commands = File(dir, "commands")
            val pidFile = File(dir, "pid").apply { writeText("4040") }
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
                    |  *"getprop ro.product.cpu.abi"*)
                    |    echo x86_64
                    |    exit 0
                    |    ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"pidof com.example.debug"*)
                    |    cat '${pidFile.path}'
                    |    exit 0
                    |    ;;
                    |  *"forward --list"*)
                    |    echo "test tcp:${server1.port} localabstract:bombadil-jvmti-4040"
                    |    echo "test tcp:${server2.port} localabstract:bombadil-jvmti-5050"
                    |    exit 0
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }

            var requestedAbi: String? = null
            val monitor = JvmtiMonitor(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.debug",
                soProvider = { abi -> requestedAbi = abi; "fake-so".toByteArray() },
                dexProvider = { "fake-dex".toByteArray() },
            )
            try {
                val attachArg = monitor.prepare()
                assertEquals("x86_64", requestedAbi)
                assertEquals(
                    "--attach-agent '/data/data/com.example.debug/code_cache/libbombadil_jvmti.so=/data/data/com.example.debug/code_cache/bombadil-jvmti-helper.dex|com.example.debug'",
                    attachArg,
                )
                val ran = commands.readText()
                assertTrue("chmod 0755 code_cache/libbombadil_jvmti.so" in ran)
                assertTrue("chmod 0444 code_cache/bombadil-jvmti-helper.dex" in ran)

                assertTrue(monitor.connect(timeoutMs = 1_000))
                assertTrue(monitor.isConnected)
                assertEquals(4040, monitor.currentPid)
                assertEquals(512, monitor.armedMethods)

                // Standalone drain_coverage.
                server1.reply = { req ->
                    assertEquals("drain_coverage", req["cmd"]?.jsonPrimitive?.content)
                    """{"ok":true,"coverage":{"edges":[11,22],"blocks":[33]}}"""
                }
                assertEquals(CoverageDelta(edges = listOf(11L, 22L), blocks = listOf(33L)), monitor.drainCoverage())

                // Idle with exception + renderFence + coverage (minIdleWaitMs omitted when 0).
                server1.reply = { req ->
                    assertEquals("idle", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals(JsonPrimitive(true), req["renderFence"])
                    assertEquals(JsonPrimitive(3), req["maxFrames"])
                    assertNull(req["minIdleWaitMs"])
                    """{"ok":true,"settled":true,"signal":"idle","waitMs":3,"frames":0,"renderFenceMs":1,"resumed":true,"exceptions":[{"type":"java.lang.RuntimeException","message":"oops","frame":"Main.kt:10","uncaught":false}],"coverage":{"edges":[44],"blocks":[55]}}"""
                }
                val r1 = monitor.awaitIdle(timeoutMs = 500, renderFence = true, maxFrames = 3)
                assertNotNull(r1)
                assertTrue(r1.settled)
                assertEquals("idle", r1.signal)
                assertEquals(1, r1.exceptions.size)
                assertEquals(CoverageDelta(edges = listOf(44L), blocks = listOf(55L)), r1.coverage)

                // Async action passes minIdleWaitMs > 0 in idle request.
                server1.reply = { req ->
                    assertEquals(JsonPrimitive(50), req["minIdleWaitMs"])
                    """{"ok":true,"settled":true,"signal":"frame","waitMs":24,"frames":1,"renderFenceMs":2,"resumed":true,"exceptions":[]}"""
                }
                val rMin = monitor.awaitIdle(timeoutMs = 500, renderFence = true, maxFrames = 3, minIdleWaitMs = 50)
                assertNotNull(rMin)
                assertTrue(rMin.settled)
                assertEquals("frame", rMin.signal)

                // Frame cap response.
                server1.reply = {
                    """{"ok":true,"settled":false,"signal":"frame_cap","waitMs":48,"frames":3,"renderFenceMs":0,"resumed":true,"exceptions":[]}"""
                }
                val r2 = monitor.awaitIdle(timeoutMs = 500, renderFence = false, maxFrames = 3)
                assertNotNull(r2)
                assertFalse(r2.settled)
                assertEquals("frame_cap", r2.signal)
                assertEquals(3, r2.frames)

                // Standalone drain_exceptions.
                server1.reply = { req ->
                    assertEquals("drain_exceptions", req["cmd"]?.jsonPrimitive?.content)
                    """{"ok":true,"exceptions":[{"type":"java.io.IOException","message":"net","frame":"Repo.kt:9","uncaught":false}]}"""
                }
                assertEquals(1, monitor.drainExceptions().size)

                // Disconnect on EOF + reconnect to new PID 5050.
                server1.reply = { null }
                assertNull(monitor.awaitIdle())
                assertFalse(monitor.isConnected)

                pidFile.writeText("5050")
                assertTrue(monitor.ensureConnected())
                assertTrue(monitor.isConnected)
                assertEquals(5050, monitor.currentPid)

                // Verify opt-in coverageEnabled = true appends |cov to --attach-agent
                // (while default coverageEnabled = false omits |cov above).
                val covMonitor = JvmtiMonitor(
                    adb = Adb("test", adbStub.absolutePath),
                    packageName = "com.example.debug",
                    coverageEnabled = true,
                    soProvider = { "fake-so".toByteArray() },
                    dexProvider = { "fake-dex".toByteArray() },
                )
                assertEquals(
                    "--attach-agent '/data/data/com.example.debug/code_cache/libbombadil_jvmti.so=/data/data/com.example.debug/code_cache/bombadil-jvmti-helper.dex|com.example.debug|cov'",
                    covMonitor.prepare(),
                )
            } finally {
                monitor.close()
            }
        } finally {
            server1.close()
            server2.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun configuresAndRestoresHiddenApiPolicySafely() {
        val dir = Files.createTempDirectory("bombadil-jvmti-hidden-api").toFile()
        try {
            fun runCase(initialPolicy: String): List<String> {
                val commands = File(dir, "commands-$initialPolicy")
                val adbStub = File(dir, "adb-$initialPolicy").apply {
                    writeText(
                        """
                        |#!/bin/sh
                        |printf '%s\n' "${'$'}*" >> '${commands.path}'
                        |case "${'$'}*" in
                        |  *"run-as com.example.debug echo debuggable"*) echo debuggable ;;
                        |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                        |  *"sha256sum"*) exit 1 ;;
                        |  *"settings get global hidden_api_policy"*) echo "$initialPolicy" ;;
                        |esac
                        |exit 0
                        """.trimMargin() + "\n",
                    )
                    setExecutable(true)
                }
                val monitor = JvmtiMonitor(
                    adb = Adb("test", adbStub.absolutePath),
                    packageName = "com.example.debug",
                    soProvider = { "fake-so".toByteArray() },
                    dexProvider = { "fake-dex".toByteArray() },
                )
                assertNotNull(monitor.prepare())
                monitor.close()
                return commands.readLines()
            }

            // Case 1: unset ("null") -> sets 1, then deletes on close.
            val unsetCmds = runCase("null")
            assertTrue(unsetCmds.any { "settings put global hidden_api_policy 1" in it })
            assertTrue(unsetCmds.any { "settings delete global hidden_api_policy" in it })

            // Case 2: previously "0" -> sets 1, then restores 0 on close.
            val zeroCmds = runCase("0")
            assertTrue(zeroCmds.any { "settings put global hidden_api_policy 1" in it })
            assertTrue(zeroCmds.any { "settings put global hidden_api_policy 0" in it })
            assertTrue(zeroCmds.none { "settings delete global hidden_api_policy" in it })

            // Case 3: already "1" -> never modifies or deletes.
            val alreadyOneCmds = runCase("1")
            assertTrue(alreadyOneCmds.none { "settings put global hidden_api_policy" in it })
            assertTrue(alreadyOneCmds.none { "settings delete global hidden_api_policy" in it })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamsRenderedEventAndHandlesActIdleWithTreeAndTreePriming() {
        val dir = Files.createTempDirectory("bombadil-jvmti-pr2").toFile()
        val server = ServerSocket(0)
        val renderedObserved = java.util.concurrent.CountDownLatch(1)
        val releaseLine2 = java.util.concurrent.CountDownLatch(1)
        val replyLines = AtomicReference<(kotlinx.serialization.json.JsonObject) -> List<String>> {
            listOf("""{"ok":true}""")
        }
        val worker = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    server.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val cmd = req["cmd"]?.jsonPrimitive?.content
                            if (cmd == "ping") {
                                output.write("""{"ok":true,"pid":6060,"api":35,"resumed":true,"exceptions":0,"armedMethods":0}""" + "\n")
                                output.flush()
                                continue
                            }
                            val lines = replyLines.get()(req)
                            for ((idx, outLine) in lines.withIndex()) {
                                output.write(outLine + "\n")
                                output.flush()
                                if (idx == 0 && lines.size > 1 && outLine.contains(""""event":"rendered"""")) {
                                    // Wait until host onRendered callback runs before releasing Line 2.
                                    releaseLine2.await(3, java.util.concurrent.TimeUnit.SECONDS)
                                }
                            }
                        }
                    }
                }
            }
        }
        try {
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"pidof com.example.debug"*) echo 6060 ;;
                    |  *"forward --list"*) echo "test tcp:${server.localPort} localabstract:bombadil-jvmti-6060" ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val monitor = JvmtiMonitor(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.debug",
            )
            try {
                assertTrue(monitor.connect(timeoutMs = 1_000, requirePrepared = false))

                // 1. tree() priming.
                replyLines.set { req ->
                    assertEquals("tree", req["cmd"]?.jsonPrimitive?.content)
                    listOf("""{"ok":true,"inProcess":true,"buildMs":2,"resumed":true,"hasExternalSurface":false,"state":{"package":"com.example.debug","windows":[]}}""")
                }
                val primed = assertNotNull(monitor.tree())
                assertTrue(primed.inProcess)
                assertEquals(2L, primed.buildMs)
                assertTrue(primed.resumed)
                assertFalse(primed.hasExternalSurface)
                assertEquals(JsonPrimitive("com.example.debug"), primed.state?.get("package"))

                // 2. awaitIdle(includeTree = true) with streaming Line-1 `rendered` ahead of Line 2.
                replyLines.set { req ->
                    assertEquals("idle", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals(JsonPrimitive(true), req["includeTree"])
                    listOf(
                        """{"event":"rendered","frames":2}""",
                        """{"ok":true,"settled":true,"signal":"frame","waitMs":6.5,"frames":2,"renderFenceMs":1.5,"resumed":true,"hasExternalSurface":false,"inProcess":true,"buildMs":3,"state":{"package":"com.example.debug","windows":[]},"exceptions":[]}""",
                    )
                }
                var renderedFrames = -1
                val idleRes = assertNotNull(
                    monitor.awaitIdle(
                        includeTree = true,
                        onRendered = { frames ->
                            renderedFrames = frames
                            renderedObserved.countDown()
                            releaseLine2.countDown()
                        },
                    ),
                )
                assertTrue(renderedObserved.await(1, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(2, renderedFrames)
                assertTrue(idleRes.inProcess)
                assertEquals(3L, idleRes.buildMs)
                assertNotNull(idleRes.state)
                assertTrue(monitor.lastResponseTimestampUs > 0L)

                // 3. act() success with Line-1 `rendered`.
                replyLines.set { req ->
                    assertEquals("act", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals("click", req["action"]?.jsonPrimitive?.content)
                    assertEquals("n1", req["node"]?.jsonPrimitive?.content)
                    listOf(
                        """{"event":"rendered","frames":1}""",
                        """{"ok":true,"done":true,"inProcess":true,"settled":true,"signal":"frame","waitMs":4.0,"frames":1,"renderFenceMs":1.0,"buildMs":1,"resumed":true,"hasExternalSurface":false,"state":{"package":"com.example.debug","windows":[]},"exceptions":[]}""",
                    )
                }
                var actRendered = -1
                val actOk = assertNotNull(monitor.act("click", node = "n1", onRendered = { actRendered = it }))
                assertEquals(1, actRendered)
                assertTrue(actOk.done)
                assertTrue(actOk.inProcess)
                assertEquals(1L, actOk.buildMs)
                assertNotNull(actOk.state)

                // 4. act() `at the end` + `fallback` + `fallbackTap`.
                replyLines.set { req ->
                    assertEquals("scroll", req["action"]?.jsonPrimitive?.content)
                    assertEquals("down", req["direction"]?.jsonPrimitive?.content)
                    listOf("""{"ok":true,"done":false,"reason":"at the end","settled":true,"frames":0,"waitMs":0,"inProcess":false}""")
                }
                val atEnd = assertNotNull(monitor.act("scroll", node = "n2", direction = "down"))
                assertFalse(atEnd.done)
                assertEquals("at the end", atEnd.reason)

                replyLines.set { listOf("""{"ok":true,"fallback":true,"reason":"not_in_cache_or_unfocused"}""") }
                val fb = assertNotNull(monitor.act("click", node = "n3"))
                assertTrue(fb.fallback)
                assertFalse(fb.fallbackTap)

                replyLines.set { listOf("""{"ok":true,"done":false,"fallbackTap":true}""") }
                val fbTap = assertNotNull(monitor.act("click", node = "n4"))
                assertTrue(fbTap.fallbackTap)
            } finally {
                monitor.close()
            }
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
            dir.deleteRecursively()
        }
    }

    @Test
    fun bundledJvmtiArtifactsArePresentWithValidHeaders() {
        for (abi in listOf("x86_64", "arm64-v8a")) {
            val so = JvmtiMonitor.loadBundledSo(abi)
            assertTrue(so != null && so.size > 100, "expected bundled libbombadil_jvmti.so for $abi")
            assertEquals(0x7f.toByte(), so[0])
            assertEquals('E'.code.toByte(), so[1])
            assertEquals('L'.code.toByte(), so[2])
            assertEquals('F'.code.toByte(), so[3])
        }
        val dex = JvmtiMonitor.loadBundledDex()
        assertTrue(dex != null && dex.size > 100, "expected bundled bombadil-jvmti-helper.dex")
        assertEquals("dex\n", dex.copyOfRange(0, 4).toString(Charsets.US_ASCII))
    }

    private class MockJvmtiServer(private val pid: Int) : AutoCloseable {
        private val server = ServerSocket(0)
        val port: Int get() = server.localPort
        private val handlerRef = AtomicReference<(kotlinx.serialization.json.JsonObject) -> String?> {
            """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"exceptions":[]}"""
        }
        var reply: (kotlinx.serialization.json.JsonObject) -> String?
            get() = handlerRef.get()
            set(value) = handlerRef.set(value)

        private val worker = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    server.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val cmd = req["cmd"]?.jsonPrimitive?.content
                            val resp = if (cmd == "ping") {
                                """{"ok":true,"pid":$pid,"api":35,"resumed":true,"exceptions":0,"armedMethods":512}"""
                            } else {
                                reply(req) ?: break
                            }
                            output.write(resp + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }
}
