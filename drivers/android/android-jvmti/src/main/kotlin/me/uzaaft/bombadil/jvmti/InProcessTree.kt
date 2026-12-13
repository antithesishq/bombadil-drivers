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
import android.webkit.WebView
import me.uzaaft.bombadil.helper.Tree
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/** Framework-independent in-process accessibility tree extractor & action dispatcher (main thread only). */
internal object InProcessTree {
    private const val TAG = "BombadilJvmti"
    private const val MAX_TREE_DEPTH = 128
    private val SYSTEM_BAR_BACKGROUNDS = setOf(android.R.id.statusBarBackground, android.R.id.navigationBarBackground)

    private class TraversalFallbackException(msg: String) : RuntimeException(msg)
    private class WalkState(var truncated: Boolean = false)

    data class Snapshot(val stateJson: String, val buildMs: Long, val hasExternalSurface: Boolean)
    data class ActOutcome(val done: Boolean, val fallback: Boolean = false, val fallbackTap: Boolean = false, val reason: String? = null)

    private sealed class NodeHandle(val rootViewRef: WeakReference<View>) {
        abstract fun freshInfo(): AccessibilityNodeInfo?
        abstract fun perform(actionId: Int, args: Bundle? = null): Boolean

        class RealView(val viewRef: WeakReference<View>, rootViewRef: WeakReference<View>) : NodeHandle(rootViewRef) {
            private fun live() = viewRef.get()?.takeIf { it.isAttachedToWindow && it.isShown }
            override fun freshInfo() = live()?.let { runCatching { it.createAccessibilityNodeInfo() }.getOrNull() }
            override fun perform(actionId: Int, args: Bundle?) = live()?.let { runCatching { it.performAccessibilityAction(actionId, args) }.getOrDefault(false) } ?: false
        }

        class Virtual(
            val hostViewRef: WeakReference<View>, val providerRef: WeakReference<AccessibilityNodeProvider>,
            val virtualId: Int, rootViewRef: WeakReference<View>,
        ) : NodeHandle(rootViewRef) {
            private fun provider() = hostViewRef.get()?.takeIf { it.isAttachedToWindow && it.isShown }?.let { providerRef.get() ?: it.accessibilityNodeProvider }
            override fun freshInfo() = provider()?.let { runCatching { it.createAccessibilityNodeInfo(virtualId) }.getOrNull() }
            override fun perform(actionId: Int, args: Bundle?) = provider()?.let { runCatching { it.performAction(virtualId, actionId, args) }.getOrDefault(false) } ?: false
        }
    }

    private fun declared(cls: Class<*>, name: String, vararg types: Class<*>) =
        runCatching { cls.getDeclaredMethod(name, *types).apply { isAccessible = true } }.getOrNull()

    private val getChildIdMethod by lazy { declared(AccessibilityNodeInfo::class.java, "getChildId", Int::class.javaPrimitiveType!!) }
    private val getVirtualDescendantIdMethod by lazy { declared(AccessibilityNodeInfo::class.java, "getVirtualDescendantId", Long::class.javaPrimitiveType!!) }
    private val getAccessibilityViewIdFromNodeIdMethod by lazy { declared(AccessibilityNodeInfo::class.java, "getAccessibilityViewId", Long::class.javaPrimitiveType!!) }
    private val getViewAccessibilityViewIdMethod by lazy { declared(View::class.java, "getAccessibilityViewId") }
    private val undefinedItemId by lazy {
        runCatching { AccessibilityNodeInfo::class.java.getDeclaredField("UNDEFINED_ITEM_ID").apply { isAccessible = true }.getInt(null) }.getOrDefault(Int.MAX_VALUE)
    }
    private val customA11yChildrenCache = ConcurrentHashMap<Class<*>, Boolean>()

    private var nodeCache: Map<String, NodeHandle> = emptyMap()

    fun clearCacheFor(view: View) {
        if (nodeCache.isNotEmpty()) nodeCache = nodeCache.filterValues { it.rootViewRef.get().let { rv -> rv != null && rv !== view } }
    }

    fun discoverFocusedActivity(): Activity? {
        val visible = visibleWindowsTopFirst()?.takeIf { ws -> ws.any { it.hasWindowFocus() } } ?: return null
        return visible.firstNotNullOfOrNull { findActivity(it)?.takeIf { a -> !a.isFinishing && !a.isDestroyed } }
    }

    fun capture(resumedActivities: Set<Activity>, defaultPackageName: String): Snapshot? {
        val start = SystemClock.uptimeMillis()
        if (resumedActivities.isEmpty() || resumedActivities.any { it.isFinishing || it.isDestroyed }) return null
        val visible = visibleWindowsTopFirst()?.takeIf { ws -> ws.any { it.hasWindowFocus() } } ?: return null
        val focusable = visible.firstOrNull {
            val p = it.layoutParams as? WindowManager.LayoutParams
            p == null || (p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        } ?: return null
        val actualFocused = visible.firstOrNull { it.hasWindowFocus() } ?: focusable

        val imeTop = imeTopPx(actualFocused)
        val windows = ArrayList<Tree.Window>()
        var activePackage: String? = null; var activeTitle: String? = null
        var topActivity: Activity? = null; var externalSurface = false
        val loc = IntArray(2)

        for ((i, view) in visible.withIndex()) {
            if (hasVisibleExternalSurface(view)) externalSurface = true
            val act = findActivity(view)
            if (topActivity == null && act != null) topActivity = act
            val title = act?.title?.toString()?.takeIf { it.isNotEmpty() }
                ?: (view.layoutParams as? WindowManager.LayoutParams)?.title?.toString()?.takeIf { '/' !in it } ?: ""
            val pkg = view.context?.packageName?.takeIf { it.isNotEmpty() } ?: defaultPackageName
            view.getLocationOnScreen(loc)
            val isFocused = view === actualFocused
            val walkState = WalkState()
            val rawRoot = try {
                walkView(view, view, 0, walkState)
            } catch (t: TraversalFallbackException) {
                Log.w(TAG, "in-process capture falling back to Helper: ${t.message}")
                return null
            } catch (t: Throwable) {
                Log.w(TAG, "in-process view/provider traversal failed: ${t.message}")
                return null
            } ?: return null
            val rootNode = if (imeTop != null) clipToIme(rawRoot, imeTop) else rawRoot
            val scaledW = (view.width * abs(view.scaleX)).roundToInt().coerceAtLeast(0)
            val scaledH = (view.height * abs(view.scaleY)).roundToInt().coerceAtLeast(0)
            windows.add(Tree.Window().apply {
                type = "application"; packageName = pkg; this.title = title; focused = isFocused; active = isFocused
                truncated = walkState.truncated
                layer = visible.size - i; left = loc[0]; top = loc[1]; right = loc[0] + scaledW; bottom = loc[1] + scaledH
                root = rootNode
            })
            if (isFocused && activePackage == null) { activePackage = pkg; activeTitle = title }
            val flags = (view.layoutParams as? WindowManager.LayoutParams)?.flags
            if (flags != null && (flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0 &&
                ((flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) == 0 ||
                    (flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0)
            ) {
                break
            }
        }
        if (windows.isEmpty() || activePackage == null) return null

        if (imeTop != null) {
            val wm = actualFocused.context?.getSystemService(WindowManager::class.java)
            val displayBounds = runCatching { wm?.currentWindowMetrics?.bounds }.getOrNull()
            val dm = actualFocused.resources?.displayMetrics
            actualFocused.getLocationOnScreen(loc)
            val dispLeft = displayBounds?.left ?: 0
            val dispRight = displayBounds?.right ?: dm?.widthPixels ?: (loc[0] + actualFocused.width)
            val dispBottom = displayBounds?.bottom ?: dm?.heightPixels ?: (loc[1] + actualFocused.height)
            windows.add(0, Tree.Window().apply {
                type = "inputMethod"; layer = Int.MAX_VALUE
                left = dispLeft; right = dispRight; bottom = dispBottom; top = imeTop
            })
        }

        val byId = Tree.build(windows).takeIf { it.isNotEmpty() } ?: return null
        nodeCache = HashMap<String, NodeHandle>(byId.size).apply {
            for ((id, n) in byId) (n.handle as? NodeHandle)?.let { put(id, it) }
        }
        val activityName = (topActivity ?: resumedActivities.lastOrNull())?.javaClass?.name
        return Snapshot(Tree.json(activePackage, activityName, activeTitle, windows), (SystemClock.uptimeMillis() - start).coerceAtLeast(0L), externalSurface)
    }

    fun performAct(
        resumedActivities: Set<Activity>, action: String, nodeId: String,
        text: String, replace: Boolean, direction: String, value: Float? = null,
    ): ActOutcome {
        if (resumedActivities.isEmpty() || resumedActivities.any { it.isFinishing || it.isDestroyed }) return ActOutcome(false, fallback = true, reason = "not_resumed")
        val visible = visibleWindowsTopFirst() ?: return ActOutcome(false, fallback = true, reason = "no_visible_windows")
        val focusedView = visible.firstOrNull { it.hasWindowFocus() } ?: return ActOutcome(false, fallback = true, reason = "unfocused")
        if (nodeId.isEmpty()) return ActOutcome(false, fallback = true, reason = "missing_node")
        val handle = nodeCache[nodeId] ?: return ActOutcome(false, fallback = true, reason = "not_in_cache")
        if (handle.rootViewRef.get()?.let(::isWindowVisible) != true) return ActOutcome(false, fallback = true, reason = "root_detached")
        val info = handle.freshInfo() ?: return ActOutcome(false, fallback = true, reason = "stale_node")
        val imeTop = imeTopPx(focusedView)
        if (imeTop != null && action in setOf("click", "longClick", "scroll")) {
            val r = Rect().also { info.getBoundsInScreen(it) }
            if (!r.isEmpty && r.top >= imeTop) return ActOutcome(false, fallback = false, reason = "obscured by ime")
        }

        return when (action) {
            "click" -> {
                if (!info.isEnabled) return ActOutcome(false, fallback = false, reason = "disabled")
                if (AccessibilityAction.ACTION_CLICK in info.actionList && handle.perform(AccessibilityNodeInfo.ACTION_CLICK)) ActOutcome(true)
                else ActOutcome(false, fallbackTap = true, reason = "needs_tap")
            }
            "longClick" -> {
                if (!info.isEnabled) return ActOutcome(false, fallback = false, reason = "disabled")
                if (AccessibilityAction.ACTION_LONG_CLICK in info.actionList && handle.perform(AccessibilityNodeInfo.ACTION_LONG_CLICK)) ActOutcome(true)
                else ActOutcome(false, fallbackTap = true, reason = "needs_long_tap")
            }
            "setText" -> {
                if (!info.isEditable) return ActOutcome(false, fallback = true, reason = "not_editable")
                if (!info.isEnabled) return ActOutcome(false, fallback = false, reason = "disabled")
                if (!info.isFocused) handle.perform(AccessibilityNodeInfo.ACTION_FOCUS)
                val effectiveReplace = replace || info.isPassword
                val current = if (info.isShowingHintText) "" else info.text?.toString() ?: ""
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, if (effectiveReplace) text else current + text)
                }
                if (handle.perform(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) ActOutcome(true) else ActOutcome(false, fallback = true, reason = "set_text_failed")
            }
            "setProgress" -> {
                if (!info.isEnabled) return ActOutcome(false, fallback = false, reason = "disabled")
                val v = value ?: return ActOutcome(false, fallback = false, reason = "missing_value")
                val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, v) }
                if (handle.perform(AccessibilityAction.ACTION_SET_PROGRESS.id, args)) ActOutcome(true)
                else ActOutcome(false, fallback = true, reason = "set_progress_failed")
            }
            "enter" -> {
                if (!info.isEnabled) return ActOutcome(false, fallback = false, reason = "disabled")
                if ((AccessibilityAction.ACTION_IME_ENTER in info.actionList || info.isEditable) &&
                    handle.perform(AccessibilityAction.ACTION_IME_ENTER.id)
                ) ActOutcome(true)
                else ActOutcome(false, fallback = true, reason = "needs_key_enter")
            }
            "scroll" -> performScroll(handle, info, direction)
            else -> ActOutcome(false, fallback = true, reason = "unsupported_action")
        }
    }

    private fun performScroll(handle: NodeHandle, info: AccessibilityNodeInfo, direction: String): ActOutcome {
        val (dir, rel, oppDir, oppRel) = when (direction) {
            "down" -> listOf(AccessibilityAction.ACTION_SCROLL_DOWN, AccessibilityAction.ACTION_SCROLL_FORWARD, AccessibilityAction.ACTION_SCROLL_UP, AccessibilityAction.ACTION_SCROLL_BACKWARD)
            "up" -> listOf(AccessibilityAction.ACTION_SCROLL_UP, AccessibilityAction.ACTION_SCROLL_BACKWARD, AccessibilityAction.ACTION_SCROLL_DOWN, AccessibilityAction.ACTION_SCROLL_FORWARD)
            "right" -> listOf(AccessibilityAction.ACTION_SCROLL_RIGHT, AccessibilityAction.ACTION_SCROLL_FORWARD, AccessibilityAction.ACTION_SCROLL_LEFT, AccessibilityAction.ACTION_SCROLL_BACKWARD)
            "left" -> listOf(AccessibilityAction.ACTION_SCROLL_LEFT, AccessibilityAction.ACTION_SCROLL_BACKWARD, AccessibilityAction.ACTION_SCROLL_RIGHT, AccessibilityAction.ACTION_SCROLL_FORWARD)
            else -> return ActOutcome(false, fallback = true, reason = "unknown_direction")
        }
        val actions = info.actionList
        val vertical = direction == "down" || direction == "up"
        val hasVertical = AccessibilityAction.ACTION_SCROLL_UP in actions || AccessibilityAction.ACTION_SCROLL_DOWN in actions
        val hasHorizontal = AccessibilityAction.ACTION_SCROLL_LEFT in actions || AccessibilityAction.ACTION_SCROLL_RIGHT in actions
        val hasOrthogonal = if (vertical) hasHorizontal else hasVertical
        val hasSameAxis = if (vertical) hasVertical else hasHorizontal

        if (dir in actions) return if (handle.perform(dir.id)) ActOutcome(true) else ActOutcome(false, reason = "at the end")
        if (oppDir in actions) return ActOutcome(false, reason = "at the end")
        if (!hasOrthogonal && !hasSameAxis) {
            if (rel in actions) return if (handle.perform(rel.id)) ActOutcome(true) else ActOutcome(false, reason = "at the end")
            if (oppRel in actions) return ActOutcome(false, reason = "at the end")
        }
        return ActOutcome(false, fallback = true, reason = "needs_swipe")
    }

    private fun isComposeOrWebView(view: View): Boolean {
        val name = view.javaClass.name
        return name.endsWith(".AndroidComposeView") || view is WebView
    }

    private fun overridesAddChildrenForAccessibility(view: ViewGroup): Boolean =
        customA11yChildrenCache.computeIfAbsent(view.javaClass) { cls ->
            runCatching {
                cls.getMethod("addChildrenForAccessibility", ArrayList::class.java).declaringClass != ViewGroup::class.java
            }.getOrDefault(false)
        }

    private fun walkView(view: View, rootView: View, depth: Int, walkState: WalkState): Tree.Node? {
        if (depth > MAX_TREE_DEPTH) {
            walkState.truncated = true
            return null
        }
        val provider = view.accessibilityNodeProvider
        if (provider != null) {
            if (getChildIdMethod == null || getVirtualDescendantIdMethod == null) {
                throw TraversalFallbackException("AccessibilityNodeProvider reflection unavailable for ${view.javaClass.name}")
            }
            val hostInfo = provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                ?: throw TraversalFallbackException("createAccessibilityNodeInfo(HOST_VIEW_ID) returned null for ${view.javaClass.name}")
            if (!hostInfo.isVisibleToUser && !view.getGlobalVisibleRect(Rect())) return null
            val embedded = lazy(LazyThreadSafetyMode.NONE) { indexEmbeddedChildViews(view) }
            return walkProviderNode(view, provider, AccessibilityNodeProvider.HOST_VIEW_ID, hostInfo, rootView, embedded, depth, walkState)
        }
        if (isComposeOrWebView(view)) {
            throw TraversalFallbackException("${view.javaClass.name} has no AccessibilityNodeProvider")
        }
        val info = view.createAccessibilityNodeInfo() ?: return null
        val isZeroSizeGroup = view is ViewGroup && (view.width <= 0 || view.height <= 0) && view.isShown
        if (!info.isVisibleToUser && !isZeroSizeGroup) return null

        val fallbackId = if (view.id == View.NO_ID || (view.id ushr 24) == 0) "" else runCatching { view.resources.getResourceName(view.id) }.getOrDefault("")
        val node = toTreeNode(info, NodeHandle.RealView(WeakReference(view), WeakReference(rootView)), fallbackId)
        if (view is ViewGroup && view.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS) {
            if (depth >= MAX_TREE_DEPTH) {
                if (view.childCount > 0) walkState.truncated = true
            } else if (overridesAddChildrenForAccessibility(view)) {
                val a11yChildren = ArrayList<View>()
                if (runCatching { view.addChildrenForAccessibility(a11yChildren); true }.getOrDefault(false)) {
                    for (child in a11yChildren) {
                        if (child.visibility == View.VISIBLE && child.id !in SYSTEM_BAR_BACKGROUNDS) {
                            walkView(child, rootView, depth + 1, walkState)?.let(node.children::add)
                        }
                    }
                } else {
                    walkDirectChildren(view, rootView, depth, walkState, node)
                }
            } else {
                walkDirectChildren(view, rootView, depth, walkState, node)
            }
        }
        return node
    }

    private fun walkDirectChildren(view: ViewGroup, rootView: View, depth: Int, walkState: WalkState, parent: Tree.Node) {
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i) ?: continue
            if (child.visibility == View.VISIBLE &&
                child.id !in SYSTEM_BAR_BACKGROUNDS &&
                child.importantForAccessibility != View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            ) {
                walkView(child, rootView, depth + 1, walkState)?.let(parent.children::add)
            }
        }
    }

    private fun walkProviderNode(
        hostView: View, provider: AccessibilityNodeProvider, virtualId: Int, info: AccessibilityNodeInfo,
        rootView: View, embeddedChildren: Lazy<Map<Int, View>>, depth: Int, walkState: WalkState,
    ): Tree.Node {
        val node = toTreeNode(info, NodeHandle.Virtual(WeakReference(hostView), WeakReference(provider), virtualId, WeakReference(rootView)), "")
        if (depth >= MAX_TREE_DEPTH) {
            if (info.childCount > 0) walkState.truncated = true
            return node
        }
        val childIdFn = getChildIdMethod ?: throw TraversalFallbackException("getChildId unavailable")
        val virtualIdFn = getVirtualDescendantIdMethod ?: throw TraversalFallbackException("getVirtualDescendantId unavailable")
        val viewIdFn = getAccessibilityViewIdFromNodeIdMethod
        for (i in 0 until info.childCount) {
            val packed = childIdFn.invoke(info, i) as Long
            val childVirt = virtualIdFn.invoke(null, packed) as Int
            if (childVirt != undefinedItemId && childVirt != AccessibilityNodeProvider.HOST_VIEW_ID) {
                val childInfo = provider.createAccessibilityNodeInfo(childVirt) ?: continue
                if (!childInfo.isVisibleToUser && childInfo.childCount == 0) continue
                val childNode = walkProviderNode(hostView, provider, childVirt, childInfo, rootView, embeddedChildren, depth + 1, walkState)
                if (!childInfo.isVisibleToUser) { childNode.left = 0; childNode.top = 0; childNode.right = 0; childNode.bottom = 0 }
                node.children.add(childNode)
            } else if (viewIdFn != null) {
                val embedded = embeddedChildren.value[viewIdFn.invoke(null, packed) as Int]?.takeIf { it.visibility == View.VISIBLE } ?: continue
                walkView(embedded, rootView, depth + 1, walkState)?.let(node.children::add)
            } else if (hostView is ViewGroup && hostView.childCount > 0) {
                throw TraversalFallbackException("getAccessibilityViewId unavailable for embedded child in ${hostView.javaClass.name}")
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

    private fun extractScrollDirs(actions: List<AccessibilityAction>): List<String> {
        val dirs = ArrayList<String>(4)
        if (AccessibilityAction.ACTION_SCROLL_UP in actions) dirs.add("up")
        if (AccessibilityAction.ACTION_SCROLL_DOWN in actions) dirs.add("down")
        if (AccessibilityAction.ACTION_SCROLL_LEFT in actions) dirs.add("left")
        if (AccessibilityAction.ACTION_SCROLL_RIGHT in actions) dirs.add("right")
        return dirs
    }

    private fun toTreeNode(info: AccessibilityNodeInfo, handle: NodeHandle, fallbackResourceId: String): Tree.Node {
        val r = Rect().also { info.getBoundsInScreen(it) }
        val actions = info.actionList
        val dirs = extractScrollDirs(actions)
        return Tree.Node().apply {
            this.handle = handle
            resourceId = (info.viewIdResourceName?.toString() ?: "").ifEmpty { fallbackResourceId }
            className = info.className?.toString() ?: ""
            text = info.text?.toString() ?: ""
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
    }

    private fun imeTopPx(focusedView: View): Int? {
        val insets = focusedView.rootWindowInsets ?: return null
        if (!insets.isVisible(WindowInsets.Type.ime())) return null
        val h = insets.getInsets(WindowInsets.Type.ime()).bottom
        if (h <= 0) return null
        val wm = focusedView.context?.getSystemService(WindowManager::class.java)
        val displayBounds = runCatching { wm?.currentWindowMetrics?.bounds }.getOrNull()
        val dm = focusedView.resources?.displayMetrics
        val loc = IntArray(2).also { focusedView.getLocationOnScreen(it) }
        val dispBottom = displayBounds?.bottom ?: dm?.heightPixels ?: (loc[1] + focusedView.height)
        return (dispBottom - h).coerceAtLeast(0)
    }

    /** Clips application nodes against the visible IME window so nodes hidden behind the keyboard are never exposed. */
    private fun clipToIme(node: Tree.Node, imeTop: Int): Tree.Node? {
        if (node.children.isNotEmpty()) {
            val kept = ArrayList<Tree.Node>(node.children.size)
            for (c in node.children) clipToIme(c, imeTop)?.let(kept::add)
            node.children = kept
        }
        if (!node.isEmpty) {
            if (node.top >= imeTop) {
                if (node.children.isEmpty()) return null
                node.left = 0; node.top = 0; node.right = 0; node.bottom = 0
            } else if (node.bottom > imeTop) {
                node.bottom = imeTop
            }
        }
        return node
    }

    private fun windowZRank(v: View): Int {
        val type = (v.layoutParams as? WindowManager.LayoutParams)?.type ?: WindowManager.LayoutParams.TYPE_BASE_APPLICATION
        return if (type == WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA) 0 else type
    }

    private fun visibleWindowsTopFirst(): List<View>? =
        runCatching { WindowInspector.getGlobalWindowViews() }.getOrNull()
            ?.asReversed()
            ?.filter(::isWindowVisible)
            ?.sortedByDescending(::windowZRank)
            ?.takeIf { it.isNotEmpty() }

    private fun isWindowVisible(v: View) = v.isAttachedToWindow && v.windowVisibility == View.VISIBLE && v.isShown && v.width > 0 && v.height > 0

    private fun findActivity(view: View): Activity? {
        var ctx: Context? = view.context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return null
    }
}
