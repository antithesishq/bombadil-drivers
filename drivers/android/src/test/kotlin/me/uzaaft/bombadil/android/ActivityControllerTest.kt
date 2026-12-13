package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityControllerTest {
    @Test
    fun parsesAllProtocolEventsAndIgnoresMalformedLines() {
        val ready = assertIs<ActivityController.Event.Ready>(
            ActivityController.parseEvent("""{"type":"ready","api":35,"pid":4242}"""),
        )
        assertEquals(35, ready.api)
        assertEquals(4242, ready.pid)

        val err = assertIs<ActivityController.Event.Error>(
            ActivityController.parseEvent("""{"type":"error","message":"permission denied"}"""),
        )
        assertEquals("permission denied", err.message)

        val blocked = assertIs<ActivityController.Event.BlockedIntent>(
            ActivityController.parseEvent(
                """{"type":"blocked_intent","action":"android.intent.action.VIEW","data":"https://example.com","package":"com.android.chrome","component":"com.android.chrome/.Main","tsMs":1234}""",
            ),
        )
        assertEquals("android.intent.action.VIEW", blocked.action)
        assertEquals("https://example.com", blocked.data)
        assertEquals("com.android.chrome", blocked.pkg)
        assertEquals("com.android.chrome/.Main", blocked.component)
        assertEquals(1234L, blocked.tsMs)
        val blockedJson = blocked.toStateJson()
        assertEquals(setOf("action", "data", "package", "component"), blockedJson.keys)
        assertEquals(JsonPrimitive("android.intent.action.VIEW"), blockedJson["action"])
        assertEquals(JsonPrimitive("https://example.com"), blockedJson["data"])
        assertEquals(JsonPrimitive("com.android.chrome"), blockedJson["package"])
        assertEquals(JsonPrimitive("com.android.chrome/.Main"), blockedJson["component"])

        val blockedNulls = assertIs<ActivityController.Event.BlockedIntent>(
            ActivityController.parseEvent("""{"type":"blocked_intent","action":null,"data":null,"package":"com.other","tsMs":5}"""),
        )
        assertNull(blockedNulls.action)
        assertNull(blockedNulls.data)
        assertNull(blockedNulls.component)
        assertEquals(JsonNull, blockedNulls.toStateJson()["action"])
        assertEquals(JsonNull, blockedNulls.toStateJson()["data"])
        assertEquals(JsonPrimitive("com.other"), blockedNulls.toStateJson()["package"])
        assertEquals(JsonNull, blockedNulls.toStateJson()["component"])

        val resuming = assertIs<ActivityController.Event.ActivityResuming>(
            ActivityController.parseEvent("""{"type":"activity_resuming","package":"com.example.app","tsMs":42}"""),
        )
        assertEquals("com.example.app", resuming.pkg)

        val crash = assertIs<ActivityController.Event.Crash>(
            ActivityController.parseEvent(
                """{"type":"crash","process":"com.example.app","pid":999,"shortMsg":"java.lang.NPE","longMsg":"NullPointerException","timeMs":5555,"stackTrace":"at Foo.bar()"}""",
            ),
        )
        assertEquals("com.example.app", crash.process)
        assertEquals(999, crash.pid)
        assertEquals("java.lang.NPE", crash.shortMsg)
        assertEquals("at Foo.bar()", crash.stackTrace)
        assertEquals(JsonPrimitive("activity_controller"), crash.toStateJson()["source"])

        val anrEarly = assertIs<ActivityController.Event.AnrEarly>(
            ActivityController.parseEvent(
                """{"type":"anr_early","process":"com.example.app","pid":999,"annotation":"Input dispatching timed out","tsMs":6666}""",
            ),
        )
        assertEquals("Input dispatching timed out", anrEarly.annotation)
        assertEquals(JsonPrimitive(true), anrEarly.toStateJson()["early"])

        val anr = assertIs<ActivityController.Event.Anr>(
            ActivityController.parseEvent(
                """{"type":"anr","process":"com.example.app","pid":999,"stats":"CPU usage 99%","tsMs":7777}""",
            ),
        )
        assertEquals("CPU usage 99%", anr.stats)
        assertEquals(JsonPrimitive(false), anr.toStateJson()["early"])

        val sysAnr = assertIs<ActivityController.Event.SystemNotResponding>(
            ActivityController.parseEvent("""{"type":"system_not_responding","message":"watchdog","tsMs":8888}"""),
        )
        assertEquals("watchdog", sysAnr.message)

        assertNull(ActivityController.parseEvent("not json at all"))
        assertNull(ActivityController.parseEvent("""{"type":"unknown_event"}"""))
        assertNull(ActivityController.parseEvent("{}"))
        assertNull(ActivityController.parseEvent("[]"))
    }

    @Test
    fun supervisesDaemonStreamsEventsDeduplicatesAnrAndStopsCleanly() {
        val dir = Files.createTempDirectory("bombadil-controller-test").toFile()
        try {
            val stopFile = File(dir, "stop-received")
            val triggerFile = File(dir, "trigger")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35}'
                    |    echo 'harmless art warning line'
                    |    echo '{"type":"activity_resuming","package":"com.example.app","tsMs":100}'
                    |    echo '{"type":"blocked_intent","action":"android.intent.action.VIEW","data":"https://example.org","package":"com.android.chrome","tsMs":101}'
                    |    echo '{"type":"crash","process":"com.google.android.gms","pid":111,"shortMsg":"unrelated","longMsg":"","timeMs":102,"stackTrace":""}'
                    |    echo '{"type":"crash","process":"com.example.app:worker","pid":222,"shortMsg":"Boom","longMsg":"Boom long","timeMs":103,"stackTrace":"trace"}'
                    |    echo '{"type":"anr_early","process":"com.example.app","pid":333,"annotation":"early","tsMs":104}'
                    |    echo '{"type":"anr","process":"com.example.app","pid":333,"stats":"full stats","tsMs":105}'
                    |    echo '{"type":"anr_early","process":"com.example.app:bg","pid":444,"annotation":"bg early","tsMs":106}'
                    |    while IFS= read -r line; do
                    |      case "${'$'}line" in
                    |        *'"cmd":"stop"'*)
                    |          echo "${'$'}line" > '${stopFile.path}'
                    |          exit 0
                    |          ;;
                    |      esac
                    |    done
                    |    exit 0
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }

            val blockedLatch = CountDownLatch(1)
            val allEventsLatch = CountDownLatch(4)
            val logs = mutableListOf<String>()
            val controller = ActivityController(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.app",
                readyTimeoutMs = 3_000,
                onBlockedIntent = { blockedLatch.countDown() },
                onCrashOrAnr = { allEventsLatch.countDown() },
                dexProvider = { "dummy-dex".toByteArray() },
                log = { synchronized(logs) { logs.add(it) } },
            )
            try {
                assertTrue(controller.start())
                assertTrue(controller.isActive)
                assertTrue(blockedLatch.await(3, TimeUnit.SECONDS))
                assertTrue(allEventsLatch.await(3, TimeUnit.SECONDS))

                assertEquals("com.example.app", controller.lastResumedPackage)

                val blocked = controller.drainBlockedIntents()
                assertEquals(1, blocked.size)
                assertEquals("https://example.org", blocked[0].data)
                assertFalse(controller.hasPendingBlockedIntents())

                val crashes = controller.drainCrashes()
                assertEquals(1, crashes.size)
                assertEquals("com.example.app:worker", crashes[0].process)
                assertEquals(222, crashes[0].pid)
                assertEquals(setOf(222), controller.reportedCrashPids())

                // Full ANR for pid 333 supersedes anr_early for pid 333; pid 444 anr_early remains.
                val anrs = controller.drainAnrs()
                assertEquals(2, anrs.size)
                assertTrue(anrs.any { it is ActivityController.Event.Anr && it.pid == 333 })
                assertTrue(anrs.any { it is ActivityController.Event.AnrEarly && it.pid == 444 })
                assertEquals(setOf(333, 444), controller.reportedAnrPids())
            } finally {
                controller.close()
            }
            assertFalse(controller.isActive)
            assertTrue(stopFile.exists(), "expected clean {\"cmd\":\"stop\"} on stdin")
            assertFalse(triggerFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun degradesLoudlyOnMissingDexOrStartupError() {
        val dir = Files.createTempDirectory("bombadil-controller-fail").toFile()
        try {
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |case "${'$'}*" in
                    |  *"app_process"*)
                    |    echo '{"type":"error","message":"SecurityException: SET_ACTIVITY_WATCHER"}'
                    |    exit 1
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }

            val missingLogs = mutableListOf<String>()
            val noDex = ActivityController(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.app",
                dexProvider = { null },
                log = { missingLogs.add(it) },
            )
            assertFalse(noDex.start())
            assertFalse(noDex.isActive)
            assertTrue(missingLogs.any { "INACTIVE" in it })

            val errLogs = mutableListOf<String>()
            val failed = ActivityController(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.app",
                readyTimeoutMs = 3_000,
                dexProvider = { "dex".toByteArray() },
                log = { synchronized(errLogs) { errLogs.add(it) } },
            )
            val t0 = System.nanoTime()
            assertFalse(failed.start())
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue(elapsedMs < 2_000, "should fail fast on daemon error, took ${elapsedMs}ms")
            assertFalse(failed.isActive)
            assertTrue(errLogs.any { "SET_ACTIVITY_WATCHER" in it })
            assertFalse(failed.ensureAlive(), "should not restart when it never became ready")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun envDisableFlagWorks() {
        assertFalse(ActivityController.isDisabledByEnv(null))
        assertFalse(ActivityController.isDisabledByEnv("0"))
        assertFalse(ActivityController.isDisabledByEnv("false"))
        assertTrue(ActivityController.isDisabledByEnv("1"))
        assertTrue(ActivityController.isDisabledByEnv("true"))
        assertTrue(ActivityController.isDisabledByEnv("YES"))
    }

    @Test
    fun bundledControllerDexIsPresentOnClasspath() {
        val dex = ActivityController.loadBundledDex()
        assertTrue(dex != null && dex.size > 100, "expected bundled bombadil-controller.dex on classpath")
        val header = dex.copyOfRange(0, 4).toString(Charsets.US_ASCII)
        assertEquals("dex\n", header, "expected valid DEX magic header")
    }

    @Test
    fun matchesWebViewSandboxedRenderersAndPassesCustomAllowlists() {
        val dir = Files.createTempDirectory("bombadil-controller-webview").toFile()
        try {
            val commands = File(dir, "commands")
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |printf '%s\n' "${'$'}*" >> '${commands.path}'
                    |case "${'$'}*" in
                    |  *"sha256sum"*) exit 1 ;;
                    |  *"push "*) exit 0 ;;
                    |  *"app_process"*)
                    |    echo '{"type":"ready","api":35,"pid":7777}'
                    |    echo '{"type":"crash","process":"com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0","pid":888,"shortMsg":"SIGSEGV","longMsg":"renderer crash","timeMs":100,"stackTrace":"native"}'
                    |    echo '{"type":"anr","process":"com.android.webview:sandboxed_process1","pid":889,"stats":"webview frozen","tsMs":101}'
                    |    echo '{"type":"crash","process":"com.example.app.other","pid":890,"shortMsg":"unrelated","longMsg":"","timeMs":102,"stackTrace":""}'
                    |    while IFS= read -r line; do
                    |      case "${'$'}line" in
                    |        *'"cmd":"stop"'*) exit 0 ;;
                    |      esac
                    |    done
                    |    exit 0
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }
            val latch = CountDownLatch(2)
            val controller = ActivityController(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.app",
                allowlist = emptyList(),
                allowedActions = listOf("android.intent.action.OPEN_DOCUMENT"),
                readyTimeoutMs = 3_000,
                onCrashOrAnr = { latch.countDown() },
                dexProvider = { "dex".toByteArray() },
            )
            assertTrue(controller.matchesTargetProcess("com.example.app"))
            assertTrue(controller.matchesTargetProcess("com.example.app:remote"))
            assertTrue(controller.matchesTargetProcess("com.google.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0"))
            assertFalse(controller.matchesTargetProcess("com.other.browser:sandboxed_process0"))
            assertFalse(controller.matchesTargetProcess("com.example.app.other"))
            assertFalse("android.settings.APPLICATION_DETAILS_SETTINGS" in ActivityController.DEFAULT_ALLOWED_ACTIONS)
            assertFalse(controller.matchesTargetProcess("com.google.android.gms"))
            assertEquals(listOf("a", "b"), ActivityController.parseCsv(" a , , b "))
            assertEquals(emptyList(), ActivityController.parseCsv(""))

            try {
                controller.killStaleDaemons()
                assertTrue(controller.start())
                assertEquals(7777, controller.daemonPid)
                assertTrue(latch.await(3, TimeUnit.SECONDS))
                val crashes = controller.drainCrashes()
                assertEquals(1, crashes.size)
                assertEquals(888, crashes[0].pid)
                assertTrue(":sandboxed_process" in crashes[0].process)
                val anrs = controller.drainAnrs()
                assertEquals(1, anrs.size)
                assertEquals(setOf(889), controller.reportedAnrPids())
            } finally {
                controller.close()
            }
            val ran = commands.readText()
            assertTrue("pkill -f '[m]e.uzaaft.bombadil.controller.ControllerMain'" in ran)
            assertTrue("--allow-packages ''" in ran, "explicit empty package allowlist must pass empty quoted arg: $ran")
            assertTrue("--allow-actions 'android.intent.action.OPEN_DOCUMENT'" in ran, "custom allowed actions must be passed: $ran")
        } finally {
            dir.deleteRecursively()
        }
    }
}
