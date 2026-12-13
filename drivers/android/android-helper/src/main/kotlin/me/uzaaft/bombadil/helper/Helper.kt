package me.uzaaft.bombadil.helper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.ComponentName
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** On-device UiAutomation instrumentation serving trees, actions, and screenshots over `@bombadil-helper`. */
class Helper : Instrumentation() {
    private lateinit var ui: UiAutomation
    private lateinit var screenshots: ScreenshotServer
    private var apkSha256 = ""
    private var nodes: Map<String, Tree.Node> = HashMap()
    @Volatile private var activity: String? = null
    @Volatile private var activityNanos = 0L
    private val isActivity = HashMap<String, Boolean>()

    private val idleLock = ReentrantLock()
    private val event = idleLock.newCondition()
    private var lastEventTime = 0L
    private var lastEventNanos = 0L
    private var wakeSeq = 0L
    @Volatile private var windowChanges = 0L
    @Volatile private var actedAt = 0L
    private val armedWindows = HashSet<Int>()
    private var windowChangesAtArm = 0L
    private var wakeSeqAtArm = 0L
    private var refreshNanos = 16_666_667L
    @Volatile private var lastActionGlobal = false
    private var topAtArm: String? = null
    private val activityManager by lazy { context.getSystemService(ActivityManager::class.java) }

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        try {
            apkSha256 = sha256(context.applicationInfo.sourceDir)
            ui = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            ui.setOnAccessibilityEventListener(::onEvent)
            ui.adoptShellPermissionIdentity()
            screenshots = ScreenshotServer(ui, "$SOCKET-screenshot").also { it.start() }
            startWakeServer()
            LocalServerSocket(SOCKET).use { server ->
                Log.i(TAG, "listening on @$SOCKET")
                while (true) try { server.accept().use(::serve) } catch (e: Exception) { Log.w(TAG, "connection ended", e) }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "failed", e)
            finish(1, Bundle().apply { putString("error", e.toString()) })
        }
    }

    private fun waitForIdle(since: Long, quietMs: Long, timeoutMs: Long): Boolean {
        val deadline = since + timeoutMs
        idleLock.withLock {
            while (true) {
                val now = SystemClock.uptimeMillis()
                val quietUntil = maxOf(lastEventTime, since) + quietMs
                if (now >= quietUntil) return true
                if (now >= deadline) return false
                event.await(minOf(quietUntil, deadline) - now, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun startWakeServer() {
        Thread({
            runCatching {
                LocalServerSocket("$SOCKET-wake").use { server ->
                    while (true) runCatching {
                        server.accept().use { client ->
                            val input = client.inputStream
                            while (input.read() != -1) idleLock.withLock { wakeSeq++; event.signalAll() }
                        }
                    }
                }
            }.onFailure { Log.w(TAG, "wake server failed", it) }
        }, "bombadil-helper-wake").apply { isDaemon = true; start() }
    }

    private fun onEvent(e: AccessibilityEvent) {
        idleLock.withLock {
            lastEventTime = SystemClock.uptimeMillis()
            lastEventNanos = System.nanoTime()
            if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                windowChanges++
            }
            event.signalAll()
        }
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        val cls = e.className?.toString() ?: return
        val key = "$pkg/$cls"
        val known = synchronized(isActivity) { isActivity[key] } ?: try {
            context.packageManager.getActivityInfo(ComponentName(pkg, cls), 0)
            true.also { synchronized(isActivity) { isActivity[key] = true } }
        } catch (_: PackageManager.NameNotFoundException) {
            false.also { synchronized(isActivity) { isActivity[key] = false } }
        } catch (_: RuntimeException) {
            false
        }
        if (known) { activityNanos = System.nanoTime(); activity = cls }
    }

    @Suppress("DEPRECATION")
    private fun topActivity(): String? =
        runCatching { activityManager.getRunningTasks(1).firstOrNull()?.topActivity?.flattenToString() }.getOrNull()

    private fun hasActiveWindow(pkg: String? = null): Boolean =
        ui.windows.any { it.isActive && it.root?.let { r -> pkg == null || r.packageName?.toString() == pkg } == true }

    private fun shown(top: String, since: Long): Boolean =
        activity == top.substringAfter('/') && activityNanos >= since && hasActiveWindow(top.substringBefore('/'))

    private fun arm() {
        armedWindows.clear()
        for (w in ui.windows) {
            if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                ui.clearWindowContentFrameStats(w.id); armedWindows.add(w.id)
            }
        }
        windowChangesAtArm = windowChanges
        wakeSeqAtArm = idleLock.withLock { wakeSeq }
        topAtArm = topActivity()
    }

    private fun next(
        frameTimeoutMs: Long, windowTimeoutMs: Long, gapMs: Long, foreignGapMs: Long, drainMaxMs: Long,
        appPackage: String, prefetchJpeg: Boolean, blockedIntent: Boolean = false,
    ): String {
        val start = System.nanoTime()
        val since = if (actedAt == 0L) start else actedAt
        val deadline = start + frameTimeoutMs * 1_000_000
        val windowDeadline = start + windowTimeoutMs * 1_000_000
        val drainDeadline = start + drainMaxMs * 1_000_000
        val gap = gapMs * 1_000_000
        val frameGap = if (lastActionGlobal && topAtArm != null && topAtArm!!.substringBefore('/') != appPackage) foreignGapMs * 1_000_000 else gap
        var windowChanged = false; var newTop: String? = null
        val seenByWindow = HashMap<Int, Int>()
        var firstFrame = -1L; var lastFrame = -1L; var polls = 0; var frames: Int; var retries = 0
        var signal: String?; var tree: String; var waitedAt: Long
        val speculative = if (prefetchJpeg) screenshots.newSpeculativeCapture() else null

        while (true) {
            polls++
            for (id in armedWindows) {
                val stats = ui.getWindowContentFrameStats(id) ?: continue
                if (stats.refreshPeriodNano > 0) refreshNanos = stats.refreshPeriodNano
                var n = 0
                for (i in 0 until stats.frameCount) {
                    val presented = stats.getFramePresentedTimeNano(i)
                    if (presented <= since) continue
                    n++
                    if (firstFrame < 0 || presented < firstFrame) firstFrame = presented
                    if (presented > lastFrame) lastFrame = presented
                }
                seenByWindow[id] = maxOf(seenByWindow[id] ?: n, n)
            }
            frames = seenByWindow.values.sum()
            if (newTop == null && topAtArm != null) topActivity()?.takeIf { it != topAtArm }?.let { newTop = it }
            var lastEvent: Long; var seenWake: Long
            idleLock.withLock {
                lastEvent = lastEventNanos; seenWake = wakeSeq
                if (windowChanges != windowChangesAtArm) windowChanged = true
            }
            val woken = blockedIntent || seenWake != wakeSeqAtArm
            val now = System.nanoTime()
            var until: Long; var waitDeadline: Long
            if (windowChanged || newTop != null) {
                val quietSince = maxOf(lastEvent, lastFrame)
                signal = when {
                    now - quietSince >= gap && (if (newTop != null) shown(newTop, since) else hasActiveWindow()) ->
                        if (newTop != null) "activity" else "window"
                    now >= windowDeadline -> "windowCap"
                    else -> null
                }
                until = quietSince + gap; waitDeadline = windowDeadline
            } else if (frames > 0) {
                val quietSince = maxOf(lastFrame, if (lastEvent > since) lastEvent else 0)
                signal = if (now - quietSince >= frameGap) "frame" else if (now >= drainDeadline) "drainCap" else null
                until = quietSince + frameGap; waitDeadline = drainDeadline
                if (speculative != null && signal == null && now - quietSince >= refreshNanos) speculative.maybeCapture(quietSince)
            } else if (woken) {
                signal = "blocked_intent"; until = now; waitDeadline = now
            } else {
                signal = if (now >= deadline) "timeout" else null; until = deadline; waitDeadline = deadline
            }
            if (signal != null) {
                waitedAt = System.nanoTime()
                tree = tree()
                if (tree.startsWith("{\"package\":\"") || System.nanoTime() >= windowDeadline) {
                    speculative?.commit(if (!windowChanged && newTop == null && frames > 0) maxOf(lastFrame, if (lastEvent > since) lastEvent else 0) else null)
                    break
                }
                speculative?.discard(); retries++; until = now + refreshNanos; waitDeadline = windowDeadline
            }
            idleLock.withLock {
                if (lastEventNanos == lastEvent && wakeSeq == seenWake) {
                    event.await(pollWaitMs(now, until, waitDeadline, refreshNanos), TimeUnit.MILLISECONDS)
                }
            }
        }
        val built = System.nanoTime()
        return "{\"ok\":true,\"signal\":\"$signal\",\"waitMs\":${(waitedAt - start) / 1e6},\"sinceActionMs\":${(waitedAt - since) / 1e6}" +
            ",\"firstFrameMs\":${if (firstFrame < 0) -1.0 else (firstFrame - since) / 1e6}" +
            ",\"lastFrameMs\":${if (lastFrame < 0) -1.0 else (lastFrame - since) / 1e6}" +
            ",\"frames\":$frames,\"polls\":$polls,\"retries\":$retries,\"buildMs\":${(built - waitedAt) / 1e6},\"state\":$tree}"
    }

    private fun serve(socket: LocalSocket) {
        val input = socket.inputStream.bufferedReader(Charsets.UTF_8)
        val out = socket.outputStream.writer(Charsets.UTF_8)
        while (true) {
            val line = input.readLine() ?: break
            val response = try { handle(JSONObject(line)) } catch (e: Exception) {
                Log.w(TAG, "request failed: $line", e)
                JSONObject().put("ok", false).put("error", e.toString()).toString()
            }
            out.write(response); out.write('\n'.code); out.flush()
        }
    }

    private fun handle(request: JSONObject): String {
        val command = request.getString("cmd")
        if (command !in ACTIONS) return handleCommand(command, request)
        screenshots.clearPrefetch()
        if (request.optBoolean("arm", true)) arm()
        lastActionGlobal = command == "global" || (command == "key" && request.optInt("code") == KeyEvent.KEYCODE_BACK)
        return try { handleCommand(command, request) } finally { actedAt = System.nanoTime() }
    }

    private fun handleCommand(command: String, request: JSONObject): String {
        val response = JSONObject().put("ok", true)
        return when (command) {
            "ping" -> response.put("apkSha256", apkSha256).toString()
            "tree" -> {
                val start = SystemClock.uptimeMillis()
                val tree = tree()
                "{\"ok\":true,\"buildMs\":${SystemClock.uptimeMillis() - start},\"state\":$tree}"
            }
            "settle" -> {
                val start = SystemClock.uptimeMillis()
                val quietMs = request.getLong("quietMs"); val deadline = start + request.getLong("timeoutMs")
                var idleMs = 0L; var buildMs = 0L; var trees = 0; var previous: String? = null; var tree: String
                while (true) {
                    val t0 = SystemClock.uptimeMillis()
                    waitForIdle(t0, quietMs, maxOf(0, deadline - t0))
                    val t1 = SystemClock.uptimeMillis()
                    tree = tree()
                    val t2 = SystemClock.uptimeMillis()
                    idleMs += t1 - t0; buildMs += t2 - t1; trees++
                    if ((tree == previous && tree.startsWith("{\"package\":\"")) || t2 >= deadline) break
                    previous = tree
                }
                "{\"ok\":true,\"stable\":${tree == previous},\"trees\":$trees,\"idleMs\":$idleMs,\"buildMs\":$buildMs," +
                    "\"ms\":${SystemClock.uptimeMillis() - start},\"state\":$tree}"
            }
            "next" -> next(
                request.getLong("frameTimeoutMs"), request.getLong("windowTimeoutMs"), request.getLong("gapMs"),
                request.getLong("foreignGapMs"), request.getLong("drainMaxMs"), request.getString("appPackage"),
                request.optBoolean("prefetchJpeg"), request.optBoolean("blockedIntent"),
            )
            "click" -> done(response, catchInputRefused { act(request, AccessibilityNodeInfo.ACTION_CLICK, false) })
            "longClick" -> done(response, catchInputRefused { act(request, AccessibilityNodeInfo.ACTION_LONG_CLICK, true) })
            "setText" -> done(response, catchInputRefused { setText(request) })
            "scroll" -> done(response, catchInputRefused { scroll(request) })
            "tap" -> done(response, catchInputRefused {
                tap(request.getInt("x"), request.getInt("y"), request.optBoolean("longPress", false))
                "input"
            })
            "swipe" -> done(response, catchInputRefused {
                swipe(
                    request.getInt("x1"), request.getInt("y1"), request.getInt("x2"), request.getInt("y2"),
                    request.optLong("durationMs", 300L), request.optLong("holdMs", 0L),
                )
                "input"
            })
            "global" -> {
                val action = when (request.getString("action")) {
                    "back" -> AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> AccessibilityService.GLOBAL_ACTION_HOME
                    else -> throw IllegalArgumentException("unknown global action $request")
                }
                done(response, if (ui.performGlobalAction(action)) "action" else null)
            }
            "key" -> done(response, catchInputRefused {
                injectKey(request.getInt("code"), request.optInt("metaState", 0))
                "input"
            })
            "enter" -> done(response, catchInputRefused { enter(request) })
            "setProgress" -> done(response, setProgress(request))
            else -> throw IllegalArgumentException("unknown command $command")
        }
    }

    private fun displaySize(infos: List<AccessibilityWindowInfo>): Pair<Int, Int> {
        val bounds = runCatching { context.getSystemService(WindowManager::class.java)?.maximumWindowMetrics?.bounds }.getOrNull()
        if (bounds != null && bounds.width() > 0 && bounds.height() > 0) return bounds.width() to bounds.height()
        var maxR = 0; var maxB = 0
        val tmp = Rect()
        for (w in infos) {
            w.getBoundsInScreen(tmp)
            if (tmp.right > maxR) maxR = tmp.right
            if (tmp.bottom > maxB) maxB = tmp.bottom
        }
        return (if (maxR > 0) maxR else 1080) to (if (maxB > 0) maxB else 2400)
    }

    private fun isSystemBarWindow(info: AccessibilityWindowInfo, bounds: Rect, displayW: Int, displayH: Int): Boolean {
        if (info.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        if (info.isActive || info.isFocused) return false
        val title = info.title?.toString() ?: ""
        if (title.isEmpty() || bounds.isEmpty) return true
        val thinHorizontal = bounds.height() <= maxOf(180, displayH / 6) && (bounds.top <= 4 || bounds.bottom >= displayH - 4)
        val thinVertical = bounds.width() <= maxOf(180, displayW / 6) && (bounds.left <= 4 || bounds.right >= displayW - 4)
        return thinHorizontal || thinVertical
    }

    private fun tree(): String = try { tree(PREFETCH) } catch (e: RuntimeException) {
        Log.w(TAG, "prefetching failed; fetching node by node", e); tree(0)
    }

    private fun tree(prefetch: Int): String {
        ui.clearCache()
        val infos = ArrayList(ui.windows).apply { sortWith { a, b -> b.layer.compareTo(a.layer) } }
        val (displayW, displayH) = displaySize(infos)
        val windows = ArrayList<Tree.Window>()
        val modalAppBounds = ArrayList<Rect>()
        var activePackage: String? = null; var activeTitle: String? = null
        var focusedPackage: String? = null; var focusedTitle: String? = null
        for (info in infos) {
            val r = Rect().also { info.getBoundsInScreen(it) }
            if (isSystemBarWindow(info, r, displayW, displayH)) continue
            if (info.type == AccessibilityWindowInfo.TYPE_APPLICATION && !info.isActive && !info.isFocused &&
                modalAppBounds.any { Rect.intersects(it, r) }
            ) {
                windows.add(Tree.Window().apply {
                    type = windowType(info.type)
                    packageName = ""
                    title = info.title?.toString() ?: ""
                    active = false; focused = false; occluded = true; layer = info.layer
                    left = r.left; top = r.top; right = r.right; bottom = r.bottom
                })
                continue
            }
            val root = (if (prefetch != 0) info.getRoot(prefetch) else info.root) ?: continue
            val pkg = root.packageName?.toString() ?: ""
            if (info.type == AccessibilityWindowInfo.TYPE_SYSTEM && !info.isActive && !info.isFocused &&
                (pkg == "com.android.systemui" || pkg.contains("launcher"))
            ) {
                continue
            }
            val truncatedFlag = BooleanArray(1)
            val window = Tree.Window().apply {
                type = windowType(info.type); packageName = pkg
                title = info.title?.toString() ?: ""; active = info.isActive; focused = info.isFocused; layer = info.layer
                left = r.left; top = r.top; right = r.right; bottom = r.bottom
                this.root = node(root, prefetch, 0, truncatedFlag)
                truncated = truncatedFlag[0]
            }
            windows.add(window)
            if (info.type == AccessibilityWindowInfo.TYPE_APPLICATION && (info.isActive || info.isFocused)) {
                modalAppBounds.add(r)
            }
            if (info.isActive) { activePackage = window.packageName; activeTitle = window.title }
            if (info.isFocused && focusedPackage == null) { focusedPackage = window.packageName; focusedTitle = window.title }
        }
        nodes = Tree.build(windows)
        return Tree.json(activePackage ?: focusedPackage, activity, activeTitle ?: focusedTitle, windows)
    }

    private fun find(request: JSONObject): AccessibilityNodeInfo? =
        (nodes[request.optString("node")]?.handle as? AccessibilityNodeInfo)?.takeIf { it.refresh() }

    private class InputRefusedException(msg: String) : RuntimeException(msg)

    private inline fun catchInputRefused(block: () -> String?): String? =
        try { block() } catch (_: InputRefusedException) { "!input refused" }

    /** Clips [node]'s screen bounds against its window and any visible IME window. Returns null if obscured by IME. */
    private fun visibleTapRect(node: AccessibilityNodeInfo): Pair<Rect, Boolean> {
        val r = Rect().also { node.getBoundsInScreen(it) }
        if (r.isEmpty) return r to false
        node.window?.let { win ->
            val winRect = Rect().also { win.getBoundsInScreen(it) }
            if (!winRect.isEmpty && !r.intersect(winRect)) return Rect() to false
        }
        for (w in ui.windows) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                val imeRect = Rect().also { w.getBoundsInScreen(it) }
                if (!imeRect.isEmpty && imeRect.top < r.bottom) {
                    if (imeRect.top <= r.top) return Rect() to true
                    r.bottom = imeRect.top
                }
            }
        }
        return r to false
    }

    private fun act(request: JSONObject, action: Int, longPress: Boolean): String {
        val node = find(request) ?: return "!no such node"
        if (!node.isEnabled) return "!disabled"
        if (node.actionList.contains(AccessibilityAction(action, null)) && node.performAction(action)) return "action"
        val (r, obscuredByIme) = visibleTapRect(node)
        if (obscuredByIme) return "!obscured by ime"
        if (r.isEmpty) return "!node has no area"
        tap(r.centerX(), r.centerY(), longPress)
        return "input"
    }

    private fun setText(request: JSONObject): String? {
        if (!request.has("text") || request.isNull("text")) return "!missing text"
        val inputText = request.getString("text")
        val hasNode = request.has("node") && !request.isNull("node") && request.optString("node").isNotEmpty()
        val node = if (hasNode) find(request) else ui.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null) return "!no editable node"
        if (!node.isEnabled) return "!disabled"
        val cls = node.className?.toString() ?: ""
        val looksEditable = node.isEditable || node.inputType != 0 ||
            AccessibilityAction.ACTION_SET_TEXT in node.actionList ||
            cls.contains("EditText") || cls.contains("WebView")
        if (!looksEditable) return "!no editable node"

        val supportsActionSetText = node.isEditable || AccessibilityAction.ACTION_SET_TEXT in node.actionList
        // Pre-validate key-mapping when ACTION_SET_TEXT isn't available so we never mutate focus/text before returning not_applied.
        val keyEvents: Array<KeyEvent>? = if (!supportsActionSetText && inputText.isNotEmpty()) {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(inputText.toCharArray())
                ?: return "!could not map text to keys"
        } else null

        if (!node.isFocused) {
            val focused = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) ||
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!focused) {
                val (r, obscuredByIme) = visibleTapRect(node)
                if (obscuredByIme) return "!obscured by ime"
                if (!r.isEmpty) tap(r.centerX(), r.centerY(), false)
            }
            node.refresh()
        }

        val effectiveReplace = request.optBoolean("replace", false) || node.isPassword
        if (supportsActionSetText) {
            val current = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
            val text = if (effectiveReplace) inputText else current + inputText
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "action"
        }

        // Fallback for custom/WebView inputs where ACTION_SET_TEXT is unsupported or fails.
        val eventsToInject = if (inputText.isNotEmpty()) {
            keyEvents ?: KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(inputText.toCharArray())
                ?: return "!could not map text to keys"
        } else null
        if (!node.isFocused) {
            val (r, obscuredByIme) = visibleTapRect(node)
            if (obscuredByIme) return "!obscured by ime"
            if (!r.isEmpty) tap(r.centerX(), r.centerY(), false)
        }
        if (effectiveReplace) {
            injectKey(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
            injectKey(KeyEvent.KEYCODE_DEL, 0)
        }
        if (eventsToInject != null) {
            for (ev in eventsToInject) inject(ev)
        }
        return "input"
    }

    private fun enter(request: JSONObject): String {
        val hasNode = request.has("node") && !request.isNull("node") && request.optString("node").isNotEmpty()
        val node = if (hasNode) find(request) else ui.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (hasNode) {
            if (node == null) return "!no such node"
            if (!node.isEnabled) return "!disabled"
        }
        if (node != null && node.isEnabled &&
            (AccessibilityAction.ACTION_IME_ENTER in node.actionList || node.isEditable) &&
            node.performAction(AccessibilityAction.ACTION_IME_ENTER.id)
        ) {
            return "action"
        }
        injectKey(KeyEvent.KEYCODE_ENTER, 0)
        return "input"
    }

    private fun setProgress(request: JSONObject): String {
        val node = find(request) ?: return "!no such node"
        if (!node.isEnabled) return "!disabled"
        if (!request.has("value") || request.isNull("value")) return "!missing value"
        val value = request.getDouble("value").toFloat()
        if (!value.isFinite()) return "!invalid value"
        val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }
        return if (node.performAction(AccessibilityAction.ACTION_SET_PROGRESS.id, args)) "action" else "!setProgress failed"
    }

    private fun scroll(request: JSONObject): String {
        val node = find(request) ?: return "!no such node"
        val direction = request.getString("direction")
        val (dir, rel, oppDir, oppRel) = when (direction) {
            "down" -> listOf(AccessibilityAction.ACTION_SCROLL_DOWN, AccessibilityAction.ACTION_SCROLL_FORWARD, AccessibilityAction.ACTION_SCROLL_UP, AccessibilityAction.ACTION_SCROLL_BACKWARD)
            "up" -> listOf(AccessibilityAction.ACTION_SCROLL_UP, AccessibilityAction.ACTION_SCROLL_BACKWARD, AccessibilityAction.ACTION_SCROLL_DOWN, AccessibilityAction.ACTION_SCROLL_FORWARD)
            "right" -> listOf(AccessibilityAction.ACTION_SCROLL_RIGHT, AccessibilityAction.ACTION_SCROLL_FORWARD, AccessibilityAction.ACTION_SCROLL_LEFT, AccessibilityAction.ACTION_SCROLL_BACKWARD)
            "left" -> listOf(AccessibilityAction.ACTION_SCROLL_LEFT, AccessibilityAction.ACTION_SCROLL_BACKWARD, AccessibilityAction.ACTION_SCROLL_RIGHT, AccessibilityAction.ACTION_SCROLL_FORWARD)
            else -> throw IllegalArgumentException("unknown direction $direction")
        }
        val actions = node.actionList
        val vertical = direction == "down" || direction == "up"
        val hasVertical = AccessibilityAction.ACTION_SCROLL_UP in actions || AccessibilityAction.ACTION_SCROLL_DOWN in actions
        val hasHorizontal = AccessibilityAction.ACTION_SCROLL_LEFT in actions || AccessibilityAction.ACTION_SCROLL_RIGHT in actions
        val hasOrthogonal = if (vertical) hasHorizontal else hasVertical
        val hasSameAxis = if (vertical) hasVertical else hasHorizontal

        if (dir in actions) return if (node.performAction(dir.id)) "action" else "!at the end"
        if (oppDir in actions) return "!at the end"
        if (!hasOrthogonal && !hasSameAxis) {
            if (rel in actions) return if (node.performAction(rel.id)) "action" else "!at the end"
            if (oppRel in actions) return "!at the end"
        }

        val r = Rect().also { node.getBoundsInScreen(it) }
        node.window?.let { win ->
            val winRect = Rect().also { win.getBoundsInScreen(it) }
            if (!winRect.isEmpty) r.intersect(winRect)
        }
        val currentWindows = ui.windows
        val (displayW, _) = displaySize(currentWindows)
        for (w in currentWindows) {
            if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                val imeRect = Rect().also { w.getBoundsInScreen(it) }
                if (!imeRect.isEmpty && imeRect.top < r.bottom) {
                    if (imeRect.top <= r.top) return "!obscured by ime"
                    r.bottom = imeRect.top
                }
            }
        }
        if (!vertical) {
            val edgeMargin = minOf(64, r.width() / 8)
            if (r.left < edgeMargin) r.left = minOf(edgeMargin, r.right - 1)
            if (r.right > displayW - edgeMargin) r.right = maxOf(displayW - edgeMargin, r.left + 1)
        }
        if (r.isEmpty) return "!node has no area"
        val dx = if (vertical) 0 else r.width() * 3 / 10
        val dy = if (vertical) r.height() * 3 / 10 else 0
        val sign = if (direction == "down" || direction == "right") 1 else -1
        swipe(r.centerX() + sign * dx, r.centerY() + sign * dy, r.centerX() - sign * dx, r.centerY() - sign * dy, 300L, 0L)
        return "input"
    }

    private fun injectKey(code: Int, metaState: Int) {
        val now = SystemClock.uptimeMillis()
        inject(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD), initial = true)
        inject(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
    }

    private fun tap(x: Int, y: Int, longPress: Boolean) {
        val down = SystemClock.uptimeMillis()
        injectMotion(down, down, MotionEvent.ACTION_DOWN, x, y, initial = true)
        val up = down + if (longPress) 1000L else 60L
        sleepUntil(up)
        injectMotion(down, up, MotionEvent.ACTION_UP, x, y)
    }

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, holdMs: Long = 0L) {
        val dur = durationMs.coerceIn(50L, 5_000L)
        val hold = holdMs.coerceIn(0L, 2_000L)
        val down = SystemClock.uptimeMillis()
        injectMotion(down, down, MotionEvent.ACTION_DOWN, x1, y1, initial = true)
        val steps = maxOf(1, (dur / 10L).toInt())
        for (i in 1..steps) {
            val t = down + dur * i / steps; sleepUntil(t)
            injectMotion(down, t, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * i / steps, y1 + (y2 - y1) * i / steps)
        }
        val end = down + dur
        if (hold > 0L) {
            val holdSteps = maxOf(1, ((hold + 19L) / 20L).toInt())
            for (i in 1..holdSteps) {
                val t = end + hold * i / holdSteps
                sleepUntil(t)
                injectMotion(down, t, MotionEvent.ACTION_MOVE, x2, y2)
            }
        }
        injectMotion(down, end + hold, MotionEvent.ACTION_UP, x2, y2)
    }

    private fun injectMotion(down: Long, time: Long, action: Int, x: Int, y: Int, initial: Boolean = false) {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x.toFloat()
            this.y = y.toFloat()
            pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
            size = 1f
        })
        val ev = MotionEvent.obtain(
            down, time, action, 1, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            inject(ev, initial = initial)
        } finally {
            ev.recycle()
        }
    }

    private fun inject(event: InputEvent, initial: Boolean = false) {
        if (!ui.injectInputEvent(event, true)) {
            if (initial) throw InputRefusedException("could not inject $event")
            error("could not inject $event")
        }
    }

    private companion object {
        const val TAG = "BombadilHelper"
        const val SOCKET = "bombadil-helper"
        const val MAX_TREE_DEPTH = 128
        const val PREFETCH = AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID or AccessibilityNodeInfo.FLAG_PREFETCH_UNINTERRUPTIBLE
        val ACTIONS = setOf("click", "longClick", "setText", "scroll", "tap", "swipe", "global", "key", "enter", "setProgress")

        fun done(response: JSONObject, via: String?): String =
            if (via == null || via.startsWith("!")) response.put("done", false).put("reason", via?.substring(1) ?: "refused").toString()
            else response.put("done", true).put("via", via).toString()

        fun extractScrollDirs(actions: List<AccessibilityAction>): List<String> {
            val dirs = ArrayList<String>(4)
            if (AccessibilityAction.ACTION_SCROLL_UP in actions) dirs.add("up")
            if (AccessibilityAction.ACTION_SCROLL_DOWN in actions) dirs.add("down")
            if (AccessibilityAction.ACTION_SCROLL_LEFT in actions) dirs.add("left")
            if (AccessibilityAction.ACTION_SCROLL_RIGHT in actions) dirs.add("right")
            return dirs
        }

        fun node(info: AccessibilityNodeInfo, prefetch: Int, depth: Int, truncated: BooleanArray): Tree.Node {
            val r = Rect().also { info.getBoundsInScreen(it) }
            val actions = info.actionList
            val dirs = extractScrollDirs(actions)
            val n = Tree.Node().apply {
                handle = info; resourceId = info.viewIdResourceName?.toString() ?: ""
                className = info.className?.toString() ?: ""; text = info.text?.toString() ?: ""
                desc = info.contentDescription?.toString() ?: ""
                hint = info.hintText?.toString() ?: ""
                error = info.error?.toString() ?: ""
                stateDesc = info.stateDescription?.toString() ?: ""
                clickable = info.isClickable || AccessibilityAction.ACTION_CLICK in actions
                longClickable = info.isLongClickable || AccessibilityAction.ACTION_LONG_CLICK in actions
                expandable = AccessibilityAction.ACTION_EXPAND in actions || AccessibilityAction.ACTION_COLLAPSE in actions
                scrollDirs = dirs
                scrollable = info.isScrollable || dirs.isNotEmpty() ||
                    AccessibilityAction.ACTION_SCROLL_FORWARD in actions || AccessibilityAction.ACTION_SCROLL_BACKWARD in actions
                enabled = info.isEnabled; checkable = info.isCheckable; checked = info.isChecked
                selected = info.isSelected; focused = info.isFocused; editable = info.isEditable
                password = info.isPassword; inputType = info.inputType
                range = info.rangeInfo?.let { Tree.Range(it.min, it.max, it.current) }
                if (editable && info.isShowingHintText) text = ""
                left = r.left; top = r.top; right = r.right; bottom = r.bottom
            }
            val count = info.childCount
            if (depth >= MAX_TREE_DEPTH) {
                if (count > 0) truncated[0] = true
                return n
            }
            for (i in 0 until count) {
                val child = if (prefetch != 0) info.getChild(i, prefetch) else info.getChild(i)
                if (child != null && (child.isVisibleToUser || (child.childCount > 0 && Rect().also(child::getBoundsInScreen).isEmpty))) {
                    n.children.add(node(child, prefetch, depth + 1, truncated))
                }
            }
            return n
        }

        fun windowType(type: Int): String = when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "inputMethod"
            AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibilityOverlay"
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "splitScreenDivider"
            else -> "type$type"
        }

        fun pollWaitMs(now: Long, target: Long, deadline: Long, refreshNanos: Long): Long {
            val remaining = (if (target > now) minOf(target, deadline) else deadline) - now
            return maxOf(1L, (minOf(refreshNanos, remaining) + 999_999L) / 1_000_000L)
        }

        fun sleepUntil(uptime: Long) { (uptime - SystemClock.uptimeMillis()).takeIf { it > 0 }?.let(Thread::sleep) }

        fun sha256(path: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(path).use { input ->
                val buf = ByteArray(65536)
                while (true) { val n = input.read(buf); if (n <= 0) break; digest.update(buf, 0, n) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
