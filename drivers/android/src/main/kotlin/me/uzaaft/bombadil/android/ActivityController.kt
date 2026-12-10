package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Supervises the on-device UID 2000 `app_process` `IActivityController` daemon
 * (`android-controller/`, bundled as `bombadil-controller.dex`).
 *
 * Provides framework-independent Tier 0 intent containment (blocking foreign
 * activity launches before they start) and synchronous Java crash / ANR
 * reporting directly from `system_server` without modifying the target APK.
 */
class ActivityController(
    private val adb: Adb,
    private val packageName: String,
    private val allowlist: List<String> = DEFAULT_ALLOWLIST,
    private val readyTimeoutMs: Long = 5_000,
    private val onBlockedIntent: ((Event.BlockedIntent) -> Unit)? = null,
    private val onCrashOrAnr: ((Event) -> Unit)? = null,
    private val onActivityResuming: ((Event.ActivityResuming) -> Unit)? = null,
    private val dexProvider: () -> ByteArray? = ::loadBundledDex,
    private val log: (String) -> Unit = { System.err.println("[bombadil-controller:${adb.serial}] $it") },
) : AutoCloseable {

    sealed interface Event {
        data class Ready(val api: Int) : Event

        data class Error(val message: String) : Event

        data class BlockedIntent(
            val action: String?,
            val data: String?,
            val pkg: String?,
            val component: String?,
            val tsMs: Long,
        ) : Event {
            /** Matches `examples/nowinandroid/spec.ts` (`{action, data, package}`). */
            fun toStateJson(): JsonObject = buildJsonObject {
                put("action", action?.let(::JsonPrimitive) ?: JsonNull)
                put("data", data?.let(::JsonPrimitive) ?: JsonNull)
                put("package", pkg?.let(::JsonPrimitive) ?: JsonNull)
            }
        }

        data class ActivityResuming(val pkg: String?, val tsMs: Long) : Event

        data class Crash(
            val process: String,
            val pid: Int,
            val shortMsg: String?,
            val longMsg: String?,
            val timeMs: Long,
            val stackTrace: String?,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller")
                put("process", process)
                put("pid", pid)
                put("shortMsg", shortMsg?.let(::JsonPrimitive) ?: JsonNull)
                put("longMsg", longMsg?.let(::JsonPrimitive) ?: JsonNull)
                put("timeMs", timeMs)
                put("stackTrace", stackTrace?.let(::JsonPrimitive) ?: JsonNull)
            }
        }

        data class AnrEarly(
            val process: String,
            val pid: Int,
            val annotation: String?,
            val tsMs: Long,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller")
                put("process", process)
                put("pid", pid)
                put("early", true)
                put("annotation", annotation?.let(::JsonPrimitive) ?: JsonNull)
                put("timeMs", tsMs)
            }
        }

        data class Anr(
            val process: String,
            val pid: Int,
            val stats: String?,
            val tsMs: Long,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller")
                put("process", process)
                put("pid", pid)
                put("early", false)
                put("stats", stats?.let(::JsonPrimitive) ?: JsonNull)
                put("timeMs", tsMs)
            }
        }

        data class SystemNotResponding(
            val message: String?,
            val tsMs: Long,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller")
                put("process", "system_server")
                put("pid", -1)
                put("early", false)
                put("message", message?.let(::JsonPrimitive) ?: JsonNull)
                put("timeMs", tsMs)
            }
        }
    }

    private val lock = Any()
    private val pendingBlockedIntents = ArrayList<Event.BlockedIntent>()
    private val pendingCrashes = ArrayList<Event.Crash>()
    private val pendingAnrs = ArrayList<Event>()
    private val crashPids = HashSet<Int>()
    private val anrPids = HashSet<Int>()

    @Volatile private var process: Process? = null
    @Volatile private var stdin: BufferedWriter? = null
    @Volatile private var stdoutThread: Thread? = null
    @Volatile private var stderrThread: Thread? = null
    @Volatile private var active = false
    @Volatile private var everReady = false
    @Volatile private var closing = false
    @Volatile private var cancelled = false
    @Volatile private var restartAttempts = 0
    @Volatile private var lastRestartAttemptMs = 0L

    @Volatile
    var lastResumedPackage: String? = null
        private set

    /** True only when the daemon reported `ready` and its process is currently alive. */
    val isActive: Boolean
        get() = active && process?.isAlive == true

    /**
     * Extracts and pushes `bombadil-controller.dex` (if needed), launches the
     * UID 2000 `app_process` controller, and waits for its `ready` handshake.
     *
     * Returns `true` if active, or logs loudly and returns `false` if startup
     * failed (never silently pretending containment is active).
     */
    fun start(): Boolean {
        synchronized(lock) {
            pendingBlockedIntents.clear()
            pendingCrashes.clear()
            pendingAnrs.clear()
            crashPids.clear()
            anrPids.clear()
        }
        lastResumedPackage = null
        if (isActive) return true
        closeProcess()
        everReady = false
        closing = false
        cancelled = false
        restartAttempts = 0
        return launch()
    }

    /**
     * Attempts a rate-limited restart if a previously-active daemon died unexpectedly
     * mid-session. Returns `true` if the controller is active afterwards.
     */
    fun ensureAlive(): Boolean {
        if (isActive) return true
        if (!everReady || closing || cancelled) return false
        val now = System.currentTimeMillis()
        if (restartAttempts >= MAX_RESTARTS || now - lastRestartAttemptMs < RESTART_COOLDOWN_MS) {
            return false
        }
        restartAttempts++
        lastRestartAttemptMs = now
        log("WARNING: ActivityController died unexpectedly; attempting restart ($restartAttempts/$MAX_RESTARTS)")
        closeProcess()
        return launch()
    }

    private fun launch(): Boolean {
        val dexBytes = dexProvider()
        if (dexBytes == null) {
            log("WARNING: bombadil-controller.dex is missing from classpath; Tier 0 intent containment is INACTIVE")
            return false
        }
        if (!pushDex(dexBytes)) return false

        val allowArg = allowlist.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(",")
        val shellCmd = buildString {
            append("CLASSPATH=").append(REMOTE_DEX_PATH)
            append(" app_process /system/bin ").append(MAIN_CLASS)
            append(' ').append(packageName)
            if (allowArg.isNotEmpty()) append(' ').append(allowArg)
        }

        val proc = try {
            adb.startProcess("shell", shellCmd)
        } catch (e: Exception) {
            log("WARNING: failed to spawn ActivityController: ${e.message}; Tier 0 intent containment is INACTIVE")
            return false
        }

        val readyLatch = CountDownLatch(1)
        val startupError = AtomicReference<String?>(null)
        val becameReady = AtomicBoolean(false)

        process = proc
        stdin = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))

        stderrThread = thread(isDaemon = true, name = "bombadil-controller-err-${adb.serial}") {
            runCatching {
                proc.errorStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isNotBlank()) log("stderr: $line")
                    }
                }
            }
        }

        stdoutThread = thread(isDaemon = true, name = "bombadil-controller-out-${adb.serial}") {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank()) continue
                        val event = parseEvent(line)
                        if (event == null) {
                            log("ignoring non-protocol line: ${line.take(200)}")
                            continue
                        }
                        when (event) {
                            is Event.Ready -> {
                                becameReady.set(true)
                                active = true
                                everReady = true
                                readyLatch.countDown()
                            }
                            is Event.Error -> {
                                startupError.set(event.message)
                                log("ERROR from controller daemon: ${event.message}")
                                readyLatch.countDown()
                            }
                            is Event.BlockedIntent -> {
                                synchronized(lock) { pendingBlockedIntents.add(event) }
                                runCatching { onBlockedIntent?.invoke(event) }
                            }
                            is Event.ActivityResuming -> {
                                lastResumedPackage = event.pkg
                                runCatching { onActivityResuming?.invoke(event) }
                            }
                            is Event.Crash -> {
                                if (matchesTargetProcess(event.process)) {
                                    synchronized(lock) {
                                        pendingCrashes.add(event)
                                        if (event.pid > 0) crashPids.add(event.pid)
                                    }
                                    runCatching { onCrashOrAnr?.invoke(event) }
                                } else {
                                    log("ignoring unrelated process crash: ${event.process} (pid=${event.pid}): ${event.shortMsg}")
                                }
                            }
                            is Event.AnrEarly -> {
                                if (matchesTargetProcess(event.process)) {
                                    synchronized(lock) {
                                        pendingAnrs.add(event)
                                        if (event.pid > 0) anrPids.add(event.pid)
                                    }
                                    runCatching { onCrashOrAnr?.invoke(event) }
                                } else {
                                    log("ignoring unrelated early ANR: ${event.process} (pid=${event.pid})")
                                }
                            }
                            is Event.Anr -> {
                                if (matchesTargetProcess(event.process)) {
                                    synchronized(lock) {
                                        pendingAnrs.add(event)
                                        if (event.pid > 0) anrPids.add(event.pid)
                                    }
                                    runCatching { onCrashOrAnr?.invoke(event) }
                                } else {
                                    log("ignoring unrelated ANR: ${event.process} (pid=${event.pid})")
                                }
                            }
                            is Event.SystemNotResponding -> {
                                log("ERROR: system_server not responding: ${event.message}")
                                synchronized(lock) { pendingAnrs.add(event) }
                                runCatching { onCrashOrAnr?.invoke(event) }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!closing && !cancelled) {
                    log("WARNING: ActivityController stream read error: ${e.message}")
                }
            } finally {
                val wasActive = active
                active = false
                readyLatch.countDown()
                if (wasActive && !closing && !cancelled) {
                    val code = runCatching { proc.exitValue() }.getOrNull()
                    log("WARNING: ActivityController daemon exited unexpectedly (exit=$code); Tier 0 containment degraded")
                }
            }
        }

        val completed = runCatching { readyLatch.await(readyTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!becameReady.get()) {
            val errMsg = startupError.get()
            val reason = when {
                cancelled -> "cancelled"
                errMsg != null -> errMsg
                !completed -> "timed out after ${readyTimeoutMs}ms waiting for ready"
                else -> "daemon exited before ready (exit=${runCatching { proc.exitValue() }.getOrNull()})"
            }
            if (!cancelled) {
                log("WARNING: ActivityController failed to start ($reason); Tier 0 intent containment is INACTIVE")
            }
            closeProcess()
            return false
        }
        return true
    }

    private fun pushDex(bytes: ByteArray): Boolean {
        val localSha = sha256(bytes)
        val existing = runCatching {
            adb.shell("sha256sum $REMOTE_DEX_PATH 2>/dev/null", timeoutSeconds = 5)
        }.getOrNull()
        if (existing != null && existing.trim().startsWith(localSha)) return true

        val temp = File.createTempFile("bombadil-controller", ".dex")
        return try {
            temp.writeBytes(bytes)
            adb.run("push", temp.path, REMOTE_DEX_PATH, timeoutSeconds = 30)
            true
        } catch (e: Exception) {
            log("WARNING: failed to push $REMOTE_DEX_PATH: ${e.message}; Tier 0 intent containment is INACTIVE")
            false
        } finally {
            temp.delete()
        }
    }

    fun hasPendingBlockedIntents(): Boolean = synchronized(lock) { pendingBlockedIntents.isNotEmpty() }

    fun hasPendingCrashOrAnr(): Boolean = synchronized(lock) { pendingCrashes.isNotEmpty() || pendingAnrs.isNotEmpty() }

    fun drainBlockedIntents(): List<Event.BlockedIntent> = synchronized(lock) {
        if (pendingBlockedIntents.isEmpty()) return emptyList()
        val out = pendingBlockedIntents.toList()
        pendingBlockedIntents.clear()
        out
    }

    fun drainCrashes(): List<Event.Crash> = synchronized(lock) {
        if (pendingCrashes.isEmpty()) return emptyList()
        val out = pendingCrashes.toList()
        pendingCrashes.clear()
        out
    }

    /**
     * Drains pending ANR events, letting a full [Event.Anr] supersede an
     * [Event.AnrEarly] for the same PID within the same step.
     */
    fun drainAnrs(): List<Event> = synchronized(lock) {
        if (pendingAnrs.isEmpty()) return emptyList()
        val fullPids = pendingAnrs.filterIsInstance<Event.Anr>().map { it.pid }.toSet()
        val out = pendingAnrs.filterNot { it is Event.AnrEarly && it.pid in fullPids }
        pendingAnrs.clear()
        out
    }

    fun reportedCrashPids(): Set<Int> = synchronized(lock) { crashPids.toSet() }

    fun reportedAnrPids(): Set<Int> = synchronized(lock) { anrPids.toSet() }

    fun matchesTargetProcess(process: String): Boolean =
        process == packageName || process.startsWith("$packageName:")

    fun cancel() {
        cancelled = true
        active = false
        runCatching { process?.destroyForcibly() }
    }

    override fun close() {
        closing = true
        active = false
        closeProcess()
    }

    private fun closeProcess() {
        val proc = process
        val out = stdin
        process = null
        stdin = null
        if (proc != null) {
            runCatching {
                out?.write("{\"cmd\":\"stop\"}\n")
                out?.flush()
            }
            runCatching { out?.close() }
            val exited = runCatching { proc.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!exited) {
                proc.destroy()
                if (!runCatching { proc.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                    proc.destroyForcibly()
                }
            }
        }
        runCatching { stdoutThread?.join(500) }
        runCatching { stderrThread?.join(500) }
        stdoutThread = null
        stderrThread = null
    }

    companion object {
        const val REMOTE_DEX_PATH = "/data/local/tmp/bombadil-controller.dex"
        const val MAIN_CLASS = "me.uzaaft.bombadil.controller.ControllerMain"
        const val NO_CONTROLLER_ENV = "BOMBADIL_ANDROID_NO_CONTROLLER"

        private const val STOP_GRACE_MS = 1_500L
        private const val MAX_RESTARTS = 3
        private const val RESTART_COOLDOWN_MS = 5_000L

        val DEFAULT_ALLOWLIST = listOf(
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
        )

        fun isDisabledByEnv(env: String? = System.getenv(NO_CONTROLLER_ENV)): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        fun loadBundledDex(): ByteArray? {
            val clazz = ActivityController::class.java
            for (name in listOf("bombadil-controller.dex", "controller.dex")) {
                val stream = clazz.getResourceAsStream(name)
                if (stream != null) return stream.use { it.readBytes() }
            }
            return null
        }

        /** Parses a single JSONL event line from `ControllerMain`, or null if malformed/unknown. */
        fun parseEvent(line: String): Event? {
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            return when (obj.str("type")) {
                "ready" -> Event.Ready(api = obj.int("api") ?: 0)
                "error" -> Event.Error(message = obj.str("message") ?: "unknown error")
                "blocked_intent" -> Event.BlockedIntent(
                    action = obj.str("action"),
                    data = obj.str("data"),
                    pkg = obj.str("package"),
                    component = obj.str("component"),
                    tsMs = obj.long("tsMs") ?: System.currentTimeMillis(),
                )
                "activity_resuming" -> Event.ActivityResuming(
                    pkg = obj.str("package"),
                    tsMs = obj.long("tsMs") ?: System.currentTimeMillis(),
                )
                "crash" -> Event.Crash(
                    process = obj.str("process") ?: "",
                    pid = obj.int("pid") ?: -1,
                    shortMsg = obj.str("shortMsg"),
                    longMsg = obj.str("longMsg"),
                    timeMs = obj.long("timeMs") ?: System.currentTimeMillis(),
                    stackTrace = obj.str("stackTrace"),
                )
                "anr_early" -> Event.AnrEarly(
                    process = obj.str("process") ?: "",
                    pid = obj.int("pid") ?: -1,
                    annotation = obj.str("annotation"),
                    tsMs = obj.long("tsMs") ?: System.currentTimeMillis(),
                )
                "anr" -> Event.Anr(
                    process = obj.str("process") ?: "",
                    pid = obj.int("pid") ?: -1,
                    stats = obj.str("stats"),
                    tsMs = obj.long("tsMs") ?: System.currentTimeMillis(),
                )
                "system_not_responding" -> Event.SystemNotResponding(
                    message = obj.str("message"),
                    tsMs = obj.long("tsMs") ?: System.currentTimeMillis(),
                )
                else -> null
            }
        }

        private fun JsonObject.str(key: String): String? {
            val el = this[key] ?: return null
            if (el is JsonNull) return null
            return el.jsonPrimitive.contentOrNull
        }

        private fun JsonObject.int(key: String): Int? {
            val el = this[key] ?: return null
            if (el is JsonNull) return null
            return el.jsonPrimitive.intOrNull
        }

        private fun JsonObject.long(key: String): Long? {
            val el = this[key] ?: return null
            if (el is JsonNull) return null
            return el.jsonPrimitive.longOrNull
        }

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
