package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Framework-independent Tier 0 bug oracle collector over `adb` (UID 2000).
 *
 * Hot path (per-step): **0ms overhead** — only drains a bounded in-memory queue
 * populated asynchronously by a filtered `adb logcat` reader thread.
 *
 * Slow path (on-demand only): `dumpsys activity exit-info <pkg>` and
 * `dumpsys dropbox --print` are invoked ONLY when a crash, ANR, native-crash
 * logcat marker, agent disconnect, or unexpected foreground exit is observed,
 * deduplicating against pre-session and already-reported entries.
 */
class OsOracle(
    private val adb: Adb,
    private val packageName: String,
    private val maxLogcatLinesPerStep: Int = 20,
    private val maxLineLength: Int = 512,
    private val maxDropboxExcerptChars: Int = 4096,
    private val log: (String) -> Unit = { System.err.println("[bombadil-oracle:${adb.serial}] $it") },
) : AutoCloseable {

    data class ExitRecord(
        val timestamp: String,
        val timeMs: Long?,
        val pid: Int,
        val process: String,
        val reasonCode: Int,
        val reasonName: String,
        val subreason: String?,
        val status: Int?,
        val description: String?,
    ) {
        val key: String get() = "$pid|$timestamp|$reasonCode"

        val isAnr: Boolean get() = reasonCode == REASON_ANR

        val isCrashOrFatal: Boolean
            get() = reasonCode in CRASH_REASON_CODES

        fun toStateJson(dropboxExcerpt: String? = null): JsonObject = buildJsonObject {
            put("source", "exit_info")
            put("process", process)
            put("pid", pid)
            put("reason", reasonName)
            subreason?.let { put("subreason", it) }
            status?.let { put("status", it) }
            put("description", description?.let(::JsonPrimitive) ?: JsonNull)
            put("timestamp", timestamp)
            timeMs?.let { put("timeMs", it) }
            dropboxExcerpt?.let { put("dropbox", it) }
        }
    }

    data class DropboxEntry(
        val timestamp: String,
        val tag: String,
    ) {
        val key: String get() = "$timestamp|$tag"
        val isAnr: Boolean get() = tag == "data_app_anr"
    }

    data class PostMortem(
        val crashes: List<JsonObject> = emptyList(),
        val anrs: List<JsonObject> = emptyList(),
    )

    private val logcatLock = Any()
    private val logcatQueue = ArrayList<String>()
    private val fatalLogcatObserved = AtomicBoolean(false)

    private val seenExitKeys = HashSet<String>()
    private val seenDropboxKeys = HashSet<String>()

    @Volatile private var logcatProcess: Process? = null
    @Volatile private var logcatThread: Thread? = null
    @Volatile private var closing = false
    @Volatile private var cancelled = false

    /**
     * Initializes session baselines so pre-session exits/dropbox entries/logs
     * never leak into the current session, and starts the background `logcat`
     * reader thread.
     */
    fun start() {
        close()
        closing = false
        cancelled = false
        synchronized(logcatLock) { logcatQueue.clear() }
        fatalLogcatObserved.set(false)
        seenExitKeys.clear()
        seenDropboxKeys.clear()

        // Seed baselines once per session (0ms per step) so prior sessions don't leak.
        runCatching { adb.shell("dumpsys activity exit-info $packageName", timeoutSeconds = 5) }
            .getOrNull()
            ?.let { output -> parseExitInfo(output).forEach { seenExitKeys.add(it.key) } }

        runCatching { adb.shell("dumpsys dropbox ${DROPBOX_TAGS.joinToString(" ")}", timeoutSeconds = 5) }
            .getOrNull()
            ?.let { output -> parseDropboxList(output).forEach { seenDropboxKeys.add(it.key) } }

        // Clear logcat before launching the app so prior session errors don't bleed in.
        runCatching { adb.run("logcat", "-c", timeoutSeconds = 5) }

        startLogcatStream()
    }

    private fun startLogcatStream() {
        val proc = try {
            adb.startProcess(
                "logcat", "-v", "brief",
                "AndroidRuntime:E",
                "libc:F",
                "DEBUG:F",
                "System.err:W",
                "*:S",
            )
        } catch (e: Exception) {
            log("WARNING: failed to start logcat stream: ${e.message}")
            return
        }
        logcatProcess = proc
        logcatThread = thread(isDaemon = true, name = "bombadil-logcat-${adb.serial}") {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (raw in lines) {
                        val line = raw.trimEnd()
                        if (line.isEmpty() || line.startsWith("--------- beginning of")) continue
                        if (isFatalLogcatLine(line)) {
                            fatalLogcatObserved.set(true)
                        }
                        val bounded = if (line.length > maxLineLength) line.substring(0, maxLineLength) else line
                        synchronized(logcatLock) {
                            // Preserve the top of a crash stack trace when capping per-step lines.
                            if (logcatQueue.size < maxLogcatLinesPerStep) {
                                logcatQueue.add(bounded)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closing && !cancelled) {
                    log("WARNING: logcat stream ended: ${e.message}")
                }
            }
        }
    }

    /** Drains bounded logcat error lines observed since the previous step (0ms, no ADB calls). */
    fun drainLogcatErrors(): List<String> = synchronized(logcatLock) {
        if (logcatQueue.isEmpty()) return emptyList()
        val out = logcatQueue.toList()
        logcatQueue.clear()
        out
    }

    /** Returns true (and resets the flag) if a fatal/native crash marker was seen in logcat. */
    fun consumeFatalLogcatSignal(): Boolean = fatalLogcatObserved.getAndSet(false)

    /**
     * Queries `dumpsys activity exit-info <pkg>` and `dumpsys dropbox --print`
     * on demand (NEVER called on normal steps). Deduplicates against pre-session
     * records and PIDs already reported by [ActivityController].
     */
    fun collectPostMortem(
        alreadyReportedCrashPids: Set<Int> = emptySet(),
        alreadyReportedAnrPids: Set<Int> = emptySet(),
    ): PostMortem {
        if (cancelled) return PostMortem()

        val newExits = runCatching {
            adb.shell("dumpsys activity exit-info $packageName", timeoutSeconds = 5)
        }.getOrNull()?.let { output ->
            parseExitInfo(output).filter { seenExitKeys.add(it.key) }
        }.orEmpty()

        val newDropbox = collectNewDropboxExcerpts()

        val crashes = ArrayList<JsonObject>()
        val anrs = ArrayList<JsonObject>()
        var usedCrashDropbox = false
        var usedAnrDropbox = false

        for (exit in newExits) {
            if (!matchesTargetProcess(exit.process)) continue
            when {
                exit.isAnr -> {
                    if (exit.pid in alreadyReportedAnrPids) continue
                    val excerpt = newDropbox.firstOrNull { it.first.isAnr }?.second?.also { usedAnrDropbox = true }
                    anrs.add(exit.toStateJson(dropboxExcerpt = excerpt))
                }
                exit.isCrashOrFatal -> {
                    // Skip plain Java REASON_CRASH if ActivityController already reported this PID,
                    // but still keep native crashes / LMK / excessive resource usage.
                    if (exit.reasonCode == REASON_CRASH && exit.pid in alreadyReportedCrashPids) continue
                    val excerpt = newDropbox.firstOrNull { !it.first.isAnr }?.second?.also { usedCrashDropbox = true }
                    crashes.add(exit.toStateJson(dropboxExcerpt = excerpt))
                }
            }
        }

        // If a dropbox crash/ANR appeared for our package without a matching exit-info entry
        // (or before exit-info flushed), emit it unless ActivityController already reported it.
        for ((entry, excerpt) in newDropbox) {
            if (entry.isAnr) {
                if (!usedAnrDropbox && anrs.isEmpty() && alreadyReportedAnrPids.isEmpty()) {
                    anrs.add(
                        buildJsonObject {
                            put("source", "dropbox")
                            put("process", packageName)
                            put("tag", entry.tag)
                            put("timestamp", entry.timestamp)
                            put("dropbox", excerpt)
                        },
                    )
                    usedAnrDropbox = true
                }
            } else {
                val isNative = entry.tag == "data_app_native_crash"
                if (!usedCrashDropbox && crashes.isEmpty() && (isNative || alreadyReportedCrashPids.isEmpty())) {
                    crashes.add(
                        buildJsonObject {
                            put("source", "dropbox")
                            put("process", packageName)
                            put("tag", entry.tag)
                            put("timestamp", entry.timestamp)
                            put("dropbox", excerpt)
                        },
                    )
                    usedCrashDropbox = true
                }
            }
        }

        return PostMortem(crashes = crashes, anrs = anrs)
    }

    private fun collectNewDropboxExcerpts(): List<Pair<DropboxEntry, String>> {
        val listing = runCatching {
            adb.shell("dumpsys dropbox ${DROPBOX_TAGS.joinToString(" ")}", timeoutSeconds = 5)
        }.getOrNull() ?: return emptyList()

        val fresh = parseDropboxList(listing).filter { seenDropboxKeys.add(it.key) }
        if (fresh.isEmpty()) return emptyList()

        val matched = ArrayList<Pair<DropboxEntry, String>>()
        // Inspect at most the 2 newest entries so dumpsys stays bounded.
        for (entry in fresh.takeLast(MAX_DROPBOX_FETCHES)) {
            val printed = runCatching {
                adb.shell("dumpsys dropbox --print ${entry.timestamp}", timeoutSeconds = 5)
            }.getOrNull() ?: continue
            if (packageName !in printed) continue
            val excerpt = if (printed.length > maxDropboxExcerptChars) {
                printed.substring(0, maxDropboxExcerptChars)
            } else {
                printed
            }
            matched.add(entry to excerpt.trim())
        }
        return matched
    }

    private fun matchesTargetProcess(process: String): Boolean =
        process == packageName || process.startsWith("$packageName:")

    fun cancel() {
        cancelled = true
        runCatching { logcatProcess?.destroyForcibly() }
    }

    override fun close() {
        closing = true
        val proc = logcatProcess
        logcatProcess = null
        if (proc != null) {
            proc.destroy()
            if (!runCatching { proc.waitFor(300, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                proc.destroyForcibly()
            }
        }
        runCatching { logcatThread?.join(500) }
        logcatThread = null
    }

    companion object {
        const val REASON_EXIT_SELF = 1
        const val REASON_SIGNALED = 2
        const val REASON_LOW_MEMORY = 3
        const val REASON_CRASH = 4
        const val REASON_CRASH_NATIVE = 5
        const val REASON_ANR = 6
        const val REASON_INITIALIZATION_FAILURE = 7
        const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
        const val REASON_USER_REQUESTED = 10

        val CRASH_REASON_CODES = setOf(
            REASON_LOW_MEMORY,
            REASON_CRASH,
            REASON_CRASH_NATIVE,
            REASON_INITIALIZATION_FAILURE,
            REASON_EXCESSIVE_RESOURCE_USAGE,
        )

        val DROPBOX_TAGS = listOf("data_app_crash", "data_app_native_crash", "data_app_anr")
        private const val MAX_DROPBOX_FETCHES = 2

        private val EXIT_HEADER_RE = Regex("""ApplicationExitInfo\s+#\d+:""")
        private val TIMESTAMP_RE = Regex("""timestamp=([0-9]{4}-[0-9]{2}-[0-9]{2}\s+[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?)""")
        private val PID_RE = Regex("""\bpid=(\d+)""")
        private val PROCESS_RE = Regex("""\bprocess=(\S+)""")
        private val REASON_RE = Regex("""\breason=(\d+)(?:\s+\((.*)\))?""")
        private val SUBREASON_RE = Regex("""\bsubreason=(\d+)(?:\s+\((.*)\))?""")
        private val STATUS_RE = Regex("""\bstatus=(-?\d+)""")
        private val DESCRIPTION_RE = Regex("""^\s*description=(.*)$""")
        private val DROPBOX_LINE_RE = Regex("""^\s*(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})\s+(data_app_(?:native_)?crash|data_app_anr)\b""")
        private val TIMESTAMP_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        private val TIMESTAMP_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun isFatalLogcatLine(line: String): Boolean =
            line.startsWith("F/libc") ||
                line.startsWith("F/DEBUG") ||
                "FATAL EXCEPTION" in line ||
                "Fatal signal " in line

        fun normalizedReasonName(code: Int, rawLabel: String?): String = when (code) {
            REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
            REASON_CRASH -> "REASON_CRASH"
            REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
            REASON_ANR -> "REASON_ANR"
            REASON_INITIALIZATION_FAILURE -> "REASON_INITIALIZATION_FAILURE"
            REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE"
            REASON_USER_REQUESTED -> "REASON_USER_REQUESTED"
            else -> rawLabel?.takeIf { it.isNotBlank() } ?: "REASON_$code"
        }

        /** Parses `dumpsys activity exit-info <pkg>` output into structured [ExitRecord] entries. */
        fun parseExitInfo(output: String): List<ExitRecord> {
            val records = ArrayList<ExitRecord>()
            var inBlock = false
            var timestamp: String? = null
            var pid: Int? = null
            var process: String? = null
            var reasonCode: Int? = null
            var reasonLabel: String? = null
            var subreason: String? = null
            var status: Int? = null
            var description: String? = null

            fun flush() {
                if (!inBlock) return
                val ts = timestamp
                val p = pid
                val proc = process
                val rc = reasonCode
                if (ts != null && p != null && proc != null && rc != null) {
                    records.add(
                        ExitRecord(
                            timestamp = ts,
                            timeMs = parseTimestampMs(ts),
                            pid = p,
                            process = proc,
                            reasonCode = rc,
                            reasonName = normalizedReasonName(rc, reasonLabel),
                            subreason = subreason,
                            status = status,
                            description = description?.takeIf { it.isNotBlank() && it != "null" },
                        ),
                    )
                }
                timestamp = null
                pid = null
                process = null
                reasonCode = null
                reasonLabel = null
                subreason = null
                status = null
                description = null
                inBlock = false
            }

            for (line in output.lineSequence()) {
                if (EXIT_HEADER_RE.containsMatchIn(line)) {
                    flush()
                    inBlock = true
                    continue
                }
                if (!inBlock) continue
                TIMESTAMP_RE.find(line)?.let { timestamp = it.groupValues[1].trim() }
                PID_RE.find(line)?.let { pid = it.groupValues[1].toIntOrNull() }
                PROCESS_RE.find(line)?.let { process = it.groupValues[1].trim() }
                REASON_RE.find(line)?.let { m ->
                    reasonCode = m.groupValues[1].toIntOrNull()
                    reasonLabel = m.groupValues.getOrNull(2)?.trim()?.ifEmpty { null }
                }
                SUBREASON_RE.find(line)?.let { m ->
                    val label = m.groupValues.getOrNull(2)?.trim()?.ifEmpty { null }
                    subreason = label ?: m.groupValues[1]
                }
                STATUS_RE.find(line)?.let { status = it.groupValues[1].toIntOrNull() }
                DESCRIPTION_RE.find(line)?.let { description = it.groupValues[1].trim() }
            }
            flush()
            return records
        }

        /** Parses `dumpsys dropbox <tags>` listing lines into [DropboxEntry] items. */
        fun parseDropboxList(output: String): List<DropboxEntry> =
            output.lineSequence().mapNotNull { line ->
                val m = DROPBOX_LINE_RE.find(line) ?: return@mapNotNull null
                DropboxEntry(timestamp = m.groupValues[1], tag = m.groupValues[2])
            }.toList()

        private fun parseTimestampMs(ts: String): Long? = runCatching {
            val fmt = if ('.' in ts) TIMESTAMP_FMT else TIMESTAMP_SEC_FMT
            LocalDateTime.parse(ts, fmt).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }
}
