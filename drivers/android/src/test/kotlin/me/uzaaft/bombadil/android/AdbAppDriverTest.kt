package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.uzaaft.bombadil.CoverageDelta
import java.io.File
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdbAppDriverTest {
    @Test
    fun rejectsUnsupportedAndroidBeforeChangingDeviceOrApp() {
        Fixture(sdk = 33).use { fixture ->
            val failure = assertFailsWith<IllegalStateException> { fixture.driver().start() }
            assertTrue(failure.message!!.contains("API 34"))
            assertTrue(failure.message!!.contains("runs API 33"))
            val commands = fixture.commands.readLines()
            assertTrue(commands.none { "settings put" in it || "install" in it || "pm clear" in it || "force-stop" in it })
        }
    }

    @Test
    fun helperSignalsAndSkippedActionsBecomeMetadataWithoutChangingState() {
        Fixture().use { fixture ->
            var stable = false
            var signal = "frame"
            var done: Boolean? = true
            var reason = "refused by device"
            var treeState = fixture.appState
            fixture.helper.reply = { command -> when (command) {
                "settle" -> """{"ok":true,"stable":$stable,"state":${fixture.appState}}"""
                "next" -> """{"ok":true,"signal":"$signal","state":${fixture.appState}}"""
                "tree" -> """{"ok":true,"buildMs":1,"state":$treeState}"""
                else -> """{"ok":true,"done":$done,"reason":"$reason"}"""
            } }
            val driver = fixture.driver()
            try {
                val before = System.currentTimeMillis() * 1_000
                val initial = driver.start()
                assertFalse(initial.settled)
                assertNull(initial.notApplied)
                assertEquals(
                    JsonObject(
                        fixture.appState + mapOf(
                            "lastAction" to JsonNull,
                            "blockedIntents" to Json.parseToJsonElement("[]"),
                            "crashes" to Json.parseToJsonElement("[]"),
                            "anrs" to Json.parseToJsonElement("[]"),
                            "logcatErrors" to Json.parseToJsonElement("[]"),
                            "exceptions" to Json.parseToJsonElement("[]"),
                            "httpErrors" to Json.parseToJsonElement("[]"),
                            "blockedRequests" to Json.parseToJsonElement("[]"),
                        ),
                    ),
                    initial.state,
                )
                assertTrue(initial.timestampUs >= before)
                var previous = initial.timestampUs
                for (next in listOf("frame", "activity", "window", "blocked_intent", "timeout", "windowCap", "drainCap", "unknown")) {
                    signal = next
                    val result = driver.apply(JsonPrimitive("Back"))
                    assertEquals(next in setOf("frame", "activity", "window", "blocked_intent"), result.settled, next)
                    assertNull(result.notApplied)
                    assertTrue(result.timestampUs >= previous)
                    assertTrue(result.timestampUs <= System.currentTimeMillis() * 1_000 + 999)
                    previous = result.timestampUs
                }
                signal = "frame"
                done = null
                assertNull(driver.apply(JsonPrimitive("Back")).notApplied)
                done = false
                var nextCalls = 0
                var treeCalls = 0
                val originalReply = fixture.helper.reply
                fixture.helper.reply = { command ->
                    if (command == "next") nextCalls++
                    if (command == "tree") treeCalls++
                    originalReply(command)
                }
                // Scroll at the end reuses the settled cached state without calling next or tree.
                reason = "at the end"
                val atEnd = driver.apply(JsonPrimitive("Back"))
                assertEquals("at the end", atEnd.notApplied)
                assertTrue(atEnd.settled)
                assertEquals(0, nextCalls)
                assertEquals(0, treeCalls)
                // Missing host selector also reuses the settled cached state without calling next or tree.
                val skipped = driver.apply(Json.parseToJsonElement("""{"Tap":{"text":"missing"}}"""))
                assertTrue(skipped.notApplied != null)
                assertTrue(skipped.settled)
                assertEquals(0, nextCalls)
                assertEquals(0, treeCalls)
                // Device-side refusal / disappeared node resyncs via tree (never 500ms next).
                reason = "no such node"
                treeState = Json.parseToJsonElement("""{"package":"updated","windows":[]}""").jsonObject
                val refused = driver.apply(JsonPrimitive("Back"))
                assertEquals("no such node", refused.notApplied)
                assertEquals(JsonPrimitive("updated"), refused.state.jsonObject["package"])
                assertEquals(0, nextCalls)
                assertEquals(1, treeCalls)
                fixture.helper.reply = originalReply
                stable = true
                assertTrue(driver.start().settled)
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun agentSettlingAndDisconnectionUseTheResponseThatSuppliedTheState() {
        Fixture().use { fixture ->
            fixture.helper.reply = { """{"ok":true,"stable":true,"state":${fixture.appState}}""" }
            var settled = false
            var disconnect = false
            fixture.agent.reply = {
                if (disconnect) null else """{"ok":true,"done":true,"settled":$settled,"focused":true,"state":${fixture.appState},"blocked":[{"action":"view"}]}"""
            }
            val driver = fixture.driver(withAgent = true)
            try {
                val initial = driver.start()
                assertFalse(initial.settled) // Agent cap overrides the helper's stable tree.
                assertNull(initial.notApplied)
                assertEquals(Json.parseToJsonElement("""[{"action":"view"}]"""), initial.state.jsonObject["blockedIntents"])
                settled = true
                assertTrue(driver.apply(JsonPrimitive("Back")).settled)
                settled = false
                assertFalse(driver.apply(JsonPrimitive("Back")).settled)
                disconnect = true
                val fallback = driver.apply(JsonPrimitive("Back"))
                assertTrue(fallback.settled) // The helper's newly captured state is stable.
                assertNull(fallback.notApplied) // The connection can close after the action applied.
                assertTrue(fallback.timestampUs >= initial.timestampUs)
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun leavingAgentUsesHelperCapAndPreservesActionRefusal() {
        Fixture().use { fixture ->
            fixture.helper.reply = { command ->
                if (command == "await") """{"ok":true,"signal":"windowCap","state":{"package":"other","windows":[]}}"""
                else """{"ok":true,"stable":true,"state":${fixture.appState}}"""
            }
            fixture.agent.reply = { command ->
                if (command == "state") """{"ok":true,"settled":true,"focused":true,"top":"app/Main","state":${fixture.appState}}"""
                else """{"ok":true,"done":false,"reason":"refused","leaving":true,"from":"app/Main"}"""
            }
            val driver = fixture.driver(withAgent = true)
            try {
                driver.start()
                val result = driver.apply(JsonPrimitive("Back"))
                assertFalse(result.settled)
                assertEquals("refused", result.notApplied)
                assertEquals(JsonPrimitive("other"), result.state.jsonObject["package"])
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun fallbackTimestampBelongsToHelperCaptureNotLaterAgentAttempt() {
        Fixture().use { fixture ->
            fixture.helper.reply = { """{"ok":true,"stable":true,"state":${fixture.appState}}""" }
            var afterHelperCapture = 0L
            fixture.agent.reply = {
                Thread.sleep(20)
                afterHelperCapture = System.currentTimeMillis() * 1_000
                """{"ok":true,"settled":false,"focused":false,"state":${fixture.appState}}"""
            }
            val driver = fixture.driver(withAgent = true)
            try {
                val result = driver.start()
                assertTrue(result.settled)
                assertTrue(result.timestampUs < afterHelperCapture)
            } finally {
                driver.stop()
            }
        }
    }

    @Test
    fun tier0BlockedIntentWakesHelperAndReportsOraclesInState() {
        val dir = Files.createTempDirectory("bombadil-tier0-test").toFile()
        val helper = Responder(helper = true)
        val wakeServer = ServerSocket(0)
        val wokenLatch = CountDownLatch(1)
        val wakeThread = thread(isDaemon = true) {
            runCatching {
                wakeServer.accept().use { sock ->
                    if (sock.getInputStream().read() != -1) wokenLatch.countDown()
                }
            }
        }
        try {
            val eventFifo = File(dir, "controller-events").apply { writeText("") }
            val commands = File(dir, "commands")
            val exitPhase = File(dir, "exit-phase").apply { writeText("before") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${wakeServer.localPort} localabstract:bombadil-helper-wake"
                    |    ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"logcat -c"*) exit 0 ;;
                    |  *"logcat -v brief"*)
                    |    echo "W/System.err(99): non-fatal warning"
                    |    sleep 10
                    |    ;;
                    |  *"dumpsys activity exit-info"*)
                    |    if [ "${'$'}(cat '${exitPhase.path}')" = "native_crash" ]; then
                    |      echo "ApplicationExitInfo #0:"
                    |      echo "  timestamp=2026-12-10 18:00:00.000"
                    |      echo "  pid=909"
                    |      echo "  process=app"
                    |      echo "  reason=5 (APP CRASH(NATIVE))"
                    |      echo "  status=11"
                    |      echo "  description=SIGSEGV"
                    |    fi
                    |    ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35}'
                    |    SENT=0
                    |    while true; do
                    |      LINES=${'$'}(wc -l < '${eventFifo.path}')
                    |      if [ "${'$'}LINES" -gt "${'$'}SENT" ]; then
                    |        sed -n "${'$'}((SENT + 1)),${'$'}{LINES}p" '${eventFifo.path}'
                    |        SENT=${'$'}LINES
                    |      fi
                    |      sleep 0.02
                    |    done
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
            val launcherState = Json.parseToJsonElement("""{"package":"com.android.launcher3","windows":[]}""").jsonObject
            var currentState = appState
            var nextWaitsForWake = false
            val inNextLatch = CountDownLatch(1)
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$currentState}"""
                    "next" -> {
                        if (nextWaitsForWake) {
                            inNextLatch.countDown()
                            assertTrue(wokenLatch.await(3, TimeUnit.SECONDS), "expected wake byte on @bombadil-helper-wake")
                            """{"ok":true,"signal":"blocked_intent","state":$currentState}"""
                        } else {
                            """{"ok":true,"signal":"frame","state":$currentState}"""
                        }
                    }
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                useActivityController = true,
                useOsOracle = true,
                useGpuLayer = false,
                useJvmti = false,
                controllerDexProvider = { "dex".toByteArray() },
            )
            try {
                val initial = driver.start()
                assertTrue(initial.settled)

                // Emit blocked_intent WHILE next() is blocked waiting on the device.
                nextWaitsForWake = true
                val emitter = thread(isDaemon = true) {
                    assertTrue(inNextLatch.await(3, TimeUnit.SECONDS))
                    eventFifo.appendText(
                        """{"type":"blocked_intent","action":"android.intent.action.VIEW","data":"https://developer.android.com","package":"com.android.chrome","tsMs":1000}""" + "\n",
                    )
                }
                val step1 = driver.apply(JsonPrimitive("Back"))
                emitter.join(3_000)
                assertTrue(step1.settled, "blocked_intent signal must be treated as settled")
                val blocked = step1.state.jsonObject.getValue("blockedIntents").jsonArray
                assertEquals(1, blocked.size)
                assertEquals(
                    Json.parseToJsonElement("""{"action":"android.intent.action.VIEW","data":"https://developer.android.com","package":"com.android.chrome"}"""),
                    blocked[0],
                )
                // Normal step must NOT invoke slow dumpsys after start().
                val dumpsysCountBefore = commands.readLines().count { "dumpsys activity exit-info" in it }
                assertEquals(1, dumpsysCountBefore, "only initial baseline dumpsys should have run")

                // Emit a crash + ANR from ActivityController, and verify state JSON reports both.
                nextWaitsForWake = false
                eventFifo.appendText(
                    """{"type":"crash","process":"app","pid":707,"shortMsg":"java.lang.IllegalStateException","longMsg":"boom","timeMs":2000,"stackTrace":"at App.kt:1"}""" + "\n" +
                        """{"type":"anr","process":"app","pid":708,"stats":"frozen","tsMs":2001}""" + "\n",
                )
                // Give reader thread a moment to ingest both JSONL lines before step finishes.
                Thread.sleep(100)
                val step2 = driver.apply(JsonPrimitive("Back"))
                val crashes = step2.state.jsonObject.getValue("crashes").jsonArray
                val anrs = step2.state.jsonObject.getValue("anrs").jsonArray
                assertEquals(1, crashes.size)
                assertEquals(JsonPrimitive("java.lang.IllegalStateException"), crashes[0].jsonObject["shortMsg"])
                assertEquals(1, anrs.size)
                assertEquals(JsonPrimitive("frozen"), anrs[0].jsonObject["stats"])

                // Unexpected exit to launcher triggers on-demand exit-info and catches native crash!
                exitPhase.writeText("native_crash")
                currentState = launcherState
                val step3 = driver.apply(JsonPrimitive("Back"))
                val nativeCrashes = step3.state.jsonObject.getValue("crashes").jsonArray
                assertEquals(1, nativeCrashes.size)
                assertEquals(JsonPrimitive("REASON_CRASH_NATIVE"), nativeCrashes[0].jsonObject["reason"])
            } finally {
                driver.stop()
            }
        } finally {
            wakeServer.close()
            wakeThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tier1GpuLayerSettlesViaTreeLogsTimingsCapsFramesAndCleansUpAfterCancel() {
        val dir = Files.createTempDirectory("bombadil-tier1-gpu-test").toFile()
        val helper = Responder(helper = true)
        val gpuServer = ServerSocket(0)
        val gpuConnected = CountDownLatch(1)
        var gpuWriter: java.io.BufferedWriter? = null
        val gpuThread = thread(isDaemon = true) {
            runCatching {
                val sock = gpuServer.accept()
                val out = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                out.write("""{"type":"hello","pid":4242,"renderer":"gles","seq":0,"tsNs":1000}""" + "\n")
                out.flush()
                gpuWriter = out
                gpuConnected.countDown()
            }
        }
        try {
            val commands = File(dir, "commands")
            val timings = File(dir, "timings.jsonl")
            val eventFifo = File(dir, "controller-events").apply { writeText("") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${gpuServer.localPort} localabstract:bombadil-gles-4242"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 4242 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35}'
                    |    SENT=0
                    |    while true; do
                    |      LINES=${'$'}(wc -l < '${eventFifo.path}')
                    |      if [ "${'$'}LINES" -gt "${'$'}SENT" ]; then
                    |        sed -n "${'$'}((SENT + 1)),${'$'}{LINES}p" '${eventFifo.path}'
                    |        SENT=${'$'}LINES
                    |      fi
                    |      sleep 0.02
                    |    done
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
            var nextCalls = 0
            var treeCalls = 0
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$appState}"""
                    "next" -> {
                        nextCalls++
                        """{"ok":true,"signal":"frame","state":$appState}"""
                    }
                    "tree" -> {
                        treeCalls++
                        """{"ok":true,"buildMs":2,"state":$appState}"""
                    }
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                gapMs = 25,
                frameTimeoutMs = 500,
                screenshots = false,
                timingLog = timings,
                useActivityController = true,
                useOsOracle = false,
                useGpuLayer = true,
                useJvmti = false,
                gpuMaxFrames = 3,
                controllerDexProvider = { "dex".toByteArray() },
            )
            try {
                assertTrue(driver.start().settled)
                assertTrue(gpuConnected.await(2, TimeUnit.SECONDS))

                // Step 1: single frame settles via GPU monitor + tree() (zero helper `next` calls).
                val t1 = thread(isDaemon = true) {
                    Thread.sleep(15)
                    gpuWriter!!.apply {
                        write("""{"type":"frame","renderer":"gles","seq":1,"tsNs":2000}""" + "\n")
                        flush()
                    }
                }
                val s1 = driver.apply(JsonPrimitive("Back"))
                t1.join(2_000)
                assertTrue(s1.settled)
                assertEquals(0, nextCalls)
                assertEquals(1, treeCalls)

                // Step 2: 3 rapid frames hit SETTLE_FRAMES_MAX = 3 -> settled = false, signal = frame_cap.
                val t2 = thread(isDaemon = true) {
                    repeat(3) { i ->
                        Thread.sleep(8)
                        gpuWriter!!.apply {
                            write("""{"type":"frame","renderer":"gles","seq":${i + 2},"tsNs":${3000 + i}}""" + "\n")
                            flush()
                        }
                    }
                }
                val s2 = driver.apply(JsonPrimitive("Back"))
                t2.join(2_000)
                assertFalse(s2.settled)
                assertEquals(0, nextCalls)
                assertEquals(2, treeCalls)

                // Step 3: blocked_intent interrupts GPU wait immediately -> settled = true.
                val t3 = thread(isDaemon = true) {
                    Thread.sleep(15)
                    eventFifo.appendText(
                        """{"type":"blocked_intent","action":"android.intent.action.VIEW","data":"https://example.com","package":"com.android.chrome","tsMs":4000}""" + "\n",
                    )
                }
                val s3 = driver.apply(JsonPrimitive("Back"))
                t3.join(2_000)
                assertTrue(s3.settled)
                assertEquals(1, s3.state.jsonObject.getValue("blockedIntents").jsonArray.size)
                assertEquals(0, nextCalls)
                assertEquals(3, treeCalls)

                val timingLines = timings.readLines().map { Json.parseToJsonElement(it).jsonObject }
                assertEquals(JsonPrimitive("gles"), timingLines[1]["gpu.renderer"])
                assertEquals(JsonPrimitive("frame"), timingLines[1]["gpu.signal"])
                assertEquals(JsonPrimitive(1), timingLines[1]["gpu.frames"])
                assertEquals(JsonPrimitive("frame_cap"), timingLines[2]["gpu.signal"])
                assertEquals(JsonPrimitive(3), timingLines[2]["gpu.frames"])
                assertEquals(JsonPrimitive("blocked_intent"), timingLines[3]["gpu.signal"])
            } finally {
                // Simulate Bombadil Terminate: cancel() followed by stop() MUST still clean up GPU settings!
                driver.cancel()
                driver.stop()
            }

            val allCommands = commands.readText()
            assertTrue("settings delete global enable_gpu_debug_layers" in allCommands)
            assertTrue("settings delete global gpu_debug_layers" in allCommands)
        } finally {
            runCatching { gpuWriter?.close() }
            runCatching { gpuServer.close() }
            gpuThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tier1JvmtiSettlesIdleCapsFramesReportsExceptionsAndFallsBackOnDisconnect() {
        val dir = Files.createTempDirectory("bombadil-tier1-jvmti-test").toFile()
        val helper = Responder(helper = true)
        val jvmtiServer = ServerSocket(0)
        val jvmtiReply = AtomicReference<(JsonObject) -> String?> {
            """{"ok":true,"settled":true,"signal":"idle","waitMs":2,"frames":0,"renderFenceMs":1,"resumed":true,"exceptions":[]}"""
        }
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val resp = when (req["cmd"]?.jsonPrimitive?.content) {
                                "ping" -> """{"ok":true,"pid":6161,"api":35,"resumed":true,"exceptions":0,"armedMethods":321}"""
                                "drain_coverage" -> """{"ok":true,"coverage":{"edges":[10,20],"blocks":[30]}}"""
                                else -> jvmtiReply.get()(req) ?: break
                            }
                            output.write(resp + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            val commands = File(dir, "commands")
            val timings = File(dir, "timings.jsonl")
            val eventFifo = File(dir, "controller-events").apply { writeText("") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-6161"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 6161 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35}'
                    |    SENT=0
                    |    while true; do
                    |      LINES=${'$'}(wc -l < '${eventFifo.path}')
                    |      if [ "${'$'}LINES" -gt "${'$'}SENT" ]; then
                    |        sed -n "${'$'}((SENT + 1)),${'$'}{LINES}p" '${eventFifo.path}'
                    |        SENT=${'$'}LINES
                    |      fi
                    |      sleep 0.02
                    |    done
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
            var nextCalls = 0
            var treeCalls = 0
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$appState}"""
                    "next" -> {
                        nextCalls++
                        """{"ok":true,"signal":"frame","state":$appState}"""
                    }
                    "tree" -> {
                        treeCalls++
                        """{"ok":true,"buildMs":2,"state":$appState}"""
                    }
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                timingLog = timings,
                useActivityController = true,
                useOsOracle = false,
                useGpuLayer = true,
                useJvmti = true,
                jvmtiCoverage = true,
                gpuMaxFrames = 3,
                controllerDexProvider = { "dex".toByteArray() },
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
            )
            try {
                val init = driver.start()
                assertTrue(init.settled)
                assertEquals(CoverageDelta(edges = listOf(10L, 20L), blocks = listOf(30L)), init.coverage)
                val ranCommands = commands.readText()
                assertTrue(
                    ranCommands.contains("--attach-agent '/data/data/app/code_cache/libbombadil_jvmti.so=/data/data/app/code_cache/bombadil-jvmti-helper.dex|app|cov'"),
                    "expected --attach-agent launch flag with opt-in |cov",
                )
                assertFalse(
                    ranCommands.contains("enable_gpu_debug_layers"),
                    "must NOT inject GPU debug layers when JVMTI agent prepared successfully",
                )
                assertTrue(ranCommands.contains("dumpsys deviceidle whitelist +app"), "expected deviceidle whitelist")
                assertTrue(ranCommands.contains("am set-standby-bucket app active"), "expected active standby bucket")
                assertTrue(ranCommands.contains("cmd power set-fixed-performance-mode-enabled true"), "expected fixed perf mode")

                // Step 1: Back uses synchronous key 4 (no 50ms minIdleWaitMs floor); idle + exception + coverage merged.
                jvmtiReply.set { req ->
                    assertEquals(JsonPrimitive(false), req["renderFence"])
                    assertNull(req["minIdleWaitMs"])
                    """{"ok":true,"settled":true,"signal":"idle","waitMs":3,"frames":0,"renderFenceMs":0,"resumed":true,"exceptions":[{"type":"java.lang.IllegalArgumentException","message":"bad","frame":"App.kt:5","uncaught":true}],"coverage":{"edges":[40],"blocks":[50]}}"""
                }
                val s1 = driver.apply(JsonPrimitive("Back"))
                assertTrue(s1.settled)
                assertEquals(1, s1.state.jsonObject.getValue("exceptions").jsonArray.size)
                assertEquals(CoverageDelta(edges = listOf(40L), blocks = listOf(50L)), s1.coverage)
                assertEquals(0, nextCalls)
                assertEquals(1, treeCalls)

                // Step 2: Tap omits minIdleWaitMs; frame_cap settles as settled=false.
                jvmtiReply.set { req ->
                    assertNull(req["minIdleWaitMs"])
                    """{"ok":true,"settled":false,"signal":"frame_cap","waitMs":45,"frames":3,"renderFenceMs":0,"resumed":true,"exceptions":[]}"""
                }
                val s2 = driver.apply(Json.parseToJsonElement("""{"Tap":{"x":10,"y":20}}"""))
                assertFalse(s2.settled)
                assertEquals(0, nextCalls)
                assertEquals(2, treeCalls)

                // Step 3: blocked_intent fast-path skips awaitIdle completely.
                var idleCalled = false
                jvmtiReply.set { idleCalled = true; null }
                eventFifo.appendText(
                    """{"type":"blocked_intent","action":"android.intent.action.VIEW","data":"https://example.com","package":"com.android.chrome","tsMs":5000}""" + "\n",
                )
                Thread.sleep(80)
                val s3 = driver.apply(JsonPrimitive("Back"))
                assertTrue(s3.settled)
                assertFalse(idleCalled)
                assertEquals(1, s3.state.jsonObject.getValue("blockedIntents").jsonArray.size)

                // Step 4: JVMTI socket drop falls back cleanly to helper `next`.
                jvmtiReply.set { null }
                val s4 = driver.apply(JsonPrimitive("Back"))
                assertTrue(s4.settled)
                assertEquals(1, nextCalls)

                val timingLines = timings.readLines().map { Json.parseToJsonElement(it).jsonObject }
                assertEquals(JsonPrimitive(false), timingLines[0]["ss.reused"])
                assertEquals(JsonPrimitive("idle"), timingLines[1]["jvmti.signal"])
                assertEquals(JsonPrimitive("jvmti"), timingLines[1]["cov.source"])
                assertEquals(JsonPrimitive(1), timingLines[1]["cov.edges"])
                assertEquals(JsonPrimitive(1), timingLines[1]["cov.blocks"])
                assertEquals(JsonPrimitive("frame_cap"), timingLines[2]["jvmti.signal"])
                assertEquals(JsonPrimitive(3), timingLines[2]["jvmti.frames"])
                assertEquals(JsonPrimitive("blocked_intent"), timingLines[3]["jvmti.signal"])
            } finally {
                driver.cancel()
                driver.stop()
            }
        } finally {
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun tier2SnapshotAutoSavesOnFirstRunAndFastRestoresOnSecondRun() {
        val dir = Files.createTempDirectory("bombadil-tier2-snap-test").toFile()
        val helper = Responder(helper = true)
        val jvmtiServer = ServerSocket(0)
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            input.readLine() ?: break
                            output.write("""{"ok":true,"pid":7171,"api":35,"resumed":true,"exceptions":0}""" + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            val commands = File(dir, "commands")
            val snapState = File(dir, "snap-state").apply { writeText("absent") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |SNAP=${'$'}(cat '${snapState.path}')
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "emulator-5560 tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "emulator-5560 tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-7171"
                    |    ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 7171 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"emu avd snapshot list"*)
                    |    if [ "${'$'}SNAP" = "saved" ]; then
                    |      echo "ID TAG VM SIZE"
                    |      echo "-- warm_clean 1.1G"
                    |      echo "OK"
                    |    else
                    |      echo "There is no snapshot available."
                    |      echo "OK"
                    |    fi
                    |    ;;
                    |  *"emu avd snapshot save warm_clean"*)
                    |    echo saved > '${snapState.path}'
                    |    echo "OK"
                    |    ;;
                    |  *"emu avd snapshot load warm_clean"*)
                    |    echo "OK"
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
            var settleCalls = 0
            var treeCalls = 0
            helper.reply = { command ->
                when (command) {
                    "settle" -> {
                        settleCalls++
                        """{"ok":true,"stable":true,"state":$appState}"""
                    }
                    "tree" -> {
                        treeCalls++
                        """{"ok":true,"buildMs":1,"state":$appState}"""
                    }
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("emulator-5560", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = false,
                useOsOracle = false,
                useGpuLayer = false,
                useJvmti = true,
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
                snapshotName = "warm_clean",
                useHttpProxy = true,
            )
            try {
                // First start: cold launch + proxy BEFORE helper.connect() + auto-save snapshot.
                val first = driver.start()
                assertTrue(first.settled)
                assertEquals(1, settleCalls)
                assertEquals(0, treeCalls)
                val firstCommands = commands.readLines()
                assertTrue(firstCommands.any { "emu avd snapshot save warm_clean" in it })
                val firstProxyIdx = firstCommands.indexOfFirst { "http_proxy" in it }
                val firstHelperIdx = firstCommands.indexOfFirst { "forward --list" in it }
                assertTrue(firstProxyIdx in 0 until firstHelperIdx, "httpProxy must start before helper.connect() in start()")

                // Second start: fast-path snapshot restore (no pm clear, no am start, no code_cache rewrite,
                // proxy still starts before helper.connect(), uses tree()).
                commands.writeText("")
                val second = driver.start()
                assertTrue(second.settled)
                assertEquals(1, settleCalls)
                assertEquals(1, treeCalls)
                val secondCommands = commands.readLines()
                assertTrue(secondCommands.any { "emu avd snapshot load warm_clean" in it })
                assertTrue(secondCommands.none { "pm clear" in it || "am start" in it })
                assertTrue(secondCommands.none { "code_cache" in it }, "snapshot restore must not rewrite mapped code_cache files")
                val secondProxyIdx = secondCommands.indexOfFirst { "settings put global http_proxy" in it }
                val secondHelperIdx = secondCommands.indexOfFirst { "forward --list" in it }
                assertTrue(secondProxyIdx in 0 until secondHelperIdx, "httpProxy must start before helper.connect() in restoreFromSnapshot()")
                assertEquals(Json.parseToJsonElement("[]"), second.state.jsonObject["httpErrors"])
                assertEquals(Json.parseToJsonElement("[]"), second.state.jsonObject["blockedRequests"])
            } finally {
                driver.stop()
            }
        } finally {
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun coverageIsNullByDefaultWithoutOptInJvmtiAndGpuFallbackActivatesOnlyWhenJvmtiUnavailable() {
        Fixture().use { fixture ->
            val screenA = Json.parseToJsonElement(
                """{"package":"app","activity":"Main","windows":[{"nodes":[{"id":"n1","children":[]}]}]}""",
            ).jsonObject
            val screenB = Json.parseToJsonElement(
                """{"package":"app","activity":"Main","windows":[{"nodes":[{"id":"n1","children":[{"id":"n2","children":[]}]}]}]}""",
            ).jsonObject
            var current = screenA
            fixture.helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$current}"""
                    "next" -> """{"ok":true,"signal":"frame","state":$current}"""
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }
            val timings = File(Files.createTempDirectory("bombadil-nocov").toFile(), "timings.jsonl")
            val driver = fixture.driver(timingLog = timings)
            try {
                // Default mode without JVMTI must NEVER fabricate UI-state novelty coverage.
                val s0 = driver.start()
                assertNull(s0.coverage)

                current = screenB
                val s1 = driver.apply(JsonPrimitive("Back"))
                assertNull(s1.coverage)

                current = screenA
                val s2 = driver.apply(JsonPrimitive("Back"))
                assertNull(s2.coverage)

                val lines = timings.readLines().map { Json.parseToJsonElement(it).jsonObject }
                assertTrue(lines.all { it["cov.source"] == null && it["cov.edges"] == null && it["cov.blocks"] == null })
            } finally {
                driver.stop()
                timings.parentFile.deleteRecursively()
            }
        }

        // Verify: (a) default jvmtiCoverage=false omits |cov and keeps coverage == null even with JVMTI connected,
        // and (b) when JVMTI prepare() returns null, GPU debug layers ARE prepared cleanly as fallback.
        val dir = Files.createTempDirectory("bombadil-jvmti-default-test").toFile()
        val helper = Responder(helper = true)
        val jvmtiServer = ServerSocket(0)
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val resp = when (req["cmd"]?.jsonPrimitive?.content) {
                                "ping" -> """{"ok":true,"pid":8181,"api":35,"resumed":true,"exceptions":0,"armedMethods":0}"""
                                else -> """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"exceptions":[]}"""
                            }
                            output.write(resp + "\n")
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
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-8181"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 8181 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$appState}"""
                    "tree" -> """{"ok":true,"buildMs":1,"state":$appState}"""
                    else -> """{"ok":true,"done":true,"via":"action"}"""
                }
            }

            // (a) Default jvmtiCoverage = false: no |cov flag, coverage is null, no dual GPU injection.
            val defaultJvmtiDriver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = false,
                useOsOracle = false,
                useGpuLayer = true,
                useJvmti = true,
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
                jvmtiCoverage = false,
            )
            try {
                val init = defaultJvmtiDriver.start()
                assertNull(init.coverage)
                val step = defaultJvmtiDriver.apply(JsonPrimitive("Back"))
                assertNull(step.coverage)
                val ran = commands.readText()
                assertTrue(
                    ran.contains("--attach-agent '/data/data/app/code_cache/libbombadil_jvmti.so=/data/data/app/code_cache/bombadil-jvmti-helper.dex|app'"),
                    "default JVMTI launch must omit |cov",
                )
                assertFalse(ran.contains("|cov"))
                assertFalse(ran.contains("enable_gpu_debug_layers"), "no GPU debug layers when JVMTI prepares")
            } finally {
                defaultJvmtiDriver.stop()
            }

            // (b) When JVMTI prepare() returns null (missing .so), GPU debug layer prepare() runs as fallback.
            commands.writeText("")
            val gpuFallbackDriver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = false,
                useActivityController = false,
                useOsOracle = false,
                useGpuLayer = true,
                useJvmti = true,
                jvmtiSoProvider = { null },
                jvmtiDexProvider = { "dex".toByteArray() },
                jvmtiCoverage = false,
            )
            try {
                gpuFallbackDriver.start()
                val ran = commands.readText()
                assertTrue(ran.contains("enable_gpu_debug_layers 1"), "GPU debug layers must activate when JVMTI prepare() returns null")
                assertFalse(ran.contains("--attach-agent"))
            } finally {
                gpuFallbackDriver.stop()
            }
        } finally {
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun zeroFrameScreenshotReuseGuardsSyncBackAndHelperArmBypass() {
        val dir = Files.createTempDirectory("bombadil-ss-reuse-test").toFile()
        val helperRequests = CopyOnWriteArrayList<JsonObject>()
        val helper = Responder(helper = true, onRequest = { helperRequests += it })
        val jpegCaptures = AtomicInteger(0)
        val screenshotServer = ServerSocket(0)
        val sampleJpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0xff.toByte(), 0xd9.toByte())
        val screenshotThread = thread(isDaemon = true) {
            runCatching {
                while (!screenshotServer.isClosed) {
                    screenshotServer.accept().use { sock ->
                        val input = sock.getInputStream()
                        val output = sock.getOutputStream()
                        while (true) {
                            val req = input.read()
                            if (req == -1) break
                            val n = jpegCaptures.incrementAndGet()
                            val payload = sampleJpeg + byteArrayOf(n.toByte())
                            val frame = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                                .put(3.toByte()).putInt(payload.size).put(payload).array()
                            output.write(frame)
                            output.flush()
                        }
                    }
                }
            }
        }
        val jvmtiServer = ServerSocket(0)
        val jvmtiReply = AtomicReference<(JsonObject) -> String?> {
            """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"hasExternalSurface":false,"exceptions":[]}"""
        }
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            val resp = when (req["cmd"]?.jsonPrimitive?.content) {
                                "ping" -> """{"ok":true,"pid":9191,"api":35,"resumed":true,"exceptions":0,"armedMethods":0}"""
                                else -> jvmtiReply.get()(req) ?: break
                            }
                            output.write(resp + "\n")
                            output.flush()
                        }
                    }
                }
            }
        }
        try {
            val timings = File(dir, "timings.jsonl")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${screenshotServer.localPort} localabstract:bombadil-helper-screenshot"
                    |    echo "test tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-9191"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 9191 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val stateA = Json.parseToJsonElement(
                """{"package":"app","activity":"Main","windows":[{"type":"application","package":"app","title":"Main","active":true,"focused":true,"bounds":[0,0,1080,2400],"nodes":[{"id":"n1","children":[]}]}]}""",
            ).jsonObject
            val stateB = Json.parseToJsonElement(
                """{"package":"app","activity":"Main","windows":[{"type":"application","package":"app","title":"Main","active":true,"focused":true,"bounds":[0,0,1080,2400],"nodes":[{"id":"n1","children":[]}]},{"type":"inputMethod","package":"com.ime","title":"IME","active":false,"focused":false,"bounds":[0,1500,1080,2400],"nodes":[]}]}""",
            ).jsonObject
            var currentState = stateA
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$currentState}"""
                    "next" -> """{"ok":true,"signal":"frame","state":$currentState}"""
                    "tree" -> """{"ok":true,"buildMs":1,"state":$currentState}"""
                    else -> """{"ok":true,"done":true,"via":"input"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = true,
                screenshotFormat = ScreenshotFormat.JPEG,
                timingLog = timings,
                useActivityController = false,
                useOsOracle = false,
                useGpuLayer = false,
                useJvmti = true,
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
            )
            try {
                // Start + initial screenshot (capture #1).
                driver.start()
                val ss0 = driver.screenshot()
                assertEquals(1, jpegCaptures.get())

                // Step 1: frames == 0, resumed == true, hasExternalSurface == false, tree unchanged -> REUSED!
                // Also verifies Back sends sync `key 4` with `arm: false`.
                helperRequests.clear()
                driver.apply(JsonPrimitive("Back"))
                val ss1 = driver.screenshot()
                assertEquals(ss0, ss1)
                assertEquals(1, jpegCaptures.get(), "zero-frame unchanged state must reuse lastScreenshot")
                val backReq = helperRequests.first { it["cmd"] == JsonPrimitive("key") }
                assertEquals(JsonPrimitive(4), backReq["code"])
                assertEquals(JsonPrimitive(false), backReq["arm"])

                // Step 2: hasExternalSurface == true -> MUST NOT reuse (capture #2).
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"hasExternalSurface":true,"exceptions":[]}"""
                }
                driver.apply(JsonPrimitive("Back"))
                driver.screenshot()
                assertEquals(2, jpegCaptures.get(), "hasExternalSurface=true must disable zero-frame reuse")

                // Step 3: frames == 0, hasExternalSurface == false, BUT IME window appeared -> MUST NOT reuse (capture #3).
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"hasExternalSurface":false,"exceptions":[]}"""
                }
                currentState = stateB
                driver.apply(JsonPrimitive("Back"))
                driver.screenshot()
                assertEquals(3, jpegCaptures.get(), "changed window signature / tree must disable zero-frame reuse")

                // Step 4: frames == 1 (draw occurred), tree unchanged -> MUST NOT reuse (capture #4).
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"frame","waitMs":5,"frames":1,"renderFenceMs":1,"resumed":true,"hasExternalSurface":false,"exceptions":[]}"""
                }
                driver.apply(JsonPrimitive("Back"))
                driver.screenshot()
                assertEquals(4, jpegCaptures.get(), "frames > 0 must disable zero-frame reuse")

                // Step 5: frames == 0, resumed == false -> MUST NOT reuse (capture #5).
                jvmtiReply.set {
                    """{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":false,"hasExternalSurface":false,"exceptions":[]}"""
                }
                driver.apply(JsonPrimitive("Back"))
                driver.screenshot()
                assertEquals(5, jpegCaptures.get(), "resumed=false must disable zero-frame reuse")

                // Step 6: Home uses Helper settling, so `arm` is omitted (defaults to true).
                helperRequests.clear()
                driver.apply(JsonPrimitive("Home"))
                val homeReq = helperRequests.first { it["cmd"] == JsonPrimitive("global") }
                assertEquals(JsonPrimitive("home"), homeReq["action"])
                assertNull(homeReq["arm"])

                val timingLines = timings.readLines().map { Json.parseToJsonElement(it).jsonObject }
                assertEquals(JsonPrimitive(false), timingLines[0]["ss.reused"])
                assertEquals(JsonPrimitive(true), timingLines[1]["ss.reused"])
                assertEquals(JsonPrimitive(false), timingLines[2]["ss.reused"])
                assertEquals(JsonPrimitive(false), timingLines[3]["ss.reused"])
                assertEquals(JsonPrimitive(false), timingLines[4]["ss.reused"])
                assertEquals(JsonPrimitive(false), timingLines[5]["ss.reused"])
            } finally {
                driver.stop()
            }
        } finally {
            runCatching { screenshotServer.close() }
            screenshotThread.join(1_000)
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    @Test
    fun singleRttActIdleTreeEarlyJpegTriggerAndFallbackTap() {
        val dir = Files.createTempDirectory("bombadil-pr2-act-test").toFile()
        val helperRequests = CopyOnWriteArrayList<JsonObject>()
        val helper = Responder(helper = true, onRequest = { helperRequests += it })
        val jpegCaptures = AtomicInteger(0)
        val earlyJpegArrived = AtomicReference<CountDownLatch?>(null)
        val screenshotServer = ServerSocket(0)
        val sampleJpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte(), 0x00, 0x10, 0xff.toByte(), 0xd9.toByte())
        val screenshotThread = thread(isDaemon = true) {
            runCatching {
                while (!screenshotServer.isClosed) {
                    screenshotServer.accept().use { sock ->
                        val input = sock.getInputStream()
                        val output = sock.getOutputStream()
                        while (true) {
                            val req = input.read()
                            if (req == -1) break
                            val n = jpegCaptures.incrementAndGet()
                            earlyJpegArrived.get()?.countDown()
                            val payload = sampleJpeg + byteArrayOf(n.toByte())
                            val frame = ByteBuffer.allocate(5 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                                .put(3.toByte()).putInt(payload.size).put(payload).array()
                            output.write(frame)
                            output.flush()
                        }
                    }
                }
            }
        }
        val state1 = Json.parseToJsonElement(
            """{"package":"app","activity":"Main","windows":[{"type":"application","package":"app","title":"Main","active":true,"focused":true,"bounds":[0,0,1080,2400],"nodes":[{"id":"n1","text":"Go","clickable":true,"bounds":[0,0,100,200],"children":[]},{"id":"n2","scrollable":true,"bounds":[0,200,1080,2000],"children":[]}]}]}""",
        ).jsonObject
        val state2 = Json.parseToJsonElement(
            """{"package":"app","activity":"Detail","windows":[{"type":"application","package":"app","title":"Detail","active":true,"focused":true,"bounds":[0,0,1080,2400],"nodes":[{"id":"n1","text":"Back","clickable":true,"bounds":[0,0,100,200],"children":[]},{"id":"n2","scrollable":true,"bounds":[0,200,1080,2000],"children":[]}]}]}""",
        ).jsonObject

        val jvmtiServer = ServerSocket(0)
        val jvmtiHandler = AtomicReference<(JsonObject, java.io.BufferedWriter) -> Unit> { req, out ->
            when (req["cmd"]?.jsonPrimitive?.content) {
                "tree" -> {
                    out.write("""{"ok":true,"inProcess":true,"buildMs":2,"resumed":true,"hasExternalSurface":false,"state":$state1}""" + "\n")
                    out.flush()
                }
                else -> {
                    out.write("""{"ok":true,"settled":true,"signal":"idle","waitMs":1,"frames":0,"renderFenceMs":0,"resumed":true,"inProcess":true,"buildMs":1,"state":$state1,"exceptions":[]}""" + "\n")
                    out.flush()
                }
            }
        }
        val jvmtiThread = thread(isDaemon = true) {
            runCatching {
                while (!jvmtiServer.isClosed) {
                    jvmtiServer.accept().use { sock ->
                        val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                        val output = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                        while (true) {
                            val line = input.readLine() ?: break
                            val req = Json.parseToJsonElement(line).jsonObject
                            if (req["cmd"]?.jsonPrimitive?.content == "ping") {
                                output.write("""{"ok":true,"pid":9292,"api":35,"resumed":true,"exceptions":0,"armedMethods":0}""" + "\n")
                                output.flush()
                            } else {
                                jvmtiHandler.get()(req, output)
                            }
                        }
                    }
                }
            }
        }
        try {
            val timings = File(dir, "timings.jsonl")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"forward --list"*)
                    |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                    |    echo "test tcp:${screenshotServer.localPort} localabstract:bombadil-helper-screenshot"
                    |    echo "test tcp:${jvmtiServer.localPort} localabstract:bombadil-jvmti-9292"
                    |    ;;
                    |  *"forward tcp:0"*) exit 1 ;;
                    |  *"getprop sys.boot_completed"*) echo 1 ;;
                    |  *"getprop ro.build.version.sdk"*) echo 35 ;;
                    |  *"getprop ro.product.cpu.abi"*) echo x86_64 ;;
                    |  *"pm clear app"*) echo Success ;;
                    |  *"resolve-activity"*) echo app/Main ;;
                    |  *"run-as app echo debuggable"*) echo debuggable ;;
                    |  *"pidof app"*) echo 9292 ;;
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            helper.reply = { command ->
                when (command) {
                    "settle" -> """{"ok":true,"stable":true,"state":$state1}"""
                    "tree" -> """{"ok":true,"buildMs":5,"state":$state1}"""
                    else -> """{"ok":true,"done":true,"via":"input"}"""
                }
            }
            val driver = AdbAppDriver(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "app",
                screenshots = true,
                screenshotFormat = ScreenshotFormat.JPEG,
                timingLog = timings,
                useActivityController = false,
                useOsOracle = false,
                useGpuLayer = false,
                useJvmti = true,
                jvmtiSoProvider = { "so".toByteArray() },
                jvmtiDexProvider = { "dex".toByteArray() },
            )
            try {
                // Start primes JvmtiHelper nodeCache via `tree` + initial screenshot (capture #1).
                val init = driver.start()
                assertTrue(init.settled)
                val ss0 = driver.screenshot()
                assertEquals(1, jpegCaptures.get())

                // Step 1: Single-RTT `act` (Tap node "n1") streams Line-1 `rendered`, triggering JPEG BEFORE Line 2!
                val earlyLatch = CountDownLatch(1)
                earlyJpegArrived.set(earlyLatch)
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    assertEquals("act", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals("click", req["action"]?.jsonPrimitive?.content)
                    assertEquals("n1", req["node"]?.jsonPrimitive?.content)
                    out.write("""{"event":"rendered","frames":1}""" + "\n")
                    out.flush()
                    assertTrue(earlyLatch.await(3, TimeUnit.SECONDS), "expected early JPEG prefetch on Line-1 rendered before Line 2")
                    out.write("""{"ok":true,"done":true,"inProcess":true,"settled":true,"signal":"frame","waitMs":4.0,"frames":1,"renderFenceMs":1.0,"buildMs":1,"resumed":true,"hasExternalSurface":false,"state":$state2,"exceptions":[]}""" + "\n")
                    out.flush()
                }
                val s1 = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"n1"}}"""))
                assertTrue(s1.settled)
                assertEquals(JsonPrimitive("Detail"), s1.state.jsonObject["activity"])
                val ss1 = driver.screenshot()
                assertEquals(2, jpegCaptures.get())
                assertTrue(helperRequests.isEmpty(), "single-RTT act must skip Helper action and Helper tree: $helperRequests")
                earlyJpegArrived.set(null)

                // Step 2: Single-RTT `act` with frames == 0 and unchanged state2 -> 0 Helper calls + screenshot REUSED!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    assertEquals("act", req["cmd"]?.jsonPrimitive?.content)
                    out.write("""{"ok":true,"done":true,"inProcess":true,"settled":true,"signal":"idle","waitMs":0.5,"frames":0,"renderFenceMs":0.0,"buildMs":1,"resumed":true,"hasExternalSurface":false,"state":$state2,"exceptions":[]}""" + "\n")
                    out.flush()
                }
                val s2 = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"n1"}}"""))
                assertTrue(s2.settled)
                assertEquals(ss1, driver.screenshot())
                assertEquals(2, jpegCaptures.get(), "0-frame unchanged single-RTT act must reuse screenshot")
                assertTrue(helperRequests.isEmpty())

                // Step 3: Single-RTT `act` scroll returning `at the end` -> cached state + screenshot reused, 0 Helper calls!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    assertEquals("act", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals("scroll", req["action"]?.jsonPrimitive?.content)
                    assertEquals("n2", req["node"]?.jsonPrimitive?.content)
                    assertEquals("down", req["direction"]?.jsonPrimitive?.content)
                    out.write("""{"ok":true,"done":false,"reason":"at the end","settled":true,"frames":0,"waitMs":0,"inProcess":false}""" + "\n")
                    out.flush()
                }
                val s3 = driver.apply(Json.parseToJsonElement("""{"Scroll":{"direction":"down","node":"n2"}}"""))
                assertEquals("at the end", s3.notApplied)
                assertTrue(s3.settled)
                assertEquals(ss1, driver.screenshot())
                assertEquals(2, jpegCaptures.get())
                assertTrue(helperRequests.isEmpty())

                // Step 4: `fallbackTap: true` falls back to Helper coordinate tap `(50, 100)` with `arm: false`,
                // then settles via `idle(includeTree=true)` skipping Helper.tree()!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "act" -> {
                            out.write("""{"ok":true,"done":false,"fallbackTap":true}""" + "\n")
                            out.flush()
                        }
                        "idle" -> {
                            assertEquals(JsonPrimitive(true), req["includeTree"])
                            out.write("""{"event":"rendered","frames":1}""" + "\n")
                            out.flush()
                            out.write("""{"ok":true,"settled":true,"signal":"frame","waitMs":3.0,"frames":1,"renderFenceMs":1.0,"resumed":true,"hasExternalSurface":false,"inProcess":true,"buildMs":2,"state":$state2,"exceptions":[]}""" + "\n")
                            out.flush()
                        }
                        else -> error("unexpected cmd $req")
                    }
                }
                val s4 = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"n1"}}"""))
                assertTrue(s4.settled)
                driver.screenshot()
                assertEquals(3, jpegCaptures.get())
                assertEquals(1, helperRequests.size, "fallbackTap should only call Helper tap (no Helper tree): $helperRequests")
                assertEquals(JsonPrimitive("tap"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(50), helperRequests[0]["x"])
                assertEquals(JsonPrimitive(100), helperRequests[0]["y"])
                assertEquals(JsonPrimitive(false), helperRequests[0]["arm"])

                // Step 5: `fallback: true` (after in-process step) ALSO falls back to coordinate tap / swipe
                // instead of stale Helper.nodes!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    when (req["cmd"]?.jsonPrimitive?.content) {
                        "act" -> {
                            out.write("""{"ok":true,"fallback":true,"reason":"not_in_cache_or_unfocused"}""" + "\n")
                            out.flush()
                        }
                        "idle" -> {
                            out.write("""{"ok":true,"settled":true,"signal":"frame","waitMs":2.0,"frames":1,"renderFenceMs":1.0,"resumed":true,"hasExternalSurface":false,"inProcess":true,"buildMs":1,"state":$state2,"exceptions":[]}""" + "\n")
                            out.flush()
                        }
                        else -> error("unexpected cmd $req")
                    }
                }
                val s4b = driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"n1"}}"""))
                assertTrue(s4b.settled)
                driver.screenshot()
                assertEquals(4, jpegCaptures.get())
                assertEquals(1, helperRequests.size)
                assertEquals(JsonPrimitive("tap"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(50), helperRequests[0]["x"])
                assertEquals(JsonPrimitive(100), helperRequests[0]["y"])
                assertEquals(JsonPrimitive(false), helperRequests[0]["arm"])

                helperRequests.clear()
                val s4c = driver.apply(Json.parseToJsonElement("""{"Scroll":{"direction":"down","node":"n2"}}"""))
                assertTrue(s4c.settled)
                driver.screenshot()
                assertEquals(5, jpegCaptures.get())
                assertEquals(1, helperRequests.size)
                assertEquals(JsonPrimitive("swipe"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(false), helperRequests[0]["arm"])

                // Step 6: Back uses Helper `key 4` (`arm: false`) + 1-line `idle(includeTree=true)` skipping Helper.tree()!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    assertEquals("idle", req["cmd"]?.jsonPrimitive?.content)
                    assertEquals(JsonPrimitive(true), req["includeTree"])
                    out.write("""{"ok":true,"settled":true,"signal":"frame","waitMs":2.0,"frames":1,"renderFenceMs":1.0,"resumed":true,"hasExternalSurface":false,"inProcess":true,"buildMs":1,"state":$state1,"exceptions":[]}""" + "\n")
                    out.flush()
                }
                val s5 = driver.apply(JsonPrimitive("Back"))
                assertTrue(s5.settled)
                assertEquals(JsonPrimitive("Main"), s5.state.jsonObject["activity"])
                driver.screenshot()
                assertEquals(6, jpegCaptures.get())
                assertEquals(1, helperRequests.size, "Back with inProcess idle+tree must skip Helper tree: $helperRequests")
                assertEquals(JsonPrimitive("key"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive(4), helperRequests[0]["code"])
                assertEquals(JsonPrimitive(false), helperRequests[0]["arm"])

                // Step 7: When `idle(includeTree=true)` returns `inProcess=false` (so Helper.tree() runs and
                // refreshes Helper.nodes), the NEXT Tap skips `jvmti.act` and uses reliable `Helper.click`!
                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    assertEquals("idle", req["cmd"]?.jsonPrimitive?.content)
                    out.write("""{"ok":true,"settled":true,"signal":"frame","waitMs":2.0,"frames":1,"renderFenceMs":1.0,"resumed":true,"hasExternalSurface":false,"inProcess":false,"buildMs":0,"exceptions":[]}""" + "\n")
                    out.flush()
                }
                driver.apply(JsonPrimitive("Back"))
                driver.screenshot()
                assertEquals(7, jpegCaptures.get())
                assertTrue(helperRequests.any { it["cmd"] == JsonPrimitive("tree") })

                helperRequests.clear()
                jvmtiHandler.set { req, out ->
                    // Must NOT call `act` when lastTreeWasInProcess == false!
                    assertEquals("idle", req["cmd"]?.jsonPrimitive?.content)
                    out.write("""{"ok":true,"settled":true,"signal":"frame","waitMs":2.0,"frames":1,"renderFenceMs":1.0,"resumed":true,"hasExternalSurface":false,"inProcess":true,"buildMs":1,"state":$state2,"exceptions":[]}""" + "\n")
                    out.flush()
                }
                driver.apply(Json.parseToJsonElement("""{"Tap":{"node":"n1"}}"""))
                driver.screenshot()
                assertEquals(8, jpegCaptures.get())
                assertEquals(1, helperRequests.size, "Tap after Helper.tree() must use Helper.click directly: $helperRequests")
                assertEquals(JsonPrimitive("click"), helperRequests[0]["cmd"])
                assertEquals(JsonPrimitive("n1"), helperRequests[0]["node"])
                assertEquals(JsonPrimitive(false), helperRequests[0]["arm"])

                val lines = timings.readLines().map { Json.parseToJsonElement(it).jsonObject }
                assertEquals(JsonPrimitive("act"), lines[1]["jvmti.via"])
                assertEquals(JsonPrimitive(true), lines[1]["jvmti.inProcess"])
                assertEquals(JsonPrimitive(1), lines[1]["jvmti.buildMs"])
                assertEquals(JsonPrimitive(true), lines[1]["ss.earlyTrigger"])
                assertEquals(JsonPrimitive(false), lines[1]["ss.reused"])
                assertEquals(JsonPrimitive("act"), lines[2]["jvmti.via"])
                assertEquals(JsonPrimitive(false), lines[2]["ss.earlyTrigger"])
                assertEquals(JsonPrimitive(true), lines[2]["ss.reused"])
                assertEquals(JsonPrimitive("idle+tree"), lines[4]["jvmti.via"])
                assertEquals(JsonPrimitive(true), lines[4]["ss.earlyTrigger"])
                assertEquals(JsonPrimitive("idle+tree"), lines[7]["jvmti.via"])
                assertEquals(JsonPrimitive(false), lines[7]["ss.earlyTrigger"])
            } finally {
                driver.stop()
            }
        } finally {
            runCatching { screenshotServer.close() }
            screenshotThread.join(1_000)
            runCatching { jvmtiServer.close() }
            jvmtiThread.join(1_000)
            helper.close()
            dir.deleteRecursively()
        }
    }

    /** Exercises the public driver over real host sockets and an adb command stub. */
    private class Fixture(sdk: Int = 34) : AutoCloseable {
        val appState = Json.parseToJsonElement("""{"package":"app","windows":[]}""").jsonObject
        val helper = Responder(helper = true)
        val agent = Responder(helper = false)
        private val directory = Files.createTempDirectory("bombadil-driver-test").toFile()
        val commands = File(directory, "commands")
        private val adb = File(directory, "adb").apply {
            writeText("""
                |#!/bin/sh
                |printf '%s\n' "${'$'}*" >> '${commands.path}'
                |case "${'$'}*" in
                |  *"forward --list"*)
                |    echo "test tcp:${helper.port} localabstract:bombadil-helper"
                |    echo "test tcp:${agent.port} localabstract:bombadil-agent" ;;
                |  *"getprop sys.boot_completed"*) echo 1 ;;
                |  *"getprop ro.build.version.sdk"*) echo $sdk ;;
                |  *"pm clear app"*) echo Success ;;
                |  *"resolve-activity"*) echo app/Main ;;
                |esac
                |exit 0
            """.trimMargin() + "\n")
            setExecutable(true)
        }

        fun driver(
            withAgent: Boolean = false,
            jvmtiCoverage: Boolean = false,
            timingLog: File? = null,
        ) = AdbAppDriver(
            Adb("test", adb.absolutePath), "app",
            agentApk = if (withAgent) File(directory, "agent.apk").apply { writeText("test") } else null,
            timingLog = timingLog,
            useActivityController = false,
            useOsOracle = false,
            useGpuLayer = false,
            useJvmti = false,
            snapshotName = null,
            useHttpProxy = false,
            jvmtiCoverage = jvmtiCoverage,
        )

        override fun close() {
            helper.close()
            agent.close()
            directory.deleteRecursively()
        }
    }

    private class Responder(
        private val helper: Boolean,
        private val onRequest: (JsonObject) -> Unit = {},
    ) : AutoCloseable {
        private val server = ServerSocket(0)
        val port get() = server.localPort
        @Volatile var reply: (String) -> String? = { error("unexpected $it") }
        private val worker = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    val output = socket.getOutputStream().bufferedWriter()
                    while (true) {
                        val line = input.readLine() ?: break
                        val req = Json.parseToJsonElement(line).jsonObject
                        onRequest(req)
                        val command = req.getValue("cmd").jsonPrimitive.content
                        val response = if (command == "ping") {
                            if (helper) """{"ok":true,"apkSha256":"${AndroidHelper.apkSha256}"}""" else """{"ok":true}"""
                        } else reply(command) ?: break
                        output.write(response + "\n")
                        output.flush()
                    }
                }
            }
        }

        override fun close() {
            server.close()
            worker.join(1_000)
        }
    }
}
