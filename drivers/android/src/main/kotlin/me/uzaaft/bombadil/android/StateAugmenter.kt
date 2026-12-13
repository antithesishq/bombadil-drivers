package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Per-step oracle draining, state augmentation, post-mortem triggering, and screenshot reuse guards. */
internal object StateAugmenter {
    val ORACLE_STATE_KEYS = listOf(
        "lastAction", "blockedIntents", "crashes", "anrs", "logcatErrors", "exceptions", "httpErrors", "blockedRequests",
    )

    data class WindowSig(
        val type: String?, val packageName: String?, val title: String?,
        val focused: Boolean?, val active: Boolean?, val bounds: List<Int>,
    )

    fun preserveOracleFields(target: JsonObject, existing: JsonObject): JsonObject = JsonObject(
        LinkedHashMap<String, JsonElement>(target).apply {
            for (key in ORACLE_STATE_KEYS) existing[key]?.let { this[key] = it }
        },
    )

    fun drainAndAugment(
        fresh: JsonObject,
        lastAction: JsonElement,
        initial: Boolean,
        previousPackage: String?,
        packageName: String,
        allowlist: List<String>,
        agentDisconnectedThisStep: Boolean,
        pidChangedThisStep: Boolean = false,
        exceptions: List<JsonElement>,
        controller: ActivityController?,
        oracle: OsOracle?,
        httpProxy: HttpProxyOracle?,
    ): JsonObject {
        val freshPackage = fresh.str("package")
        val controllerBlocked = controller?.drainBlockedIntents().orEmpty()
        val controllerCrashes = controller?.drainCrashes().orEmpty()
        val controllerAnrs = controller?.drainAnrs().orEmpty()
        val logcatErrors = oracle?.drainLogcatErrors().orEmpty()
        val fatalLogcat = oracle?.consumeFatalLogcatSignal() == true

        val isAllowedPkg = freshPackage in allowlist || controller?.isAllowedActionPackage(freshPackage) == true
        val unexpectedExit = if (initial) {
            freshPackage != null && freshPackage != packageName && !isAllowedPkg
        } else {
            previousPackage == packageName && freshPackage != packageName &&
                lastAction != JsonPrimitive("Home") && !isAllowedPkg
        }
        val needPostMortem = oracle != null && (
            controllerCrashes.isNotEmpty() || controllerAnrs.isNotEmpty() || fatalLogcat ||
                agentDisconnectedThisStep || pidChangedThisStep || unexpectedExit
            )
        val postMortem = if (needPostMortem) {
            oracle!!.collectPostMortem(
                alreadyReportedCrashPids = controller?.reportedCrashPids().orEmpty(),
                alreadyReportedAnrPids = controller?.reportedAnrPids().orEmpty(),
            )
        } else {
            OsOracle.PostMortem()
        }

        val blockedJson = controllerBlocked.map { it.toStateJson() }.distinct()
        val crashesJson = controllerCrashes.map { it.toStateJson() } + postMortem.crashes
        val anrsJson = controllerAnrs.map { event ->
            when (event) {
                is ActivityController.Event.Anr -> event.toStateJson()
                is ActivityController.Event.AnrEarly -> event.toStateJson()
                is ActivityController.Event.SystemNotResponding -> event.toStateJson()
                else -> error("unexpected ANR event: $event")
            }
        } + postMortem.anrs
        val httpErrorsJson = httpProxy?.drainHttpErrors().orEmpty().map { e ->
            buildJsonObject { put("method", e.method); put("url", e.url); put("status", e.status); put("tsMs", e.tsMs) }
        }
        val blockedRequestsJson = httpProxy?.drainBlockedRequests().orEmpty().map { r ->
            buildJsonObject { put("method", r.method); put("host", r.host); put("url", r.url); put("reason", r.reason); put("tsMs", r.tsMs) }
        }

        return JsonObject(
            fresh + mapOf(
                "lastAction" to lastAction,
                "blockedIntents" to JsonArray(blockedJson),
                "crashes" to JsonArray(crashesJson),
                "anrs" to JsonArray(anrsJson),
                "logcatErrors" to JsonArray(logcatErrors.map(::JsonPrimitive)),
                "exceptions" to JsonArray(exceptions),
                "httpErrors" to JsonArray(httpErrorsJson),
                "blockedRequests" to JsonArray(blockedRequestsJson),
            ),
        )
    }

    fun windowSignature(stateObj: JsonObject): List<WindowSig> =
        (stateObj["windows"] as? JsonArray).orEmpty().mapNotNull { el ->
            val w = el as? JsonObject ?: return@mapNotNull null
            WindowSig(
                w.str("type"), w.str("package"), w.str("title"), w.bool("focused"), w.bool("active"),
                (w["bounds"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() },
            )
        }

    fun isJvmtiScreenshotReusable(
        earlyTriggered: Boolean, hasLastScreenshot: Boolean, frames: Int, signal: String,
        hadBlockedIntent: Boolean, resumed: Boolean, hasExternalSurface: Boolean,
    ): Boolean = !earlyTriggered && hasLastScreenshot &&
        (frames == 0 || signal == "blocked_intent" || hadBlockedIntent) && resumed && !hasExternalSurface

    fun canReuseScreenshot(eligible: Boolean, previousState: JsonObject?, freshState: JsonObject): Boolean =
        eligible && previousState != null && windowSignature(freshState) == windowSignature(previousState) && freshState == previousState
}
