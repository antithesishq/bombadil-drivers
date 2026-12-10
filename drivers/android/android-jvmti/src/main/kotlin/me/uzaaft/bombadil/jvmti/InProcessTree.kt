package me.uzaaft.bombadil.jvmti

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inspector.WindowInspector
import me.uzaaft.bombadil.helper.Tree
import java.lang.ref.WeakReference

/**
 * Framework-independent in-process OS accessibility tree extractor and action
 * dispatcher across Views, Jetpack Compose, Flutter, React Native, and WebView:
 *   - Enumerates all app windows in Z-order via public API 29+
 *     [WindowInspector.getGlobalWindowViews].
 *   - Walks regular [View]/[ViewGroup] hierarchies directly via
 *     [View.createAccessibilityNodeInfo] and virtual subtrees directly via
 *     [View.getAccessibilityNodeProvider] ->
 *     [AccessibilityNodeProvider.createAccessibilityNodeInfo] (direct
 *     in-process traversal with zero Binder IPC and no persistent accessibility
 *     connection state slowing down frames).
 *   - Dispatches actions directly via [View.performAccessibilityAction] /
 *     [AccessibilityNodeProvider.performAction].
 *   - Uses shared [Tree] so node IDs and JSON schema match `Helper.tree()`.
 *
 * Strictly main-thread only.
 */
internal object InProcessTree {
    private const val TAG = "BombadilJvmti"
    private const val MAX_TREE_DEPTH = 64
    private val SYSTEM_BAR_BACKGROUNDS = setOf(
        android.R.id.statusBarBackground,
        android.R.id.navigationBarBackground,
    )

    data class Snapshot(
        val stateJson: String,
        val buildMs: Long,
        val hasExternalSurface: Boolean,
    )

    data class ActOutcome(
        val done: Boolean,
        val fallback: Boolean = false,
        val fallbackTap: Boolean = false,
        val reason: String? = null,
    )

    private sealed class NodeHandle {
        abstract val rootViewRef: WeakReference<View>
        abstract fun freshInfo(): AccessibilityNodeInfo?
        abstract fun perform(actionId: Int, args: Bundle? = null): Boolean

        class RealView(
            val viewRef: WeakReference<View>,
            override val rootViewRef: WeakReference<View>,
        ) : NodeHandle() {
            override fun freshInfo(): AccessibilityNodeInfo? {
                val v = viewRef.get() ?: return null
                if (!v.isAttachedToWindow || !v.isShown) return null
                return runCatching { v.createAccessibilityNodeInfo() }.getOrNull()
            }

            override fun perform(actionId: Int, args: Bundle?): Boolean {
                val v = viewRef.get() ?: return false
                if (!v.isAttachedToWindow || !v.isShown) return false
                return runCatching { v.performAccessibilityAction(actionId, args) }.getOrDefault(false)
            }
        }

        class Virtual(
            val hostViewRef: WeakReference<View>,
            val providerRef: WeakReference<AccessibilityNodeProvider>,
            val virtualId: Int,
            override val rootViewRef: WeakReference<View>,
        ) : NodeHandle() {
            override fun freshInfo(): AccessibilityNodeInfo? {
                val host = hostViewRef.get() ?: return null
                if (!host.isAttachedToWindow || !host.isShown) return null
                val provider = providerRef.get() ?: host.accessibilityNodeProvider ?: return null
                return runCatching { provider.createAccessibilityNodeInfo(virtualId) }.getOrNull()
            }

            override fun perform(actionId: Int, args: Bundle?): Boolean {
                val host = hostViewRef.get() ?: return false
                if (!host.isAttachedToWindow || !host.isShown) return false
                val provider = providerRef.get() ?: host.accessibilityNodeProvider ?: return false
                return runCatching { provider.performAction(virtualId, actionId, args) }.getOrDefault(false)
            }
        }
    }

    // Cached reflection for packed 64-bit child IDs returned by AccessibilityNodeProvider.
    private val getChildIdMethod by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java
                .getDeclaredMethod("getChildId", Int::class.javaPrimitiveType!!)
                .apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "AccessibilityNodeInfo.getChildId unavailable: ${it.message}") }.getOrNull()
    }

    private val getVirtualDescendantIdMethod by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java
                .getDeclaredMethod("getVirtualDescendantId", Long::class.javaPrimitiveType!!)
                .apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "AccessibilityNodeInfo.getVirtualDescendantId unavailable: ${it.message}") }.getOrNull()
    }

    private val getAccessibilityViewIdFromNodeIdMethod by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java
                .getDeclaredMethod("getAccessibilityViewId", Long::class.javaPrimitiveType!!)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private val getViewAccessibilityViewIdMethod by lazy {
        runCatching {
            View::class.java
                .getDeclaredMethod("getAccessibilityViewId")
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private val undefinedItemId: Int by lazy {
        runCatching {
            AccessibilityNodeInfo::class.java
                .getDeclaredField("UNDEFINED_ITEM_ID")
                .apply { isAccessible = true }
                .getInt(null)
        }.getOrDefault(Int.MAX_VALUE)
    }

    private val canWalkProviderDirectly: Boolean
        get() = getChildIdMethod != null && getVirtualDescendantIdMethod != null

    private var nodeCache: Map<String, NodeHandle> = emptyMap()

    fun clearCacheFor(view: View) {
        if (nodeCache.isEmpty()) return
        nodeCache = nodeCache.filterValues { handle ->
            val rv = handle.rootViewRef.get()
            rv != null && rv !== view
        }
    }

    /**
     * Discovers any currently visible, focused, non-finishing [Activity] from
     * [WindowInspector.getGlobalWindowViews]. Handles the cold-start race where
     * `MainActivity.onResume()` ran before `registerActivityLifecycleCallbacks`.
     */
    fun discoverFocusedActivity(): Activity? {
        val visibleTopFirst = visibleWindowsTopFirst() ?: return null
        if (visibleTopFirst.none { it.hasWindowFocus() }) return null
        for (view in visibleTopFirst) {
            val act = findActivity(view)
            if (act != null && !act.isFinishing && !act.isDestroyed) return act
        }
        return null
    }

    /**
     * Captures the in-process accessibility tree for all visible app windows
     * and refreshes [nodeCache] for subsequent [performAct] calls.
     *
     * Returns `null` (`inProcess = false`, triggering fallback to `Helper.tree()`)
     * whenever no app activity is resumed, an activity is finishing, no app window
     * holds input focus (system dialog / permission prompt / foreign app), or
     * direct provider traversal is unavailable.
     */
    fun capture(resumedActivities: Set<Activity>, defaultPackageName: String): Snapshot? {
        val start = SystemClock.uptimeMillis()
        if (resumedActivities.isEmpty() || resumedActivities.any { it.isFinishing || it.isDestroyed }) {
            return null
        }

        val visibleTopFirst = visibleWindowsTopFirst() ?: return null
        val focusable = topFocusable(visibleTopFirst) ?: return null
        // Require at least one app window to hold window focus: if a system dialog,
        // permission prompt, or foreign app is in front, ALL app windows lose focus.
        // Checking `any` (rather than only `focusable`) avoids spurious fallback during
        // the ~2–5 ms handoff while focus transfers from MainActivity to a newly attached
        // in-app Dialog (e.g. Compose Settings dialog).
        if (visibleTopFirst.none { it.hasWindowFocus() }) {
            return null
        }

        val windows = ArrayList<Tree.Window>()
        var activePackage: String? = null
        var activeTitle: String? = null
        var topActivity: Activity? = null
        var externalSurface = false
        val loc = IntArray(2)

        for ((i, view) in visibleTopFirst.withIndex()) {
            if (hasVisibleExternalSurface(view)) externalSurface = true

            val act = findActivity(view)
            if (topActivity == null && act != null) topActivity = act

            val title = act?.title?.toString()?.takeIf { it.isNotEmpty() } ?: windowTitle(view)
            val pkg = view.context?.packageName?.takeIf { it.isNotEmpty() } ?: defaultPackageName

            view.getLocationOnScreen(loc)
            val window = Tree.Window()
            window.type = "application"
            window.packageName = pkg
            window.title = title
            // Mark the topmost focusable app window focused/active when focus is
            // currently inside our app (including brief in-app Dialog focus handoff).
            val isFocusedWindow = view.hasWindowFocus() || (view === focusable)
            window.focused = isFocusedWindow
            window.active = isFocusedWindow
            window.layer = visibleTopFirst.size - i
            window.left = loc[0]
            window.top = loc[1]
            window.right = loc[0] + view.width
            window.bottom = loc[1] + view.height

            val rootNode = runCatching { walkView(view, rootView = view, depth = 0) }.onFailure {
                Log.w(TAG, "in-process view/provider traversal failed: ${it.message}")
            }.getOrNull() ?: return null

            window.root = rootNode
            windows.add(window)
            if (window.active && activePackage == null) {
                activePackage = pkg
                activeTitle = title
            }
            if (isModal(view)) break
        }

        if (windows.isEmpty() || activePackage == null) {
            return null
        }

        buildKeyboardWindow(focusable)?.let { windows.add(0, it) }

        val byId = Tree.build(windows)
        if (byId.isEmpty()) {
            return null
        }

        val newCache = HashMap<String, NodeHandle>(byId.size)
        for ((id, node) in byId) {
            val handle = node.handle as? NodeHandle
            if (handle != null) newCache[id] = handle
        }
        nodeCache = newCache

        val activityName = (topActivity ?: resumedActivities.lastOrNull())?.javaClass?.name
        val stateJson = Tree.json(activePackage, activityName, activeTitle, windows)
        val buildMs = (SystemClock.uptimeMillis() - start).coerceAtLeast(0L)
        return Snapshot(
            stateJson = stateJson,
            buildMs = buildMs,
            hasExternalSurface = externalSurface,
        )
    }

    /**
     * Dispatches `click`, `longClick`, `setText`, or `scroll` directly on the
     * cached [View] or [AccessibilityNodeProvider] virtual node in-process.
     */
    fun performAct(
        resumedActivities: Set<Activity>,
        action: String,
        nodeId: String,
        text: String,
        replace: Boolean,
        direction: String,
    ): ActOutcome {
        if (resumedActivities.isEmpty() || resumedActivities.any { it.isFinishing || it.isDestroyed }) {
            return ActOutcome(done = false, fallback = true, reason = "not_resumed")
        }
        val visibleTopFirst = visibleWindowsTopFirst()
            ?: return ActOutcome(done = false, fallback = true, reason = "no_visible_windows")
        if (visibleTopFirst.none { it.hasWindowFocus() }) {
            return ActOutcome(done = false, fallback = true, reason = "unfocused")
        }

        if (nodeId.isEmpty()) {
            return ActOutcome(done = false, fallback = true, reason = "missing_node")
        }
        val handle = nodeCache[nodeId]
            ?: return ActOutcome(done = false, fallback = true, reason = "not_in_cache")
        val rootView = handle.rootViewRef.get()
        if (rootView == null || !isWindowVisible(rootView)) {
            return ActOutcome(done = false, fallback = true, reason = "root_detached")
        }
        val info = handle.freshInfo()
            ?: return ActOutcome(done = false, fallback = true, reason = "stale_node")

        return when (action) {
            "click" -> {
                if (info.actionList.contains(AccessibilityAction.ACTION_CLICK) &&
                    handle.perform(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    ActOutcome(done = true)
                } else {
                    ActOutcome(done = false, fallbackTap = true, reason = "needs_tap")
                }
            }

            "longClick" -> {
                if (info.actionList.contains(AccessibilityAction.ACTION_LONG_CLICK) &&
                    handle.perform(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                ) {
                    ActOutcome(done = true)
                } else {
                    ActOutcome(done = false, fallbackTap = true, reason = "needs_long_tap")
                }
            }

            "setText" -> {
                if (!info.isEditable) {
                    return ActOutcome(done = false, fallback = true, reason = "not_editable")
                }
                var current = info.text?.toString() ?: ""
                if (info.isShowingHintText) current = ""
                val nextText = if (replace) text else current + text
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, nextText)
                }
                if (handle.perform(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    ActOutcome(done = true)
                } else {
                    ActOutcome(done = false, fallback = true, reason = "set_text_failed")
                }
            }

            "scroll" -> performScroll(handle, info, direction)

            else -> ActOutcome(done = false, fallback = true, reason = "unsupported_action")
        }
    }

    private fun performScroll(handle: NodeHandle, info: AccessibilityNodeInfo, direction: String): ActOutcome {
        val (directional, relative, oppositeDirectional, oppositeRelative) = when (direction) {
            "down" -> listOf(
                AccessibilityAction.ACTION_SCROLL_DOWN,
                AccessibilityAction.ACTION_SCROLL_FORWARD,
                AccessibilityAction.ACTION_SCROLL_UP,
                AccessibilityAction.ACTION_SCROLL_BACKWARD,
            )
            "up" -> listOf(
                AccessibilityAction.ACTION_SCROLL_UP,
                AccessibilityAction.ACTION_SCROLL_BACKWARD,
                AccessibilityAction.ACTION_SCROLL_DOWN,
                AccessibilityAction.ACTION_SCROLL_FORWARD,
            )
            "right" -> listOf(
                AccessibilityAction.ACTION_SCROLL_RIGHT,
                AccessibilityAction.ACTION_SCROLL_FORWARD,
                AccessibilityAction.ACTION_SCROLL_LEFT,
                AccessibilityAction.ACTION_SCROLL_BACKWARD,
            )
            "left" -> listOf(
                AccessibilityAction.ACTION_SCROLL_LEFT,
                AccessibilityAction.ACTION_SCROLL_BACKWARD,
                AccessibilityAction.ACTION_SCROLL_RIGHT,
                AccessibilityAction.ACTION_SCROLL_FORWARD,
            )
            else -> return ActOutcome(done = false, fallback = true, reason = "unknown_direction")
        }
        val actions = info.actionList
        if (actions.contains(directional)) {
            return if (handle.perform(directional.id)) {
                ActOutcome(done = true)
            } else {
                ActOutcome(done = false, reason = "at the end")
            }
        }
        if (actions.contains(relative)) {
            return if (handle.perform(relative.id)) {
                ActOutcome(done = true)
            } else {
                ActOutcome(done = false, reason = "at the end")
            }
        }
        if (actions.contains(oppositeDirectional) || actions.contains(oppositeRelative)) {
            return ActOutcome(done = false, reason = "at the end")
        }
        return ActOutcome(done = false, fallback = true, reason = "needs_swipe")
    }

    private fun walkView(view: View, rootView: View, depth: Int): Tree.Node? {
        if (depth > MAX_TREE_DEPTH) return null
        val provider = view.accessibilityNodeProvider
        if (provider != null) {
            if (!canWalkProviderDirectly) return null
            val hostInfo = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                ?: return null
            val embeddedChildren = lazy(LazyThreadSafetyMode.NONE) { indexEmbeddedChildViews(view) }
            return walkProviderNode(
                hostView = view,
                provider = provider,
                virtualId = AccessibilityNodeProvider.HOST_VIEW_ID,
                info = hostInfo,
                rootView = rootView,
                embeddedChildren = embeddedChildren,
                depth = depth,
            )
        }

        val info = view.createAccessibilityNodeInfo() ?: return null
        val node = toTreeNode(
            info = info,
            handle = NodeHandle.RealView(WeakReference(view), WeakReference(rootView)),
            fallbackResourceId = resourceName(view),
        )
        if (view is ViewGroup &&
            view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS &&
            depth < MAX_TREE_DEPTH
        ) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (child.visibility != View.VISIBLE || child.id in SYSTEM_BAR_BACKGROUNDS) continue
                val childNode = walkView(child, rootView, depth + 1) ?: continue
                node.children.add(childNode)
            }
        }
        return node
    }

    private fun walkProviderNode(
        hostView: View,
        provider: AccessibilityNodeProvider,
        virtualId: Int,
        info: AccessibilityNodeInfo,
        rootView: View,
        embeddedChildren: Lazy<Map<Int, View>>,
        depth: Int,
    ): Tree.Node {
        val handle = NodeHandle.Virtual(
            hostViewRef = WeakReference(hostView),
            providerRef = WeakReference(provider),
            virtualId = virtualId,
            rootViewRef = WeakReference(rootView),
        )
        val node = toTreeNode(info = info, handle = handle, fallbackResourceId = "")
        if (depth >= MAX_TREE_DEPTH) return node

        val childIdFn = getChildIdMethod ?: return node
        val virtualIdFn = getVirtualDescendantIdMethod ?: return node
        val viewIdFn = getAccessibilityViewIdFromNodeIdMethod
        val count = info.childCount
        for (i in 0 until count) {
            val packedId = childIdFn.invoke(info, i) as Long
            val childVirtualId = virtualIdFn.invoke(null, packedId) as Int
            if (childVirtualId != undefinedItemId && childVirtualId != AccessibilityNodeProvider.HOST_VIEW_ID) {
                val childInfo = provider.createAccessibilityNodeInfo(childVirtualId) ?: continue
                if (!childInfo.isVisibleToUser) continue
                node.children.add(
                    walkProviderNode(
                        hostView = hostView,
                        provider = provider,
                        virtualId = childVirtualId,
                        info = childInfo,
                        rootView = rootView,
                        embeddedChildren = embeddedChildren,
                        depth = depth + 1,
                    ),
                )
            } else if (viewIdFn != null) {
                // Embedded real View inside an AccessibilityNodeProvider (e.g. Compose AndroidView).
                val childViewId = viewIdFn.invoke(null, packedId) as Int
                val embedded = embeddedChildren.value[childViewId] ?: continue
                if (embedded.visibility != View.VISIBLE) continue
                val childNode = walkView(embedded, rootView, depth + 1) ?: continue
                node.children.add(childNode)
            }
        }
        return node
    }

    private fun indexEmbeddedChildViews(host: View): Map<Int, View> {
        val fn = getViewAccessibilityViewIdMethod ?: return emptyMap()
        if (host !is ViewGroup || host.childCount == 0) return emptyMap()
        val map = HashMap<Int, View>()
        fun collect(vg: ViewGroup) {
            for (i in 0 until vg.childCount) {
                val child = vg.getChildAt(i) ?: continue
                runCatching { fn.invoke(child) as Int }.getOrNull()?.let { map[it] = child }
                if (child is ViewGroup) collect(child)
            }
        }
        collect(host)
        return map
    }

    private fun toTreeNode(
        info: AccessibilityNodeInfo,
        handle: NodeHandle,
        fallbackResourceId: String,
    ): Tree.Node {
        val node = Tree.Node()
        node.handle = handle
        val rawResId = str(info.viewIdResourceName)
        node.resourceId = if (rawResId.isNotEmpty()) rawResId else fallbackResourceId
        node.className = str(info.className)
        node.text = str(info.text)
        node.desc = str(info.contentDescription)
        node.clickable = info.isClickable
        node.longClickable = info.isLongClickable
        node.scrollable = info.isScrollable
        node.enabled = info.isEnabled
        node.checkable = info.isCheckable
        node.checked = info.isChecked
        node.selected = info.isSelected
        node.focused = info.isFocused
        node.editable = info.isEditable
        if (node.editable && info.isShowingHintText) node.text = ""
        val r = Rect()
        info.getBoundsInScreen(r)
        node.left = r.left
        node.top = r.top
        node.right = r.right
        node.bottom = r.bottom
        return node
    }

    private fun resourceName(view: View): String {
        if (view.id == View.NO_ID || (view.id ushr 24) == 0) return ""
        return runCatching { view.resources.getResourceName(view.id) }.getOrDefault("")
    }

    private fun visibleWindowsTopFirst(): List<View>? {
        val raw = runCatching { WindowInspector.getGlobalWindowViews() }.getOrNull() ?: return null
        val visible = raw.asReversed().filter { isWindowVisible(it) }
        return visible.takeIf { it.isNotEmpty() }
    }

    private fun isWindowVisible(view: View): Boolean =
        view.isAttachedToWindow && view.windowVisibility == View.VISIBLE && view.isShown &&
            view.width > 0 && view.height > 0

    private fun topFocusable(windowsTopFirst: List<View>): View? = windowsTopFirst.firstOrNull { view ->
        val params = view.layoutParams as? WindowManager.LayoutParams
        params == null || (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
    }

    private fun isModal(view: View): Boolean {
        val flags = (view.layoutParams as? WindowManager.LayoutParams)?.flags ?: return false
        return (flags and (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)) == 0
    }

    private fun findActivity(view: View): Activity? {
        var ctx: Context? = view.context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }

    private fun windowTitle(view: View): String {
        val raw = (view.layoutParams as? WindowManager.LayoutParams)?.title?.toString() ?: return ""
        return if ('/' in raw) "" else raw
    }

    private fun buildKeyboardWindow(front: View): Tree.Window? {
        val insets = front.rootWindowInsets ?: return null
        if (!insets.isVisible(WindowInsets.Type.ime())) return null
        val height = insets.getInsets(WindowInsets.Type.ime()).bottom
        val loc = IntArray(2)
        front.getLocationOnScreen(loc)
        return Tree.Window().apply {
            type = "inputMethod"
            layer = Int.MAX_VALUE
            left = loc[0]
            right = loc[0] + front.width
            bottom = loc[1] + front.height
            top = bottom - height
        }
    }

    private fun str(s: CharSequence?): String = s?.toString() ?: ""
}
