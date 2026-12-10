package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

        fun driver(withAgent: Boolean = false) = AdbAppDriver(
            Adb("test", adb.absolutePath), "app",
            agentApk = if (withAgent) File(directory, "agent.apk").apply { writeText("test") } else null,
            useActivityController = false,
            useOsOracle = false,
        )

        override fun close() {
            helper.close()
            agent.close()
            directory.deleteRecursively()
        }
    }

    private class Responder(private val helper: Boolean) : AutoCloseable {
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
                        val command = Json.parseToJsonElement(line).jsonObject.getValue("cmd").jsonPrimitive.content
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
