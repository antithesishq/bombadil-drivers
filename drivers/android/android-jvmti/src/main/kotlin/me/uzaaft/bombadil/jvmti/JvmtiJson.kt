package me.uzaaft.bombadil.jvmti

import org.json.JSONArray
import org.json.JSONObject

/**
 * Zero-dependency JSON parsing and wire-response formatting helpers for
 * [JvmtiHelper], backed by Android's platform `org.json` APIs.
 */
internal object JvmtiJson {
    fun parseJsonObject(raw: String): JSONObject = JSONObject(raw)

    fun string(obj: JSONObject, key: String, default: String = ""): String = obj.optString(key, default)

    fun long(obj: JSONObject, key: String, default: Long): Long = obj.optLong(key, default)

    fun int(obj: JSONObject, key: String, default: Int): Int = obj.optInt(key, default)

    fun boolean(obj: JSONObject, key: String, default: Boolean): Boolean = obj.optBoolean(key, default)

    fun error(message: String): String =
        JSONObject().put("ok", false).put("error", message).toString()

    fun ping(
        pid: Int,
        api: Int,
        resumed: Boolean,
        exceptions: Int,
        armedMethods: Int,
    ): String = JSONObject()
        .put("ok", true)
        .put("pid", pid)
        .put("api", api)
        .put("resumed", resumed)
        .put("exceptions", exceptions)
        .put("armedMethods", armedMethods)
        .toString()

    fun uncaughtException(t: Throwable): String {
        val topFrame = t.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}" } ?: ""
        return JSONObject()
            .put("type", t.javaClass.name)
            .put("message", (t.message ?: "").take(160))
            .put("frame", topFrame.take(160))
            .put("uncaught", true)
            .toString()
    }

    fun drainExceptions(rawItems: List<String>): String = JSONObject()
        .put("ok", true)
        .put("exceptions", exceptionsArray(rawItems))
        .toString()

    fun drainCoverage(packed: IntArray): String = JSONObject()
        .put("ok", true)
        .put("coverage", coverageObject(packed))
        .toString()

    fun treeResponse(snap: InProcessTree.Snapshot?, resumed: Boolean): String {
        if (snap == null) {
            return JSONObject()
                .put("ok", true)
                .put("inProcess", false)
                .put("resumed", resumed)
                .toString()
        }
        val head = JSONObject()
            .put("ok", true)
            .put("inProcess", true)
            .put("buildMs", snap.buildMs)
            .put("resumed", resumed)
            .put("hasExternalSurface", snap.hasExternalSurface)
            .toString()
        return spliceStateJson(head, snap.stateJson)
    }

    fun actRefusal(outcome: InProcessTree.ActOutcome): String {
        val obj = JSONObject()
            .put("ok", true)
            .put("done", false)
        if (outcome.fallback) {
            obj.put("fallback", true)
            if (outcome.reason != null) obj.put("reason", outcome.reason)
            return obj.toString()
        }
        if (outcome.fallbackTap) {
            obj.put("fallbackTap", true)
            if (outcome.reason != null) obj.put("reason", outcome.reason)
            return obj.toString()
        }
        // Non-fallback refusal (e.g. scroll "at the end").
        return obj
            .put("reason", outcome.reason ?: "refused")
            .put("settled", true)
            .put("frames", 0)
            .put("waitMs", 0L)
            .put("inProcess", false)
            .toString()
    }

    fun idleOrActResponse(
        result: IdleResult,
        includeDone: Boolean,
        uncaughtItems: List<String>,
        coveragePacked: IntArray,
    ): String {
        val snap = result.snapshot
        val obj = JSONObject().put("ok", true)
        if (includeDone) obj.put("done", true)
        obj.put("inProcess", snap != null)
            .put("settled", result.settled)
            .put("signal", result.signal)
            .put("waitMs", result.waitMs)
            .put("frames", result.frames)
            .put("renderFenceMs", result.renderFenceMs)
            .put("buildMs", snap?.buildMs ?: 0L)
            .put("resumed", result.resumed)
            .put("hasExternalSurface", result.hasExternalSurface)
            .put("exceptions", exceptionsArray(uncaughtItems))
            .put("coverage", coverageObject(coveragePacked))
        val head = obj.toString()
        return if (snap != null) spliceStateJson(head, snap.stateJson) else head
    }

    private fun exceptionsArray(rawItems: List<String>): JSONArray {
        val out = JSONArray()
        for (raw in rawItems) {
            runCatching { out.put(JSONObject(raw)) }
        }
        return out
    }

    private fun coverageObject(packed: IntArray): JSONObject {
        val edges = JSONArray()
        val blocks = JSONArray()
        if (packed.isNotEmpty()) {
            val edgeCount = packed[0].coerceIn(0, packed.size - 1)
            for (i in 1..edgeCount) {
                edges.put(packed[i])
            }
            for (i in (1 + edgeCount) until packed.size) {
                blocks.put(packed[i])
            }
        }
        return JSONObject()
            .put("edges", edges)
            .put("blocks", blocks)
    }

    private fun spliceStateJson(headObjectJson: String, stateJson: String): String =
        headObjectJson.substring(0, headObjectJson.length - 1) + ",\"state\":" + stateJson + "}"
}
