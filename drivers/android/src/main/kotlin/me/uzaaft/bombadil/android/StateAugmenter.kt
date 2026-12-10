package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Encapsulates per-step oracle draining and state augmentation (`blockedIntents`
 * deduplication, `crashes`, `anrs`, `logcatErrors`, `exceptions`, `httpErrors`,
 * `blockedRequests`), on-demand post-mortem triggering, and zero-frame screenshot
 * reuse guards.
 */
internal object StateAugmenter {

    val ORACLE_STATE_KEYS = listOf(
        "lastAction",
        "blockedIntents",
        "crashes",
        "anrs",
        "logcatErrors",
        "exceptions",
        "httpErrors",
        "blockedRequests",
    )

    data class WindowSig(
        val type: String?,
        val packageName: String?,
        val title: String?,
        val focused: Boolean?,
        val active: Boolean?,
        val bounds: List<Int>,
    )

    /** Copies any existing oracle keys from [existing] onto [target] (used when priming an in-process initial tree). */
    fun preserveOracleFields(target: JsonObject, existing: JsonObject): JsonObject {
        val merged = LinkedHashMap<String, JsonElement>(target)
        for (key in ORACLE_STATE_KEYS) {
            existing[key]?.let { merged[key] = it }
        }
        return JsonObject(merged)
    }

    /** Drains all configured oracles (triggering post-mortem dumps only on anomalies) and merges them onto [fresh]. */
    fun drainAndAugment(
        fresh: JsonObject,
        lastAction: JsonElement,
        initial: Boolean,
        previousPackage: String?,
        packageName: String,
        allowlist: List<String>,
        agentDisconnectedThisStep: Boolean,
        agentBlockedIntents: List<JsonElement>,
        exceptions: List<JsonElement>,
        controller: ActivityController?,
        oracle: OsOracle?,
        httpProxy: HttpProxyOracle?,
    ): JsonObject {
        val freshPackage = fresh["package"]?.jsonPrimitive?.contentOrNull
        val controllerBlocked = controller?.drainBlockedIntents().orEmpty()
        val controllerCrashes = controller?.drainCrashes().orEmpty()
        val controllerAnrs = controller?.drainAnrs().orEmpty()
        val logcatErrors = oracle?.drainLogcatErrors().orEmpty()
        val fatalLogcat = oracle?.consumeFatalLogcatSignal() == true

        val needPostMortem = oracle != null && shouldCollectPostMortem(
            packageName = packageName,
            allowlist = allowlist,
            initial = initial,
            previousPackage = previousPackage,
            freshPackage = freshPackage,
            lastAction = lastAction,
            controllerCrashes = controllerCrashes,
            controllerAnrs = controllerAnrs,
            fatalLogcat = fatalLogcat,
            agentDisconnectedThisStep = agentDisconnectedThisStep,
        )
        val postMortem = if (needPostMortem) {
            oracle!!.collectPostMortem(
                alreadyReportedCrashPids = controller?.reportedCrashPids().orEmpty(),
                alreadyReportedAnrPids = controller?.reportedAnrPids().orEmpty(),
            )
        } else {
            OsOracle.PostMortem()
        }

        return augment(
            fresh = fresh,
            lastAction = lastAction,
            agentBlockedIntents = agentBlockedIntents,
            controllerBlockedIntents = controllerBlocked,
            controllerCrashes = controllerCrashes,
            controllerAnrs = controllerAnrs,
            postMortem = postMortem,
            logcatErrors = logcatErrors,
            exceptions = exceptions,
            httpErrors = httpProxy?.drainHttpErrors().orEmpty(),
            blockedRequests = httpProxy?.drainBlockedRequests().orEmpty(),
        )
    }

    /** Returns true when on-demand post-mortem collection (`exit-info` + `dropbox`) should run for this step. */
    fun shouldCollectPostMortem(
        packageName: String,
        allowlist: List<String>,
        initial: Boolean,
        previousPackage: String?,
        freshPackage: String?,
        lastAction: JsonElement,
        controllerCrashes: List<ActivityController.Event.Crash>,
        controllerAnrs: List<ActivityController.Event>,
        fatalLogcat: Boolean,
        agentDisconnectedThisStep: Boolean,
    ): Boolean {
        val unexpectedExit = if (initial) {
            freshPackage != null && freshPackage != packageName && freshPackage !in allowlist
        } else {
            previousPackage == packageName &&
                freshPackage != packageName &&
                lastAction != JsonPrimitive("Home") &&
                freshPackage !in allowlist
        }
        return controllerCrashes.isNotEmpty() ||
            controllerAnrs.isNotEmpty() ||
            fatalLogcat ||
            agentDisconnectedThisStep ||
            unexpectedExit
    }

    /** Merges all step oracle signals onto [fresh], deduplicating `blockedIntents` in arrival order. */
    fun augment(
        fresh: JsonObject,
        lastAction: JsonElement,
        agentBlockedIntents: List<JsonElement>,
        controllerBlockedIntents: List<ActivityController.Event.BlockedIntent>,
        controllerCrashes: List<ActivityController.Event.Crash>,
        controllerAnrs: List<ActivityController.Event>,
        postMortem: OsOracle.PostMortem,
        logcatErrors: List<String>,
        exceptions: List<JsonElement>,
        httpErrors: List<HttpErrorEvent>,
        blockedRequests: List<BlockedRequestEvent>,
    ): JsonObject {
        val mergedBlocked = ArrayList<JsonElement>(agentBlockedIntents.size + controllerBlockedIntents.size)
        val seenBlocked = HashSet<JsonElement>()
        for (item in agentBlockedIntents) {
            if (seenBlocked.add(item)) mergedBlocked.add(item)
        }
        for (event in controllerBlockedIntents) {
            val json = event.toStateJson()
            if (seenBlocked.add(json)) mergedBlocked.add(json)
        }

        val crashes = JsonArray(controllerCrashes.map { it.toStateJson() } + postMortem.crashes)
        val anrs = JsonArray(
            controllerAnrs.map { event ->
                when (event) {
                    is ActivityController.Event.Anr -> event.toStateJson()
                    is ActivityController.Event.AnrEarly -> event.toStateJson()
                    is ActivityController.Event.SystemNotResponding -> event.toStateJson()
                    else -> error("unexpected ANR event: $event")
                }
            } + postMortem.anrs,
        )
        val logcat = JsonArray(logcatErrors.map(::JsonPrimitive))
        val httpErrorsJson = JsonArray(
            httpErrors.map { e ->
                buildJsonObject {
                    put("method", e.method)
                    put("url", e.url)
                    put("status", e.status)
                    put("tsMs", e.tsMs)
                }
            },
        )
        val blockedRequestsJson = JsonArray(
            blockedRequests.map { r ->
                buildJsonObject {
                    put("method", r.method)
                    put("host", r.host)
                    put("url", r.url)
                    put("reason", r.reason)
                    put("tsMs", r.tsMs)
                }
            },
        )

        return JsonObject(
            fresh +
                ("lastAction" to lastAction) +
                ("blockedIntents" to JsonArray(mergedBlocked)) +
                ("crashes" to crashes) +
                ("anrs" to anrs) +
                ("logcatErrors" to logcat) +
                ("exceptions" to JsonArray(exceptions)) +
                ("httpErrors" to httpErrorsJson) +
                ("blockedRequests" to blockedRequestsJson),
        )
    }

    /** Extracts a structural signature of the visible window stack for zero-frame screenshot reuse guards. */
    fun windowSignature(stateObj: JsonObject): List<WindowSig> =
        (stateObj["windows"] as? JsonArray).orEmpty().mapNotNull { el ->
            val w = el as? JsonObject ?: return@mapNotNull null
            WindowSig(
                type = w["type"]?.jsonPrimitive?.contentOrNull,
                packageName = w["package"]?.jsonPrimitive?.contentOrNull,
                title = w["title"]?.jsonPrimitive?.contentOrNull,
                focused = w["focused"]?.jsonPrimitive?.booleanOrNull,
                active = w["active"]?.jsonPrimitive?.booleanOrNull,
                bounds = (w["bounds"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull },
            )
        }

    /** Returns true if a JVMTI step produced no new pixels and had no external surfaces or early capture. */
    fun isJvmtiScreenshotReusable(
        earlyTriggered: Boolean,
        hasLastScreenshot: Boolean,
        frames: Int,
        signal: String,
        hadBlockedIntent: Boolean,
        resumed: Boolean,
        hasExternalSurface: Boolean,
    ): Boolean =
        !earlyTriggered &&
            hasLastScreenshot &&
            (frames == 0 || signal == "blocked_intent" || hadBlockedIntent) &&
            resumed &&
            !hasExternalSurface

    /** Returns true only when [eligible] and both window stack signature and full state JSON are unchanged. */
    fun canReuseScreenshot(
        eligible: Boolean,
        previousState: JsonObject?,
        freshState: JsonObject,
    ): Boolean =
        eligible &&
            previousState != null &&
            windowSignature(freshState) == windowSignature(previousState) &&
            freshState == previousState
}
