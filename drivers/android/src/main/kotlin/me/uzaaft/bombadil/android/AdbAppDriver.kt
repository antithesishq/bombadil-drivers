package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.uzaaft.bombadil.BombadilDriver
import me.uzaaft.bombadil.CoverageDelta
import me.uzaaft.bombadil.ScreenshotBlob
import me.uzaaft.bombadil.StateResult
import java.io.File

/**
 * Drives an installed Android app over adb, through the on-device helper
 * ([AndroidHelper]): the state is the focused window and the accessibility
 * tree of every interactive window, and actions are accessibility actions on
 * nodes (falling back to injected touches), text input, swipes and global
 * actions.
 *
 * Each session clears the app's data and launches it fresh (or restores a
 * warm emulator VM snapshot). The first state is reported once two trees in a
 * row agree; after each action, the state is reported best effort once the app
 * has responded, even if it is still animating.
 *
 * With an agent ([AppAgent]), the agent reads and drives the app from inside
 * its process while the app's windows are in front; the helper takes over when
 * the app starts or finishes an activity, or something else is in front.
 *
 * Actions, externally tagged:
 * - `{"Tap": selector}` / `{"Tap": {"x": x, "y": y}}`
 * - `{"LongPress": selector}`
 * - `{"TypeText": {"text": "...", "into": selector}}`
 * - `{"Scroll": {"direction": "up"|"down"|"left"|"right", ...selector, "percent": 1..100}}`
 * - `{"Swipe": {"from": [x, y], "to": [x, y]}}`
 * - `"Back"`, `"Home"`, `"Enter"`
 *
 * An action on a node that isn't there leaves the app alone, since replayed or
 * shrunk traces may refer to nodes that are gone.
 */
class AdbAppDriver(
    private val adb: Adb,
    private val packageName: String,
    /** Installed at the start of each session if given. */
    private val apk: String? = null,
    /** Permissions granted before launching, so their prompts don't block the app. */
    private val permissions: List<String> = emptyList(),
    /** Initial session settle quiet window and timeout (ms). */
    private val quietMs: Long = 200,
    private val settleTimeoutMs: Long = 10_000,
    /** Post-action quiet gap (ms; two refresh periods at 60Hz) for frames/events. */
    private val gapMs: Long = 33,
    /** Post-action quiet gap (ms) after Back/Home in a foreign app. */
    private val foreignGapMs: Long = 250,
    /** Fallback timeout (ms) when no frame or window change follows an action. */
    private val frameTimeoutMs: Long = 500,
    /** Fallback cap (ms) for a window change that never goes quiet. */
    private val windowTimeoutMs: Long = 1_000,
    /** Fallback timeout (ms) awaiting a new top activity's window. */
    private val activityTimeoutMs: Long = 3_000,
    /** Fallback cap (ms) for continuous animations that never stop presenting frames. */
    private val drainMaxMs: Long = 2_000,
    /** Optional in-process agent APK (`android-agent/package.sh`). */
    agentApk: File? = null,
    /** Cap (ms) the in-process agent waits before reporting an endlessly animating app. */
    private val agentCapMs: Long = 2_000,
    /** Allow launching other apps' activities instead of blocking and recording them in `blockedIntents`. */
    allowExternalActivities: Boolean = false,
    /** Run Compose frames on the agent's virtual clock while settling (requires [agentApk]). */
    virtualFrameClock: Boolean = false,
    /** Capture and send a screenshot with every state. */
    private val screenshots: Boolean = true,
    /** Screenshot encoding format: [ScreenshotFormat.JPEG] (default) or [ScreenshotFormat.PNG]. */
    private val screenshotFormat: ScreenshotFormat = ScreenshotFormat.JPEG,
    /** Optional file to append per-step timings to, as JSON lines. */
    private val timingLog: File? = null,
    override val stallTimeoutMs: Long? = 120_000,
    /** Run the UID 2000 `IActivityController` daemon for intent containment and synchronous crash/ANR reporting. */
    useActivityController: Boolean = !allowExternalActivities && !ActivityController.isDisabledByEnv(),
    /** Packages allowed to start activities when [useActivityController] is enabled. */
    private val activityControllerAllowlist: List<String> = ActivityController.DEFAULT_ALLOWLIST,
    /** Collect OS oracles (`logcat` stream + on-demand `exit-info` / `dropbox`). */
    useOsOracle: Boolean = true,
    /** Provider for `bombadil-controller.dex` bytes (overridable in tests). */
    controllerDexProvider: () -> ByteArray? = ActivityController::loadBundledDex,
    /** Enable Dual GPU Debug Layers (`libGLES_bombadil.so` + `libVkLayer_bombadil.so`) for debuggable APKs. */
    useGpuLayer: Boolean = !GpuFrameMonitor.isDisabledByEnv(),
    /** Maximum consecutive frames before capping settling (`SETTLE_FRAMES_MAX`, default 3). */
    private val gpuMaxFrames: Int = GpuFrameMonitor.maxFramesFromEnv(),
    /** Enable minimal framework-independent JVMTI agent for debuggable APKs in black-box mode. */
    useJvmti: Boolean = !JvmtiMonitor.isDisabledByEnv(),
    /** Providers for bundled JVMTI `.so` and `.dex` bytes (overridable in tests). */
    jvmtiSoProvider: (abi: String) -> ByteArray? = JvmtiMonitor::loadBundledSo,
    jvmtiDexProvider: () -> ByteArray? = JvmtiMonitor::loadBundledDex,
    /** Optional Android Emulator VM snapshot name (`--snapshot` / `BOMBADIL_ANDROID_SNAPSHOT`). */
    private val snapshotName: String? = EmulatorSnapshots.snapshotFromEnv(),
    /** Force saving (overwriting) [snapshotName] after a clean cold launch (`--save-snapshot`). */
    private val saveSnapshot: Boolean = EmulatorSnapshots.isSaveSnapshotEnv(),
    /** Enable opt-in HTTP/HTTPS proxy oracle (`--http-proxy` / `BOMBADIL_ANDROID_HTTP_PROXY=1`). */
    useHttpProxy: Boolean = AndroidDriverConfig.isTruthyEnv(System.getenv(AndroidDriverConfig.HTTP_PROXY_ENV)),
    /** Enable opt-in root transparent HTTPS MITM via Conscrypt APEX CA + `iptables` (`--mitm-root`). */
    mitmRoot: Boolean = AndroidDriverConfig.isTruthyEnv(System.getenv(AndroidDriverConfig.MITM_ROOT_ENV)),
    /** Hostnames allowed through the HTTP proxy (`--allowed-hosts`). */
    allowedHosts: Set<String> = HttpProxyOracle.parseHosts(System.getenv(AndroidDriverConfig.ALLOWED_HOSTS_ENV)),
    /** Hostnames blocked by the HTTP proxy (`--blocked-hosts`). */
    blockedHosts: Set<String> = HttpProxyOracle.parseHosts(System.getenv(AndroidDriverConfig.BLOCKED_HOSTS_ENV)),
    /** Upstream HTTP/HTTPS timeout in milliseconds for the proxy oracle (default 30s). */
    httpUpstreamTimeoutMs: Long = HttpProxyOracle.parseUpstreamTimeoutMs(System.getenv(HttpProxyOracle.UPSTREAM_TIMEOUT_ENV)),
    /** Opt-in JVMTI one-shot method-entry breakpoint coverage (`--jvmti-coverage`, default `false`). */
    private val jvmtiCoverage: Boolean = JvmtiMonitor.isCoverageEnabledByEnv(),
) : BombadilDriver {
    override val name = "android-adb ($packageName on ${adb.serial})"

    private val helper = AndroidHelper(adb)
    private val agent = agentApk?.let {
        AppAgent(adb, it, packageName, allowExternalActivities, virtualFrameClock, renderFence = screenshots)
    }

    @Volatile private var awaitingHelperNext = false
    private var agentDisconnectedThisStep = false

    private val snapshots = EmulatorSnapshots(adb, log = ::log)

    private val httpProxy = if (useHttpProxy || mitmRoot || allowedHosts.isNotEmpty() || blockedHosts.isNotEmpty()) {
        HttpProxyOracle(
            adb = adb,
            packageName = packageName,
            enabled = true,
            mitmRoot = mitmRoot,
            allowedHosts = allowedHosts,
            blockedHosts = blockedHosts,
            upstreamTimeoutMs = httpUpstreamTimeoutMs,
            log = ::log,
        )
    } else {
        null
    }

    private val jvmtiMonitor = if (useJvmti && agentApk == null) {
        JvmtiMonitor(
            adb = adb,
            packageName = packageName,
            coverageEnabled = jvmtiCoverage,
            soProvider = jvmtiSoProvider,
            dexProvider = jvmtiDexProvider,
        )
    } else {
        null
    }

    private val gpuMonitor = if (useGpuLayer && agentApk == null) {
        GpuFrameMonitor(adb, packageName)
    } else {
        null
    }

    private val controller = if (useActivityController) {
        ActivityController(
            adb = adb,
            packageName = packageName,
            allowlist = activityControllerAllowlist,
            onBlockedIntent = {
                gpuMonitor?.interrupt()
                if (awaitingHelperNext) helper.wake()
            },
            dexProvider = controllerDexProvider,
        )
    } else {
        null
    }

    private val oracle = if (useOsOracle) OsOracle(adb, packageName) else null

    /** Whether the last state came from the agent, so its node ids belong to the agent. */
    private var inAgent = false
    private var lastTop: String? = null
    private val step = LinkedHashMap<String, JsonElement>()
    private val blockedIntents = ArrayList<JsonElement>()
    private val pendingExceptions = ArrayList<JsonElement>()
    private var pendingJvmtiCoverage: CoverageDelta? = null
    private var state: JsonObject? = null
    private var lastSettled = true
    private var lastScreenshot: ScreenshotBlob? = null
    private var reuseLastScreenshot = false
    private var lastHasExternalSurface = false
    private var lastStepUsedHelperPrefetch = false
    private var lastTreeWasInProcess = false
    private var lastTimestampUs = Long.MIN_VALUE

    override fun start(): StateResult {
        lastTimestampUs = Long.MIN_VALUE
        lastScreenshot = null
        reuseLastScreenshot = false
        lastHasExternalSurface = false
        lastStepUsedHelperPrefetch = false
        lastTreeWasInProcess = false
        step.clear()
        pendingJvmtiCoverage = null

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
        if (apk != null) adb.run("install", "-r", "-g", apk, timeoutSeconds = 120)
        adb.shell("am force-stop $packageName")
        adb.shell("pm clear $packageName").let { check("Success" in it) { "pm clear failed: $it" } }
        for (permission in permissions) adb.shell("pm grant $packageName $permission")
        // Best-effort OS background-throttling disable.
        runCatching {
            adb.shell(
                "dumpsys deviceidle whitelist +$packageName >/dev/null 2>&1 || true; " +
                    "am set-standby-bucket $packageName active >/dev/null 2>&1 || true; " +
                    "cmd power set-fixed-performance-mode-enabled true >/dev/null 2>&1 || true",
                timeoutSeconds = 5,
            )
        }
        val activity = adb.shell("cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $packageName")
            .lines().map { it.trim() }.lastOrNull { it.startsWith("$packageName/") }
            ?: error("$packageName has no launcher activity; is it installed?")
        // Start HTTP/HTTPS proxy before helper.connect() so any `adb root` restart of
        // `adbd` (for --mitm-root) happens before helper's `adb forward` socket opens.
        httpProxy?.start()
        helper.connect()
        // Stage JVMTI (debuggable APKs only) after helper installation and before app launch;
        // only prepare GPU debug layers when JVMTI is disabled/unavailable to avoid dual native hooks.
        val attachAgentArg = jvmtiMonitor?.prepare()
        if (attachAgentArg == null) {
            gpuMonitor?.prepare()
        }
        // Start OS oracle and IActivityController after force-stop/pm-clear and before launch.
        oracle?.start()
        controller?.start()
        agent?.let {
            it.install()
            it.start()
        }
        val started = System.nanoTime()
        val launchCmd = if (attachAgentArg != null) "am start -W $attachAgentArg -n $activity" else "am start -W -n $activity"
        adb.shell(launchCmd)
        val initial = settle(JsonNull, started, initial = true)
        val jvmtiConnected = jvmtiMonitor?.connect() == true
        if (attachAgentArg == null) {
            gpuMonitor?.connect()
        }
        var initialResult = initial
        if (jvmtiConnected) {
            // Prime JvmtiHelper's in-process nodeCache so the first action can execute via single-RTT `act`.
            val primed = jvmtiMonitor?.tree()
            if (primed != null) {
                lastHasExternalSurface = primed.hasExternalSurface
                if (primed.inProcess && primed.state != null) {
                    state = primed.state
                    lastTreeWasInProcess = true
                    initialResult = initialResult.copy(
                        state = StateAugmenter.preserveOracleFields(primed.state, initialResult.state.jsonObject),
                    )
                }
            }
        }
        if (jvmtiCoverage && jvmtiConnected) {
            val initCov = jvmtiMonitor?.drainCoverage()
            if (initCov != null && !initCov.isEmpty) {
                initialResult = initialResult.copy(coverage = initCov)
            }
        }
        if (snap != null && snapshots.supported) {
            snapshots.save(snap)?.let { saveMs -> log("saved emulator snapshot '$snap' in ${saveMs}ms") }
        }
        return initialResult
    }

    private fun restoreFromSnapshot(snap: String): StateResult? {
        controller?.close()
        oracle?.close()
        helper.close()
        agent?.close()
        jvmtiMonitor?.close()
        gpuMonitor?.close()
        httpProxy?.close()

        val loadMs = snapshots.load(snap) ?: return null
        log("restored emulator snapshot '$snap' in ${loadMs}ms")
        if (timingLog != null) {
            step["snapshot.loadMs"] = JsonPrimitive(loadMs)
            step["snapshot.restored"] = JsonPrimitive(true)
        }
        val started = System.nanoTime()
        // Start proxy before helper.connect() so `adb root` cannot sever helper's socket.
        httpProxy?.start()
        helper.connect()
        oracle?.start()
        controller?.start()
        // Reconnect directly to already-listening sockets inside the restored process without
        // running prepare() (which would rewrite mapped code_cache/ files on disk).
        val jvmtiConnected = jvmtiMonitor?.connect(timeoutMs = 300, requirePrepared = false) == true
        if (!jvmtiConnected) {
            gpuMonitor?.connect(timeoutMs = 300, requirePrepared = false)
        }
        if (jvmtiCoverage && jvmtiConnected) {
            pendingJvmtiCoverage = jvmtiMonitor?.drainCoverage()
        }
        val acted = System.nanoTime()
        val primed = if (jvmtiConnected) jvmtiMonitor?.tree() else null
        val captured = if (primed != null && primed.inProcess && primed.state != null) {
            lastHasExternalSurface = primed.hasExternalSurface
            lastTreeWasInProcess = true
            recordJvmtiTimings(via = "tree", inProcess = true, buildMs = primed.buildMs, appendJvmtiPath = true)
            inAgent = false
            StateResult(
                state = primed.state,
                settled = true,
                timestampUs = jvmtiMonitor!!.lastResponseTimestampUs,
            )
        } else {
            val response = helper.request("tree")
            record("tree", response, helper, acted)
            inAgent = false
            StateResult(
                state = response.getValue("state"),
                settled = true,
                timestampUs = helper.lastResponseTimestampUs,
            )
        }
        return finish(JsonNull, started, initial = true, captured = captured, usePrefetchJpeg = false)
    }

    override fun apply(action: JsonElement): StateResult {
        val started = System.nanoTime()
        step.clear()
        reuseLastScreenshot = false
        agentDisconnectedThisStep = false
        controller?.ensureAlive()
        jvmtiMonitor?.ensureConnected()
        gpuMonitor?.ensureConnected()
        val (tag, args) = when (action) {
            is JsonPrimitive -> action.content to JsonObject(emptyMap())
            is JsonObject -> action.entries.single().let { it.key to it.value.jsonObject }
            else -> error("not an action: $action")
        }
        // Act through the in-process agent when the app's own windows are in front; otherwise through the helper.
        val agent = agent?.takeIf { inAgent && it.connected }
        val target: DeviceSocket = agent ?: helper
        val via = if (agent != null) "agent" else "helper"
        val inAppBefore = state?.get("package")?.jsonPrimitive?.contentOrNull == packageName
        var useJvmtiSettle = agent == null && tag != "Home" && inAppBefore && jvmtiMonitor?.isConnected == true
        val gpuSeqBefore = if (agent == null && tag != "Home" && inAppBefore && gpuMonitor?.isConnected == true) {
            gpuMonitor.currentSeq()
        } else {
            null
        }

        // Single-RTT in-process `act + settle + tree` via JVMTI when the last state came from InProcessTree.
        var fallbackTapPoint: Pair<Int, Int>? = null
        var fallbackScrollSwipe = false
        if (useJvmtiSettle && lastTreeWasInProcess) {
            when (val outcome = trySingleRttJvmtiAct(action, tag, args, started)) {
                is SingleRttOutcome.Handled -> return outcome.result
                is SingleRttOutcome.Fallback -> {
                    fallbackTapPoint = outcome.tapPoint
                    fallbackScrollSwipe = outcome.scrollSwipe
                    useJvmtiSettle = outcome.useJvmtiSettle
                }
            }
        }

        val armArg = "arm" to if (useJvmtiSettle) false else null
        val capMs = "capMs" to agentCapMs
        val result: JsonObject? = attempt(via) {
            when (tag) {
                "Tap" -> (fallbackTapPoint ?: point(args))?.let { (x, y) -> target.request("tap", "x" to x, "y" to y, capMs, armArg) }
                    ?: target(args)?.let { target.request("click", "node" to it, capMs, armArg) }
                "LongPress" -> target(args)?.let { target.request("longClick", "node" to it, capMs, armArg) }
                "TypeText" -> {
                    val into = args["into"]?.jsonObject?.let { target(it) ?: return@attempt null }
                    target.request("setText", "node" to into, "text" to args.string("text"), capMs, armArg)
                }
                "Scroll" -> scroll(args, target, armArg, forceSwipe = fallbackScrollSwipe)
                "Swipe" -> {
                    val (x1, y1) = args.getValue("from").jsonArray.map { it.jsonPrimitive.int }
                    val (x2, y2) = args.getValue("to").jsonArray.map { it.jsonPrimitive.int }
                    target.request("swipe", "x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to 300, capMs, armArg)
                }
                // Synchronous KEYCODE_BACK via InputDispatcher avoids the ~50ms async GLOBAL_ACTION_BACK delay.
                "Back" -> target.request("key", "code" to 4, capMs, armArg)
                "Home" -> helper.request("global", "action" to "home")
                "Enter" -> target.request("key", "code" to 66, capMs, armArg)
                else -> error("unknown action `$tag`")
            }
        }
        if (result != null && result["done"] == JsonPrimitive(false)) {
            log("$action not done: ${result["reason"]?.jsonPrimitive?.content}")
        }
        val notApplied = when {
            result == null && (agent == null || agent.connected) -> "action target not found"
            result?.get("done") == JsonPrimitive(false) -> result["reason"]?.jsonPrimitive?.contentOrNull ?: "action refused"
            else -> null
        }
        val currentState = state
        if (notApplied != null && currentState != null && (agent == null || (result == null && agent.connected))) {
            if (lastSettled && (notApplied == "at the end" || result == null)) {
                reuseLastScreenshot = lastScreenshot != null
                return finish(
                    action,
                    started,
                    initial = false,
                    captured = StateResult(currentState, settled = true, notApplied = notApplied),
                )
            }
            if (agent == null) {
                return finishNotAppliedTree(action, started, notApplied, usePrefetchJpeg = true)
            }
        }
        val fresh = when {
            agent == null && useJvmtiSettle -> settleWithJvmti(action, started, gpuSeqBefore)
            agent == null && gpuSeqBefore != null -> settleWithGpu(action, started, gpuSeqBefore)
            agent == null || tag == "Home" -> settle(action, started, fromTop = if (agent != null) lastTop else null)
            else -> settleAfterAgent(action, started, result)
        }
        return fresh.copy(notApplied = notApplied)
    }

    private sealed interface SingleRttOutcome {
        data class Handled(val result: StateResult) : SingleRttOutcome
        data class Fallback(
            val tapPoint: Pair<Int, Int>?,
            val scrollSwipe: Boolean,
            val useJvmtiSettle: Boolean,
        ) : SingleRttOutcome
    }

    private fun trySingleRttJvmtiAct(
        action: JsonElement,
        tag: String,
        args: JsonObject,
        started: Long,
    ): SingleRttOutcome {
        val actSpec = resolveJvmtiActSpec(tag, args)
            ?: return SingleRttOutcome.Fallback(null, false, useJvmtiSettle = true)
        var earlyTriggered = false
        val actResult = jvmtiMonitor!!.act(
            action = actSpec.action,
            node = actSpec.node,
            text = actSpec.text,
            direction = actSpec.direction,
            timeoutMs = frameTimeoutMs,
            renderFence = screenshots,
            maxFrames = gpuMaxFrames,
            onRendered = { frames ->
                if (frames > 0 && screenshots && screenshotFormat == ScreenshotFormat.JPEG) {
                    earlyTriggered = true
                    helper.beginScreenshotJpeg(usePrefetch = false)
                }
            },
        )
        return when {
            actResult == null -> {
                agentDisconnectedThisStep = true
                SingleRttOutcome.Fallback(
                    tapPoint = if (lastTreeWasInProcess && actSpec.action == "click") nodeCenter(actSpec.node) else null,
                    scrollSwipe = lastTreeWasInProcess && actSpec.action == "scroll",
                    useJvmtiSettle = false,
                )
            }
            actResult.fallback || actResult.fallbackTap -> SingleRttOutcome.Fallback(
                tapPoint = if ((actResult.fallbackTap || lastTreeWasInProcess) && actSpec.action == "click") {
                    nodeCenter(actSpec.node)
                } else {
                    null
                },
                scrollSwipe = lastTreeWasInProcess && actSpec.action == "scroll",
                useJvmtiSettle = jvmtiMonitor.isConnected,
            )
            !actResult.done -> {
                val notApplied = actResult.reason ?: "action refused"
                recordJvmtiTimings(via = "act", inProcess = actResult.inProcess, buildMs = actResult.buildMs, earlyTriggered = earlyTriggered)
                val currentState = state
                val result = if (lastSettled && notApplied == "at the end" && currentState != null) {
                    reuseLastScreenshot = !earlyTriggered && lastScreenshot != null
                    finish(
                        action,
                        started,
                        initial = false,
                        captured = StateResult(currentState, settled = true, notApplied = notApplied),
                        usePrefetchJpeg = false,
                    )
                } else {
                    finishNotAppliedTree(action, started, notApplied, usePrefetchJpeg = false)
                }
                SingleRttOutcome.Handled(result)
            }
            else -> {
                pendingExceptions.addAll(actResult.exceptions)
                pendingJvmtiCoverage = actResult.coverage
                lastHasExternalSurface = actResult.hasExternalSurface
                val hadBlocked = controller?.hasPendingBlockedIntents() == true
                val settled = if (hadBlocked) true else actResult.settled
                val canReuseScreenshot = StateAugmenter.isJvmtiScreenshotReusable(
                    earlyTriggered = earlyTriggered,
                    hasLastScreenshot = lastScreenshot != null,
                    frames = actResult.frames,
                    signal = actResult.signal,
                    hadBlockedIntent = hadBlocked,
                    resumed = actResult.resumed,
                    hasExternalSurface = actResult.hasExternalSurface,
                )
                recordJvmtiTimings(
                    via = if (actResult.inProcess && actResult.state != null) "act" else "helper",
                    inProcess = actResult.inProcess,
                    buildMs = actResult.buildMs,
                    signal = if (hadBlocked) "blocked_intent" else actResult.signal,
                    waitMs = actResult.waitMs,
                    frames = actResult.frames,
                    renderFenceMs = actResult.renderFenceMs,
                    earlyTriggered = earlyTriggered,
                    appendJvmtiPath = true,
                )
                val result = if (actResult.inProcess && actResult.state != null) {
                    finishInProcessJvmtiState(
                        lastAction = action,
                        started = started,
                        settled = settled,
                        fresh = actResult.state,
                        timestampUs = jvmtiMonitor.lastResponseTimestampUs,
                        canReuseScreenshot = canReuseScreenshot,
                    )
                } else {
                    captureTreeAndFinish(action, started, settled, canReuseScreenshot = canReuseScreenshot)
                }
                SingleRttOutcome.Handled(result)
            }
        }
    }

    private fun finishNotAppliedTree(
        action: JsonElement,
        started: Long,
        notApplied: String,
        usePrefetchJpeg: Boolean,
    ): StateResult {
        val acted = System.nanoTime()
        val response = helper.request("tree")
        record("tree", response, helper, acted)
        inAgent = false
        return finish(
            action,
            started,
            initial = false,
            captured = StateResult(
                response.getValue("state"),
                settled = lastSettled,
                notApplied = notApplied,
                timestampUs = helper.lastResponseTimestampUs,
            ),
            usePrefetchJpeg = usePrefetchJpeg,
        )
    }

    override fun screenshot(): ScreenshotBlob? {
        if (!screenshots) return null
        if (reuseLastScreenshot) {
            reuseLastScreenshot = false
            lastScreenshot?.let { return it }
        }
        val blob = if (screenshotFormat == ScreenshotFormat.JPEG) {
            helper.screenshotJpeg(usePrefetch = lastStepUsedHelperPrefetch)?.let { ScreenshotBlob(ScreenshotFormat.JPEG.mediaType, it) }
                ?: screenshotPng()?.let { ScreenshotBlob(ScreenshotFormat.PNG.mediaType, it) }
        } else {
            screenshotPng()?.let { ScreenshotBlob(ScreenshotFormat.PNG.mediaType, it) }
        }
        lastScreenshot = blob
        return blob
    }

    override fun screenshotPng(): ByteArray? {
        if (!screenshots) return null
        return helper.screenshotPng()
            ?: adb.screencap(consume = ::screencapPng)
            ?: adb.screencap(png = true) { it.readBytes() }
    }

    override fun cancel() {
        helper.cancel()
        agent?.cancel()
        controller?.cancel()
        oracle?.cancel()
        jvmtiMonitor?.cancel()
        gpuMonitor?.cancel()
        adb.cancel()
    }

    override fun stop() {
        controller?.close()
        oracle?.close()
        helper.close()
        agent?.close()
        adb.resume()
        jvmtiMonitor?.close()
        gpuMonitor?.close()
        httpProxy?.close()
        runCatching { adb.shell("am force-stop $packageName", timeoutSeconds = 3) }
    }

    private fun scroll(
        args: JsonObject,
        target: DeviceSocket,
        armArg: Pair<String, Any?>,
        forceSwipe: Boolean = false,
    ): JsonObject? {
        val direction = args.string("direction") ?: "down"
        val id = args["node"]?.jsonPrimitive?.content
        val node = when {
            id != null -> nodes().firstOrNull { it.id == id } ?: return null.also { log("no node $id; skipping") }
            args.keys.any { it in selectorKeys } -> select(args) ?: return null
            else -> largestScrollable()
        }
        val percent = args["percent"]?.jsonPrimitive?.intOrNull
        if (node != null && percent == null && !forceSwipe) {
            return target.request("scroll", "node" to node.id, "direction" to direction, "capMs" to agentCapMs, armArg)
        }
        val area = node?.bounds ?: screenBounds()
        val share = (percent ?: 50).coerceIn(1, 100) / 100.0
        // Keep clear of the area's edges, where system gestures and bars live.
        val left = area[0] + (area[2] - area[0]) / 10
        val right = area[2] - (area[2] - area[0]) / 10
        val top = area[1] + (area[3] - area[1]) / 10
        val bottom = area[3] - (area[3] - area[1]) / 10
        val dx = ((right - left) * share).toInt()
        val dy = ((bottom - top) * share).toInt()
        val (cx, cy) = (area[0] + area[2]) / 2 to (area[1] + area[3]) / 2
        // Content moves with the finger, so scrolling down drags upwards.
        val (from, to) = when (direction) {
            "down" -> (cx to bottom) to (cx to bottom - dy)
            "up" -> (cx to top) to (cx to top + dy)
            "right" -> (right to cy) to (right - dx to cy)
            "left" -> (left to cy) to (left + dx to cy)
            else -> error("unknown scroll direction in $args")
        }
        return target.request(
            "swipe", "x1" to from.first, "y1" to from.second, "x2" to to.first, "y2" to to.second, "durationMs" to 400,
            "capMs" to agentCapMs, armArg,
        )
    }

    /** A node in the last state, flattened. */
    data class Node(
        val id: String,
        val window: JsonObject,
        val fields: JsonObject,
    ) {
        val bounds get() = fields.getValue("bounds").jsonArray.map { it.jsonPrimitive.int }
        fun field(key: String) = fields[key]?.jsonPrimitive?.content
    }

    /** Every node of the last state, depth first, windows from top to bottom. */
    fun nodes(): Sequence<Node> = sequence {
        for (window in state?.get("windows")?.jsonArray.orEmpty().map { it.jsonObject }) {
            suspend fun SequenceScope<Node>.walk(nodes: JsonArray) {
                for (node in nodes.map { it.jsonObject }) {
                    yield(Node(node.getValue("id").jsonPrimitive.content, window, node))
                    walk(node.getValue("children").jsonArray)
                }
            }
            walk(window.getValue("nodes").jsonArray)
        }
    }

    private fun largestScrollable() = nodes()
        .filter { it.window["type"]?.jsonPrimitive?.content == "application" && it.field("scrollable") == "true" }
        .maxByOrNull { val (l, t, r, b) = it.bounds; (r - l).toLong() * (b - t) }

    private fun screenBounds(): List<Int> =
        state?.get("windows")?.jsonArray?.map { w -> w.jsonObject.getValue("bounds").jsonArray.map { it.jsonPrimitive.int } }
            ?.reduceOrNull { a, b -> listOf(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[2], b[2]), maxOf(a[3], b[3])) }
            ?: listOf(0, 0, 1080, 2400)

    private fun point(args: JsonObject): Pair<Int, Int>? {
        val x = args["x"]?.jsonPrimitive?.intOrNull
        val y = args["y"]?.jsonPrimitive?.intOrNull
        return if (x != null && y != null) x to y else null
    }

    /** The id of the node [selector] picks: its `node` id, or what [select] finds. */
    private fun target(selector: JsonObject): String? =
        selector["node"]?.jsonPrimitive?.content ?: select(selector)?.id

    /**
     * The node in the last state whose `resourceId`, `text`, `desc`,
     * `label` and `class` equal those given (all optional), taking the
     * `index`th match (default 0) in depth-first order.
     */
    fun select(selector: JsonObject): Node? {
        val wanted = selector.filterKeys { it in selectorKeys }.mapValues { it.value.jsonPrimitive.content }
        val matches = nodes().filter { node -> wanted.all { (key, value) -> node.field(key) == value } }
        val node = matches.elementAtOrNull(selector["index"]?.jsonPrimitive?.intOrNull ?: 0)
        if (node == null) log("no node matches $selector; skipping")
        return node
    }

    private data class JvmtiActSpec(
        val action: String,
        val node: String,
        val text: String? = null,
        val direction: String? = null,
    )

    private fun resolveJvmtiActSpec(tag: String, args: JsonObject): JvmtiActSpec? {
        return when (tag) {
            "Tap" -> if (point(args) != null) null else target(args)?.let { JvmtiActSpec("click", it) }
            "LongPress" -> target(args)?.let { JvmtiActSpec("longClick", it) }
            "TypeText" -> {
                val intoObj = args["into"] as? JsonObject ?: return null
                val nodeId = target(intoObj) ?: return null
                JvmtiActSpec("setText", nodeId, text = args.string("text"))
            }
            "Scroll" -> {
                if (args["percent"]?.jsonPrimitive?.intOrNull != null) return null
                val direction = args.string("direction") ?: "down"
                val id = args["node"]?.jsonPrimitive?.content
                val node = when {
                    id != null -> nodes().firstOrNull { it.id == id }
                    args.keys.any { it in selectorKeys } -> select(args)
                    else -> largestScrollable()
                } ?: return null
                JvmtiActSpec("scroll", node.id, direction = direction)
            }
            else -> null
        }
    }

    private fun nodeCenter(nodeId: String): Pair<Int, Int>? {
        val node = nodes().firstOrNull { it.id == nodeId } ?: return null
        val bounds = (node.fields["bounds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull } ?: return null
        if (bounds.size < 4) return null
        val (l, t, r, b) = bounds
        if (r <= l || b <= t) return null
        return ((l + r) / 2) to ((t + b) / 2)
    }

    private fun finishInProcessJvmtiState(
        lastAction: JsonElement,
        started: Long,
        settled: Boolean,
        fresh: JsonObject,
        timestampUs: Long,
        canReuseScreenshot: Boolean,
    ): StateResult {
        inAgent = false
        lastTreeWasInProcess = true
        if (StateAugmenter.canReuseScreenshot(canReuseScreenshot, state, fresh)) {
            reuseLastScreenshot = true
        }
        val captured = StateResult(state = fresh, settled = settled, timestampUs = timestampUs)
        return finish(lastAction, started, initial = false, captured = captured, usePrefetchJpeg = false)
    }

    /**
     * Waits for main-thread `Looper` idle + `Choreographer` frame cap + API 34 `RenderFence`
     * via the JVMTI agent, requesting an in-process tree (`includeTree = true`) and triggering
     * early JPEG capture on Line 1 `rendered`.
     */
    private fun settleWithJvmti(lastAction: JsonElement, started: Long, gpuSeqBefore: Long?): StateResult {
        val monitor = jvmtiMonitor!!
        val settled: Boolean
        val canReuseScreenshot: Boolean
        if (controller?.hasPendingBlockedIntents() == true) {
            settled = true
            canReuseScreenshot = lastScreenshot != null && !lastHasExternalSurface
            recordJvmtiTimings(
                via = "helper",
                inProcess = false,
                buildMs = 0L,
                signal = "blocked_intent",
                waitMs = 0.0,
                frames = 0,
                renderFenceMs = 0.0,
                earlyTriggered = false,
                appendJvmtiPath = true,
            )
        } else {
            var earlyTriggered = false
            val jvmtiResult = monitor.awaitIdle(
                timeoutMs = frameTimeoutMs,
                renderFence = screenshots,
                maxFrames = gpuMaxFrames,
                minIdleWaitMs = 0L,
                includeTree = true,
                onRendered = { frames ->
                    if (frames > 0 && screenshots && screenshotFormat == ScreenshotFormat.JPEG) {
                        earlyTriggered = true
                        helper.beginScreenshotJpeg(usePrefetch = false)
                    }
                },
            )
            if (jvmtiResult == null) {
                agentDisconnectedThisStep = true
                return if (gpuSeqBefore != null && gpuMonitor?.isConnected == true) {
                    settleWithGpu(lastAction, started, gpuSeqBefore)
                } else {
                    settle(lastAction, started)
                }
            }
            pendingExceptions.addAll(jvmtiResult.exceptions)
            pendingJvmtiCoverage = jvmtiResult.coverage
            lastHasExternalSurface = jvmtiResult.hasExternalSurface
            settled = jvmtiResult.settled
            canReuseScreenshot = StateAugmenter.isJvmtiScreenshotReusable(
                earlyTriggered = earlyTriggered,
                hasLastScreenshot = lastScreenshot != null,
                frames = jvmtiResult.frames,
                signal = jvmtiResult.signal,
                hadBlockedIntent = false,
                resumed = jvmtiResult.resumed,
                hasExternalSurface = jvmtiResult.hasExternalSurface,
            )
            val useInProcess = jvmtiResult.inProcess && jvmtiResult.state != null
            recordJvmtiTimings(
                via = if (useInProcess) "idle+tree" else "helper",
                inProcess = jvmtiResult.inProcess,
                buildMs = jvmtiResult.buildMs,
                signal = jvmtiResult.signal,
                waitMs = jvmtiResult.waitMs,
                frames = jvmtiResult.frames,
                renderFenceMs = jvmtiResult.renderFenceMs,
                earlyTriggered = earlyTriggered,
                appendJvmtiPath = true,
            )
            if (useInProcess) {
                return finishInProcessJvmtiState(
                    lastAction = lastAction,
                    started = started,
                    settled = settled,
                    fresh = jvmtiResult.state!!,
                    timestampUs = monitor.lastResponseTimestampUs,
                    canReuseScreenshot = canReuseScreenshot,
                )
            }
        }
        return captureTreeAndFinish(lastAction, started, settled, canReuseScreenshot)
    }

    /**
     * Waits for GPU swap/present quiescence via [GpuFrameMonitor] (with [gpuMaxFrames] cap and
     * immediate `blocked_intent` interrupt), falling back to [settle] if the GPU socket drops.
     */
    private fun settleWithGpu(lastAction: JsonElement, started: Long, seqBefore: Long): StateResult {
        val monitor = gpuMonitor!!
        val gpuResult = monitor.awaitQuiescence(
            afterSeq = seqBefore,
            firstFrameTimeoutMs = frameTimeoutMs,
            quietGapMs = gapMs,
            maxFrames = gpuMaxFrames,
            isInterrupted = { controller?.hasPendingBlockedIntents() == true },
        )
        if (timingLog != null) {
            step["gpu.renderer"] = JsonPrimitive(gpuResult.renderer)
            step["gpu.frames"] = JsonPrimitive(gpuResult.frames)
            step["gpu.waitMs"] = JsonPrimitive(gpuResult.waitMs)
            step["gpu.signal"] = JsonPrimitive(gpuResult.signal)
            appendPath("gpu")
        }
        if (gpuResult.signal == "disconnected") {
            return settle(lastAction, started)
        }
        return captureTreeAndFinish(lastAction, started, gpuResult.settled)
    }

    private fun captureTreeAndFinish(
        lastAction: JsonElement,
        started: Long,
        settled: Boolean,
        canReuseScreenshot: Boolean = false,
    ): StateResult {
        if (screenshots && screenshotFormat == ScreenshotFormat.JPEG && !canReuseScreenshot) {
            helper.beginScreenshotJpeg(usePrefetch = false)
        }
        val acted = System.nanoTime()
        var response = helper.request("tree")
        var fresh = response.getValue("state").jsonObject
        if (fresh["package"] == null || fresh["package"] is JsonNull) {
            val deadline = System.nanoTime() + windowTimeoutMs * 1_000_000
            while ((fresh["package"] == null || fresh["package"] is JsonNull) && System.nanoTime() < deadline) {
                Thread.sleep(16)
                response = helper.request("tree")
                fresh = response.getValue("state").jsonObject
            }
        }
        record("tree", response, helper, acted)
        inAgent = false
        lastTreeWasInProcess = false
        if (StateAugmenter.canReuseScreenshot(canReuseScreenshot, state, fresh)) {
            reuseLastScreenshot = true
        }
        val captured = StateResult(state = fresh, settled = settled, timestampUs = helper.lastResponseTimestampUs)
        return finish(lastAction, started, initial = false, captured = captured, usePrefetchJpeg = false)
    }

    /** Returns the state after an action the helper performed ([initial] launch or [fromTop] activity change). */
    private fun settle(lastAction: JsonElement, started: Long, initial: Boolean = false, fromTop: String? = null): StateResult {
        val acted = System.nanoTime()
        val prefetchJpeg = screenshots && screenshotFormat == ScreenshotFormat.JPEG && agent == null
        val response = when {
            initial -> helper.request("settle", "quietMs" to quietMs, "timeoutMs" to settleTimeoutMs)
            fromTop != null -> helper.request(
                "await", "fromTop" to fromTop, "gapMs" to gapMs, "windowTimeoutMs" to activityTimeoutMs,
                "sinceActionMs" to (acted - started) / 1_000_000, "prefetchJpeg" to prefetchJpeg,
            )
            else -> {
                val hadBlocked = controller?.hasPendingBlockedIntents() == true
                awaitingHelperNext = controller != null && !hadBlocked
                try {
                    val blockedNow = hadBlocked || controller?.hasPendingBlockedIntents() == true
                    helper.request(
                        "next", "gapMs" to gapMs, "foreignGapMs" to foreignGapMs, "appPackage" to packageName,
                        "frameTimeoutMs" to frameTimeoutMs, "windowTimeoutMs" to windowTimeoutMs, "drainMaxMs" to drainMaxMs,
                        "prefetchJpeg" to prefetchJpeg,
                        "blockedIntent" to if (blockedNow) true else null,
                    )
                } finally {
                    awaitingHelperNext = false
                }
            }
        }
        record(if (initial) "settle" else if (fromTop != null) "await" else "next", response, helper, acted)
        inAgent = false
        lastTreeWasInProcess = false
        val fresh = response.getValue("state").jsonObject
        val captured = helperResult(response)
        val inApp = fresh["package"]?.jsonPrimitive?.contentOrNull == packageName
        return finish(lastAction, started, initial, (if (inApp) agentState() else null) ?: captured)
    }

    /** Returns the state after an action the in-process agent performed. */
    private fun settleAfterAgent(lastAction: JsonElement, started: Long, result: JsonObject?): StateResult {
        if (result != null) record("agent", result, agent!!, started)
        if (result?.get("leaving")?.jsonPrimitive?.boolean == true) {
            return settle(lastAction, started, fromTop = result["from"]?.jsonPrimitive?.contentOrNull ?: lastTop)
        }
        result?.let(::agentResult)?.let { return finish(lastAction, started, false, it) }
        val acted = System.nanoTime()
        val response = helper.request("settle", "quietMs" to quietMs, "timeoutMs" to settleTimeoutMs)
        record("settle", response, helper, acted)
        inAgent = false
        return finish(lastAction, started, false, helperResult(response))
    }

    private fun helperResult(response: JsonObject) = StateResult(
        response.getValue("state"),
        settled = response["stable"] == JsonPrimitive(true) ||
            response["signal"]?.jsonPrimitive?.content in setOf("frame", "activity", "window", "blocked_intent"),
        timestampUs = helper.lastResponseTimestampUs,
    )

    private fun agentState(): StateResult? {
        val agent = agent?.takeIf { it.connected } ?: return null
        val acted = System.nanoTime()
        val response = attempt("agent") { agent.request("state", "capMs" to agentCapMs) } ?: return null
        record("agentState", response, agent, acted)
        return agentResult(response)
    }

    private fun agentResult(response: JsonObject): StateResult? {
        val state = response["state"]?.jsonObject
        if (state == null || response["focused"]?.jsonPrimitive?.boolean != true) {
            inAgent = false
            return null
        }
        inAgent = true
        lastTop = response["top"]?.jsonPrimitive?.contentOrNull
        return StateResult(state, settled = response["settled"] == JsonPrimitive(true), timestampUs = agent!!.lastResponseTimestampUs)
    }

    private fun <T> attempt(via: String, block: () -> T): T? {
        if (via != "agent") return block()
        return try {
            block()
        } catch (e: IllegalStateException) {
            log("the agent failed, using the helper: ${e.message}")
            agentDisconnectedThisStep = true
            agent?.close()
            inAgent = false
            null
        }
    }

    private fun appendPath(segment: String) {
        step["path"] = JsonPrimitive(listOfNotNull(step["path"]?.jsonPrimitive?.content, segment).joinToString("+"))
    }

    private fun recordJvmtiTimings(
        via: String,
        inProcess: Boolean,
        buildMs: Long,
        signal: String? = null,
        waitMs: Double? = null,
        frames: Int? = null,
        renderFenceMs: Double? = null,
        earlyTriggered: Boolean? = null,
        appendJvmtiPath: Boolean = false,
    ) {
        if (timingLog == null) return
        step["jvmti.via"] = JsonPrimitive(via)
        step["jvmti.inProcess"] = JsonPrimitive(inProcess)
        step["jvmti.buildMs"] = JsonPrimitive(buildMs)
        signal?.let { step["jvmti.signal"] = JsonPrimitive(it) }
        waitMs?.let { step["jvmti.waitMs"] = JsonPrimitive(it) }
        frames?.let { step["jvmti.frames"] = JsonPrimitive(it) }
        renderFenceMs?.let { step["jvmti.renderFenceMs"] = JsonPrimitive(it) }
        earlyTriggered?.let { step["ss.earlyTrigger"] = JsonPrimitive(it) }
        if (appendJvmtiPath) appendPath("jvmti")
    }

    private fun record(what: String, response: JsonObject, socket: DeviceSocket, sent: Long) {
        (response["blocked"] as? JsonArray)?.let { blockedIntents.addAll(it) }
        if (timingLog == null) return
        for ((key, value) in response) {
            if (key == "state" || key == "ok" || value !is JsonPrimitive) continue
            step["$what.$key"] = value
        }
        step["$what.requestMs"] = JsonPrimitive((System.nanoTime() - sent) / 1_000_000.0)
        step["$what.bytes"] = JsonPrimitive(socket.lastResponseBytes)
        step["$what.parseMs"] = JsonPrimitive(socket.lastParseMs)
        appendPath(what)
    }

    private fun finish(
        lastAction: JsonElement,
        started: Long,
        initial: Boolean,
        captured: StateResult,
        usePrefetchJpeg: Boolean = !inAgent,
    ): StateResult {
        lastStepUsedHelperPrefetch = usePrefetchJpeg
        if (screenshots && screenshotFormat == ScreenshotFormat.JPEG && !reuseLastScreenshot) {
            helper.beginScreenshotJpeg(usePrefetch = usePrefetchJpeg)
        }
        val fresh = captured.state.jsonObject
        val previousPackage = state?.get("package")?.jsonPrimitive?.contentOrNull
        state = fresh
        lastSettled = captured.settled

        val augmentedState = StateAugmenter.drainAndAugment(
            fresh = fresh,
            lastAction = lastAction,
            initial = initial,
            previousPackage = previousPackage,
            packageName = packageName,
            allowlist = activityControllerAllowlist,
            agentDisconnectedThisStep = agentDisconnectedThisStep,
            agentBlockedIntents = blockedIntents,
            exceptions = pendingExceptions.toList(),
            controller = controller,
            oracle = oracle,
            httpProxy = httpProxy,
        )
        blockedIntents.clear()
        pendingExceptions.clear()

        val coverage: CoverageDelta? = if (jvmtiCoverage && jvmtiMonitor?.isConnected == true) {
            pendingJvmtiCoverage.also { pendingJvmtiCoverage = null }
        } else {
            pendingJvmtiCoverage = null
            null
        }
        if (timingLog != null) {
            if (coverage != null && !coverage.isEmpty) {
                step["cov.edges"] = JsonPrimitive(coverage.edges.size)
                step["cov.blocks"] = JsonPrimitive(coverage.blocks.size)
                step["cov.source"] = JsonPrimitive("jvmti")
            }
            step["ss.reused"] = JsonPrimitive(reuseLastScreenshot)
            timingLog.appendText(
                JsonObject(
                    step + mapOf(
                        "initial" to JsonPrimitive(initial),
                        "inAgent" to JsonPrimitive(inAgent),
                        "totalMs" to JsonPrimitive((System.nanoTime() - started) / 1_000_000.0),
                    ),
                ).toString() + "\n",
            )
        }
        step.clear()

        lastTimestampUs = maxOf(lastTimestampUs, captured.timestampUs)
        return captured.copy(
            state = augmentedState,
            timestampUs = lastTimestampUs,
            coverage = coverage?.takeIf { !it.isEmpty },
        )
    }

    private fun waitUntil(timeoutMs: Long, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!runCatching(condition).getOrDefault(false)) {
            check(System.currentTimeMillis() < deadline) { "timed out waiting for $what" }
            Thread.sleep(500)
        }
    }

    private fun log(message: String) = System.err.println("[$name] $message")

    private fun JsonObject.string(key: String) = this[key]?.jsonPrimitive?.content

    private companion object {
        val selectorKeys = setOf("resourceId", "text", "desc", "label", "class")
    }
}

/** Entrypoint for `bin/bombadil-android`; delegates to [runAndroidDriverMain]. */
fun main(args: Array<String>) = runAndroidDriverMain(args)
