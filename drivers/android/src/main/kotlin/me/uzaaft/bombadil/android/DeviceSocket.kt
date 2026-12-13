package me.uzaaft.bombadil.android

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.uzaaft.bombadil.nowEpochMicros
import java.io.BufferedReader
import java.io.Writer
import java.net.Socket

/** Line-delimited JSON RPC client over an `adb forward`ed abstract device socket. */
open class DeviceSocket(protected val adb: Adb, private val socketName: String) {
    @Volatile private var socket: Socket? = null
    @Volatile private var reader: BufferedReader? = null
    @Volatile private var writer: Writer? = null

    @Volatile private var cancelled = false

    var lastResponseBytes = 0; private set
    var lastParseMs = 0.0; private set
    var lastResponseTimestampUs = 0L; private set
    val connected get() = writer != null

    fun request(request: JsonObject): JsonObject {
        check(!cancelled) { "cancelled" }
        val w = writer ?: error("not connected to $socketName")
        val r = reader ?: error("not connected to $socketName")
        w.write(request.toString() + "\n")
        w.flush()
        val line = r.readLine() ?: run {
            close()
            error("$socketName closed the connection")
        }
        lastResponseTimestampUs = nowEpochMicros()
        val t0 = System.nanoTime()
        val response = Json.parseToJsonElement(line) as JsonObject
        lastResponseBytes = line.length
        lastParseMs = (System.nanoTime() - t0) / 1e6
        check(response["ok"] == JsonPrimitive(true)) { "$socketName failed $request: ${response["error"]}" }
        return response
    }

    fun request(cmd: String, vararg args: Pair<String, Any?>) = request(
        buildJsonObject {
            put("cmd", JsonPrimitive(cmd))
            for ((k, v) in args) when (v) {
                null -> Unit
                is Number -> put(k, JsonPrimitive(v))
                is Boolean -> put(k, JsonPrimitive(v))
                else -> put(k, JsonPrimitive(v.toString()))
            }
        },
    )

    open fun cancel() {
        cancelled = true
        close()
    }

    open fun close() {
        val open = socket
        socket = null; reader = null; writer = null
        runCatching { open?.close() }
    }

    protected fun open(port: Int): Boolean {
        close()
        return runCatching {
            val s = Socket("127.0.0.1", port).apply { soTimeout = 30_000; tcpNoDelay = true }
            socket = s
            reader = s.getInputStream().bufferedReader()
            writer = s.getOutputStream().bufferedWriter()
        }.isSuccess
    }

    protected fun forward(socketName: String = this.socketName): Int = adb.forwardAbstract(socketName, timeoutSeconds = 60).first

    protected fun await(timeoutMs: Long, what: String, ready: () -> Boolean) {
        val port = forward()
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            check(!cancelled) { "cancelled" }
            if (open(port) && runCatching(ready).getOrDefault(false)) return
            close()
            check(System.currentTimeMillis() < deadline) { "$what didn't start on ${adb.serial}" }
            Thread.sleep(100)
        }
    }
}
