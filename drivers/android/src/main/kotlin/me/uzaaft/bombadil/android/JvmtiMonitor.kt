package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.uzaaft.bombadil.nowEpochMicros
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

data class JvmtiIdleResult(
    val settled: Boolean,
    val signal: String,
    val waitMs: Double,
    val frames: Int,
    val renderFenceMs: Double,
    val resumed: Boolean,
    val exceptions: List<JsonElement>,
    val hasExternalSurface: Boolean = false,
    val inProcess: Boolean = false,
    val buildMs: Long = 0L,
    val state: JsonObject? = null,
)

data class JvmtiTreeResult(
    val inProcess: Boolean,
    val buildMs: Long = 0L,
    val resumed: Boolean = false,
    val hasExternalSurface: Boolean = false,
    val state: JsonObject? = null,
)

data class JvmtiActResult(
    val done: Boolean,
    val fallback: Boolean = false,
    val fallbackTap: Boolean = false,
    val reason: String? = null,
    val inProcess: Boolean = false,
    val settled: Boolean = false,
    val signal: String = "unknown",
    val waitMs: Double = 0.0,
    val frames: Int = 0,
    val renderFenceMs: Double = 0.0,
    val buildMs: Long = 0L,
    val resumed: Boolean = false,
    val hasExternalSurface: Boolean = false,
    val state: JsonObject? = null,
    val exceptions: List<JsonElement> = emptyList(),
    val hasExceptionsField: Boolean = false,
)

/**
 * Host controller for the framework-independent JVMTI agent (`android-jvmti/`:
 * `libbombadil_jvmti.so` + `bombadil-jvmti-helper.dex`) on debuggable APKs.
 */
class JvmtiMonitor(
    private val adb: Adb,
    private val packageName: String,
    private val soProvider: (abi: String) -> ByteArray? = ::loadBundledSo,
    private val dexProvider: () -> ByteArray? = ::loadBundledDex,
    private val log: (String) -> Unit = { System.err.println("[bombadil-jvmti:${adb.serial}] $it") },
) : AutoCloseable {
    private val ioLock = Any()
    private var socket: Socket? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    private var forwardedPort: Int? = null
    private var ownedForward = false

    @Volatile private var prepared = false
    @Volatile private var closing = false
    @Volatile private var cancelled = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var lastReconnectAttemptMs = 0L
    @Volatile private var hiddenApiPolicyModified = false
    @Volatile private var previousHiddenApiPolicy: String? = null

    @Volatile var currentPid: Int? = null; private set
    @Volatile var lastResponseTimestampUs: Long = 0L; private set

    val isPrepared: Boolean get() = prepared
    val isConnected: Boolean get() = synchronized(ioLock) { socket?.isClosed == false && writer != null }

    fun attachAgentArg(): String =
        "--attach-agent '/data/data/$packageName/code_cache/$SO_NAME=/data/data/$packageName/code_cache/$DEX_NAME|$packageName'"

    fun prepare(): String? {
        closing = false; cancelled = false; prepared = false; reconnectAttempts = 0
        val debuggable = runCatching { adb.shell("run-as $packageName echo debuggable", 5).trim() == "debuggable" }.getOrDefault(false)
        if (!debuggable) return null

        val abi = runCatching { adb.shell("getprop ro.product.cpu.abi", 5).trim() }.getOrNull()?.takeIf { it in SUPPORTED_ABIS }
            ?: return null.also { log("WARNING: unsupported or unknown device ABI for JVMTI agent; skipping") }
        val soBytes = soProvider(abi)
        val dexBytes = dexProvider()
        if (soBytes == null || dexBytes == null) {
            log("WARNING: bundled JVMTI artifacts missing (abi=$abi, so=${soBytes != null}, dex=${dexBytes != null}); skipping")
            return null
        }

        val pushed = runCatching {
            adb.pushIfChanged(soBytes, TMP_SO_PATH, "bombadil-jvmti-$abi", ".so") &&
                adb.pushIfChanged(dexBytes, TMP_DEX_PATH, "bombadil-jvmti-helper", ".dex")
        }.getOrElse { log("WARNING: failed to push JVMTI artifacts: ${it.message}"); false }
        if (!pushed) return null

        // Stream via shell stdin into `run-as` (SELinux) and set 0444 on DEX (API 34+ Safer DCL).
        val stageCmd = listOf(
            "run-as $packageName sh -c 'mkdir -p code_cache && rm -f code_cache/$SO_NAME code_cache/$DEX_NAME'",
            "run-as $packageName sh -c 'cat > code_cache/$SO_NAME' < $TMP_SO_PATH",
            "run-as $packageName sh -c 'cat > code_cache/$DEX_NAME' < $TMP_DEX_PATH",
            "run-as $packageName sh -c 'chmod 0755 code_cache/$SO_NAME && chmod 0444 code_cache/$DEX_NAME'",
        ).joinToString(" && ")

        return try {
            adb.shell(stageCmd, timeoutSeconds = 15)
            configureHiddenApiPolicy()
            prepared = true
            "--attach-agent '/data/data/$packageName/code_cache/$SO_NAME=/data/data/$packageName/code_cache/$DEX_NAME|$packageName'"
        } catch (e: Exception) {
            log("WARNING: failed to stage JVMTI agent into $packageName code_cache: ${e.message}")
            null
        }
    }

    fun connect(timeoutMs: Long = 1_000, requirePrepared: Boolean = true): Boolean {
        if (cancelled) return false
        if (!requirePrepared) closing = false
        if ((requirePrepared && !prepared) || closing) return false
        if (isConnected) return true
        closeSocket()

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastPid: Int? = null
        while (!closing && !cancelled) {
            val pids = adb.resolvePids(packageName)
            for (pid in pids) {
                if (closing || cancelled) break
                lastPid = pid; currentPid = pid
                if (tryConnectSocket("bombadil-jvmti-$pid")) {
                    prepared = true; reconnectAttempts = 0; return true
                }
            }
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(50)
        }
        if (requirePrepared && !closing && !cancelled) {
            log("WARNING: JVMTI agent was attached for $packageName (pid=$lastPid) but @bombadil-jvmti-$lastPid did not answer ping within ${timeoutMs}ms; falling back")
        }
        return false
    }

    fun ensureConnected(): Boolean {
        if (isConnected) return true
        if (!prepared || closing || cancelled) return false
        val now = System.currentTimeMillis()
        if (reconnectAttempts >= MAX_RECONNECTS || now - lastReconnectAttemptMs < RECONNECT_COOLDOWN_MS) return false
        reconnectAttempts++; lastReconnectAttemptMs = now
        return connect(timeoutMs = 250)
    }

    fun awaitIdle(
        timeoutMs: Long = 500, renderFence: Boolean = true, maxFrames: Int = DEFAULT_MAX_FRAMES,
        minIdleWaitMs: Long = 0, includeTree: Boolean = false, onRendered: (Int) -> Unit = {},
    ): JvmtiIdleResult? = sendRequest(
        buildJsonObject {
            put("cmd", "idle"); put("timeoutMs", timeoutMs); put("renderFence", renderFence)
            put("maxFrames", maxFrames.coerceAtLeast(1))
            if (minIdleWaitMs > 0) put("minIdleWaitMs", minIdleWaitMs)
            if (includeTree) put("includeTree", true)
        },
        soTimeoutMs = (timeoutMs + 2_000).coerceAtLeast(3_000).toInt(),
        onRendered = onRendered,
    )?.let(::parseIdleResponse)

    fun act(
        action: String, node: String = "", text: String? = null, replace: Boolean? = null, direction: String? = null,
        value: Double? = null, timeoutMs: Long = 500, renderFence: Boolean = true, maxFrames: Int = DEFAULT_MAX_FRAMES,
        minIdleWaitMs: Long = DEFAULT_MIN_IDLE_WAIT_MS, onRendered: (Int) -> Unit = {},
    ): JvmtiActResult? {
        if (!isConnected) return null
        return sendRequest(
            buildJsonObject {
                put("cmd", "act"); put("action", action); put("node", node)
                text?.let { put("text", it) }
                replace?.let { put("replace", it) }
                direction?.let { put("direction", it) }
                value?.let { put("value", it) }
                put("timeoutMs", timeoutMs); put("renderFence", renderFence); put("maxFrames", maxFrames.coerceAtLeast(1))
                put("minIdleWaitMs", minIdleWaitMs.coerceAtLeast(0L))
            },
            soTimeoutMs = (timeoutMs + 2_000).coerceAtLeast(3_000).toInt(),
            onRendered = onRendered,
        )?.let(::parseActResponse)
    }

    fun tree(): JvmtiTreeResult? = if (!isConnected) null else
        sendRequest(buildJsonObject { put("cmd", "tree") }, 2_000)?.let(::parseTreeResponse)

    fun drainExceptions(): List<JsonElement> = if (!isConnected) emptyList() else
        (sendRequest(buildJsonObject { put("cmd", "drain_exceptions") }, 1_500)?.get("exceptions") as? JsonArray)?.toList().orEmpty()

    fun cancel() { cancelled = true; synchronized(ioLock) { runCatching { socket?.close() } } }

    fun disconnectForSnapshot() {
        closeSocket()
    }

    override fun close() {
        closing = true; prepared = false
        closeSocket(forceRemoveForward = true)
        restoreHiddenApiPolicy()
    }

    private fun configureHiddenApiPolicy() {
        runCatching {
            val current = adb.shell("settings get global hidden_api_policy", 5).trim()
            if (current == "1") return
            previousHiddenApiPolicy = current.takeIf { it.isNotEmpty() && !it.equals("null", true) && it.all(Char::isDigit) }
            adb.shell("settings put global hidden_api_policy 1", 5)
            hiddenApiPolicyModified = true
        }.onFailure { log("WARNING: failed to set hidden_api_policy=1: ${it.message}") }
    }

    private fun restoreHiddenApiPolicy() {
        if (!hiddenApiPolicyModified) return
        val prev = previousHiddenApiPolicy; hiddenApiPolicyModified = false; previousHiddenApiPolicy = null
        val cmd = if (prev != null) "settings put global hidden_api_policy $prev" else "settings delete global hidden_api_policy"
        runCatching { adb.shell(cmd, 5) }.onFailure { log("WARNING: failed to restore hidden_api_policy: ${it.message}") }
    }

    private fun tryConnectSocket(socketName: String): Boolean {
        val (port, owned) = runCatching { adb.forwardAbstract(socketName) }.getOrNull() ?: return false
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress("127.0.0.1", port), HANDSHAKE_TIMEOUT_MS)
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS; sock.tcpNoDelay = true
            val r = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
            w.write("""{"cmd":"ping"}""" + "\n"); w.flush()
            val obj = r.readLine()?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            if (obj == null || obj["ok"] != JsonPrimitive(true)) {
                runCatching { sock.close() }; if (owned) adb.removeForward(port); return false
            }
            sock.soTimeout = DEFAULT_SO_TIMEOUT_MS
            val accepted = synchronized(ioLock) {
                if (closing || cancelled) false
                else {
                    socket = sock; reader = r; writer = w; forwardedPort = port; ownedForward = owned
                    true
                }
            }
            if (!accepted) {
                runCatching { sock.close() }; if (owned) adb.removeForward(port); return false
            }
            log("connected to @$socketName")
            return true
        } catch (_: Exception) {
            runCatching { sock.close() }; if (owned) adb.removeForward(port); return false
        }
    }

    private fun sendRequest(request: JsonObject, soTimeoutMs: Int, onRendered: ((Int) -> Unit)? = null): JsonObject? {
        if (cancelled || closing) return null
        var portToRemove: Int? = null
        val result: JsonObject? = synchronized(ioLock) {
            val sock = socket ?: return@synchronized null
            val r = reader ?: return@synchronized null
            val w = writer ?: return@synchronized null
            try {
                sock.soTimeout = soTimeoutMs
                w.write(request.toString() + "\n"); w.flush()
                var reply: JsonObject? = null
                while (reply == null) {
                    val line = r.readLine() ?: run { portToRemove = closeSocketLocked(); return@synchronized null }
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val event = obj.str("event")
                    if (event != null) {
                        if (event == "rendered") runCatching { onRendered?.invoke(obj.int("frames") ?: 0) }
                        continue
                    }
                    lastResponseTimestampUs = nowEpochMicros()
                    if (obj["ok"] != JsonPrimitive(true)) {
                        log("WARNING: JVMTI request $request failed: ${obj["error"]}")
                        return@synchronized null
                    }
                    reply = obj
                }
                reply
            } catch (e: Exception) {
                if (!cancelled && !closing) log("WARNING: JVMTI socket error during ${request["cmd"]}: ${e.message}")
                portToRemove = closeSocketLocked()
                null
            }
        }
        portToRemove?.takeIf { !cancelled }?.let(adb::removeForward)
        return result
    }

    private fun closeSocket(forceRemoveForward: Boolean = false) {
        val port = synchronized(ioLock) { closeSocketLocked() }
        port?.takeIf { forceRemoveForward || !cancelled }?.let(adb::removeForward)
    }

    private fun closeSocketLocked(): Int? {
        runCatching { socket?.close() }
        socket = null; reader = null; writer = null
        return (if (ownedForward) forwardedPort else null).also { forwardedPort = null; ownedForward = false }
    }

    companion object {
        const val SO_NAME = "libbombadil_jvmti.so"
        const val DEX_NAME = "bombadil-jvmti-helper.dex"
        const val TMP_SO_PATH = "/data/local/tmp/$SO_NAME"
        const val TMP_DEX_PATH = "/data/local/tmp/$DEX_NAME"
        const val NO_JVMTI_ENV = "BOMBADIL_ANDROID_NO_JVMTI"
        const val DEFAULT_MAX_FRAMES = 8
        const val DEFAULT_MIN_IDLE_WAIT_MS = 35L
        val SUPPORTED_ABIS = setOf("x86_64", "arm64-v8a")

        private const val HANDSHAKE_TIMEOUT_MS = 400
        private const val DEFAULT_SO_TIMEOUT_MS = 5_000
        private const val MAX_RECONNECTS = 3
        private const val RECONNECT_COOLDOWN_MS = 2_000L

        fun isDisabledByEnv(env: String? = System.getenv(NO_JVMTI_ENV)): Boolean = isTruthyEnv(env)
        fun loadBundledSo(abi: String): ByteArray? = JvmtiMonitor::class.java.getResourceAsStream("jvmti/$abi/$SO_NAME")?.use { it.readBytes() }
        fun loadBundledDex(): ByteArray? = JvmtiMonitor::class.java.getResourceAsStream(DEX_NAME)?.use { it.readBytes() }

        private fun parseBuildMs(obj: JsonObject): Long = obj.long("buildMs") ?: obj.dbl("buildMs")?.toLong() ?: 0L

        fun parseIdleResponse(obj: JsonObject) = JvmtiIdleResult(
            settled = obj.bool("settled") ?: false,
            signal = obj.str("signal") ?: "unknown",
            waitMs = obj.dbl("waitMs") ?: 0.0,
            frames = obj.int("frames") ?: 0,
            renderFenceMs = obj.dbl("renderFenceMs") ?: 0.0,
            resumed = obj.bool("resumed") ?: false,
            exceptions = (obj["exceptions"] as? JsonArray)?.toList().orEmpty(),
            hasExternalSurface = obj.bool("hasExternalSurface") ?: false,
            inProcess = obj.bool("inProcess") ?: false,
            buildMs = parseBuildMs(obj),
            state = obj["state"] as? JsonObject,
        )

        fun parseTreeResponse(obj: JsonObject) = JvmtiTreeResult(
            inProcess = obj.bool("inProcess") ?: false,
            buildMs = parseBuildMs(obj),
            resumed = obj.bool("resumed") ?: false,
            hasExternalSurface = obj.bool("hasExternalSurface") ?: false,
            state = obj["state"] as? JsonObject,
        )

        fun parseActResponse(obj: JsonObject) = JvmtiActResult(
            done = obj.bool("done") ?: false,
            fallback = obj.bool("fallback") ?: false,
            fallbackTap = obj.bool("fallbackTap") ?: false,
            reason = obj.str("reason"),
            inProcess = obj.bool("inProcess") ?: false,
            settled = obj.bool("settled") ?: false,
            signal = obj.str("signal") ?: "unknown",
            waitMs = obj.dbl("waitMs") ?: 0.0,
            frames = obj.int("frames") ?: 0,
            renderFenceMs = obj.dbl("renderFenceMs") ?: 0.0,
            buildMs = parseBuildMs(obj),
            resumed = obj.bool("resumed") ?: false,
            hasExternalSurface = obj.bool("hasExternalSurface") ?: false,
            state = obj["state"] as? JsonObject,
            exceptions = (obj["exceptions"] as? JsonArray)?.toList().orEmpty(),
            hasExceptionsField = obj["exceptions"] is JsonArray,
        )
    }
}
