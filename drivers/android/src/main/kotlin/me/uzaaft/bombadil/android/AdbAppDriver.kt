package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.uzaaft.bombadil.BombadilDriver
import me.uzaaft.bombadil.ScreenshotBlob
import me.uzaaft.bombadil.StateResult
import java.io.File

/**
 * Drives an Android app over adb via [AndroidHelper] (Tier 0 UiAutomation),
 * accelerated by [JvmtiMonitor] on debuggable APKs, with [ActivityController],
 * [OsOracle], [EmulatorSnapshots], and opt-in [HttpProxyOracle].
 */
class AdbAppDriver(
    private val adb: Adb,
    private val packageName: String,
    private val apk: String? = null,
    private val permissions: List<String> = emptyList(),
    private val clearData: Boolean = true,
    private val grantAllPermissions: Boolean = apk != null,
    private val launchUri: String? = null,
    private val launchExtras: List<Pair<String, String>> = emptyList(),
    private val quietMs: Long = 200,
    private val settleTimeoutMs: Long = 10_000,
    private val gapMs: Long = 33,
    private val foreignGapMs: Long = 250,
    private val frameTimeoutMs: Long = 500,
    private val windowTimeoutMs: Long = 1_000,
    private val drainMaxMs: Long = 2_000,
    allowExternalActivities: Boolean = false,
    private val screenshots: Boolean = true,
    private val screenshotFormat: ScreenshotFormat = ScreenshotFormat.JPEG,
    private val timingLog: File? = null,
    override val stallTimeoutMs: Long? = 120_000,
    useActivityController: Boolean = !allowExternalActivities && !ActivityController.isDisabledByEnv(),
    private val activityControllerAllowlist: List<String> = ActivityController.DEFAULT_ALLOWLIST,
    private val activityControllerAllowedActions: List<String>? = null,
    useOsOracle: Boolean = true,
    controllerDexProvider: () -> ByteArray? = ActivityController::loadBundledDex,
    useJvmti: Boolean = !JvmtiMonitor.isDisabledByEnv(),
    private val maxFrames: Int = JvmtiMonitor.DEFAULT_MAX_FRAMES,
    private val minIdleWaitMs: Long = JvmtiMonitor.DEFAULT_MIN_IDLE_WAIT_MS,
    jvmtiSoProvider: (abi: String) -> ByteArray? = JvmtiMonitor::loadBundledSo,
    jvmtiDexProvider: () -> ByteArray? = JvmtiMonitor::loadBundledDex,
    private val snapshotName: String? = EmulatorSnapshots.snapshotFromEnv(),
    private val saveSnapshot: Boolean = EmulatorSnapshots.isSaveSnapshotEnv(),
    useHttpProxy: Boolean = isTruthyEnv(System.getenv(AndroidDriverConfig.HTTP_PROXY_ENV)),
    mitmRoot: Boolean = isTruthyEnv(System.getenv(AndroidDriverConfig.MITM_ROOT_ENV)),
    allowedHosts: Set<String> = HttpProxyOracle.parseHosts(System.getenv(AndroidDriverConfig.ALLOWED_HOSTS_ENV)),
    blockedHosts: Set<String> = HttpProxyOracle.parseHosts(System.getenv(AndroidDriverConfig.BLOCKED_HOSTS_ENV)),
    httpUpstreamTimeoutMs: Long = HttpProxyOracle.parseUpstreamTimeoutMs(System.getenv(HttpProxyOracle.UPSTREAM_TIMEOUT_ENV)),
    proxyPorts: List<Int> = HttpProxyOracle.parsePorts(System.getenv(HttpProxyOracle.PROXY_PORTS_ENV)),
) : BombadilDriver {
    override val name = "android-adb ($packageName on ${adb.serial})"

    private val helper = AndroidHelper(adb)
    private val snapshots = EmulatorSnapshots(adb, log = ::log)
    private val httpProxy = if (useHttpProxy || mitmRoot || allowedHosts.isNotEmpty() || blockedHosts.isNotEmpty()) {
        HttpProxyOracle(
            adb, packageName, enabled = true, mitmRoot = mitmRoot, allowedHosts = allowedHosts,
            blockedHosts = blockedHosts, upstreamTimeoutMs = httpUpstreamTimeoutMs, proxyPorts = proxyPorts, log = ::log,
        )
    } else null
    private val jvmtiMonitor = if (useJvmti) JvmtiMonitor(adb, packageName, jvmtiSoProvider, jvmtiDexProvider) else null
    private val controller = if (useActivityController) {
        ActivityController(
            adb, packageName, activityControllerAllowlist,
            allowedActions = activityControllerAllowedActions,
            onBlockedIntent = { if (awaitingHelperNext) helper.wake() },
            onCrashOrAnr = { if (awaitingHelperNext) helper.wake() },
            dexProvider = controllerDexProvider,
        )
    } else null
    private val oracle = if (useOsOracle) OsOracle(adb, packageName) else null

    @Volatile private var awaitingHelperNext = false
    private var agentDisconnectedThisStep = false
    private var pidChangedThisStep = false
    private var drainedJvmtiExceptionsThisStep = false
    private val step = LinkedHashMap<String, JsonElement>()
    private val pendingExceptions = ArrayList<JsonElement>()
    private var state: JsonObject? = null
    private var lastSettled = true
    private var lastScreenshot: ScreenshotBlob? = null
    private var reuseLastScreenshot = false
    private var lastHasExternalSurface = false
    private var lastStepUsedHelperPrefetch = false
    private var lastTreeWasInProcess = false
    private var lastTimestampUs = Long.MIN_VALUE
    private var lastTargetPid: Int? = null
    private var resolvedLauncherActivity: String? = null
    private var lastAttachAgentArg: String? = null

    override fun start(): StateResult {
        lastTimestampUs = Long.MIN_VALUE; lastScreenshot = null; reuseLastScreenshot = false
        lastHasExternalSurface = false; lastStepUsedHelperPrefetch = false; lastTreeWasInProcess = false
        lastTargetPid = null; pidChangedThisStep = false; drainedJvmtiExceptionsThisStep = false
        step.clear()

        val snap = snapshotName?.takeIf { it.isNotBlank() }
        if (snap != null && !saveSnapshot && snapshots.supported && snapshots.hasSnapshot(snap)) {
            restoreFromSnapshot(snap)?.let { return it }
        }

        adb.run("wait-for-device", timeoutSeconds = 60)
        waitUntil(60_000, "boot") { adb.shell("getprop sys.boot_completed").trim() == "1" }
        val sdk = adb.shell("getprop ro.build.version.sdk").trim().toInt()
        check(sdk >= 34) { "Android 14 (API 34) or newer is required; ${adb.serial} runs API $sdk" }
        for (setting in listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")) {
            adb.shell("settings put global $setting 0")
        }
        apk?.let { adb.run("install", "-r", "-g", it, timeoutSeconds = 120) }
        adb.shell("am force-stop $packageName")
        if (clearData) {
            adb.shell("pm clear $packageName").let { check("Success" in it) { "pm clear failed: $it" } }
        }
        for (permission in permissions) adb.shell("pm grant $packageName $permission")
        if (grantAllPermissions) autoGrantRuntimePermissions()
        runCatching {
            adb.shell(
                "dumpsys deviceidle whitelist +$packageName >/dev/null 2>&1 || true; " +
                    "am set-standby-bucket $packageName active >/dev/null 2>&1 || true; " +
                    "cmd power set-fixed-performance-mode-enabled true >/dev/null 2>&1 || true",
                timeoutSeconds = 5,
            )
        }
        val activity = resolveLauncherActivity(required = launchUri == null)

        // Start proxy before helper.connect() so any `adb root` restart of adbd happens first.
        httpProxy?.start()
        helper.connect()
        val attachAgentArg = jvmtiMonitor?.prepare()
        lastAttachAgentArg = attachAgentArg
        oracle?.start()
        controller?.start()

        val started = System.nanoTime()
        adb.shell(buildLaunchCommand(attachAgentArg, activity, launchUri, launchExtras))
        oracle?.updateTargetPids(adb.resolvePids(packageName))

        val acted = System.nanoTime()
        val settleResponse = helper.request("settle", "quietMs" to quietMs, "timeoutMs" to settleTimeoutMs)
        record("settle", settleResponse, acted)
        lastTreeWasInProcess = false
        var captured = StateResult(
            settleResponse.getValue("state"),
            settled = settleResponse["stable"] == JsonPrimitive(true),
            timestampUs = helper.lastResponseTimestampUs,
        )

        // Prime JVMTI before finish() so initial tree, screenshot, and startup exceptions match.
        if (jvmtiMonitor?.connect() == true) {
            jvmtiMonitor.tree()?.let { primed ->
                lastHasExternalSurface = primed.hasExternalSurface
                if (primed.inProcess && primed.state != null) {
                    lastTreeWasInProcess = true
                    captured = StateResult(primed.state, settled = captured.settled, timestampUs = jvmtiMonitor.lastResponseTimestampUs)
                }
            }
        }
        val initialResult = finish(JsonNull, started, initial = true, captured = captured, usePrefetchJpeg = false)

        if (snap != null && snapshots.supported) {
            // Save snapshot without ephemeral controller, proxy, or host-socket state so restore never inherits stale daemons/sockets.
            controller?.close()
            httpProxy?.close()
            helper.close()
            jvmtiMonitor?.disconnectForSnapshot()
            snapshots.save(snap)?.let { log("saved emulator snapshot '$snap' in ${it}ms") }
            httpProxy?.start()
            helper.connect()
            controller?.start()
            jvmtiMonitor?.connect(timeoutMs = 500, requirePrepared = false)
        }
        return initialResult
    }

    private fun restoreFromSnapshot(snap: String): StateResult? {
        controller?.close(); oracle?.close(); helper.close(); jvmtiMonitor?.disconnectForSnapshot(); httpProxy?.close()
        val loadMs = snapshots.load(snap) ?: return null
        log("restored emulator snapshot '$snap' in ${loadMs}ms")
        if (timingLog != null) {
            step["snapshot.loadMs"] = JsonPrimitive(loadMs); step["snapshot.restored"] = JsonPrimitive(true)
        }
        val started = System.nanoTime()
        // Defensively clean any stale device-side daemon/iptables/proxy state baked into older or external snapshots.
        controller?.killStaleDaemons()
        httpProxy?.cleanupStaleDeviceState()
        httpProxy?.start(); helper.connect(); oracle?.start(); controller?.start()
        val jvmtiConnected = jvmtiMonitor?.connect(timeoutMs = 300, requirePrepared = false) == true
        if (jvmtiConnected && lastAttachAgentArg == null) {
            lastAttachAgentArg = jvmtiMonitor?.attachAgentArg()
        }
        val acted = System.nanoTime()
        val primed = if (jvmtiConnected) jvmtiMonitor?.tree() else null
        val captured = if (primed != null && primed.inProcess && primed.state != null && primed.state.str("package") != null) {
            lastHasExternalSurface = primed.hasExternalSurface; lastTreeWasInProcess = true
            recordJvmtiTimings("tree", true, primed.buildMs, appendJvmtiPath = true)
            StateResult(primed.state, settled = true, timestampUs = jvmtiMonitor!!.lastResponseTimestampUs)
        } else {
            val (response, fresh) = captureHelperTreeWithNullRetry(acted, settleFallback = true)
            lastTreeWasInProcess = false
            StateResult(fresh, settled = response["stable"] != JsonPrimitive(false), timestampUs = helper.lastResponseTimestampUs)
        }
        return finish(JsonNull, started, initial = true, captured = captured, usePrefetchJpeg = false)
    }

    override fun apply(action: JsonElement): StateResult {
        val started = System.nanoTime()
        step.clear(); reuseLastScreenshot = false; agentDisconnectedThisStep = false
        pidChangedThisStep = false; drainedJvmtiExceptionsThisStep = false
        controller?.ensureAlive()
        jvmtiMonitor?.ensureConnected()
        val (tag, args) = when (action) {
            is JsonPrimitive -> action.content to JsonObject(emptyMap())
            is JsonObject -> action.entries.single().let { it.key to it.value.jsonObject }
            else -> error("not an action: $action")
        }

        // App-lifecycle / deep-link actions always run via `am start` + Helper settle.
        when (tag) {
            "LaunchApp" -> return applyLaunchApp(action, started)
            "OpenDeepLink" -> return applyOpenDeepLink(action, args, started)
        }

        // Validate required action arguments upfront before touching device.
        val validatedText: String? = if (tag == "TypeText") {
            requireNotNull(args.str("text")) { "TypeText requires a string `text` argument: $args" }
        } else null
        val validatedKeyCode: Int? = if (tag == "Key") {
            requireNotNull(args.int("code") ?: args.int("keyCode")) { "Key requires an integer `code` argument: $args" }
        } else null
        val validatedProgress: Double? = if (tag == "SetProgress") {
            requireNotNull(args.dbl("value") ?: args.dbl("progress")) { "SetProgress requires a numeric `value` argument: $args" }
        } else null
        val validatedSwipe: Pair<Pair<Int, Int>, Pair<Int, Int>>? = if (tag == "Swipe") {
            val fromArr = args.getValue("from").jsonArray.map { it.jsonPrimitive.int }
            val toArr = args.getValue("to").jsonArray.map { it.jsonPrimitive.int }
            require(fromArr.size >= 2 && toArr.size >= 2) { "Swipe requires 2-element `from` and `to` arrays: $args" }
            (fromArr[0] to fromArr[1]) to (toArr[0] to toArr[1])
        } else null

        val inAppBefore = state?.str("package") == packageName
        var useJvmtiSettle = tag != "Home" && inAppBefore && jvmtiMonitor?.isConnected == true

        // Single-RTT in-process `act + settle + tree` via JVMTI when the last state came from InProcessTree.
        var fallbackTapPoint: Pair<Int, Int>? = null
        var fallbackLongPressPoint: Pair<Int, Int>? = null
        var fallbackTypeTextFocusPoint: Pair<Int, Int>? = null
        var fallbackScrollSwipe = false
        var fallbackNeedsHelperTree = false
        var fallbackOmitNode = false
        if (useJvmtiSettle && lastTreeWasInProcess) {
            when (val outcome = trySingleRttJvmtiAct(action, tag, args, started, validatedText, validatedProgress)) {
                is SingleRttOutcome.Handled -> return outcome.result
                is SingleRttOutcome.Fallback -> {
                    fallbackTapPoint = outcome.tapPoint
                    fallbackLongPressPoint = outcome.longPressPoint
                    fallbackTypeTextFocusPoint = outcome.typeTextFocusPoint
                    fallbackScrollSwipe = outcome.scrollSwipe
                    fallbackNeedsHelperTree = outcome.needsHelperTree
                    fallbackOmitNode = outcome.omitNode
                    useJvmtiSettle = outcome.useJvmtiSettle
                }
            }
        }

        // Never send stale InProcessTree node IDs to Helper when JVMTI is disconnected or fell back.
        if (lastTreeWasInProcess) {
            when (tag) {
                "Tap" -> if (fallbackTapPoint == null && point(args) == null) {
                    val center = target(args)?.let(::nodeCenter)
                    if (center != null) fallbackTapPoint = center else fallbackNeedsHelperTree = true
                }
                "LongPress" -> if (fallbackLongPressPoint == null && point(args) == null) {
                    val center = target(args)?.let(::nodeCenter)
                    if (center != null) fallbackLongPressPoint = center else fallbackNeedsHelperTree = true
                }
                "Scroll" -> fallbackScrollSwipe = true
                "TypeText" -> if (fallbackTypeTextFocusPoint == null && args["into"] is JsonObject) {
                    val center = target(args["into"]!!.jsonObject)?.let(::nodeCenter)
                    if (center != null) fallbackTypeTextFocusPoint = center else fallbackNeedsHelperTree = true
                }
                "ClearText" -> if (fallbackTypeTextFocusPoint == null) {
                    val intoObj = (args["into"] as? JsonObject) ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
                    if (intoObj != null) {
                        val center = target(intoObj)?.let(::nodeCenter)
                        if (center != null) fallbackTypeTextFocusPoint = center else fallbackNeedsHelperTree = true
                    }
                }
                "SetProgress" -> fallbackNeedsHelperTree = true
                "ImeAction" -> {
                    val intoObj = (args["into"] as? JsonObject)
                        ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
                    if (intoObj != null) fallbackNeedsHelperTree = true
                }
            }
        }
        if (fallbackNeedsHelperTree) refreshHelperTreeForFallback()

        val armArg = "arm" to if (useJvmtiSettle) false else null
        val result: JsonObject? = when (tag) {
            "Tap" -> (fallbackTapPoint ?: point(args))?.let { (x, y) -> helper.request("tap", "x" to x, "y" to y, armArg) }
                ?: target(args)?.let { helper.request("click", "node" to it, armArg) }
            "LongPress" -> (fallbackLongPressPoint ?: point(args))?.let { (x, y) ->
                helper.request("tap", "x" to x, "y" to y, "longPress" to true, armArg)
            } ?: target(args)?.let { helper.request("longClick", "node" to it, armArg) }
            "TypeText" -> {
                val replace = args.bool("replace") ?: true
                applyHelperSetText(args["into"] as? JsonObject, validatedText!!, replace, fallbackTypeTextFocusPoint, armArg)
            }
            "ClearText" -> {
                val intoObj = (args["into"] as? JsonObject)
                    ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
                applyHelperSetText(intoObj, "", replace = true, fallbackTypeTextFocusPoint, armArg)
            }
            "Scroll" -> scroll(args, armArg, forceSwipe = fallbackScrollSwipe)
            "Swipe" -> {
                val (fromPt, toPt) = validatedSwipe!!
                val durationMs = args.long("durationMs") ?: 300L
                val holdMs = args.long("holdMs") ?: 0L
                helper.request(
                    "swipe", "x1" to fromPt.first, "y1" to fromPt.second, "x2" to toPt.first, "y2" to toPt.second,
                    "durationMs" to durationMs, "holdMs" to holdMs, armArg,
                )
            }
            "Key" -> {
                val metaState = args.int("metaState") ?: 0
                helper.request("key", "code" to validatedKeyCode!!, "metaState" to metaState.takeIf { it != 0 }, armArg)
            }
            "ImeAction" -> {
                val intoObj = if (fallbackOmitNode) null else {
                    (args["into"] as? JsonObject)
                        ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
                }
                val into = intoObj?.let { target(it) ?: return@let null }
                if (intoObj != null && into == null) null
                else helper.request("enter", "node" to into, armArg)
            }
            "SetProgress" -> target(args)?.let { helper.request("setProgress", "node" to it, "value" to validatedProgress!!, armArg) }
            "Back" -> helper.request("key", "code" to 4, armArg)
            "Home" -> helper.request("global", "action" to "home")
            "Enter" -> helper.request("enter", armArg)
            else -> error("unknown action `$tag`")
        }
        if (result != null && result["done"] == JsonPrimitive(false)) log("$action not done: ${result.str("reason")}")

        val notApplied = when {
            result == null -> "action target not found"
            result["done"] == JsonPrimitive(false) -> result.str("reason") ?: "action refused"
            else -> null
        }
        val currentState = state
        if (notApplied != null && currentState != null) {
            if (lastSettled && notApplied == "at the end") {
                reuseLastScreenshot = lastScreenshot != null
                return finish(action, started, initial = false, captured = StateResult(currentState, settled = true, notApplied = notApplied))
            }
            return finishNotAppliedTree(action, started, notApplied, usePrefetchJpeg = true)
        }
        val fresh = if (useJvmtiSettle) settleWithJvmti(action, started) else settle(action, started)
        return fresh.copy(notApplied = notApplied)
    }

    private fun applyHelperSetText(
        intoObj: JsonObject?,
        text: String,
        replace: Boolean,
        focusPoint: Pair<Int, Int>?,
        armArg: Pair<String, Any?>,
    ): JsonObject? {
        if (focusPoint != null) {
            val tapped = helper.request("tap", "x" to focusPoint.first, "y" to focusPoint.second, "arm" to false)
            if (tapped["done"] == JsonPrimitive(false)) return tapped
            Thread.sleep(50)
            val setResp = helper.request("setText", "text" to text, "replace" to replace, armArg)
            // Focus tap already injected input, so never misreport post-input refusal as not_applied.
            return if (setResp["done"] == JsonPrimitive(false)) {
                log("setText after focus tap refused (${setResp.str("reason")}); settling after tap")
                JsonObject(setResp + ("done" to JsonPrimitive(true)))
            } else setResp
        }
        val into = intoObj?.let { target(it) ?: return null }
        return helper.request("setText", "node" to into, "text" to text, "replace" to replace, armArg)
    }

    private fun applyLaunchApp(action: JsonElement, started: Long): StateResult {
        val activity = resolveLauncherActivity(required = true)!!
        val attach = if (adb.resolvePid(packageName) == null) lastAttachAgentArg else null
        val cmd = buildLaunchCommand(attach, activity, uri = null, extras = emptyList())
        val out = runCatching { adb.shell(cmd) }.getOrElse { e ->
            if (e is IllegalStateException && e.message == "cancelled") throw e
            log("LaunchApp failed: ${e.message}")
            return finishNotAppliedTree(action, started, "activity not started", usePrefetchJpeg = false)
        }
        if ("Error:" in out || "Activity not started" in out) {
            log("LaunchApp refused: ${out.trim()}")
            return finishNotAppliedTree(action, started, "activity not started", usePrefetchJpeg = false)
        }
        return settleAfterActivityLaunch(action, started)
    }

    private fun applyOpenDeepLink(action: JsonElement, args: JsonObject, started: Long): StateResult {
        val uri = (args.str("uri") ?: args.str("url"))?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("OpenDeepLink requires a non-blank `uri` argument: $args")
        val targetPkg = when {
            args.bool("external") == true -> null
            args.str("package") != null -> args.str("package")
            else -> packageName
        }
        val pkgArg = targetPkg?.let { " -p ${shellSingleQuote(it)}" } ?: ""
        val out = runCatching {
            adb.shell("am start -W -a android.intent.action.VIEW -d ${shellSingleQuote(uri)}$pkgArg")
        }.getOrElse { e ->
            if (e is IllegalStateException && e.message == "cancelled") throw e
            log("OpenDeepLink failed: ${e.message}")
            return finishNotAppliedTree(action, started, "activity not started", usePrefetchJpeg = false)
        }
        if ("Error:" in out || "Activity not started" in out) {
            log("OpenDeepLink refused: ${out.trim()}")
            return finishNotAppliedTree(action, started, "activity not started", usePrefetchJpeg = false)
        }
        return settleAfterActivityLaunch(action, started)
    }

    private fun settleAfterActivityLaunch(action: JsonElement, started: Long): StateResult {
        val acted = System.nanoTime()
        val response = helper.request(
            "settle",
            "quietMs" to maxOf(gapMs, 150L),
            "timeoutMs" to maxOf(windowTimeoutMs, settleTimeoutMs),
        )
        record("settle", response, acted)
        lastTreeWasInProcess = false
        jvmtiMonitor?.ensureConnected()
        val captured = StateResult(
            response.getValue("state"),
            settled = response["stable"] == JsonPrimitive(true),
            timestampUs = helper.lastResponseTimestampUs,
        )
        return finish(action, started, initial = false, captured = captured, usePrefetchJpeg = false)
    }

    private fun refreshHelperTreeForFallback() {
        val acted = System.nanoTime()
        val response = helper.request("tree")
        record("tree", response, acted)
        state = response.getValue("state").jsonObject
        lastTreeWasInProcess = false
    }

    private sealed interface SingleRttOutcome {
        data class Handled(val result: StateResult) : SingleRttOutcome
        data class Fallback(
            val tapPoint: Pair<Int, Int>? = null,
            val longPressPoint: Pair<Int, Int>? = null,
            val typeTextFocusPoint: Pair<Int, Int>? = null,
            val scrollSwipe: Boolean = false,
            val needsHelperTree: Boolean = false,
            val omitNode: Boolean = false,
            val useJvmtiSettle: Boolean = true,
        ) : SingleRttOutcome
    }

    private fun trySingleRttJvmtiAct(
        action: JsonElement,
        tag: String,
        args: JsonObject,
        started: Long,
        validatedText: String?,
        validatedProgress: Double?,
    ): SingleRttOutcome {
        val spec = resolveJvmtiActSpec(tag, args, validatedText, validatedProgress)
            ?: return SingleRttOutcome.Fallback(useJvmtiSettle = true)
        var earlyTriggered = false
        val actResult = jvmtiMonitor!!.act(
            action = spec.action, node = spec.node, text = spec.text, replace = spec.replace,
            direction = spec.direction, value = spec.value,
            timeoutMs = frameTimeoutMs, renderFence = screenshots, maxFrames = maxFrames,
            minIdleWaitMs = minIdleWaitMs,
            onRendered = { frames ->
                if (frames > 0 && screenshots && screenshotFormat == ScreenshotFormat.JPEG) {
                    earlyTriggered = true; helper.beginScreenshotJpeg(usePrefetch = false)
                }
            },
        )
        return when {
            actResult == null -> {
                agentDisconnectedThisStep = true
                SingleRttOutcome.Fallback(needsHelperTree = true, useJvmtiSettle = false)
            }
            !actResult.done && actResult.reason in NON_FALLBACK_REASONS -> {
                // Never blind-tap when the target window is unfocused or detached: refresh tree and report notApplied.
                pendingExceptions.addAll(actResult.exceptions)
                if (actResult.hasExceptionsField) drainedJvmtiExceptionsThisStep = true
                val notApplied = actResult.reason!!
                recordJvmtiTimings("act", actResult.inProcess, actResult.buildMs, earlyTriggered = earlyTriggered)
                SingleRttOutcome.Handled(finishNotAppliedTree(action, started, notApplied, usePrefetchJpeg = false))
            }
            actResult.fallback || actResult.fallbackTap -> {
                pendingExceptions.addAll(actResult.exceptions)
                buildJvmtiFallback(spec, useJvmtiSettle = jvmtiMonitor.isConnected)
            }
            !actResult.done -> {
                pendingExceptions.addAll(actResult.exceptions)
                if (actResult.hasExceptionsField) drainedJvmtiExceptionsThisStep = true
                val notApplied = actResult.reason ?: "action refused"
                recordJvmtiTimings("act", actResult.inProcess, actResult.buildMs, earlyTriggered = earlyTriggered)
                val currentState = state
                val res = if (lastSettled && notApplied == "at the end" && currentState != null) {
                    reuseLastScreenshot = !earlyTriggered && lastScreenshot != null
                    finish(action, started, false, StateResult(currentState, settled = true, notApplied = notApplied), usePrefetchJpeg = false)
                } else finishNotAppliedTree(action, started, notApplied, usePrefetchJpeg = false)
                SingleRttOutcome.Handled(res)
            }
            else -> SingleRttOutcome.Handled(
                finishJvmtiStep(
                    action = action, started = started,
                    via = if (actResult.inProcess && actResult.state != null) "act" else "helper",
                    inProcess = actResult.inProcess, settled = actResult.settled, signal = actResult.signal,
                    waitMs = actResult.waitMs, frames = actResult.frames, renderFenceMs = actResult.renderFenceMs,
                    buildMs = actResult.buildMs, resumed = actResult.resumed, hasExternalSurface = actResult.hasExternalSurface,
                    freshState = actResult.state, exceptions = actResult.exceptions, earlyTriggered = earlyTriggered,
                    checkBlockedIntent = true,
                ),
            )
        }
    }

    private fun buildJvmtiFallback(spec: JvmtiActSpec, useJvmtiSettle: Boolean): SingleRttOutcome.Fallback = when (spec.action) {
        "click" -> {
            val center = nodeCenter(spec.node)
            SingleRttOutcome.Fallback(tapPoint = center, needsHelperTree = center == null, useJvmtiSettle = useJvmtiSettle)
        }
        "longClick" -> {
            val center = nodeCenter(spec.node)
            SingleRttOutcome.Fallback(longPressPoint = center, needsHelperTree = center == null, useJvmtiSettle = useJvmtiSettle)
        }
        "scroll" -> SingleRttOutcome.Fallback(scrollSwipe = true, useJvmtiSettle = useJvmtiSettle)
        "setText" -> {
            val center = if (spec.node.isNotEmpty()) nodeCenter(spec.node) else null
            SingleRttOutcome.Fallback(
                typeTextFocusPoint = center,
                needsHelperTree = spec.node.isNotEmpty() && center == null,
                useJvmtiSettle = useJvmtiSettle,
            )
        }
        "setProgress" -> SingleRttOutcome.Fallback(needsHelperTree = true, useJvmtiSettle = useJvmtiSettle)
        "enter" -> if (spec.explicitTarget) {
            SingleRttOutcome.Fallback(needsHelperTree = true, useJvmtiSettle = useJvmtiSettle)
        } else {
            SingleRttOutcome.Fallback(omitNode = true, useJvmtiSettle = useJvmtiSettle)
        }
        else -> SingleRttOutcome.Fallback(needsHelperTree = true, useJvmtiSettle = useJvmtiSettle)
    }

    private fun finishJvmtiStep(
        action: JsonElement, started: Long, via: String, inProcess: Boolean, settled: Boolean, signal: String,
        waitMs: Double, frames: Int, renderFenceMs: Double, buildMs: Long, resumed: Boolean, hasExternalSurface: Boolean,
        freshState: JsonObject?, exceptions: List<JsonElement>, earlyTriggered: Boolean, checkBlockedIntent: Boolean,
    ): StateResult {
        drainedJvmtiExceptionsThisStep = true
        pendingExceptions.addAll(exceptions)
        lastHasExternalSurface = hasExternalSurface
        val hadBlocked = checkBlockedIntent && controller?.hasPendingBlockedIntents() == true
        val effectiveSettled = if (hadBlocked) true else settled
        val canReuse = StateAugmenter.isJvmtiScreenshotReusable(
            earlyTriggered, lastScreenshot != null, frames, signal, hadBlocked, resumed, hasExternalSurface,
        )
        recordJvmtiTimings(
            via = via, inProcess = inProcess, buildMs = buildMs,
            signal = if (hadBlocked) "blocked_intent" else signal, waitMs = waitMs, frames = frames,
            renderFenceMs = renderFenceMs, earlyTriggered = earlyTriggered, appendJvmtiPath = true,
        )
        return when {
            inProcess && freshState != null && freshState.str("package") != null -> {
                lastTreeWasInProcess = true
                if (StateAugmenter.canReuseScreenshot(canReuse, state, freshState)) reuseLastScreenshot = true
                finish(action, started, false, StateResult(freshState, effectiveSettled, timestampUs = jvmtiMonitor!!.lastResponseTimestampUs), false)
            }
            !inProcess && !hadBlocked && !resumed -> {
                // App left foreground / dialog or external transition while Helper was unarmed: settle via Helper `settle`.
                settleUnarmedViaHelper(action, started)
            }
            else -> captureTreeAndFinish(
                action, started, effectiveSettled, canReuse,
                settleOnForeignOrNull = !inProcess && !hadBlocked,
            )
        }
    }

    private fun finishNotAppliedTree(action: JsonElement, started: Long, notApplied: String, usePrefetchJpeg: Boolean): StateResult {
        val acted = System.nanoTime()
        val (_, fresh) = captureHelperTreeWithNullRetry(acted, settleFallback = false)
        lastTreeWasInProcess = false
        return finish(
            action, started, false,
            StateResult(fresh, lastSettled, notApplied, helper.lastResponseTimestampUs),
            usePrefetchJpeg,
        )
    }

    override fun screenshot(): ScreenshotBlob? {
        if (!screenshots) return null
        if (reuseLastScreenshot) { reuseLastScreenshot = false; lastScreenshot?.let { return it } }
        val blob = runCatching {
            if (screenshotFormat == ScreenshotFormat.JPEG) {
                helper.screenshotJpeg(lastStepUsedHelperPrefetch)?.let { ScreenshotBlob(ScreenshotFormat.JPEG.mediaType, it) }
                    ?: screenshotPng()?.let { ScreenshotBlob(ScreenshotFormat.PNG.mediaType, it) }
            } else screenshotPng()?.let { ScreenshotBlob(ScreenshotFormat.PNG.mediaType, it) }
        }.getOrElse { e ->
            if (e is IllegalStateException && e.message == "cancelled") throw e
            log("screenshot capture failed: ${e.message}")
            null
        }
        lastScreenshot = blob
        return blob
    }

    override fun screenshotPng(): ByteArray? {
        if (!screenshots) return null
        val png = helper.screenshotPng()
            ?: adb.screencap(consume = ::screencapPng)
            ?: adb.screencap(png = true) { it.readBytes() }
        return png.takeIf(::isValidPngBytes)
    }

    private fun isValidPngBytes(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() && bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()

    override fun cancel() {
        helper.cancel(); controller?.cancel(); oracle?.cancel(); jvmtiMonitor?.cancel(); adb.cancel()
    }

    override fun stop() {
        controller?.close(); oracle?.close(); helper.close(); adb.resume(); jvmtiMonitor?.close()
        runCatching { adb.shell("am force-stop $packageName", timeoutSeconds = 3) }
        httpProxy?.close()
    }

    private fun scroll(args: JsonObject, armArg: Pair<String, Any?>, forceSwipe: Boolean = false): JsonObject? {
        val direction = args.str("direction") ?: "down"
        val id = args.str("node")
        val explicitTarget = id != null || args.keys.any { it in selectorKeys }
        val node = when {
            id != null -> nodes().firstOrNull { it.id == id } ?: return null.also { log("no node $id; skipping") }
            args.keys.any { it in selectorKeys } -> select(args) ?: return null
            else -> largestScrollable(direction)
        }
        val percent = args.int("percent")
        val durationOverride = args.long("durationMs")
        val holdMs = args.long("holdMs") ?: 0L
        if (node != null && percent == null && durationOverride == null && holdMs == 0L && !forceSwipe) {
            return helper.request("scroll", "node" to node.id, "direction" to direction, armArg)
        }
        val horizontal = direction == "left" || direction == "right"
        val viewport = visibleSwipeViewport()
        val rawArea = node?.bounds ?: viewport
        val area = intersectBounds(rawArea, viewport) ?: if (explicitTarget) {
            return JsonObject(mapOf("ok" to JsonPrimitive(true), "done" to JsonPrimitive(false), "reason" to JsonPrimitive("obscured by ime")))
        } else viewport
        val defaultPercent = if (horizontal) 65 else 50
        val share = (percent ?: defaultPercent).coerceIn(1, 100) / 100.0
        val left = if (horizontal) area[0] else area[0] + (area[2] - area[0]) / 10
        val right = if (horizontal) area[2] else area[2] - (area[2] - area[0]) / 10
        val top = area[1] + (area[3] - area[1]) / 10
        val bottom = area[3] - (area[3] - area[1]) / 10
        val dx = ((right - left) * share).toInt()
        val dy = ((bottom - top) * share).toInt()
        val cx = (area[0] + area[2]) / 2
        val cy = (area[1] + area[3]) / 2
        val (from, to) = when (direction) {
            "down" -> (cx to bottom) to (cx to bottom - dy)
            "up" -> (cx to top) to (cx to top + dy)
            "right" -> (right to cy) to (right - dx to cy)
            "left" -> (left to cy) to (left + dx to cy)
            else -> error("unknown scroll direction in $args")
        }
        val durationMs = durationOverride ?: if (horizontal) 250L else 350L
        return helper.request(
            "swipe", "x1" to from.first, "y1" to from.second, "x2" to to.first, "y2" to to.second,
            "durationMs" to durationMs, "holdMs" to holdMs, armArg,
        )
    }

    data class Node(val id: String, val window: JsonObject, val fields: JsonObject) {
        val bounds get() = fields.getValue("bounds").jsonArray.map { it.jsonPrimitive.int }
        fun field(key: String) = fields[key]?.jsonPrimitive?.content
    }

    fun nodes(): Sequence<Node> = nodesIn(state?.get("windows")?.jsonArray.orEmpty().map { it.jsonObject })

    private fun nodesIn(windows: List<JsonObject>): Sequence<Node> = sequence {
        for (window in windows) {
            suspend fun SequenceScope<Node>.walk(nodes: JsonArray) {
                for (node in nodes.map { it.jsonObject }) {
                    yield(Node(node.getValue("id").jsonPrimitive.content, window, node))
                    walk(node.getValue("children").jsonArray)
                }
            }
            walk(window.getValue("nodes").jsonArray)
        }
    }

    private fun activeWindows(appOnly: Boolean): List<JsonObject> {
        val all = state?.get("windows")?.jsonArray.orEmpty().map { it.jsonObject }
        if (all.isEmpty()) return emptyList()
        val nonOccluded = all.filter { it.bool("occluded") != true }.ifEmpty { all }
        val candidates = if (appOnly) {
            nonOccluded.filter { it.str("type") == "application" }
        } else {
            nonOccluded.filter { it.str("type") != "inputMethod" }.ifEmpty { nonOccluded }
        }
        if (candidates.isEmpty()) return emptyList()
        val focused = candidates.filter { it.bool("focused") == true }
        if (focused.isNotEmpty()) return focused
        val active = candidates.filter { it.bool("active") == true }
        if (active.isNotEmpty()) return active
        return listOf(candidates.first())
    }

    internal fun largestScrollable(direction: String? = null): Node? {
        val scrollables = nodesIn(activeWindows(appOnly = true))
            .filter { it.field("scrollable") == "true" }
            .toList()
        if (scrollables.isEmpty()) return null
        fun area(n: Node): Long { val (l, t, r, b) = n.bounds; return (r - l).toLong() * (b - t) }
        fun dirsOf(n: Node): List<String> = (n.fields["scrollDirs"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content }.orEmpty()
        if (direction != null) {
            scrollables.filter { direction in dirsOf(it) }.maxByOrNull(::area)?.let { return it }
            val axis = if (direction == "left" || direction == "right") setOf("left", "right") else setOf("up", "down")
            scrollables.filter { dirsOf(it).any { d -> d in axis } }.maxByOrNull(::area)?.let { return it }
        }
        return scrollables.maxByOrNull(::area)
    }

    private fun screenBounds(): List<Int> =
        state?.get("windows")?.jsonArray?.mapNotNull { w ->
            (w.jsonObject["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }?.takeIf { it.size >= 4 }
        }?.reduceOrNull { a, b -> listOf(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[2], b[2]), maxOf(a[3], b[3])) }
            ?: listOf(0, 0, 1080, 2400)

    internal fun visibleViewport(): List<Int> {
        val screen = screenBounds()
        var visibleBottom = screen[3]
        for (w in state?.get("windows")?.jsonArray.orEmpty().map { it.jsonObject }) {
            if (w.str("type") == "inputMethod") {
                val b = (w["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }
                if (b != null && b.size >= 4 && b[3] > b[1] && b[1] > screen[1] && b[1] < visibleBottom) {
                    visibleBottom = b[1]
                }
            }
        }
        return listOf(screen[0], screen[1], screen[2], visibleBottom)
    }

    internal fun visibleSwipeViewport(): List<Int> {
        val vp = visibleViewport()
        val width = vp[2] - vp[0]
        val edgeMargin = minOf(maxOf(48, width / 16), width / 6)
        val left = vp[0] + edgeMargin
        val right = vp[2] - edgeMargin
        return if (right > left) listOf(left, vp[1], right, vp[3]) else vp
    }

    private fun intersectBounds(a: List<Int>, b: List<Int>): List<Int>? {
        if (a.size < 4 || b.size < 4) return null
        val l = maxOf(a[0], b[0])
        val t = maxOf(a[1], b[1])
        val r = minOf(a[2], b[2])
        val bot = minOf(a[3], b[3])
        return if (r > l && bot > t) listOf(l, t, r, bot) else null
    }

    private fun point(args: JsonObject): Pair<Int, Int>? {
        val x = args.int("x"); val y = args.int("y")
        return if (x != null && y != null) x to y else null
    }

    private fun target(selector: JsonObject): String? = selector.str("node") ?: select(selector)?.id

    fun select(selector: JsonObject): Node? {
        val wanted = selector.filterKeys { it in selectorKeys }.mapValues { it.value.jsonPrimitive.content }
        if (wanted.isEmpty()) return null.also { log("empty selector $selector; skipping") }
        return nodesIn(activeWindows(appOnly = false))
            .filter { node -> wanted.all { (k, v) -> node.field(k) == v } }
            .elementAtOrNull(selector.int("index") ?: 0)
            .also { if (it == null) log("no node matches $selector; skipping") }
    }

    private data class JvmtiActSpec(
        val action: String,
        val node: String,
        val text: String? = null,
        val replace: Boolean? = null,
        val direction: String? = null,
        val value: Double? = null,
        val explicitTarget: Boolean = true,
    )

    private fun resolveJvmtiActSpec(
        tag: String,
        args: JsonObject,
        validatedText: String?,
        validatedProgress: Double?,
    ): JvmtiActSpec? = when (tag) {
        "Tap" -> if (point(args) != null) null else target(args)?.let { JvmtiActSpec("click", it) }
        "LongPress" -> if (point(args) != null) null else target(args)?.let { JvmtiActSpec("longClick", it) }
        "TypeText" -> {
            val replace = args.bool("replace") ?: true
            val intoObj = args["into"] as? JsonObject
            val nodeId = if (intoObj != null) target(intoObj)
            else nodesIn(activeWindows(appOnly = true)).firstOrNull { it.field("focused") == "true" && it.field("editable") == "true" }?.id
            nodeId?.let { JvmtiActSpec("setText", it, text = validatedText, replace = replace) }
        }
        "ClearText" -> {
            val intoObj = (args["into"] as? JsonObject)
                ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
            val nodeId = if (intoObj != null) target(intoObj)
            else nodesIn(activeWindows(appOnly = true)).firstOrNull { it.field("focused") == "true" && it.field("editable") == "true" }?.id
            nodeId?.let { JvmtiActSpec("setText", it, text = "", replace = true) }
        }
        "Scroll" -> if (args.int("percent") != null || args.long("durationMs") != null || (args.long("holdMs") ?: 0L) != 0L) null else {
            val direction = args.str("direction") ?: "down"
            val id = args.str("node")
            val node = when {
                id != null -> nodes().firstOrNull { it.id == id }
                args.keys.any { it in selectorKeys } -> select(args)
                else -> largestScrollable(direction)
            }
            node?.let { JvmtiActSpec("scroll", it.id, direction = direction) }
        }
        "SetProgress" -> target(args)?.let { JvmtiActSpec("setProgress", it, value = validatedProgress) }
        "ImeAction" -> {
            val intoObj = (args["into"] as? JsonObject)
                ?: args.takeIf { it.containsKey("node") || it.keys.any { k -> k in selectorKeys } }
            val nodeId = if (intoObj != null) target(intoObj)
            else nodesIn(activeWindows(appOnly = true)).firstOrNull { it.field("focused") == "true" && it.field("editable") == "true" }?.id
            nodeId?.let { JvmtiActSpec("enter", it, explicitTarget = intoObj != null) }
        }
        else -> null
    }

    internal fun nodeCenter(nodeId: String): Pair<Int, Int>? {
        val node = nodes().firstOrNull { it.id == nodeId } ?: return null
        val b = (node.fields["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: return null
        if (b.size < 4 || b[2] <= b[0] || b[3] <= b[1]) return null
        val vp = visibleViewport()
        val clipped = intersectBounds(b, vp) ?: return null
        val winBounds = (node.window["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull }?.takeIf { it.size >= 4 }
        val finalBounds = if (winBounds != null) intersectBounds(clipped, winBounds) ?: return null else clipped
        return ((finalBounds[0] + finalBounds[2]) / 2) to ((finalBounds[1] + finalBounds[3]) / 2)
    }

    private fun settleWithJvmti(lastAction: JsonElement, started: Long): StateResult {
        val monitor = jvmtiMonitor!!
        if (controller?.hasPendingBlockedIntents() == true) {
            recordJvmtiTimings("helper", false, 0L, "blocked_intent", 0.0, 0, 0.0, false, true)
            return captureTreeAndFinish(lastAction, started, settled = true, canReuseScreenshot = lastScreenshot != null && !lastHasExternalSurface)
        }
        var earlyTriggered = false
        val r = monitor.awaitIdle(
            timeoutMs = frameTimeoutMs, renderFence = screenshots, maxFrames = maxFrames,
            minIdleWaitMs = minIdleWaitMs, includeTree = true,
            onRendered = { frames ->
                if (frames > 0 && screenshots && screenshotFormat == ScreenshotFormat.JPEG) {
                    earlyTriggered = true; helper.beginScreenshotJpeg(usePrefetch = false)
                }
            },
        ) ?: run {
            agentDisconnectedThisStep = true
            return settle(lastAction, started)
        }
        return finishJvmtiStep(
            action = lastAction, started = started,
            via = if (r.inProcess && r.state != null) "idle+tree" else "helper",
            inProcess = r.inProcess, settled = r.settled, signal = r.signal, waitMs = r.waitMs, frames = r.frames,
            renderFenceMs = r.renderFenceMs, buildMs = r.buildMs, resumed = r.resumed, hasExternalSurface = r.hasExternalSurface,
            freshState = r.state, exceptions = r.exceptions, earlyTriggered = earlyTriggered, checkBlockedIntent = true,
        )
    }

    private fun captureHelperTreeWithNullRetry(acted: Long, settleFallback: Boolean = false): Pair<JsonObject, JsonObject> {
        var response = helper.request("tree")
        var fresh = response.getValue("state").jsonObject
        if (fresh["package"] == null || fresh["package"] is JsonNull) {
            val deadline = System.nanoTime() + windowTimeoutMs * 1_000_000
            while ((fresh["package"] == null || fresh["package"] is JsonNull) && System.nanoTime() < deadline) {
                Thread.sleep(16)
                response = helper.request("tree")
                fresh = response.getValue("state").jsonObject
            }
            if (settleFallback && (fresh["package"] == null || fresh["package"] is JsonNull)) {
                response = helper.request("settle", "quietMs" to gapMs, "timeoutMs" to windowTimeoutMs)
                fresh = response.getValue("state").jsonObject
                record("settle", response, acted)
                return response to fresh
            }
        }
        record("tree", response, acted)
        return response to fresh
    }

    private fun settleUnarmedViaHelper(lastAction: JsonElement, started: Long): StateResult {
        val acted = System.nanoTime()
        val response = helper.request("settle", "quietMs" to gapMs, "timeoutMs" to windowTimeoutMs)
        record("settle", response, acted)
        lastTreeWasInProcess = false
        val captured = StateResult(
            response.getValue("state"),
            settled = response["stable"] == JsonPrimitive(true),
            timestampUs = helper.lastResponseTimestampUs,
        )
        return finish(lastAction, started, initial = false, captured = captured, usePrefetchJpeg = false)
    }

    private fun captureTreeAndFinish(
        lastAction: JsonElement,
        started: Long,
        settled: Boolean,
        canReuseScreenshot: Boolean = false,
        settleOnForeignOrNull: Boolean = false,
    ): StateResult {
        val acted = System.nanoTime()
        if (settleOnForeignOrNull) {
            val response = helper.request("tree")
            val fresh = response.getValue("state").jsonObject
            val pkg = fresh.str("package")
            if (pkg == null || pkg != packageName) {
                return settleUnarmedViaHelper(lastAction, started)
            }
            record("tree", response, acted)
            lastTreeWasInProcess = false
            if (StateAugmenter.canReuseScreenshot(canReuseScreenshot, state, fresh)) reuseLastScreenshot = true
            return finish(lastAction, started, false, StateResult(fresh, settled, timestampUs = helper.lastResponseTimestampUs), false)
        }
        val (_, fresh) = captureHelperTreeWithNullRetry(acted, settleFallback = false)
        lastTreeWasInProcess = false
        if (StateAugmenter.canReuseScreenshot(canReuseScreenshot, state, fresh)) reuseLastScreenshot = true
        // Screenshot capture begins inside finish() AFTER the null-package retry loop so tree & screenshot match.
        return finish(lastAction, started, false, StateResult(fresh, settled, timestampUs = helper.lastResponseTimestampUs), false)
    }

    private fun settle(lastAction: JsonElement, started: Long, initial: Boolean = false): StateResult {
        val acted = System.nanoTime()
        val prefetchJpeg = screenshots && screenshotFormat == ScreenshotFormat.JPEG
        val response = if (initial) {
            helper.request("settle", "quietMs" to quietMs, "timeoutMs" to settleTimeoutMs)
        } else {
            val hadBlocked = controller?.hasPendingBlockedIntents() == true
            awaitingHelperNext = controller != null && !hadBlocked
            try {
                val blockedNow = hadBlocked || controller?.hasPendingBlockedIntents() == true
                helper.request(
                    "next", "gapMs" to gapMs, "foreignGapMs" to foreignGapMs, "appPackage" to packageName,
                    "frameTimeoutMs" to frameTimeoutMs, "windowTimeoutMs" to windowTimeoutMs, "drainMaxMs" to drainMaxMs,
                    "prefetchJpeg" to prefetchJpeg, "blockedIntent" to if (blockedNow) true else null,
                )
            } finally {
                awaitingHelperNext = false
            }
        }
        record(if (initial) "settle" else "next", response, acted)
        lastTreeWasInProcess = false
        val captured = StateResult(
            response.getValue("state"),
            settled = response["stable"] == JsonPrimitive(true) ||
                response.str("signal") in setOf("frame", "activity", "window", "blocked_intent"),
            timestampUs = helper.lastResponseTimestampUs,
        )
        return finish(lastAction, started, initial, captured)
    }

    private fun resolveLauncherActivity(required: Boolean): String? {
        resolvedLauncherActivity?.let { return it }
        val resolved = runCatching {
            adb.shell("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName")
                .lines().map(String::trim).lastOrNull { it.startsWith("$packageName/") }
        }.getOrNull()
        if (resolved != null) resolvedLauncherActivity = resolved
        else if (required) error("$packageName has no launcher activity; is it installed?")
        return resolved
    }

    private fun autoGrantRuntimePermissions() {
        val dumpsys = runCatching { adb.shell("dumpsys package $packageName", timeoutSeconds = 10) }.getOrNull() ?: return
        val explicit = permissions.toSet()
        val toGrant = parseRequestedPermissions(dumpsys)
            .filter { it !in explicit && PERMISSION_NAME_RE.matches(it) }
        if (toGrant.isEmpty()) return
        val cmd = toGrant.joinToString("; ") { perm -> "pm grant $packageName $perm >/dev/null 2>&1 || true" }
        runCatching { adb.shell(cmd, timeoutSeconds = 15) }
    }

    private fun buildLaunchCommand(
        attachAgentArg: String?,
        activity: String?,
        uri: String?,
        extras: List<Pair<String, String>>,
    ): String = buildString {
        append("am start -W")
        if (attachAgentArg != null) append(' ').append(attachAgentArg)
        if (uri != null) {
            append(" -a android.intent.action.VIEW -d ").append(shellSingleQuote(uri))
            append(" -p ").append(shellSingleQuote(packageName))
        } else {
            append(" -n ").append(requireNotNull(activity))
        }
        for ((k, v) in extras) {
            append(" --es ").append(shellSingleQuote(k)).append(' ').append(shellSingleQuote(v))
        }
    }

    private fun appendPath(segment: String) {
        step["path"] = JsonPrimitive(listOfNotNull(step["path"]?.jsonPrimitive?.content, segment).joinToString("+"))
    }

    private fun recordJvmtiTimings(
        via: String, inProcess: Boolean, buildMs: Long, signal: String? = null, waitMs: Double? = null,
        frames: Int? = null, renderFenceMs: Double? = null, earlyTriggered: Boolean? = null, appendJvmtiPath: Boolean = false,
    ) {
        if (timingLog == null) return
        step["jvmti.via"] = JsonPrimitive(via); step["jvmti.inProcess"] = JsonPrimitive(inProcess); step["jvmti.buildMs"] = JsonPrimitive(buildMs)
        signal?.let { step["jvmti.signal"] = JsonPrimitive(it) }
        waitMs?.let { step["jvmti.waitMs"] = JsonPrimitive(it) }
        frames?.let { step["jvmti.frames"] = JsonPrimitive(it) }
        renderFenceMs?.let { step["jvmti.renderFenceMs"] = JsonPrimitive(it) }
        earlyTriggered?.let { step["ss.earlyTrigger"] = JsonPrimitive(it) }
        if (appendJvmtiPath) appendPath("jvmti")
    }

    private fun record(what: String, response: JsonObject, sent: Long) {
        if (timingLog == null) return
        for ((k, v) in response) if (k != "state" && k != "ok" && v is JsonPrimitive) step["$what.$k"] = v
        step["$what.requestMs"] = JsonPrimitive((System.nanoTime() - sent) / 1e6)
        step["$what.bytes"] = JsonPrimitive(helper.lastResponseBytes)
        step["$what.parseMs"] = JsonPrimitive(helper.lastParseMs)
        appendPath(what)
    }

    private fun finish(
        lastAction: JsonElement, started: Long, initial: Boolean, captured: StateResult, usePrefetchJpeg: Boolean = true,
    ): StateResult {
        lastStepUsedHelperPrefetch = usePrefetchJpeg
        if (screenshots && screenshotFormat == ScreenshotFormat.JPEG && !reuseLastScreenshot) helper.beginScreenshotJpeg(usePrefetchJpeg)
        val fresh = captured.state.jsonObject
        val previousPackage = state?.str("package")
        state = fresh
        lastSettled = captured.settled

        // Track target PID across steps to keep OsOracle logcat filtered and detect silent LMKD/SIGKILL restarts.
        val observedPid = when {
            jvmtiMonitor?.isConnected == true -> jvmtiMonitor.currentPid
            oracle != null && fresh.str("package") == packageName -> adb.resolvePid(packageName)
            else -> null
        }
        if (observedPid != null) {
            if (!initial && lastTargetPid != null && observedPid != lastTargetPid) {
                pidChangedThisStep = true
            }
            lastTargetPid = observedPid
            oracle?.updateTargetPids(setOf(observedPid))
        }

        // Drain JVMTI uncaught exceptions on start() and non-JVMTI steps whenever connected.
        if (!drainedJvmtiExceptionsThisStep && jvmtiMonitor?.isConnected == true) {
            pendingExceptions.addAll(jvmtiMonitor.drainExceptions())
            drainedJvmtiExceptionsThisStep = true
        }

        val augmented = StateAugmenter.drainAndAugment(
            fresh = fresh,
            lastAction = lastAction,
            initial = initial,
            previousPackage = previousPackage,
            packageName = packageName,
            allowlist = activityControllerAllowlist,
            agentDisconnectedThisStep = agentDisconnectedThisStep,
            pidChangedThisStep = pidChangedThisStep,
            exceptions = pendingExceptions.toList(),
            controller = controller,
            oracle = oracle,
            httpProxy = httpProxy,
        )
        pendingExceptions.clear()

        if (timingLog != null) {
            step["ss.reused"] = JsonPrimitive(reuseLastScreenshot)
            timingLog.appendText(
                JsonObject(step + mapOf("initial" to JsonPrimitive(initial), "totalMs" to JsonPrimitive((System.nanoTime() - started) / 1e6))).toString() + "\n",
            )
        }
        step.clear()
        lastTimestampUs = maxOf(lastTimestampUs, captured.timestampUs)
        return captured.copy(state = augmented, timestampUs = lastTimestampUs)
    }

    private fun waitUntil(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching(condition).getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(500)
        }
    }

    private fun log(message: String) = System.err.println("[$name] $message")

    companion object {
        private val selectorKeys = setOf("resourceId", "text", "desc", "label", "class")
        private val NON_FALLBACK_REASONS = setOf(
            "unfocused", "root_detached", "not_resumed", "no_visible_windows",
            "stale_node", "not_in_cache", "obscured by ime",
        )
        private val PERMISSION_NAME_RE = Regex("""^[A-Za-z0-9._]+$""")
        private val PERM_ENTRY_RE = Regex("""^([A-Za-z0-9._]+)(?::\s*(.*))?$""")

        /**
         * Extracts candidate runtime permissions from `dumpsys package <pkg>` output,
         * excluding install-time permissions already marked `granted=true`.
         */
        internal fun parseRequestedPermissions(dumpsysOutput: String): List<String> {
            var section = ""
            var sectionIndent = -1
            val requested = LinkedHashSet<String>()
            val runtime = LinkedHashSet<String>()
            val grantedInstall = HashSet<String>()

            for (raw in dumpsysOutput.lineSequence()) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val indent = raw.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                if (section.isNotEmpty() && indent <= sectionIndent) {
                    section = ""; sectionIndent = -1
                }
                when (trimmed) {
                    "requested permissions:" -> { section = "requested"; sectionIndent = indent; continue }
                    "install permissions:" -> { section = "install"; sectionIndent = indent; continue }
                    "runtime permissions:" -> { section = "runtime"; sectionIndent = indent; continue }
                }
                if (section.isEmpty()) continue
                val m = PERM_ENTRY_RE.matchEntire(trimmed) ?: continue
                val perm = m.groupValues[1]
                val details = m.groupValues[2]
                if (!perm.contains('.')) continue
                when (section) {
                    "requested" -> requested.add(perm)
                    "runtime" -> runtime.add(perm)
                    "install" -> if ("granted=true" in details) grantedInstall.add(perm)
                }
            }
            return (runtime + requested).filterNot { it in grantedInstall }
        }
    }
}

fun main(args: Array<String>) = runAndroidDriverMain(args)
