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

/** Tier 0 OS bug oracle: background filtered `logcat` (0ms/step) + on-demand `exit-info`/`dropbox`. */
class OsOracle(
    private val adb: Adb,
    private val packageName: String,
    private val maxLogcatLinesPerStep: Int = 20,
    private val maxLineLength: Int = 512,
    private val maxDropboxExcerptChars: Int = 4096,
    private val log: (String) -> Unit = { System.err.println("[bombadil-oracle:${adb.serial}] $it") },
) : AutoCloseable {

    data class ExitRecord(
        val timestamp: String, val timeMs: Long?, val pid: Int, val process: String,
        val reasonCode: Int, val reasonName: String, val subreason: String?, val status: Int?, val description: String?,
    ) {
        val key: String get() = "$pid|$timestamp|$reasonCode"
        val isAnr: Boolean get() = reasonCode == REASON_ANR
        val isCrashOrFatal: Boolean get() = reasonCode in CRASH_REASON_CODES

        fun toStateJson(dropboxExcerpt: String? = null): JsonObject = buildJsonObject {
            put("source", "exit_info"); put("process", process); put("pid", pid); put("reason", reasonName)
            subreason?.let { put("subreason", it) }; status?.let { put("status", it) }
            put("description", description?.let(::JsonPrimitive) ?: JsonNull); put("timestamp", timestamp)
            timeMs?.let { put("timeMs", it) }; dropboxExcerpt?.let { put("dropbox", it) }
        }
    }

    data class DropboxEntry(val timestamp: String, val tag: String) {
        val key: String get() = "$timestamp|$tag"
        val isAnr: Boolean get() = tag == "data_app_anr"
    }

    data class PostMortem(val crashes: List<JsonObject> = emptyList(), val anrs: List<JsonObject> = emptyList())

    private enum class TombstoneState { IDLE, BUFFERING, MATCHED, IGNORED }

    private val logcatLock = Any()
    private val logcatQueue = ArrayList<String>()
    private val fatalLogcatObserved = AtomicBoolean(false)
    private val seenExitKeys = HashSet<String>()
    private val seenDropboxKeys = HashSet<String>()
    private val targetPidsLock = Any()
    private val knownTargetPids = HashSet<Int>()
    @Volatile private var targetPids: Set<Int> = emptySet()

    private var tombstoneState = TombstoneState.IDLE
    private val tombstoneBuffer = ArrayList<String>()
    private val pendingRuntimeFatals = HashMap<Int?, String>()
    private val ignoredRuntimePids = HashSet<Int>()

    @Volatile private var logcatProcess: Process? = null
    @Volatile private var logcatThread: Thread? = null
    @Volatile private var closing = false
    @Volatile private var cancelled = false

    fun updateTargetPids(pids: Set<Int>) {
        if (pids.isEmpty()) return
        synchronized(targetPidsLock) {
            knownTargetPids.addAll(pids)
            targetPids = knownTargetPids.toSet()
        }
    }

    fun start() {
        close()
        closing = false; cancelled = false
        synchronized(logcatLock) {
            logcatQueue.clear()
            tombstoneState = TombstoneState.IDLE
            tombstoneBuffer.clear()
            pendingRuntimeFatals.clear()
            ignoredRuntimePids.clear()
        }
        synchronized(targetPidsLock) {
            knownTargetPids.clear()
            targetPids = emptySet()
        }
        fatalLogcatObserved.set(false); seenExitKeys.clear(); seenDropboxKeys.clear()

        val initialPids = adb.resolvePids(packageName)
        if (initialPids.isNotEmpty()) updateTargetPids(initialPids)

        runCatching { adb.shell("dumpsys activity exit-info $packageName", timeoutSeconds = 5) }
            .getOrNull()?.let { parseExitInfo(it).forEach { r -> seenExitKeys.add(r.key) } }
        runCatching { adb.shell("dumpsys dropbox ${DROPBOX_TAGS.joinToString(" ")}", timeoutSeconds = 5) }
            .getOrNull()?.let { parseDropboxList(it).forEach { e -> seenDropboxKeys.add(e.key) } }
        runCatching { adb.run("logcat", "-c", timeoutSeconds = 5) }

        val proc = try {
            adb.startProcess("logcat", "-v", "brief", "AndroidRuntime:E", "libc:F", "DEBUG:F", "System.err:W", "*:S")
        } catch (e: Exception) {
            log("WARNING: failed to start logcat stream: ${e.message}"); return
        }
        logcatProcess = proc
        logcatThread = thread(isDaemon = true, name = "bombadil-logcat-${adb.serial}") {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine(::processLogcatLine)
            } catch (e: Exception) {
                if (!closing && !cancelled) log("WARNING: logcat stream ended: ${e.message}")
            }
        }
    }

    internal fun processLogcatLine(raw: String) {
        val line = raw.trimEnd()
        if (line.isEmpty() || line.startsWith("--------- beginning of")) return
        val m = LOGCAT_BRIEF_RE.find(line)
        val tag = m?.groupValues?.get(2)
        val linePid = m?.groupValues?.get(3)?.toIntOrNull()
        val msg = m?.groupValues?.get(4) ?: line

        synchronized(logcatLock) {
            when (tag) {
                "DEBUG" -> handleTombstoneLineLocked(line, msg)
                "AndroidRuntime" -> handleAndroidRuntimeLineLocked(line, linePid, msg)
                else -> {
                    val pids = targetPids
                    val keep = when {
                        matchesTargetProcessMention(msg) -> true
                        pids.isNotEmpty() -> linePid != null && linePid in pids
                        else -> false
                    }
                    if (keep) emitLogcatLineLocked(line, isFatal = isFatalLogcatLine(line))
                }
            }
        }
    }

    private fun handleTombstoneLineLocked(line: String, msg: String) {
        if ("*** *** ***" in msg) {
            tombstoneState = TombstoneState.BUFFERING
            tombstoneBuffer.clear()
            tombstoneBuffer.add(line)
            return
        }
        val pidMatch = TOMBSTONE_PID_RE.find(msg)
        if (pidMatch != null) {
            val pid = pidMatch.groupValues[1].toIntOrNull()
            val proc = pidMatch.groupValues[2]
            val matches = matchesTargetProcess(proc) || (pid != null && pid in targetPids)
            if (matches) {
                if (pid != null) updateTargetPids(setOf(pid))
                tombstoneState = TombstoneState.MATCHED
                for (buffered in tombstoneBuffer) emitLogcatLineLocked(buffered, isFatal = true)
                tombstoneBuffer.clear()
                emitLogcatLineLocked(line, isFatal = true)
            } else {
                tombstoneState = TombstoneState.IGNORED
                tombstoneBuffer.clear()
            }
            return
        }
        when (tombstoneState) {
            TombstoneState.MATCHED -> emitLogcatLineLocked(line, isFatal = true)
            TombstoneState.BUFFERING -> if (tombstoneBuffer.size < 12) tombstoneBuffer.add(line)
            TombstoneState.IGNORED -> Unit
            TombstoneState.IDLE -> if (matchesTargetProcessMention(msg)) emitLogcatLineLocked(line, isFatal = true)
        }
    }

    private fun handleAndroidRuntimeLineLocked(line: String, linePid: Int?, msg: String) {
        if ("FATAL EXCEPTION" in msg) {
            pendingRuntimeFatals[linePid] = line
            if (linePid != null) ignoredRuntimePids.remove(linePid)
            return
        }
        val procMatch = ANDROID_RUNTIME_PROC_RE.find(msg)
        if (procMatch != null) {
            val proc = procMatch.groupValues[1]
            val pid = procMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: linePid
            val matches = matchesTargetProcess(proc) || (pid != null && pid in targetPids)
            val pending = pendingRuntimeFatals.remove(linePid) ?: pendingRuntimeFatals.remove(null)
            if (matches) {
                if (pid != null) updateTargetPids(setOf(pid))
                if (linePid != null) updateTargetPids(setOf(linePid))
                if (pending != null) emitLogcatLineLocked(pending, isFatal = true)
                emitLogcatLineLocked(line, isFatal = true)
            } else if (linePid != null) {
                ignoredRuntimePids.add(linePid)
            }
            return
        }
        if (linePid != null && linePid in ignoredRuntimePids) return
        val pids = targetPids
        val keep = when {
            matchesTargetProcessMention(msg) -> true
            pids.isNotEmpty() -> linePid != null && linePid in pids
            else -> false
        }
        if (!keep) return
        val pending = pendingRuntimeFatals.remove(linePid) ?: pendingRuntimeFatals.remove(null)
        if (pending != null) emitLogcatLineLocked(pending, isFatal = true)
        emitLogcatLineLocked(line, isFatal = isFatalLogcatLine(line))
    }

    private fun emitLogcatLineLocked(line: String, isFatal: Boolean) {
        if (isFatal) fatalLogcatObserved.set(true)
        val bounded = if (line.length > maxLineLength) line.substring(0, maxLineLength) else line
        if (logcatQueue.size < maxLogcatLinesPerStep) logcatQueue.add(bounded)
    }

    private val targetPackageMentionRe = Regex(
        """(?<![A-Za-z0-9._])${Regex.escape(packageName)}(?:(?::[A-Za-z0-9._-]+)|(?![A-Za-z0-9._]))""",
    )

    private fun matchesTargetProcess(process: String): Boolean =
        process == packageName || process.startsWith("$packageName:") ||
            ((process.startsWith("com.google.android.webview:") || process.startsWith("com.android.webview:")) &&
                ":sandboxed_process" in process)

    private fun matchesTargetProcessMention(msg: String): Boolean =
        targetPackageMentionRe.containsMatchIn(msg) ||
            (("com.google.android.webview:" in msg || "com.android.webview:" in msg) && ":sandboxed_process" in msg)

    fun drainLogcatErrors(): List<String> = synchronized(logcatLock) { logcatQueue.toList().also { logcatQueue.clear() } }
    fun consumeFatalLogcatSignal(): Boolean = fatalLogcatObserved.getAndSet(false)

    fun collectPostMortem(alreadyReportedCrashPids: Set<Int> = emptySet(), alreadyReportedAnrPids: Set<Int> = emptySet()): PostMortem {
        if (cancelled) return PostMortem()
        val newExits = runCatching { adb.shell("dumpsys activity exit-info $packageName", timeoutSeconds = 5) }
            .getOrNull()?.let { parseExitInfo(it).filter { r -> seenExitKeys.add(r.key) } }.orEmpty()
        val newDropbox = collectNewDropboxExcerpts()

        val crashes = ArrayList<JsonObject>()
        val anrs = ArrayList<JsonObject>()
        var usedCrashDropbox = false; var usedAnrDropbox = false

        for (exit in newExits) {
            if (!matchesTargetProcess(exit.process)) continue
            when {
                exit.isAnr && exit.pid !in alreadyReportedAnrPids ->
                    anrs.add(exit.toStateJson(newDropbox.firstOrNull { it.first.isAnr }?.second?.also { usedAnrDropbox = true }))
                exit.isCrashOrFatal && !(exit.reasonCode == REASON_CRASH && exit.pid in alreadyReportedCrashPids) ->
                    crashes.add(exit.toStateJson(newDropbox.firstOrNull { !it.first.isAnr }?.second?.also { usedCrashDropbox = true }))
            }
        }

        fun dropboxJson(entry: DropboxEntry, excerpt: String) = buildJsonObject {
            put("source", "dropbox"); put("process", packageName); put("tag", entry.tag)
            put("timestamp", entry.timestamp); put("dropbox", excerpt)
        }
        for ((entry, excerpt) in newDropbox) {
            val dropboxPid = DROPBOX_PID_RE.find(excerpt)?.groupValues?.get(1)?.toIntOrNull()
            if (entry.isAnr && !usedAnrDropbox && anrs.isEmpty() &&
                (dropboxPid == null || dropboxPid !in alreadyReportedAnrPids)
            ) {
                anrs.add(dropboxJson(entry, excerpt)); usedAnrDropbox = true
            } else if (!entry.isAnr && !usedCrashDropbox && crashes.isEmpty() &&
                (entry.tag == "data_app_native_crash" || dropboxPid == null || dropboxPid !in alreadyReportedCrashPids)
            ) {
                crashes.add(dropboxJson(entry, excerpt)); usedCrashDropbox = true
            }
        }
        return PostMortem(crashes, anrs)
    }

    private fun matchesDropboxContent(printed: String): Boolean =
        printed.lineSequence().any { line ->
            val trimmed = line.trim()
            (trimmed.startsWith("Process:") || trimmed.startsWith("Package:") || trimmed.startsWith("Cmd line:") || ">>>" in trimmed) &&
                matchesTargetProcessMention(trimmed)
        }

    private fun collectNewDropboxExcerpts(): List<Pair<DropboxEntry, String>> {
        val listing = runCatching { adb.shell("dumpsys dropbox ${DROPBOX_TAGS.joinToString(" ")}", timeoutSeconds = 5) }.getOrNull()
            ?: return emptyList()
        return parseDropboxList(listing).filter { it.key !in seenDropboxKeys }.takeLast(MAX_DROPBOX_FETCHES).mapNotNull { entry ->
            seenDropboxKeys.add(entry.key)
            val printed = runCatching { adb.shell("dumpsys dropbox --print ${entry.timestamp}", timeoutSeconds = 5) }.getOrNull()
                ?.takeIf(::matchesDropboxContent) ?: return@mapNotNull null
            entry to printed.take(maxDropboxExcerptChars).trim()
        }
    }

    fun cancel() { cancelled = true; runCatching { logcatProcess?.destroyForcibly() } }

    override fun close() {
        closing = true
        val proc = logcatProcess; logcatProcess = null
        if (proc != null) {
            proc.destroy()
            if (!runCatching { proc.waitFor(300, TimeUnit.MILLISECONDS) }.getOrDefault(false)) proc.destroyForcibly()
        }
        runCatching { logcatThread?.join(500) }; logcatThread = null
    }

    companion object {
        const val REASON_EXIT_SELF = 1; const val REASON_SIGNALED = 2; const val REASON_LOW_MEMORY = 3
        const val REASON_CRASH = 4; const val REASON_CRASH_NATIVE = 5; const val REASON_ANR = 6
        const val REASON_INITIALIZATION_FAILURE = 7; const val REASON_EXCESSIVE_RESOURCE_USAGE = 9; const val REASON_USER_REQUESTED = 10

        val CRASH_REASON_CODES = setOf(REASON_LOW_MEMORY, REASON_CRASH, REASON_CRASH_NATIVE, REASON_INITIALIZATION_FAILURE, REASON_EXCESSIVE_RESOURCE_USAGE)
        val DROPBOX_TAGS = listOf("data_app_crash", "data_app_native_crash", "data_app_anr")
        private const val MAX_DROPBOX_FETCHES = 2

        private val EXIT_HEADER_RE = Regex("""ApplicationExitInfo\s+#\d+:""")
        private val LOGCAT_BRIEF_RE = Regex("""^([VDIWEFS])/([^\s(]+)\s*\(\s*(\d+)\):\s?(.*)$""")
        private val TOMBSTONE_PID_RE = Regex("""pid:\s*(\d+)\b.*>>>\s*([^\s<]+)\s*<<<""")
        private val ANDROID_RUNTIME_PROC_RE = Regex("""Process:\s*([^\s,]+)(?:,\s*PID:\s*(\d+))?""")
        private val DROPBOX_PID_RE = Regex("""(?i)\bpid\s*[:=]\s*(\d+)\b""")
        private val TIMESTAMP_RE = Regex("""timestamp=([0-9]{4}-[0-9]{2}-[0-9]{2}\s+[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]+)?)""")
        private val PID_RE = Regex("""\bpid=(\d+)""")
        private val PROCESS_RE = Regex("""\bprocess=(\S+)""")
        private val REASON_RE = Regex("""\breason=(\d+)(?:\s+\((.*)\))?""")
        private val SUBREASON_RE = Regex("""\bsubreason=(\d+)(?:\s+\((.*)\))?""")
        private val STATUS_RE = Regex("""\bstatus=(-?\d+)""")
        private val DESCRIPTION_RE = Regex("""^\s*description=(.*)$""", RegexOption.MULTILINE)
        private val DROPBOX_LINE_RE = Regex("""^\s*(\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2})\s+(data_app_(?:native_)?crash|data_app_anr)\b""")
        private val TIMESTAMP_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
        private val TIMESTAMP_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun isFatalLogcatLine(line: String): Boolean =
            line.startsWith("F/libc") || line.startsWith("F/DEBUG") || "FATAL EXCEPTION" in line || "Fatal signal " in line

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

        fun parseExitInfo(output: String): List<ExitRecord> =
            output.split(EXIT_HEADER_RE).drop(1).mapNotNull { block ->
                val ts = TIMESTAMP_RE.find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
                val pid = PID_RE.find(block)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                val proc = PROCESS_RE.find(block)?.groupValues?.get(1)?.trim() ?: return@mapNotNull null
                val reasonMatch = REASON_RE.find(block) ?: return@mapNotNull null
                val rc = reasonMatch.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val subMatch = SUBREASON_RE.find(block)
                ExitRecord(
                    timestamp = ts,
                    timeMs = runCatching {
                        LocalDateTime.parse(ts, if ('.' in ts) TIMESTAMP_FMT else TIMESTAMP_SEC_FMT)
                            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    }.getOrNull(),
                    pid = pid,
                    process = proc,
                    reasonCode = rc,
                    reasonName = normalizedReasonName(rc, reasonMatch.groupValues.getOrNull(2)?.trim()?.ifEmpty { null }),
                    subreason = subMatch?.let { it.groupValues.getOrNull(2)?.trim()?.ifEmpty { null } ?: it.groupValues[1] },
                    status = STATUS_RE.find(block)?.groupValues?.get(1)?.toIntOrNull(),
                    description = DESCRIPTION_RE.find(block)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() && it != "null" },
                )
            }

        fun parseDropboxList(output: String): List<DropboxEntry> = output.lineSequence().mapNotNull { line ->
            DROPBOX_LINE_RE.find(line)?.let { DropboxEntry(it.groupValues[1], it.groupValues[2]) }
        }.toList()
    }
}
