package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Supervises the UID 2000 `app_process` `IActivityController` daemon (`bombadil-controller.dex`). */
class ActivityController(
    private val adb: Adb,
    private val packageName: String,
    private val allowlist: List<String> = DEFAULT_ALLOWLIST,
    private val allowedActions: List<String>? = null,
    private val readyTimeoutMs: Long = 5_000,
    private val onBlockedIntent: ((Event.BlockedIntent) -> Unit)? = null,
    private val onCrashOrAnr: ((Event) -> Unit)? = null,
    private val onActivityResuming: ((Event.ActivityResuming) -> Unit)? = null,
    private val dexProvider: () -> ByteArray? = ::loadBundledDex,
    private val log: (String) -> Unit = { System.err.println("[bombadil-controller:${adb.serial}] $it") },
) : AutoCloseable {

    sealed interface Event {
        data class Ready(val api: Int, val pid: Int? = null) : Event
        data class Error(val message: String) : Event
        data class ActivityResuming(val pkg: String?, val tsMs: Long) : Event
        data class AllowedAction(val action: String?, val pkg: String?, val tsMs: Long) : Event

        data class BlockedIntent(
            val action: String?, val data: String?, val pkg: String?, val component: String?, val tsMs: Long,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("action", action?.let(::JsonPrimitive) ?: JsonNull)
                put("data", data?.let(::JsonPrimitive) ?: JsonNull)
                put("package", pkg?.let(::JsonPrimitive) ?: JsonNull)
                put("component", component?.let(::JsonPrimitive) ?: JsonNull)
            }
        }

        data class Crash(
            val process: String, val pid: Int, val shortMsg: String?, val longMsg: String?, val timeMs: Long, val stackTrace: String?,
        ) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller"); put("process", process); put("pid", pid)
                put("shortMsg", shortMsg?.let(::JsonPrimitive) ?: JsonNull)
                put("longMsg", longMsg?.let(::JsonPrimitive) ?: JsonNull)
                put("timeMs", timeMs)
                put("stackTrace", stackTrace?.let(::JsonPrimitive) ?: JsonNull)
            }
        }

        data class AnrEarly(val process: String, val pid: Int, val annotation: String?, val tsMs: Long) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller"); put("process", process); put("pid", pid)
                put("early", true); put("annotation", annotation?.let(::JsonPrimitive) ?: JsonNull); put("timeMs", tsMs)
            }
        }

        data class Anr(val process: String, val pid: Int, val stats: String?, val tsMs: Long) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller"); put("process", process); put("pid", pid)
                put("early", false); put("stats", stats?.let(::JsonPrimitive) ?: JsonNull); put("timeMs", tsMs)
            }
        }

        data class SystemNotResponding(val message: String?, val tsMs: Long) : Event {
            fun toStateJson(): JsonObject = buildJsonObject {
                put("source", "activity_controller"); put("process", "system_server"); put("pid", -1)
                put("early", false); put("message", message?.let(::JsonPrimitive) ?: JsonNull); put("timeMs", tsMs)
            }
        }
    }

    private val lock = Any()
    private val pendingBlockedIntents = ArrayList<Event.BlockedIntent>()
    private val pendingCrashes = ArrayList<Event.Crash>()
    private val pendingAnrs = ArrayList<Event>()
    private val crashPids = HashSet<Int>()
    private val anrPids = HashSet<Int>()
    private val allowedActionPackages = HashSet<String>()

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
    @Volatile var lastResumedPackage: String? = null; private set
    @Volatile var daemonPid: Int? = null; private set

    val isActive: Boolean get() = active && process?.isAlive == true

    fun killStaleDaemons() {
        runCatching {
            adb.shell("pkill -f '[m]e.uzaaft.bombadil.controller.ControllerMain' >/dev/null 2>&1 || true", timeoutSeconds = 3)
        }
    }

    fun start(): Boolean {
        synchronized(lock) {
            pendingBlockedIntents.clear(); pendingCrashes.clear(); pendingAnrs.clear()
            crashPids.clear(); anrPids.clear(); allowedActionPackages.clear()
        }
        lastResumedPackage = null
        if (isActive) return true
        closeProcess()
        everReady = false; closing = false; cancelled = false; restartAttempts = 0
        return launch()
    }

    fun ensureAlive(): Boolean {
        if (isActive) return true
        if (!everReady || closing || cancelled) return false
        val now = System.currentTimeMillis()
        if (restartAttempts >= MAX_RESTARTS || now - lastRestartAttemptMs < RESTART_COOLDOWN_MS) return false
        restartAttempts++; lastRestartAttemptMs = now
        log("WARNING: ActivityController died unexpectedly; attempting restart ($restartAttempts/$MAX_RESTARTS)")
        closeProcess()
        return launch()
    }

    private fun launch(): Boolean {
        val dexBytes = dexProvider() ?: run {
            log("WARNING: bombadil-controller.dex is missing from classpath; Tier 0 intent containment is INACTIVE")
            return false
        }
        val pushed = runCatching { adb.pushIfChanged(dexBytes, REMOTE_DEX_PATH, "bombadil-controller", ".dex") }.getOrElse {
            log("WARNING: failed to push $REMOTE_DEX_PATH: ${it.message}; Tier 0 intent containment is INACTIVE")
            false
        }
        if (!pushed) return false

        val pkgArg = allowlist.map(String::trim).filter(String::isNotEmpty).joinToString(",")
        val cmdParts = mutableListOf(
            "CLASSPATH=$REMOTE_DEX_PATH", "app_process", "/system/bin", MAIN_CLASS,
            shellSingleQuote(packageName),
            "--allow-packages", shellSingleQuote(pkgArg),
        )
        if (allowedActions != null) {
            val actArg = allowedActions.map(String::trim).filter(String::isNotEmpty).joinToString(",")
            cmdParts += listOf("--allow-actions", shellSingleQuote(actArg))
        }
        val shellCmd = cmdParts.joinToString(" ")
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
            runCatching { proc.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { if (it.isNotBlank()) log("stderr: $it") } }
        }
        stdoutThread = thread(isDaemon = true, name = "bombadil-controller-out-${adb.serial}") {
            try {
                proc.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val event = parseEvent(line) ?: return@forEachLine log("ignoring non-protocol line: ${line.take(200)}")
                    handleEvent(event, becameReady, startupError, readyLatch)
                }
            } catch (e: Exception) {
                if (!closing && !cancelled) log("WARNING: ActivityController stream read error: ${e.message}")
            } finally {
                val wasActive = active; active = false; readyLatch.countDown()
                if (wasActive && !closing && !cancelled) {
                    log("WARNING: ActivityController daemon exited unexpectedly (exit=${runCatching { proc.exitValue() }.getOrNull()}); Tier 0 containment degraded")
                }
            }
        }

        val completed = runCatching { readyLatch.await(readyTimeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!becameReady.get()) {
            val reason = when {
                cancelled -> "cancelled"
                startupError.get() != null -> startupError.get()!!
                !completed -> "timed out after ${readyTimeoutMs}ms waiting for ready"
                else -> "daemon exited before ready (exit=${runCatching { proc.exitValue() }.getOrNull()})"
            }
            if (!cancelled) log("WARNING: ActivityController failed to start ($reason); Tier 0 intent containment is INACTIVE")
            closeProcess()
            return false
        }
        return true
    }

    private fun handleEvent(
        event: Event, becameReady: AtomicBoolean, startupError: AtomicReference<String?>, readyLatch: CountDownLatch,
    ) = when (event) {
        is Event.Ready -> { daemonPid = event.pid; becameReady.set(true); active = true; everReady = true; readyLatch.countDown() }
        is Event.Error -> { startupError.set(event.message); log("ERROR from controller daemon: ${event.message}"); readyLatch.countDown() }
        is Event.BlockedIntent -> { synchronized(lock) { pendingBlockedIntents.add(event) }; runCatching { onBlockedIntent?.invoke(event) } }
        is Event.ActivityResuming -> { lastResumedPackage = event.pkg; runCatching { onActivityResuming?.invoke(event) } }
        is Event.AllowedAction -> { event.pkg?.takeIf { it.isNotEmpty() }?.let { synchronized(lock) { allowedActionPackages.add(it) } } }
        is Event.Crash -> if (matchesTargetProcess(event.process)) {
            synchronized(lock) { pendingCrashes.add(event); if (event.pid > 0) crashPids.add(event.pid) }
            runCatching { onCrashOrAnr?.invoke(event) }
        } else log("ignoring unrelated process crash: ${event.process} (pid=${event.pid}): ${event.shortMsg}")
        is Event.AnrEarly -> recordAnr(event, event.process, event.pid)
        is Event.Anr -> recordAnr(event, event.process, event.pid)
        is Event.SystemNotResponding -> {
            log("ERROR: system_server not responding: ${event.message}")
            synchronized(lock) { pendingAnrs.add(event) }
            runCatching { onCrashOrAnr?.invoke(event) }
        }
    }

    private fun recordAnr(event: Event, procName: String, pid: Int) {
        if (!matchesTargetProcess(procName)) return log("ignoring unrelated ANR: $procName (pid=$pid)")
        synchronized(lock) { pendingAnrs.add(event); if (pid > 0) anrPids.add(pid) }
        runCatching { onCrashOrAnr?.invoke(event) }
    }

    fun hasPendingBlockedIntents(): Boolean = synchronized(lock) { pendingBlockedIntents.isNotEmpty() }
    fun hasPendingCrashOrAnr(): Boolean = synchronized(lock) { pendingCrashes.isNotEmpty() || pendingAnrs.isNotEmpty() }
    fun drainBlockedIntents(): List<Event.BlockedIntent> = synchronized(lock) { pendingBlockedIntents.toList().also { pendingBlockedIntents.clear() } }
    fun drainCrashes(): List<Event.Crash> = synchronized(lock) { pendingCrashes.toList().also { pendingCrashes.clear() } }

    fun drainAnrs(): List<Event> = synchronized(lock) {
        if (pendingAnrs.isEmpty()) return emptyList()
        val fullPids = pendingAnrs.filterIsInstance<Event.Anr>().map { it.pid }.toSet()
        pendingAnrs.filterNot { it is Event.AnrEarly && it.pid in fullPids }.also { pendingAnrs.clear() }
    }

    fun reportedCrashPids(): Set<Int> = synchronized(lock) { crashPids.toSet() }
    fun reportedAnrPids(): Set<Int> = synchronized(lock) { anrPids.toSet() }
    fun isAllowedActionPackage(pkg: String?): Boolean = pkg != null && synchronized(lock) { pkg in allowedActionPackages }
    fun matchesTargetProcess(process: String): Boolean =
        process == packageName || process.startsWith("$packageName:") ||
            ((process.startsWith("com.google.android.webview:") || process.startsWith("com.android.webview:")) &&
                ":sandboxed_process" in process)

    fun cancel() { cancelled = true; active = false; runCatching { process?.destroyForcibly() } }
    override fun close() { closing = true; active = false; closeProcess() }

    private fun closeProcess() {
        val proc = process; val out = stdin; process = null; stdin = null
        if (proc != null) {
            runCatching { out?.write("{\"cmd\":\"stop\"}\n"); out?.flush() }
            runCatching { out?.close() }
            if (!runCatching { proc.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                proc.destroy()
                if (!runCatching { proc.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) proc.destroyForcibly()
            }
        }
        runCatching { stdoutThread?.join(500) }; runCatching { stderrThread?.join(500) }
        stdoutThread = null; stderrThread = null
    }

    companion object {
        const val REMOTE_DEX_PATH = "/data/local/tmp/bombadil-controller.dex"
        const val MAIN_CLASS = "me.uzaaft.bombadil.controller.ControllerMain"
        const val NO_CONTROLLER_ENV = "BOMBADIL_ANDROID_NO_CONTROLLER"
        private const val STOP_GRACE_MS = 1_500L
        private const val MAX_RESTARTS = 3
        private const val RESTART_COOLDOWN_MS = 5_000L

        val DEFAULT_ALLOWLIST = listOf(
            "com.google.android.permissioncontroller", "com.android.permissioncontroller",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
        )

        val DEFAULT_ALLOWED_ACTIONS = listOf(
            "android.intent.action.OPEN_DOCUMENT",
            "android.provider.action.PICK_IMAGES",
            "android.intent.action.GET_CONTENT",
            "android.intent.action.CREATE_DOCUMENT",
        )

        fun parseCsv(csv: String?): List<String> =
            csv?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

        fun isDisabledByEnv(env: String? = System.getenv(NO_CONTROLLER_ENV)): Boolean = isTruthyEnv(env)

        fun loadBundledDex(): ByteArray? = listOf("bombadil-controller.dex", "controller.dex").firstNotNullOfOrNull {
            ActivityController::class.java.getResourceAsStream(it)?.use { s -> s.readBytes() }
        }

        fun parseEvent(line: String): Event? {
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            val now = System.currentTimeMillis()
            return when (obj.str("type")) {
                "ready" -> Event.Ready(obj.int("api") ?: 0, obj.int("pid"))
                "error" -> Event.Error(obj.str("message") ?: "unknown error")
                "blocked_intent" -> Event.BlockedIntent(obj.str("action"), obj.str("data"), obj.str("package"), obj.str("component"), obj.long("tsMs") ?: now)
                "activity_resuming" -> Event.ActivityResuming(obj.str("package"), obj.long("tsMs") ?: now)
                "allowed_action" -> Event.AllowedAction(obj.str("action"), obj.str("package"), obj.long("tsMs") ?: now)
                "crash" -> Event.Crash(obj.str("process") ?: "", obj.int("pid") ?: -1, obj.str("shortMsg"), obj.str("longMsg"), obj.long("timeMs") ?: now, obj.str("stackTrace"))
                "anr_early" -> Event.AnrEarly(obj.str("process") ?: "", obj.int("pid") ?: -1, obj.str("annotation"), obj.long("tsMs") ?: now)
                "anr" -> Event.Anr(obj.str("process") ?: "", obj.int("pid") ?: -1, obj.str("stats"), obj.long("tsMs") ?: now)
                "system_not_responding" -> Event.SystemNotResponding(obj.str("message"), obj.long("tsMs") ?: now)
                else -> null
            }
        }
    }
}
