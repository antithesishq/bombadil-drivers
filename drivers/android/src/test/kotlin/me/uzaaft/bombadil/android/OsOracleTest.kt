package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OsOracleTest {
    @Test
    fun parsesAndroidExitInfoAndDropboxListings() {
        val sample = """
            ACTIVITY MANAGER HISTORICAL PROCESS EXIT INFO (dumpsys activity exit-info)
              package: com.example.app
                Historical Process Exit for uid=10234
                    ApplicationExitInfo #0:
                      timestamp=2026-12-10 17:40:12.345
                      pid=12345 realUid=10234 packageUid=10234 definingUid=10234 user=0
                      process=com.example.app
                      reason=5 (APP CRASH(NATIVE))
                      subreason=0 (UNKNOWN)
                      status=11
                      importance=100 pss=45MB rss=112MB
                      description=Native crash: Segmentation fault
                      state=empty
                      trace=File(/data/system/procstate/trace)
                    ApplicationExitInfo #1:
                      timestamp=2026-12-10 17:39:01.123
                      pid=11111 realUid=10234 packageUid=10234 definingUid=10234 user=0
                      process=com.example.app
                      reason=6 (ANR)
                      subreason=0 (UNKNOWN)
                      status=0
                      description=Input dispatching timed out
                    ApplicationExitInfo #2:
                      timestamp=2026-12-10 17:38:00.000
                      pid=10000 realUid=10234 packageUid=10234 definingUid=10234 user=0
                      process=com.example.app
                      reason=10 (USER REQUESTED)
                      subreason=0 (UNKNOWN)
                      status=0
                      description=force-stop
                    ApplicationExitInfo #3:
                      timestamp=2026-12-10 17:37:00.000
                      pid=9999 realUid=10234 packageUid=10234 definingUid=10234 user=0
                      process=com.example.app
                      reason=3 (LOW MEMORY)
                      subreason=0 (UNKNOWN)
                      status=9
                      description=lmkd kill
        """.trimIndent()

        val exits = OsOracle.parseExitInfo(sample)
        assertEquals(4, exits.size)

        assertEquals(12345, exits[0].pid)
        assertEquals("REASON_CRASH_NATIVE", exits[0].reasonName)
        assertEquals(11, exits[0].status)
        assertEquals("Native crash: Segmentation fault", exits[0].description)
        assertTrue(exits[0].isCrashOrFatal)
        assertFalse(exits[0].isAnr)

        assertEquals(11111, exits[1].pid)
        assertEquals("REASON_ANR", exits[1].reasonName)
        assertTrue(exits[1].isAnr)
        assertFalse(exits[1].isCrashOrFatal)

        assertEquals("REASON_USER_REQUESTED", exits[2].reasonName)
        assertFalse(exits[2].isCrashOrFatal)
        assertFalse(exits[2].isAnr)

        assertEquals("REASON_LOW_MEMORY", exits[3].reasonName)
        assertTrue(exits[3].isCrashOrFatal)

        val dropboxSample = """
            Drop box contents: 4 entries
            2026-12-10 17:35:00 system_server_wtf (text, 512 bytes)
            2026-12-10 17:40:12 data_app_native_crash (compressed text, 4096 bytes)
            2026-12-10 17:41:00 data_app_anr (text, 8192 bytes)
        """.trimIndent()

        val entries = OsOracle.parseDropboxList(dropboxSample)
        assertEquals(2, entries.size)
        assertEquals(OsOracle.DropboxEntry("2026-12-10 17:40:12", "data_app_native_crash"), entries[0])
        assertEquals(OsOracle.DropboxEntry("2026-12-10 17:41:00", "data_app_anr"), entries[1])
        assertTrue(entries[1].isAnr)
        assertFalse(entries[0].isAnr)
    }

    @Test
    fun detectsFatalLogcatLines() {
        assertTrue(OsOracle.isFatalLogcatLine("F/libc    (12345): Fatal signal 11 (SIGSEGV)"))
        assertTrue(OsOracle.isFatalLogcatLine("F/DEBUG   (12346): *** *** ***"))
        assertTrue(OsOracle.isFatalLogcatLine("E/AndroidRuntime(12345): FATAL EXCEPTION: main"))
        assertFalse(OsOracle.isFatalLogcatLine("W/System.err(12345): java.io.IOException: timeout"))
    }

    @Test
    fun baselinesPreSessionExitsCapsLogcatAndDeduplicatesPostMortem() {
        val dir = Files.createTempDirectory("bombadil-oracle-test").toFile()
        try {
            val phaseFile = File(dir, "phase").apply { writeText("before") }
            val adbStub = File(dir, "adb").apply {
                writeText(
                    """
                    |#!/bin/sh
                    |PHASE=${'$'}(cat '${phaseFile.path}')
                    |case "${'$'}*" in
                    |  *"dumpsys activity exit-info"*)
                    |    echo "ApplicationExitInfo #0:"
                    |    echo "  timestamp=2026-12-10 17:00:00.000"
                    |    echo "  pid=1001"
                    |    echo "  process=com.example.app"
                    |    echo "  reason=4 (APP CRASH(EXCEPTION))"
                    |    echo "  description=old crash from previous session"
                    |    if [ "${'$'}PHASE" = "after" ]; then
                    |      echo "ApplicationExitInfo #1:"
                    |      echo "  timestamp=2026-12-10 17:45:00.000"
                    |      echo "  pid=2002"
                    |      echo "  process=com.example.app"
                    |      echo "  reason=4 (APP CRASH(EXCEPTION))"
                    |      echo "  description=already reported by controller"
                    |      echo "ApplicationExitInfo #2:"
                    |      echo "  timestamp=2026-12-10 17:45:01.000"
                    |      echo "  pid=2003"
                    |      echo "  process=com.example.app"
                    |      echo "  reason=5 (APP CRASH(NATIVE))"
                    |      echo "  status=11"
                    |      echo "  description=SIGSEGV in libfoo.so"
                    |    fi
                    |    exit 0
                    |    ;;
                    |  *"dumpsys dropbox --print"*)
                    |    echo "Process: com.example.app"
                    |    echo "Signal 11 (SIGSEGV), fault addr 0x0"
                    |    exit 0
                    |    ;;
                    |  *"dumpsys dropbox"*)
                    |    echo "2026-12-10 17:00:00 data_app_crash (text, 100 bytes)"
                    |    if [ "${'$'}PHASE" = "after" ]; then
                    |      echo "2026-12-10 17:45:01 data_app_native_crash (text, 200 bytes)"
                    |    fi
                    |    exit 0
                    |    ;;
                    |  *"pidof com.example.app"*)
                    |    echo 2003
                    |    exit 0
                    |    ;;
                    |  *"logcat -c"*) exit 0 ;;
                    |  *"logcat -v brief"*)
                    |    echo "--------- beginning of main"
                    |    echo "F/libc    (2003): Fatal signal 11 (SIGSEGV)"
                    |    i=1
                    |    while [ "${'$'}i" -le 10 ]; do
                    |      echo "W/System.err(2003): line ${'$'}i"
                    |      i=${'$'}((i + 1))
                    |    done
                    |    sleep 5
                    |    exit 0
                    |    ;;
                    |esac
                    |exit 0
                    """.trimMargin() + "\n",
                )
                setExecutable(true)
            }

            val oracle = OsOracle(
                adb = Adb("test", adbStub.absolutePath),
                packageName = "com.example.app",
                maxLogcatLinesPerStep = 5,
            )
            try {
                oracle.start()

                // Wait briefly for the logcat lines to be ingested.
                val deadline = System.currentTimeMillis() + 2_000
                var lines = emptyList<String>()
                while (System.currentTimeMillis() < deadline) {
                    lines = oracle.drainLogcatErrors()
                    if (lines.isNotEmpty()) break
                    Thread.sleep(20)
                }
                assertEquals(5, lines.size, "should cap logcat errors at maxLogcatLinesPerStep")
                assertTrue(lines[0].startsWith("F/libc"), "should preserve top fatal line")
                assertTrue(oracle.consumeFatalLogcatSignal())
                assertFalse(oracle.consumeFatalLogcatSignal())
                assertTrue(oracle.drainLogcatErrors().isEmpty())

                // Pre-session exit (pid 1001) must NOT be reported.
                val emptyPm = oracle.collectPostMortem()
                assertTrue(emptyPm.crashes.isEmpty())
                assertTrue(emptyPm.anrs.isEmpty())

                // Now simulate new exits: pid 2002 (Java crash already seen by controller) + pid 2003 (native crash).
                phaseFile.writeText("after")
                val pm = oracle.collectPostMortem(alreadyReportedCrashPids = setOf(2002))
                assertEquals(1, pm.crashes.size)
                val crash = pm.crashes[0]
                assertEquals(JsonPrimitive("exit_info"), crash["source"])
                assertEquals(JsonPrimitive(2003), crash["pid"])
                assertEquals(JsonPrimitive("REASON_CRASH_NATIVE"), crash["reason"])
                assertTrue(crash["dropbox"]!!.jsonPrimitive.content.contains("Signal 11"))
                assertTrue(pm.anrs.isEmpty())

                // Second call deduplicates the already-seen exit and dropbox entry.
                val pmAgain = oracle.collectPostMortem(alreadyReportedCrashPids = setOf(2002))
                assertTrue(pmAgain.crashes.isEmpty())
                assertTrue(pmAgain.anrs.isEmpty())
            } finally {
                oracle.close()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun filtersLogcatByTargetPidPackageTombstonesAndRuntimeFatalProcess() {
        val oracle = OsOracle(adb = Adb("test", "/bin/true"), packageName = "com.example.app")
        // Before targetPids is populated, unrelated System.err / AndroidRuntime lines must NOT be ingested.
        oracle.processLogcatLine("W/System.err(9999): unrelated boot warning")
        oracle.processLogcatLine("E/AndroidRuntime(9999): FATAL EXCEPTION: boot")
        oracle.processLogcatLine("E/AndroidRuntime(9999): java.lang.RuntimeException: boot")
        assertTrue(oracle.drainLogcatErrors().isEmpty(), "empty targetPids must not ingest unrelated logcat lines")
        assertFalse(oracle.consumeFatalLogcatSignal())

        oracle.updateTargetPids(setOf(5000))

        // Unrelated GMS / prefix-colliding package errors must NOT pollute logcatErrors or trip fatal signal.
        oracle.processLogcatLine("W/System.err(9999): java.io.IOException: com.google.android.gms network fail")
        oracle.processLogcatLine("W/System.err(9998): com.example.app.other warning should not match")
        oracle.processLogcatLine("F/libc    (9999): Fatal signal 11 (SIGSEGV) in unrelated process")
        oracle.processLogcatLine("E/AndroidRuntime(9999): FATAL EXCEPTION: gms-worker")
        oracle.processLogcatLine("E/AndroidRuntime(9999): Process: com.google.android.gms, PID: 9999")
        oracle.processLogcatLine("E/AndroidRuntime(9999): java.lang.NullPointerException: gms crash")
        oracle.processLogcatLine("F/DEBUG   (9990): *** *** *** *** *** *** *** ***")
        oracle.processLogcatLine("F/DEBUG   (9990): pid: 9999, tid: 9999, name: gms  >>> com.google.android.gms <<<")
        oracle.processLogcatLine("F/DEBUG   (9990): signal 11 (SIGSEGV)")
        assertTrue(oracle.drainLogcatErrors().isEmpty(), "unrelated process logcat must be filtered out")
        assertFalse(oracle.consumeFatalLogcatSignal(), "unrelated process fatals must not trip fatalLogcatObserved")

        // Target PID non-fatal warning is kept without setting fatal signal.
        oracle.processLogcatLine("W/System.err(5000): java.io.IOException: app warning")
        assertEquals(1, oracle.drainLogcatErrors().size)
        assertFalse(oracle.consumeFatalLogcatSignal())

        // Target process AndroidRuntime crash (even on a newly spawned PID 5001) flushes buffered FATAL header.
        oracle.processLogcatLine("E/AndroidRuntime(5001): FATAL EXCEPTION: main")
        oracle.processLogcatLine("E/AndroidRuntime(5001): Process: com.example.app, PID: 5001")
        oracle.processLogcatLine("E/AndroidRuntime(5001): java.lang.IllegalStateException: boom")
        val runtimeLines = oracle.drainLogcatErrors()
        assertEquals(3, runtimeLines.size)
        assertTrue(runtimeLines[0].contains("FATAL EXCEPTION"))
        assertTrue(runtimeLines[1].contains("Process: com.example.app"))
        assertTrue(oracle.consumeFatalLogcatSignal())

        // WebView sandboxed renderer native tombstone is buffered and emitted once `>>> ... <<<` matches.
        oracle.processLogcatLine("F/DEBUG   (6000): *** *** *** *** *** *** *** ***")
        oracle.processLogcatLine("F/DEBUG   (6000): Build fingerprint: 'google/sdk_gphone/emulator'")
        oracle.processLogcatLine("F/DEBUG   (6000): pid: 6001, tid: 6001, name: CrRendererMain  >>> com.google.android.webview:sandboxed_process0 <<<")
        oracle.processLogcatLine("F/DEBUG   (6000): signal 11 (SIGSEGV), code 1")
        val tombstone = oracle.drainLogcatErrors()
        assertEquals(4, tombstone.size)
        assertTrue(tombstone[0].contains("*** *** ***"))
        assertTrue(tombstone[2].contains(":sandboxed_process0"))
        assertTrue(oracle.consumeFatalLogcatSignal())
    }
}
