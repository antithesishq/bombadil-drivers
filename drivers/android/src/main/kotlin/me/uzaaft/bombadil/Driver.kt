package me.uzaaft.bombadil

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.OutputStream
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

const val PROTOCOL_VERSION = 0

internal fun nowEpochMicros(): Long = Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 }

data class CoverageDelta(
    val edges: List<Long> = emptyList(),
    val blocks: List<Long> = emptyList(),
) {
    val isEmpty: Boolean get() = edges.isEmpty() && blocks.isEmpty()

    init {
        require(edges.all { it in 0L..MAX_U32 }) { "coverage edge IDs must be unsigned 32-bit integers" }
        require(blocks.all { it in 0L..MAX_U32 }) { "coverage block IDs must be unsigned 32-bit integers" }
    }

    companion object {
        const val MAX_U32 = 0xFFFF_FFFFL
    }
}

data class StateResult(
    val state: JsonElement,
    val settled: Boolean = true,
    val notApplied: String? = null,
    val timestampUs: Long = nowEpochMicros(),
    val coverage: CoverageDelta? = null,
)

class ScreenshotBlob(val mediaType: String, val bytes: ByteArray)

internal fun isValidScreenshotBlob(blob: ScreenshotBlob): Boolean {
    val b = blob.bytes
    if (b.isEmpty()) return false
    return when (blob.mediaType) {
        "image/png" -> b.size >= 8 &&
            b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() &&
            b[4] == 0x0D.toByte() && b[5] == 0x0A.toByte() && b[6] == 0x1A.toByte() && b[7] == 0x0A.toByte()
        "image/jpeg" -> b.size >= 3 &&
            b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        else -> true
    }
}

interface BombadilDriver {
    val name: String
    val stallTimeoutMs: Long? get() = null
    fun start(): StateResult
    fun apply(action: JsonElement): StateResult
    fun screenshotPng(): ByteArray? = null
    fun screenshot(): ScreenshotBlob? = null
    fun stop()
    fun cancel() {}
}

sealed interface BombadilMessage {
    data class ApplyAction(val action: JsonElement) : BombadilMessage
    data object Terminate : BombadilMessage

    companion object {
        fun parse(line: String): BombadilMessage {
            val message = Json.parseToJsonElement(line).jsonObject
            return when (val type = message["type"]?.jsonPrimitive?.content) {
                "apply_action" -> ApplyAction(message["action"] ?: error("`apply_action` without `action`"))
                "terminate" -> Terminate
                else -> error("unknown message type `$type`")
            }
        }
    }
}

fun runDriver(
    driver: BombadilDriver,
    readLine: () -> String? = ::readlnOrNull,
    output: OutputStream = FileOutputStream(FileDescriptor.out),
) {
    fun send(message: JsonObject, screenshot: ByteArray? = null) {
        output.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
        screenshot?.let(output::write)
        output.flush()
    }

    var lastTimestampUs = Long.MIN_VALUE
    fun state(result: StateResult, initial: Boolean = false) {
        require(!initial || result.notApplied == null) { "initial state cannot have not_applied" }
        lastTimestampUs = maxOf(lastTimestampUs, result.timestampUs)
        // Serialize state JSON before awaiting the screenshot so host work overlaps capture.
        val stateJson = result.state.toString()
        val screenshot = (driver.screenshot() ?: driver.screenshotPng()?.let { ScreenshotBlob("image/png", it) })
            ?.takeIf(::isValidScreenshotBlob)
        val line = buildString(stateJson.length + 160) {
            append("{\"type\":\"state\",\"state\":").append(stateJson)
            append(",\"settled\":").append(result.settled)
            result.notApplied?.let { append(",\"not_applied\":").append(JsonPrimitive(it)) }
            append(",\"timestamp_us\":").append(lastTimestampUs)
            result.coverage?.takeIf { !it.isEmpty }?.let { cov ->
                append(",\"coverage\":{\"edges\":[").append(cov.edges.joinToString(","))
                append("],\"blocks\":[").append(cov.blocks.joinToString(",")).append("]}")
            }
            screenshot?.let {
                append(",\"blobs\":[{\"name\":\"screenshot\",\"media_type\":")
                append(JsonPrimitive(it.mediaType)).append(",\"bytes\":").append(it.bytes.size).append("}]")
            }
            append("}\n")
        }
        output.write(line.toByteArray(Charsets.UTF_8))
        screenshot?.let { output.write(it.bytes) }
        output.flush()
    }

    send(buildJsonObject {
        put("type", "initialized")
        put("protocol", PROTOCOL_VERSION)
        put("name", driver.name)
        driver.stallTimeoutMs?.let { put("stall_timeout_ms", it) }
    })

    val messages = LinkedBlockingQueue<Result<BombadilMessage?>>()
    val terminating = AtomicBoolean(false)
    thread(isDaemon = true, name = "bombadil-reader") {
        while (true) {
            val message = runCatching {
                var line: String?
                do line = readLine() while (line != null && line.isBlank())
                line?.let(BombadilMessage::parse)
            }
            if (message.getOrNull() == BombadilMessage.Terminate) {
                terminating.set(true)
                driver.cancel()
            }
            messages.put(message)
            if (message.getOrNull() !is BombadilMessage.ApplyAction) break
        }
    }

    try {
        state(driver.start(), initial = true)
        while (true) {
            when (val message = messages.take().getOrThrow()) {
                is BombadilMessage.ApplyAction -> state(driver.apply(message.action))
                BombadilMessage.Terminate, null -> return
            }
        }
    } catch (error: Exception) {
        if (terminating.get()) return
        send(buildJsonObject {
            put("type", "error")
            put("message", JsonPrimitive(error.toString()))
        })
        throw error
    } finally {
        driver.stop()
    }
}
