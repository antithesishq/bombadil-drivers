package me.uzaaft.bombadil.jvmti

import android.app.Activity
import android.util.Log
import android.view.SurfaceControl
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inspector.WindowInspector
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.concurrent.Executor

internal fun hasVisibleExternalSurface(view: View): Boolean {
    if (view.visibility != View.VISIBLE || !view.isAttachedToWindow) return false
    if (view is SurfaceView || view is TextureView) return true
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) view.getChildAt(i)?.let { if (hasVisibleExternalSurface(it)) return true }
    }
    return false
}

/** Manages persistent API 34+ [RenderFence] instances across all visible window roots (main thread only). */
internal class RenderFenceTracker(private val executor: Executor) {
    @Volatile var fenceArmed: Boolean = false
    var globalDrawSeq: Long = 0L; private set
    private var lastSettledDrawSeq: Long = -1L
    private val fences = LinkedHashMap<View, RenderFence>()
    var onRenderCommit: (() -> Unit)? = null

    fun hasUnsettledDraw() = lastSettledDrawSeq >= 0L && globalDrawSeq > lastSettledDrawSeq
    fun markSettled() { lastSettledDrawSeq = globalDrawSeq }
    internal fun recordDraw() { globalDrawSeq++ }
    internal fun notifyCommit() { onRenderCommit?.invoke() }

    fun attachForActivity(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        fences.getOrPut(decor) { RenderFence(decor, executor, this) }.ensureAlive()
    }

    fun removeForView(decor: View) { fences.remove(decor)?.close() }

    fun clearUncommitted() {
        for (f in fences.values) f.clearUncommitted()
    }

    fun activeFences(resumedActivities: Set<Activity>): List<RenderFence> {
        val live = LinkedHashSet<View>()
        runCatching { WindowInspector.getGlobalWindowViews() }.getOrNull()?.forEach { v ->
            if (v.isAttachedToWindow && v.windowVisibility == View.VISIBLE && v.isShown && v.width > 0 && v.height > 0) {
                live.add(v)
                fences.getOrPut(v) { RenderFence(v, executor, this) }.ensureAlive()
            }
        }
        for (a in resumedActivities) {
            val decor = a.window?.peekDecorView()?.takeIf { it.isAttachedToWindow && it.visibility == View.VISIBLE } ?: continue
            if (live.add(decor)) {
                fences.getOrPut(decor) { RenderFence(decor, executor, this) }.ensureAlive()
            }
        }
        val iter = fences.entries.iterator()
        while (iter.hasNext()) {
            val (v, f) = iter.next()
            if (v !in live && !v.isAttachedToWindow) { f.close(); iter.remove() }
        }
        return live.mapNotNull { fences[it] }
    }

    fun hasExternalSurface(activeFences: List<RenderFence>) = activeFences.any { hasVisibleExternalSurface(it.view) }
}

internal class RenderFence(
    val view: View, private val executor: Executor, private val tracker: RenderFenceTracker,
) : ViewTreeObserver.OnDrawListener, View.OnAttachStateChangeListener {
    private var observer = view.viewTreeObserver
    var draws = 0L; private set
    var committed = 0L; private set
    private var closed = false

    init {
        view.addOnAttachStateChangeListener(this)
        if (observer.isAlive) observer.addOnDrawListener(this)
    }

    val hasUncommittedDraw get() = !closed && view.isAttachedToWindow && draws > committed
    val isPendingLayoutOrDraw get() = !closed && view.isAttachedToWindow && (view.isDirty || view.isLayoutRequested)

    fun ensureAlive() {
        if (!closed && !observer.isAlive) {
            observer = view.viewTreeObserver
            if (observer.isAlive) observer.addOnDrawListener(this)
        }
    }

    fun clearUncommitted() {
        committed = maxOf(committed, draws)
    }

    override fun onViewAttachedToWindow(v: View) {
        ensureAlive()
    }

    override fun onViewDetachedFromWindow(v: View) {
        if (draws > committed) {
            committed = draws
            tracker.notifyCommit()
        }
    }

    override fun onDraw() {
        if (closed || !view.isAttachedToWindow) return
        val nextFrame = draws + 1L
        tracker.recordDraw()
        val surface = if (tracker.fenceArmed && view.isHardwareAccelerated) view.rootSurfaceControl else null
        if (surface == null) { draws = nextFrame; committed = maxOf(committed, nextFrame); return }
        val owner = WeakReference(this)
        try {
            SurfaceControl.Transaction().use { tx ->
                tx.addTransactionCommittedListener(executor) {
                    owner.get()?.takeIf { !it.closed }?.let { f -> f.committed = maxOf(f.committed, nextFrame); f.tracker.notifyCommit() }
                }
                draws = nextFrame
                if (!surface.applyTransactionOnDraw(tx)) committed = maxOf(committed, nextFrame)
            }
        } catch (t: Throwable) {
            draws = nextFrame; committed = maxOf(committed, nextFrame)
            Log.w("BombadilJvmti", "render fence attach failed", t)
        }
    }

    fun close() {
        closed = true
        committed = maxOf(committed, draws)
        runCatching { view.removeOnAttachStateChangeListener(this) }
        if (observer.isAlive) runCatching { observer.removeOnDrawListener(this) }
    }
}
