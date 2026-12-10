package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.uzaaft.bombadil.CoverageDelta
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.time.Instant

/** Result of an `idle` RPC to the on-device Tier 1 JVMTI agent. */
data class JvmtiIdleResult(
    val settled: Boolean,
    val signal: String,
    val waitMs: Double,
    val frames: Int,
    val renderFenceMs: Double,
    val resumed: Boolean,
    val exceptions: List<JsonElement>,
    val coverage: CoverageDelta? = null,
    val hasExternalSurface: Boolean = false,
    val inProcess: Boolean = false,
    val buildMs: Long = 0L,
    val state: JsonObject? = null,
)

/** Result of a `tree` RPC to the on-device Tier 1 JVMTI agent. */
data class JvmtiTreeResult(
    val inProcess: Boolean,
    val buildMs: Long = 0L,
    val resumed: Boolean = false,
    val hasExternalSurface: Boolean = false,
    val state: JsonObject? = null,
)

/** Result of a unified single-RTT `act` (`act + settle + tree`) RPC to the Tier 1 JVMTI agent. */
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
    val coverage: CoverageDelta? = null,
    val exceptions: List<JsonElement> = emptyList(),
)

/**
 * Host-side controller for the Tier 1 minimal framework-independent JVMTI agent
 * (`android-jvmti/`: `libbombadil_jvmti.so` + public-SDK `bombadil-jvmti-helper.dex`).
 *
 * For debuggable target APKs, stages the ABI-matched `.so` (`chmod 0755`) and
 * read-only `.dex` (`chmod 0444`, required by API 34+ Safer DCL) into the app's
 * `code_cache/` via `run-as <pkg>`, returns the `--attach-agent` launch flag for
 * `am start -W`, and speaks line-delimited JSONL over
 * `adb forward tcp:0 localabstract:bombadil-jvmti-<pid>`.
 *
 * For non-debuggable release APKs (or when disabled), [prepare] returns `null`
 * cleanly so the driver falls back transparently to Tier 1 GPU / Tier 0.
 */
class JvmtiMonitor(
    private val adb: Adb,
    private val packageName: String,
    private val coverageEnabled: Boolean = false,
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

    @Volatile
    var currentPid: Int? = null
        private set

    @Volatile
    var armedMethods: Int = 0
        private set

    /** Host epoch microseconds when the last complete JVMTI JSON response arrived. */
    @Volatile
    var lastResponseTimestampUs: Long = 0L
        private set

    val isPrepared: Boolean get() = prepared

    val isConnected: Boolean
        get() = synchronized(ioLock) { socket != null && socket?.isClosed == false && writer != null }

    /**
     * Probes debuggability (`run-as <pkg> echo debuggable`), pushes ABI-matched
     * `libbombadil_jvmti.so` and `bombadil-jvmti-helper.dex` to `/data/local/tmp/`,
     * and stages them into `/data/data/<pkg>/code_cache/` (`0755` / `0444`).
     *
     * Returns the single-quoted `--attach-agent '...'` argument for `am start -W`,
     * or `null` if the APK is non-debuggable, the ABI/resources are unavailable,
     * or staging fails.
     */
    fun prepare(): String? {
        closing = false
        cancelled = false
        prepared = false
        reconnectAttempts = 0

        val debuggable = runCatching {
            adb.shell("run-as $packageName echo debuggable", timeoutSeconds = 5).trim() == "debuggable"
        }.getOrDefault(false)
        if (!debuggable) return null

        val abi = runCatching {
            adb.shell("getprop ro.product.cpu.abi", timeoutSeconds = 5).trim()
        }.getOrNull()?.takeIf { it in SUPPORTED_ABIS }
        if (abi == null) {
            log("WARNING: unsupported or unknown device ABI for JVMTI agent; skipping")
            return null
        }

        val soBytes = soProvider(abi)
        val dexBytes = dexProvider()
        if (soBytes == null || dexBytes == null) {
            log("WARNING: bundled JVMTI artifacts missing (abi=$abi, so=${soBytes != null}, dex=${dexBytes != null}); skipping")
            return null
        }

        if (!pushIfChanged(soBytes, TMP_SO_PATH, "bombadil-jvmti-$abi", ".so")) return null
        if (!pushIfChanged(dexBytes, TMP_DEX_PATH, "bombadil-jvmti-helper", ".dex")) return null

        // Stream via shell stdin into `run-as` so `runas_app` SELinux domain never
        // needs direct open/read access on `/data/local/tmp` (`shell_data_file`).
        // `rm -f` first because overwriting a `0444` file fails without unlink.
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
            val remoteSo = "/data/data/$packageName/code_cache/$SO_NAME"
            val remoteDex = "/data/data/$packageName/code_cache/$DEX_NAME"
            val covSuffix = if (coverageEnabled) "|cov" else ""
            // Single-quote so `/system/bin/sh` does not interpret `|` as a shell pipe.
            "--attach-agent '$remoteSo=$remoteDex|$packageName$covSuffix'"
        } catch (e: Exception) {
            log("WARNING: failed to stage JVMTI agent into $packageName code_cache: ${e.message}")
            null
        }
    }

    /**
     * Resolves `pidof <pkg>`, forwards `localabstract:bombadil-jvmti-<pid>`, and
     * verifies the agent via `{"cmd":"ping"}`, retrying up to [timeoutMs].
     *
     * Pass [requirePrepared] = `false` when reconnecting to an already-running
     * process after restoring an emulator VM snapshot (avoids rewriting mapped
     * `code_cache/` files on disk).
     */
    fun connect(timeoutMs: Long = 1_000, requirePrepared: Boolean = true): Boolean {
        if ((requirePrepared && !prepared) || closing || cancelled) return false
        if (isConnected) return true
        closeSocket()

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastPid: Int? = null
        while (!closing && !cancelled) {
            val pid = resolvePid()
            if (pid != null) {
                lastPid = pid
                currentPid = pid
                if (tryConnectSocket("bombadil-jvmti-$pid")) {
                    prepared = true
                    reconnectAttempts = 0
                    return true
                }
            }
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(50)
        }
        if (requirePrepared && !closing && !cancelled) {
            log(
                "WARNING: JVMTI agent was attached for $packageName (pid=$lastPid) but " +
                    "@bombadil-jvmti-$lastPid did not answer ping within ${timeoutMs}ms; falling back",
            )
        }
        return false
    }

    /** Fast-path 0ms check when connected; rate-limited reconnect if disconnected. */
    fun ensureConnected(): Boolean {
        if (isConnected) return true
        if (!prepared || closing || cancelled) return false
        val now = System.currentTimeMillis()
        if (reconnectAttempts >= MAX_RECONNECTS || now - lastReconnectAttemptMs < RECONNECT_COOLDOWN_MS) {
            return false
        }
        reconnectAttempts++
        lastReconnectAttemptMs = now
        return connect(timeoutMs = 250)
    }

    /**
     * Sends `{"cmd":"idle","timeoutMs":...,"renderFence":...,"maxFrames":...}` (plus optional
     * `minIdleWaitMs` and `includeTree`) and returns the parsed [JvmtiIdleResult], or `null` if
     * the socket closed / errored.
     *
     * If the agent emits a streaming Line-1 `{"event":"rendered","frames":N}` before Line 2,
     * [onRendered] is invoked immediately so the host can overlap screenshot capture with
     * Line-2 tree transfer and JSON parsing.
     */
    fun awaitIdle(
        timeoutMs: Long = 500,
        renderFence: Boolean = true,
        maxFrames: Int = GpuFrameMonitor.DEFAULT_MAX_FRAMES,
        minIdleWaitMs: Long = 0,
        includeTree: Boolean = false,
        onRendered: (Int) -> Unit = {},
    ): JvmtiIdleResult? {
        val req = buildJsonObject {
            put("cmd", "idle")
            put("timeoutMs", timeoutMs)
            put("renderFence", renderFence)
            put("maxFrames", maxFrames.coerceAtLeast(1))
            if (minIdleWaitMs > 0) put("minIdleWaitMs", minIdleWaitMs)
            if (includeTree) put("includeTree", true)
        }
        val response = sendRequest(
            req,
            soTimeoutMs = (timeoutMs + 2_000).coerceAtLeast(3_000).toInt(),
            onRendered = onRendered,
        ) ?: return null
        return parseIdleResponse(response)
    }

    /**
     * Executes an in-process accessibility action + settle + in-process tree extraction in a
     * single RTT (`{"cmd":"act",...}`), invoking [onRendered] immediately if Line 1
     * `{"event":"rendered","frames":N}` arrives ahead of Line 2.
     */
    fun act(
        action: String,
        node: String,
        text: String? = null,
        direction: String? = null,
        timeoutMs: Long = 500,
        renderFence: Boolean = true,
        maxFrames: Int = GpuFrameMonitor.DEFAULT_MAX_FRAMES,
        onRendered: (Int) -> Unit = {},
    ): JvmtiActResult? {
        if (!isConnected) return null
        val req = buildJsonObject {
            put("cmd", "act")
            put("action", action)
            put("node", node)
            if (text != null) put("text", text)
            if (direction != null) put("direction", direction)
            put("timeoutMs", timeoutMs)
            put("renderFence", renderFence)
            put("maxFrames", maxFrames.coerceAtLeast(1))
        }
        val response = sendRequest(
            req,
            soTimeoutMs = (timeoutMs + 2_000).coerceAtLeast(3_000).toInt(),
            onRendered = onRendered,
        ) ?: return null
        return parseActResponse(response)
    }

    /** Extracts an in-process tree and primes the on-device `nodeCache` (`{"cmd":"tree"}`). */
    fun tree(): JvmtiTreeResult? {
        if (!isConnected) return null
        val req = buildJsonObject { put("cmd", "tree") }
        val response = sendRequest(req, soTimeoutMs = 2_000) ?: return null
        return parseTreeResponse(response)
    }

    /** Drains pending uncaught exceptions from the JVMTI agent without waiting for idle. */
    fun drainExceptions(): List<JsonElement> {
        if (!isConnected) return emptyList()
        val req = buildJsonObject { put("cmd", "drain_exceptions") }
        val response = sendRequest(req, soTimeoutMs = 1_500) ?: return emptyList()
        return (response["exceptions"] as? JsonArray)?.toList().orEmpty()
    }

    /** Drains pending opt-in one-shot breakpoint coverage (`edges`/`blocks`) from the JVMTI agent. */
    fun drainCoverage(): CoverageDelta? {
        if (!isConnected) return null
        val req = buildJsonObject { put("cmd", "drain_coverage") }
        val response = sendRequest(req, soTimeoutMs = 1_500) ?: return null
        return parseCoverage(response)
    }

    fun cancel() {
        cancelled = true
        synchronized(ioLock) {
            runCatching { socket?.close() }
        }
    }

    override fun close() {
        closing = true
        prepared = false
        closeSocket()
        restoreHiddenApiPolicy()
    }

    private fun configureHiddenApiPolicy() {
        runCatching {
            val current = adb.shell("settings get global hidden_api_policy", timeoutSeconds = 5).trim()
            if (current == "1") return
            val prev = current.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) && it.all(Char::isDigit) }
            adb.shell("settings put global hidden_api_policy 1", timeoutSeconds = 5)
            previousHiddenApiPolicy = prev
            hiddenApiPolicyModified = true
        }.onFailure { e ->
            log("WARNING: failed to set hidden_api_policy=1: ${e.message}")
        }
    }

    private fun restoreHiddenApiPolicy() {
        if (!hiddenApiPolicyModified) return
        val prev = previousHiddenApiPolicy
        hiddenApiPolicyModified = false
        previousHiddenApiPolicy = null
        val cmd = if (prev != null) {
            "settings put global hidden_api_policy $prev"
        } else {
            "settings delete global hidden_api_policy"
        }
        runCatching { adb.shell(cmd, timeoutSeconds = 5) }
            .onFailure { e -> log("WARNING: failed to restore hidden_api_policy: ${e.message}") }
    }

    private fun tryConnectSocket(socketName: String): Boolean {
        val (port, owned) = forward(socketName) ?: return false
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress("127.0.0.1", port), HANDSHAKE_TIMEOUT_MS)
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS
            sock.tcpNoDelay = true
            val r = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val w = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
            w.write("""{"cmd":"ping"}""" + "\n")
            w.flush()
            val line = r.readLine()
            val obj = line?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            if (obj == null || obj["ok"] != JsonPrimitive(true)) {
                runCatching { sock.close() }
                if (owned) removeForward(port)
                return false
            }
            val armed = obj["armedMethods"]?.jsonPrimitive?.intOrNull ?: 0
            armedMethods = armed
            log("connected to @$socketName (armedMethods=$armed)")
            sock.soTimeout = DEFAULT_SO_TIMEOUT_MS
            synchronized(ioLock) {
                socket = sock
                reader = r
                writer = w
                forwardedPort = port
                ownedForward = owned
            }
            return true
        } catch (_: Exception) {
            runCatching { sock.close() }
            if (owned) removeForward(port)
            return false
        }
    }

    private fun sendRequest(
        request: JsonObject,
        soTimeoutMs: Int,
        onRendered: ((Int) -> Unit)? = null,
    ): JsonObject? {
        if (cancelled || closing) return null
        var portToRemove: Int? = null
        val result: JsonObject? = synchronized(ioLock) {
            val sock = socket ?: return@synchronized null
            val r = reader ?: return@synchronized null
            val w = writer ?: return@synchronized null
            try {
                sock.soTimeout = soTimeoutMs
                w.write(request.toString() + "\n")
                w.flush()
                var reply: JsonObject? = null
                while (reply == null) {
                    val line = r.readLine() ?: run {
                        portToRemove = closeSocketLocked()
                        return@synchronized null
                    }
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val event = obj["event"]?.jsonPrimitive?.contentOrNull
                    if (event != null) {
                        if (event == "rendered") {
                            val frames = obj["frames"]?.jsonPrimitive?.intOrNull ?: 0
                            runCatching { onRendered?.invoke(frames) }
                        }
                        continue
                    }
                    lastResponseTimestampUs = Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 }
                    if (obj["ok"] != JsonPrimitive(true)) {
                        log("WARNING: JVMTI request $request failed: ${obj["error"]}")
                        return@synchronized null
                    }
                    reply = obj
                }
                reply
            } catch (e: Exception) {
                if (!cancelled && !closing) {
                    log("WARNING: JVMTI socket error during ${request["cmd"]}: ${e.message}")
                }
                portToRemove = closeSocketLocked()
                null
            }
        }
        if (portToRemove != null && !cancelled) {
            removeForward(portToRemove!!)
        }
        return result
    }

    private fun pushIfChanged(bytes: ByteArray, remotePath: String, prefix: String, suffix: String): Boolean {
        val localSha = sha256(bytes)
        val existing = runCatching {
            adb.shell("sha256sum $remotePath 2>/dev/null", timeoutSeconds = 5)
        }.getOrNull()
        if (existing != null && existing.trim().startsWith(localSha)) return true

        val temp = File.createTempFile(prefix, suffix)
        return try {
            temp.writeBytes(bytes)
            adb.run("push", temp.path, remotePath, timeoutSeconds = 30)
            true
        } catch (e: Exception) {
            log("WARNING: failed to push $remotePath: ${e.message}")
            false
        } finally {
            temp.delete()
        }
    }

    private fun resolvePid(): Int? = runCatching {
        adb.shell("pidof $packageName", timeoutSeconds = 3)
            .trim()
            .split(Regex("\\s+"))
            .firstNotNullOfOrNull { it.toIntOrNull() }
    }.getOrNull()

    private fun forward(socketName: String): Pair<Int, Boolean>? = runCatching {
        val existing = adb.run("forward", "--list", timeoutSeconds = 5).lines()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.size == 3 && it[0] == adb.serial && it[2] == "localabstract:$socketName" }
        if (existing != null) {
            existing[1].removePrefix("tcp:").toInt() to false
        } else {
            adb.run("forward", "tcp:0", "localabstract:$socketName", timeoutSeconds = 5).trim().toInt() to true
        }
    }.getOrNull()

    private fun removeForward(port: Int) {
        runCatching { adb.run("forward", "--remove", "tcp:$port", timeoutSeconds = 3) }
    }

    private fun closeSocket() {
        val portToRemove = synchronized(ioLock) { closeSocketLocked() }
        if (portToRemove != null && !cancelled) {
            removeForward(portToRemove)
        }
    }

    private fun closeSocketLocked(): Int? {
        runCatching { socket?.close() }
        socket = null
        reader = null
        writer = null
        val port = if (ownedForward) forwardedPort else null
        forwardedPort = null
        ownedForward = false
        return port
    }

    companion object {
        const val SO_NAME = "libbombadil_jvmti.so"
        const val DEX_NAME = "bombadil-jvmti-helper.dex"
        const val TMP_SO_PATH = "/data/local/tmp/$SO_NAME"
        const val TMP_DEX_PATH = "/data/local/tmp/$DEX_NAME"
        const val NO_JVMTI_ENV = "BOMBADIL_ANDROID_NO_JVMTI"
        const val JVMTI_COVERAGE_ENV = "BOMBADIL_ANDROID_JVMTI_COVERAGE"

        val SUPPORTED_ABIS = setOf("x86_64", "arm64-v8a")

        private const val HANDSHAKE_TIMEOUT_MS = 400
        private const val DEFAULT_SO_TIMEOUT_MS = 5_000
        private const val MAX_RECONNECTS = 3
        private const val RECONNECT_COOLDOWN_MS = 2_000L

        fun isDisabledByEnv(env: String? = System.getenv(NO_JVMTI_ENV)): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        fun isCoverageEnabledByEnv(env: String? = System.getenv(JVMTI_COVERAGE_ENV)): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        fun loadBundledSo(abi: String): ByteArray? =
            JvmtiMonitor::class.java.getResourceAsStream("jvmti/$abi/$SO_NAME")?.use { it.readBytes() }

        fun loadBundledDex(): ByteArray? =
            JvmtiMonitor::class.java.getResourceAsStream(DEX_NAME)?.use { it.readBytes() }

        fun parseCoverage(obj: JsonObject): CoverageDelta? {
            val covObj = obj["coverage"] as? JsonObject ?: return null
            val edges = (covObj["edges"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.longOrNull?.takeIf { v -> v in 0L..CoverageDelta.MAX_U32 } }
                .orEmpty()
            val blocks = (covObj["blocks"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.longOrNull?.takeIf { v -> v in 0L..CoverageDelta.MAX_U32 } }
                .orEmpty()
            return if (edges.isEmpty() && blocks.isEmpty()) null else CoverageDelta(edges = edges, blocks = blocks)
        }

        fun parseIdleResponse(obj: JsonObject): JvmtiIdleResult {
            val settled = obj["settled"]?.jsonPrimitive?.booleanOrNull ?: false
            val signal = obj["signal"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            val waitMs = obj["waitMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val frames = obj["frames"]?.jsonPrimitive?.intOrNull ?: 0
            val renderFenceMs = obj["renderFenceMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val resumed = obj["resumed"]?.jsonPrimitive?.booleanOrNull ?: false
            val exceptions = (obj["exceptions"] as? JsonArray)?.toList().orEmpty()
            val coverage = parseCoverage(obj)
            val hasExternalSurface = obj["hasExternalSurface"]?.jsonPrimitive?.booleanOrNull ?: false
            val inProcess = obj["inProcess"]?.jsonPrimitive?.booleanOrNull ?: false
            val buildMs = parseBuildMs(obj)
            val state = obj["state"] as? JsonObject
            return JvmtiIdleResult(
                settled = settled,
                signal = signal,
                waitMs = waitMs,
                frames = frames,
                renderFenceMs = renderFenceMs,
                resumed = resumed,
                exceptions = exceptions,
                coverage = coverage,
                hasExternalSurface = hasExternalSurface,
                inProcess = inProcess,
                buildMs = buildMs,
                state = state,
            )
        }

        fun parseTreeResponse(obj: JsonObject): JvmtiTreeResult {
            val inProcess = obj["inProcess"]?.jsonPrimitive?.booleanOrNull ?: false
            val buildMs = parseBuildMs(obj)
            val resumed = obj["resumed"]?.jsonPrimitive?.booleanOrNull ?: false
            val hasExternalSurface = obj["hasExternalSurface"]?.jsonPrimitive?.booleanOrNull ?: false
            val state = obj["state"] as? JsonObject
            return JvmtiTreeResult(
                inProcess = inProcess,
                buildMs = buildMs,
                resumed = resumed,
                hasExternalSurface = hasExternalSurface,
                state = state,
            )
        }

        fun parseActResponse(obj: JsonObject): JvmtiActResult {
            val done = obj["done"]?.jsonPrimitive?.booleanOrNull ?: false
            val fallback = obj["fallback"]?.jsonPrimitive?.booleanOrNull ?: false
            val fallbackTap = obj["fallbackTap"]?.jsonPrimitive?.booleanOrNull ?: false
            val reason = obj["reason"]?.jsonPrimitive?.contentOrNull
            val inProcess = obj["inProcess"]?.jsonPrimitive?.booleanOrNull ?: false
            val settled = obj["settled"]?.jsonPrimitive?.booleanOrNull ?: false
            val signal = obj["signal"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            val waitMs = obj["waitMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val frames = obj["frames"]?.jsonPrimitive?.intOrNull ?: 0
            val renderFenceMs = obj["renderFenceMs"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val buildMs = parseBuildMs(obj)
            val resumed = obj["resumed"]?.jsonPrimitive?.booleanOrNull ?: false
            val hasExternalSurface = obj["hasExternalSurface"]?.jsonPrimitive?.booleanOrNull ?: false
            val state = obj["state"] as? JsonObject
            val coverage = parseCoverage(obj)
            val exceptions = (obj["exceptions"] as? JsonArray)?.toList().orEmpty()
            return JvmtiActResult(
                done = done,
                fallback = fallback,
                fallbackTap = fallbackTap,
                reason = reason,
                inProcess = inProcess,
                settled = settled,
                signal = signal,
                waitMs = waitMs,
                frames = frames,
                renderFenceMs = renderFenceMs,
                buildMs = buildMs,
                resumed = resumed,
                hasExternalSurface = hasExternalSurface,
                state = state,
                coverage = coverage,
                exceptions = exceptions,
            )
        }

        private fun parseBuildMs(obj: JsonObject): Long =
            obj["buildMs"]?.jsonPrimitive?.longOrNull
                ?: obj["buildMs"]?.jsonPrimitive?.doubleOrNull?.toLong()
                ?: 0L

        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
