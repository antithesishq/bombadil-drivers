package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Result of waiting for GPU frame quiescence via [GpuFrameMonitor]. */
data class GpuWaitResult(
    val settled: Boolean,
    val frames: Int,
    val signal: String,
    val waitMs: Double,
    val renderer: String,
)

/**
 * Host-side monitor for Tier 1 Dual GPU Debug Layers (`libGLES_bombadil.so` and
 * `libVkLayer_bombadil.so`, packaged inside `me.uzaaft.bombadil.helper`).
 *
 * For debuggable target APKs, configures Android's global GPU debug layer
 * settings before launch (and cleans them up on [close]), connects over
 * `adb forward` to `@bombadil-gles-<pid>` and/or `@bombadil-vk-<pid>`, and
 * receives push-based JSONL swap/present events (`eglSwapBuffers` /
 * `vkQueuePresentKHR`).
 *
 * For non-debuggable release APKs, [prepare] cleanly skips setup with zero
 * errors so the driver falls back transparently to Tier 0.
 */
class GpuFrameMonitor(
    private val adb: Adb,
    private val packageName: String,
    private val log: (String) -> Unit = { System.err.println("[bombadil-gpu:${adb.serial}] $it") },
) : AutoCloseable {

    sealed interface Event {
        data class Hello(
            val pid: Int,
            val renderer: String,
            val seq: Long,
            val tsNs: Long,
        ) : Event

        data class Frame(
            val renderer: String,
            val seq: Long,
            val tsNs: Long,
        ) : Event
    }

    private class LayerConnection(
        val renderer: String,
        val port: Int,
        val ownedForward: Boolean,
        val socket: Socket,
        var thread: Thread? = null,
    )

    private val lock = ReentrantLock()
    private val condition = lock.newCondition()

    private var frameSeq = 0L
    private var lastFrameNanos = 0L
    private var lastRenderer: String? = null
    private val connections = ArrayList<LayerConnection>()

    @Volatile private var settingsConfigured = false
    @Volatile private var prepared = false
    @Volatile private var closing = false
    @Volatile private var cancelled = false
    @Volatile private var reconnectAttempts = 0
    @Volatile private var lastReconnectAttemptMs = 0L

    @Volatile
    var currentPid: Int? = null
        private set

    /** True when the target APK is debuggable and GPU debug layer settings were applied. */
    val isPrepared: Boolean get() = prepared

    /** True when at least one GLES or Vulkan layer socket is currently connected. */
    val isConnected: Boolean get() = lock.withLock { isConnectedLocked() }

    private fun isConnectedLocked(): Boolean = connections.any { !it.socket.isClosed }

    private fun activeRendererLocked(): String? {
        val alive = connections.filter { !it.socket.isClosed }.map { it.renderer }.distinct()
        return when (alive.size) {
            0 -> null
            1 -> alive[0]
            else -> lastRenderer ?: alive.joinToString("+")
        }
    }

    /**
     * Probes whether [packageName] is debuggable (`run-as <pkg> echo debuggable`).
     * If debuggable, writes the 5 global GPU debug layer settings and returns `true`.
     * If not debuggable, skips cleanly and returns `false`.
     */
    fun prepare(): Boolean {
        closing = false
        cancelled = false
        prepared = false
        reconnectAttempts = 0
        val debuggable = runCatching {
            adb.shell("run-as $packageName echo debuggable", timeoutSeconds = 5).trim() == "debuggable"
        }.getOrDefault(false)
        if (!debuggable) return false

        val setupCmd = listOf(
            "settings put global enable_gpu_debug_layers 1",
            "settings put global gpu_debug_app $packageName",
            "settings put global gpu_debug_layer_app $LAYER_APP",
            "settings put global gpu_debug_layers_gles $GLES_LAYER",
            "settings put global gpu_debug_layers $VULKAN_LAYER",
        ).joinToString(" && ")
        return try {
            adb.shell(setupCmd, timeoutSeconds = 10)
            settingsConfigured = true
            prepared = true
            true
        } catch (e: Exception) {
            log("WARNING: failed to configure GPU debug layer settings: ${e.message}")
            cleanupSettings()
            false
        }
    }

    /**
     * Resolves the target process PID and connects to `@bombadil-gles-<pid>` and/or
     * `@bombadil-vk-<pid>`, retrying briefly up to [timeoutMs] if the renderer has
     * not yet opened its socket.
     *
     * Pass [requirePrepared] = `false` when reconnecting after restoring a VM snapshot.
     */
    fun connect(timeoutMs: Long = 500, requirePrepared: Boolean = true): Boolean {
        if ((requirePrepared && !prepared) || closing || cancelled) return false
        if (isConnected) return true
        closeConnections()

        val deadline = System.currentTimeMillis() + timeoutMs
        var lastPid: Int? = null
        while (!closing && !cancelled) {
            val pid = resolvePid()
            if (pid != null) {
                lastPid = pid
                currentPid = pid
                val gles = tryConnectLayer("bombadil-gles-$pid", "gles")
                val vk = tryConnectLayer("bombadil-vk-$pid", "vulkan")
                val opened = listOfNotNull(gles, vk)
                if (opened.isNotEmpty()) {
                    prepared = true
                    lock.withLock {
                        connections.addAll(opened)
                        if (lastRenderer == null) lastRenderer = opened.first().renderer
                        condition.signalAll()
                    }
                    reconnectAttempts = 0
                    return true
                }
            }
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(50)
        }
        if (requirePrepared && !closing && !cancelled) {
            if (lastPid != null) {
                log(
                    "WARNING: GPU debug layers enabled for $packageName (pid=$lastPid) but neither " +
                        "@bombadil-gles-$lastPid nor @bombadil-vk-$lastPid connected within ${timeoutMs}ms; " +
                        "falling back to Tier 0",
                )
            } else {
                log(
                    "WARNING: GPU debug layers enabled for $packageName but pidof returned no PID " +
                        "within ${timeoutMs}ms; falling back to Tier 0",
                )
            }
        }
        return false
    }

    /**
     * Fast-path no-op (0ms) when already connected. If a prepared target lost its
     * GPU connection (e.g. process restarted with a new PID), attempts a rate-limited
     * reconnect.
     */
    fun ensureConnected(): Boolean {
        if (isConnected) return true
        if (!prepared || closing || cancelled) return false
        val now = System.currentTimeMillis()
        if (reconnectAttempts >= MAX_RECONNECTS || now - lastReconnectAttemptMs < RECONNECT_COOLDOWN_MS) {
            return false
        }
        reconnectAttempts++
        lastReconnectAttemptMs = now
        return connect(timeoutMs = 200)
    }

    fun currentSeq(): Long = lock.withLock { frameSeq }

    fun activeRenderer(): String? = lock.withLock { activeRendererLocked() }

    /** Wakes any thread blocked inside [awaitQuiescence] immediately (e.g. on `blocked_intent`). */
    fun interrupt() {
        lock.withLock { condition.signalAll() }
    }

    /**
     * Waits for GPU frames after [afterSeq]:
     * - Waits up to [firstFrameTimeoutMs] for the first frame (`seq > afterSeq`),
     *   breaking immediately if [isInterrupted] returns `true` (`signal = "blocked_intent"`).
     * - Once at least 1 frame arrives, waits until [quietGapMs] elapses without a new
     *   frame (`settled = true, signal = "frame"`), OR stops immediately once
     *   `framesSeen >= maxFrames` (`settled = false, signal = "frame_cap"`).
     */
    fun awaitQuiescence(
        afterSeq: Long,
        firstFrameTimeoutMs: Long = 500,
        quietGapMs: Long = 33,
        maxFrames: Int = DEFAULT_MAX_FRAMES,
        isInterrupted: () -> Boolean = { false },
    ): GpuWaitResult {
        val cappedMaxFrames = maxFrames.coerceAtLeast(1)
        val startNanos = System.nanoTime()
        val firstDeadline = startNanos + firstFrameTimeoutMs * 1_000_000L
        val quietGapNanos = quietGapMs * 1_000_000L

        lock.withLock {
            while (true) {
                val now = System.nanoTime()
                val framesSeen = (frameSeq - afterSeq).coerceAtLeast(0L).toInt()
                val renderer = lastRenderer ?: activeRendererLocked() ?: "unknown"

                if (framesSeen > 0) {
                    val quietRemaining = (lastFrameNanos + quietGapNanos) - now
                    if (quietRemaining <= 0L) {
                        return GpuWaitResult(
                            settled = true,
                            frames = framesSeen,
                            signal = "frame",
                            waitMs = (now - startNanos) / 1e6,
                            renderer = renderer,
                        )
                    }
                    if (framesSeen >= cappedMaxFrames) {
                        return GpuWaitResult(
                            settled = false,
                            frames = framesSeen,
                            signal = "frame_cap",
                            waitMs = (now - startNanos) / 1e6,
                            renderer = renderer,
                        )
                    }
                    if (cancelled || !isConnectedLocked()) {
                        return GpuWaitResult(
                            settled = false,
                            frames = framesSeen,
                            signal = "disconnected",
                            waitMs = (now - startNanos) / 1e6,
                            renderer = renderer,
                        )
                    }
                    condition.awaitNanos(quietRemaining)
                    continue
                }

                // framesSeen == 0
                if (isInterrupted()) {
                    return GpuWaitResult(
                        settled = true,
                        frames = 0,
                        signal = "blocked_intent",
                        waitMs = (now - startNanos) / 1e6,
                        renderer = renderer,
                    )
                }
                if (cancelled || !isConnectedLocked()) {
                    return GpuWaitResult(
                        settled = false,
                        frames = 0,
                        signal = "disconnected",
                        waitMs = (now - startNanos) / 1e6,
                        renderer = renderer,
                    )
                }
                val remaining = firstDeadline - now
                if (remaining <= 0L) {
                    return GpuWaitResult(
                        settled = false,
                        frames = 0,
                        signal = "timeout",
                        waitMs = (now - startNanos) / 1e6,
                        renderer = renderer,
                    )
                }
                condition.awaitNanos(remaining)
            }
        }
    }

    fun cancel() {
        cancelled = true
        lock.withLock {
            for (conn in connections) {
                runCatching { conn.socket.close() }
            }
            condition.signalAll()
        }
    }

    override fun close() {
        closing = true
        prepared = false
        closeConnections()
        cleanupSettings()
    }

    private fun resolvePid(): Int? = runCatching {
        adb.shell("pidof $packageName", timeoutSeconds = 3)
            .trim()
            .split(Regex("\\s+"))
            .firstNotNullOfOrNull { it.toIntOrNull() }
    }.getOrNull()

    private fun tryConnectLayer(socketName: String, fallbackRenderer: String): LayerConnection? {
        val (port, owned) = forward(socketName) ?: return null
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress("127.0.0.1", port), HANDSHAKE_TIMEOUT_MS)
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS
            sock.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
            val firstLine = reader.readLine()
            val hello = firstLine?.let(::parseEvent) as? Event.Hello
            if (hello == null) {
                runCatching { sock.close() }
                if (owned) removeForward(port)
                return null
            }
            // Handshake succeeded: switch to blocking read for the long-lived stream.
            sock.soTimeout = 0
            val conn = LayerConnection(
                renderer = hello.renderer.ifBlank { fallbackRenderer },
                port = port,
                ownedForward = owned,
                socket = sock,
            )
            conn.thread = thread(isDaemon = true, name = "bombadil-gpu-${conn.renderer}-${adb.serial}") {
                readLoop(conn, reader)
            }
            return conn
        } catch (_: Exception) {
            runCatching { sock.close() }
            if (owned) removeForward(port)
            return null
        }
    }

    private fun readLoop(conn: LayerConnection, reader: BufferedReader) {
        try {
            while (!closing && !cancelled) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                when (val event = parseEvent(line)) {
                    is Event.Frame -> {
                        val now = System.nanoTime()
                        lock.withLock {
                            frameSeq++
                            lastFrameNanos = now
                            lastRenderer = event.renderer.ifBlank { conn.renderer }
                            condition.signalAll()
                        }
                    }
                    is Event.Hello -> Unit
                    null -> log("ignoring non-protocol GPU line: ${line.take(120)}")
                }
            }
        } catch (_: Exception) {
            // Socket closed on disconnect/shutdown.
        } finally {
            runCatching { conn.socket.close() }
            lock.withLock {
                connections.remove(conn)
                condition.signalAll()
            }
            if (conn.ownedForward && !cancelled) {
                removeForward(conn.port)
            }
        }
    }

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

    private fun closeConnections() {
        val snapshot = lock.withLock {
            val copy = connections.toList()
            connections.clear()
            condition.signalAll()
            copy
        }
        for (conn in snapshot) {
            runCatching { conn.socket.close() }
            runCatching { conn.thread?.join(300) }
            if (conn.ownedForward) removeForward(conn.port)
        }
    }

    private fun cleanupSettings() {
        if (!settingsConfigured) return
        settingsConfigured = false
        val deleteCmd = listOf(
            "settings delete global enable_gpu_debug_layers",
            "settings delete global gpu_debug_app",
            "settings delete global gpu_debug_layer_app",
            "settings delete global gpu_debug_layers_gles",
            "settings delete global gpu_debug_layers",
        ).joinToString("; ")
        runCatching { adb.shell(deleteCmd, timeoutSeconds = 5) }
    }

    companion object {
        const val LAYER_APP = "me.uzaaft.bombadil.helper"
        const val GLES_LAYER = "libGLES_bombadil.so"
        const val VULKAN_LAYER = "VK_LAYER_bombadil"
        const val DEFAULT_MAX_FRAMES = 3
        const val NO_GPU_LAYER_ENV = "BOMBADIL_ANDROID_NO_GPU_LAYER"
        const val MAX_FRAMES_ENV = "BOMBADIL_ANDROID_GPU_MAX_FRAMES"

        private const val HANDSHAKE_TIMEOUT_MS = 400
        private const val MAX_RECONNECTS = 3
        private const val RECONNECT_COOLDOWN_MS = 2_000L

        fun isDisabledByEnv(env: String? = System.getenv(NO_GPU_LAYER_ENV)): Boolean =
            env != null && env.trim().lowercase() in setOf("1", "true", "yes")

        fun maxFramesFromEnv(env: String? = System.getenv(MAX_FRAMES_ENV)): Int =
            env?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: DEFAULT_MAX_FRAMES

        /** Parses a single JSONL event line from `libGLES_bombadil.so` or `libVkLayer_bombadil.so`. */
        fun parseEvent(line: String): Event? {
            val obj = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
            return when (obj.str("type")) {
                "hello" -> Event.Hello(
                    pid = obj.int("pid") ?: return null,
                    renderer = obj.str("renderer") ?: return null,
                    seq = obj.long("seq") ?: 0L,
                    tsNs = obj.long("tsNs") ?: 0L,
                )
                "frame" -> Event.Frame(
                    renderer = obj.str("renderer") ?: return null,
                    seq = obj.long("seq") ?: return null,
                    tsNs = obj.long("tsNs") ?: 0L,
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
    }
}
