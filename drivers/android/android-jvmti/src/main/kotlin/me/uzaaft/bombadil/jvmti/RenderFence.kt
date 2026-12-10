package me.uzaaft.bombadil.jvmti

import android.app.Activity
import android.util.Log
import android.view.SurfaceControl
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.concurrent.Executor

private const val RENDER_FENCE_TAG = "BombadilJvmti"

/**
 * Scans [view] and its descendants for any visible, attached [SurfaceView] or
 * [TextureView] whose frames may bypass normal View invalidation.
 */
internal fun hasVisibleExternalSurface(view: View): Boolean {
    if (view.visibility != View.VISIBLE || !view.isAttachedToWindow) return false
    if (view is SurfaceView || view is TextureView) return true
    if (view is ViewGroup) {
        for (i in 0 until view.childCount) {
            val child = view.getChildAt(i)
            if (child != null && hasVisibleExternalSurface(child)) return true
        }
    }
    return false
}

/**
 * Manages persistent API 34+ [RenderFence] instances across active DecorViews,
 * along with [fenceArmed] gating and monotonic draw sequence tracking so draws
 * between consecutive idle waits are observed without allocating transactions
 * during normal animations.
 *
 * Main thread only (except [fenceArmed], which is volatile).
 */
internal class RenderFenceTracker(private val executor: Executor) {
    /**
     * Armed strictly during an active `awaitIdle(..., renderFence = true)` wait
     * so normal draws/animations allocate zero [SurfaceControl.Transaction]s.
     */
    @Volatile
    var fenceArmed: Boolean = false

    /**
     * Monotonic main-thread draw counter across all active DecorViews so draws
     * occurring between consecutive `idle` calls (e.g. during action dispatch)
     * are still observed and never misreported as `frames == 0`.
     */
    var globalDrawSeq: Long = 0L
        private set

    private var lastSettledDrawSeq: Long = -1L
    private val fences = LinkedHashMap<View, RenderFence>()

    var onRenderCommit: (() -> Unit)? = null

    fun hasUnsettledDraw(): Boolean = lastSettledDrawSeq >= 0L && globalDrawSeq > lastSettledDrawSeq

    fun markSettled() {
        lastSettledDrawSeq = globalDrawSeq
    }

    internal fun recordDraw() {
        globalDrawSeq++
    }

    internal fun notifyCommit() {
        onRenderCommit?.invoke()
    }

    fun attachForActivity(activity: Activity) {
        val decor = activity.window?.decorView ?: return
        val existing = fences[decor]
        if (existing != null) {
            existing.ensureAlive()
        } else {
            fences[decor] = RenderFence(decor, executor, this)
        }
    }

    fun removeForView(decor: View) {
        fences.remove(decor)?.close()
    }

    fun activeFences(resumedActivities: Set<Activity>): List<RenderFence> {
        val liveViews = LinkedHashSet<View>()
        for (activity in resumedActivities) {
            val decor = activity.window?.peekDecorView() ?: continue
            if (decor.isAttachedToWindow && decor.visibility == View.VISIBLE) {
                liveViews.add(decor)
                fences.getOrPut(decor) { RenderFence(decor, executor, this) }.ensureAlive()
            }
        }
        val iter = fences.entries.iterator()
        while (iter.hasNext()) {
            val (view, fence) = iter.next()
            if (view !in liveViews && !view.isAttachedToWindow) {
                fence.close()
                iter.remove()
            }
        }
        return liveViews.mapNotNull { fences[it] }
    }

    fun hasExternalSurface(activeFences: List<RenderFence>): Boolean {
        for (fence in activeFences) {
            if (hasVisibleExternalSurface(fence.view)) return true
        }
        return false
    }
}

/**
 * Public API 34+ render commit fence on an Activity's DecorView.
 * Tracks every draw via [ViewTreeObserver.OnPreDrawListener] and attaches a
 * [SurfaceControl.Transaction] commit listener when armed so screenshots taken
 * after `idle` observe the latched frame without forcing extra draws.
 */
internal class RenderFence(
    val view: View,
    private val executor: Executor,
    private val tracker: RenderFenceTracker,
) : ViewTreeObserver.OnPreDrawListener {
    private var observer: ViewTreeObserver = view.viewTreeObserver
    var draws: Long = 0L
        private set
    var committed: Long = 0L
        private set
    private var closed = false

    init {
        if (observer.isAlive) observer.addOnPreDrawListener(this)
    }

    val hasUncommittedDraw: Boolean
        get() = !closed && draws > committed

    val isPendingLayoutOrDraw: Boolean
        get() = !closed && view.isAttachedToWindow && (view.isDirty || view.isLayoutRequested)

    fun ensureAlive() {
        if (closed) return
        if (!observer.isAlive) {
            observer = view.viewTreeObserver
            if (observer.isAlive) observer.addOnPreDrawListener(this)
        }
    }

    override fun onPreDraw(): Boolean {
        if (closed || !view.isAttachedToWindow) return true
        val nextFrame = draws + 1L
        tracker.recordDraw()
        if (!tracker.fenceArmed || !view.isHardwareAccelerated) {
            draws = nextFrame
            committed = maxOf(committed, nextFrame)
            return true
        }
        val surface = view.rootSurfaceControl
        if (surface == null) {
            draws = nextFrame
            committed = maxOf(committed, nextFrame)
            return true
        }
        val owner = WeakReference(this)
        try {
            SurfaceControl.Transaction().use { tx ->
                tx.addTransactionCommittedListener(executor) {
                    owner.get()?.let { fence ->
                        if (!fence.closed) {
                            fence.committed = maxOf(fence.committed, nextFrame)
                            fence.tracker.notifyCommit()
                        }
                    }
                }
                if (surface.applyTransactionOnDraw(tx)) {
                    draws = nextFrame
                } else {
                    // Transaction was not attached; mark draw committed so idle never stalls on it.
                    draws = nextFrame
                    committed = maxOf(committed, nextFrame)
                }
            }
        } catch (t: Throwable) {
            draws = nextFrame
            committed = maxOf(committed, nextFrame)
            Log.w(RENDER_FENCE_TAG, "render fence attach failed", t)
        }
        return true
    }

    fun close() {
        closed = true
        if (observer.isAlive) {
            runCatching { observer.removeOnPreDrawListener(this) }
        }
    }
}
