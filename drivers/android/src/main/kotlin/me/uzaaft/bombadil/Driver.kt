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

/** Version of Bombadil's external driver protocol this library speaks. */
const val PROTOCOL_VERSION = 0

/** Optional gray-box code coverage delta emitted on a protocol `state` message (`u32` IDs). */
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

/** An app state and the metadata for its top-level protocol message. */
data class StateResult(
    val state: JsonElement,
    val settled: Boolean = true,
    /** Why the action was skipped/refused; must be null for the initial state. */
    val notApplied: String? = null,
    /** Host epoch microseconds at state capture/receipt, before screenshot encoding. */
    val timestampUs: Long = Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 },
    /** Optional gray-box coverage delta (`edges` and `blocks`) for this step. */
    val coverage: CoverageDelta? = null,
)

/** Encoded screenshot blob returned by a driver. */
class ScreenshotBlob(val mediaType: String, val bytes: ByteArray)

/**
 * Drives one app session for Bombadil.
 *
 * States and actions are JSON values whose shape the driver and the
 * specification agree on.
 */
interface BombadilDriver {
    /** Name reported to Bombadil in the handshake. */
    val name: String

    /**
     * How long Bombadil waits for each `state` (including the first one,
     * after [start]) before considering the driver stalled, or null for
     * Bombadil's default of 30 seconds.
     */
    val stallTimeoutMs: Long? get() = null

    /** Launches the app and returns its first state, without [StateResult.notApplied]. */
    fun start(): StateResult

    /** Performs [action] and returns the resulting state and capture metadata. */
    fun apply(action: JsonElement): StateResult

    fun screenshotPng(): ByteArray? = null

    fun screenshot(): ScreenshotBlob? = null

    /** Shuts the app down. */
    fun stop()

    /**
     * Called from another thread when Bombadil asks the driver to stop
     * while [start] or [apply] may still be running. Drivers whose actions
     * take a while should make those calls return or throw soon after;
     * errors after this are not reported. [stop] is called afterwards.
     */
    fun cancel() {}
}

/** Messages Bombadil sends to the driver. */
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

/**
 * Runs [driver] for one Bombadil session, reading Bombadil's messages
 * with [readLine] and writing the driver's to [output] (stdin and
 * stdout by default), until Bombadil terminates it or closes the input.
 *
 * Errors from the driver are reported to Bombadil and rethrown. Log to
 * stderr: stdout carries the protocol.
 */
fun runDriver(
    driver: BombadilDriver,
    readLine: () -> String? = ::readlnOrNull,
    output: OutputStream = FileOutputStream(FileDescriptor.out),
) {
    fun send(message: JsonObject, screenshot: ByteArray? = null) {
        output.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
        screenshot?.let { output.write(it) }
        output.flush()
    }
    var lastTimestampUs = Long.MIN_VALUE
    fun state(result: StateResult, initial: Boolean = false) {
        require(!initial || result.notApplied == null) { "initial state cannot have not_applied" }
        lastTimestampUs = maxOf(lastTimestampUs, result.timestampUs)
        // Serialize the state JSON before awaiting the screenshot so host work overlaps capture.
        val stateJson = result.state.toString()
        val screenshot = driver.screenshot() ?: driver.screenshotPng()?.let { ScreenshotBlob("image/png", it) }
        val line = buildString(stateJson.length + 160) {
            append("{\"type\":\"state\",\"state\":")
            append(stateJson)
            append(",\"settled\":")
            append(result.settled)
            result.notApplied?.let {
                append(",\"not_applied\":")
                append(JsonPrimitive(it).toString())
            }
            append(",\"timestamp_us\":")
            append(lastTimestampUs)
            result.coverage?.takeIf { !it.isEmpty }?.let { cov ->
                append(",\"coverage\":{\"edges\":[")
                cov.edges.forEachIndexed { index, edge ->
                    if (index > 0) append(',')
                    append(edge)
                }
                append("],\"blocks\":[")
                cov.blocks.forEachIndexed { index, block ->
                    if (index > 0) append(',')
                    append(block)
                }
                append("]}")
            }
            screenshot?.let {
                append(",\"blobs\":[{\"name\":\"screenshot\",\"media_type\":")
                append(JsonPrimitive(it.mediaType).toString())
                append(",\"bytes\":")
                append(it.bytes.size)
                append("}]")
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
    // Read on another thread, so that a `terminate` can cancel the action
    // in progress instead of waiting for it (Bombadil kills drivers that
    // take more than 5 seconds to exit). A null in the queue stands for
    // the end of the input.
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
