package me.uzaaft.bombadil.jvmti

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.MessageQueue
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class IdleResult(
    val settled: Boolean,
    val signal: String,
    val waitMs: Long,
    val frames: Int,
    val renderFenceMs: Long,
    val resumed: Boolean,
    val hasExternalSurface: Boolean,
    val snapshot: InProcessTree.Snapshot? = null,
    val actOutcome: InProcessTree.ActOutcome? = null,
)

/**
 * Main-thread frame/queue/render-fence settle engine backing `idle` and `act`.
 *
 * Uses [MainQueue] + [ChoreographerKick] for zero-vsync idle confirmation and
 * immediate frame kicking when hidden-API reflection is available, degrading
 * cleanly to public [MessageQueue.IdleHandler] + [Choreographer.FrameCallback]
 * otherwise. Overlaps in-process accessibility tree capture with RenderThread
 * commit while waiting on API 34+ [RenderFence].
 */
internal class IdleWaiter(
    private val mainHandler: Handler,
    private val asyncHandler: Handler,
    private val fenceTracker: RenderFenceTracker,
    private val resumedActivities: Set<Activity>,
    private val hasResumedSnapshot: () -> Boolean,
    private val appPackageName: () -> String,
    private val ensureLifecycleAttached: () -> Unit,
    private val activeFences: () -> List<RenderFence>,
) {
    private companion object {
        const val TAG = "BombadilJvmti"
    }

    fun run(
        timeoutMs: Long,
        renderFence: Boolean,
        maxFrames: Int,
        minIdleWaitMs: Long,
        includeTree: Boolean,
        preAction: (() -> InProcessTree.ActOutcome)?,
    ): IdleResult {
        val start = SystemClock.uptimeMillis()
        val deadline = start + timeoutMs
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<IdleResult?>(null)
        val actionDispatched = AtomicBoolean(false)

        val waiter = object : MessageQueue.IdleHandler, Choreographer.FrameCallback {
            var finished = false
            var fastPath = false
            var frames = 0
            var frameTicks = 0
            var prevDrawSeq = 0L
            var waitingForIdle = false
            var waitingForFrame = false
            var waitingForRender = false
            var waitingForRenderToKick = false
            var renderWaitStart = 0L
            var renderFenceMs = 0L
            var preBuiltSnapshot: InProcessTree.Snapshot? = null
            var preBuiltDrawSeq = -1L

            val checkRunnable = Runnable { checkState() }
            val afterFrameCheck = Runnable { onAfterFrame() }
            val deadlineRunnable = Runnable { finish(settled = false, signal = "timeout") }

            fun startOnMain() {
                if (finished) return
                ensureLifecycleAttached()
                fenceTracker.fenceArmed = renderFence
                // Ensure active DecorViews have RenderFences attached before snapshotting.
                activeFences()
                if (preAction == null && fenceTracker.hasUnsettledDraw()) {
                    // For standalone `idle` (after an external action), count a draw that already
                    // landed since the previous settled state. For in-process `act`, never
                    // pre-charge background draws against this action's `maxFrames` budget.
                    frames = 1
                }
                prevDrawSeq = fenceTracker.globalDrawSeq

                if (preAction != null) {
                    val outcome = try {
                        preAction.invoke()
                    } catch (t: Throwable) {
                        Log.w(TAG, "in-process act threw; falling back", t)
                        InProcessTree.ActOutcome(done = false, fallback = true, reason = "exception")
                    }
                    if (!outcome.done) {
                        finished = true
                        cleanup()
                        resultRef.set(
                            IdleResult(
                                settled = true,
                                signal = "act_refused",
                                waitMs = (SystemClock.uptimeMillis() - start).coerceAtLeast(0L),
                                frames = 0,
                                renderFenceMs = 0L,
                                resumed = resumedActivities.isNotEmpty(),
                                hasExternalSurface = false,
                                actOutcome = outcome,
                            ),
                        )
                        latch.countDown()
                        return
                    }
                    actionDispatched.set(true)
                }

                val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L)
                asyncHandler.postDelayed(deadlineRunnable, remaining)
                checkState()
            }

            private fun checkState() {
                if (finished || waitingForFrame) return
                val fences = activeFences()
                val nowDrawSeq = fenceTracker.globalDrawSeq
                if (nowDrawSeq > prevDrawSeq) {
                    frames++
                    prevDrawSeq = nowDrawSeq
                }

                // Enforce maxFrames before draining due messages so frames never overshoot
                // maxFrames when draws land during message drains.
                if (frames >= maxFrames) {
                    maybeWaitRenderFenceThenFinish(settled = false, signal = "frame_cap", fences = fences)
                    return
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    finish(settled = false, signal = "timeout", fences = fences)
                    return
                }

                val due = MainQueue.due()
                val scheduled = ChoreographerKick.isFrameScheduled()
                if (due == null || scheduled == null) {
                    // Hidden-API reflection unavailable: degrade cleanly to public
                    // IdleHandler + Choreographer.postFrameCallback flow.
                    fastPath = false
                    armFallbackIdle()
                    return
                }
                fastPath = true

                // 1. Drain due async messages (Compose coroutines, input, or an already-queued vsync runnable).
                if (due.async) {
                    asyncHandler.post(checkRunnable)
                    return
                }
                // 2. Drain due sync messages (when no traversal sync barrier holds them back).
                if (due.sync) {
                    armFallbackIdle()
                    return
                }
                // 3. Check if a frame is pending (Choreographer scheduled, dirty view, or sync barrier).
                val anyDirty = fences.any { it.isPendingLayoutOrDraw }
                if (scheduled || anyDirty || due.barrier) {
                    if (frameTicks >= maxFrames) {
                        maybeWaitRenderFenceThenFinish(settled = false, signal = "frame_cap", fences = fences)
                        return
                    }
                    // GPU backpressure guard: keep at most 1 GPU frame in flight so software
                    // renderers (e.g. SwiftShader) never stall on a full 3-buffer BufferQueue.
                    if (renderFence && fences.any { it.hasUncommittedDraw }) {
                        waitingForRenderToKick = true
                        fenceTracker.onRenderCommit = {
                            if (!finished && waitingForRenderToKick) {
                                val currentFences = activeFences()
                                if (currentFences.none { it.hasUncommittedDraw }) {
                                    waitingForRenderToKick = false
                                    fenceTracker.onRenderCommit = null
                                    asyncHandler.post(checkRunnable)
                                }
                            }
                        }
                        return
                    }
                    frameTicks++
                    waitingForFrame = true
                    val choreographer = Choreographer.getInstance()
                    choreographer.postFrameCallback(this)
                    // Kick the scheduled frame immediately with real System.nanoTime() instead of
                    // waiting 8–16.7 ms for hardware 60 Hz vsync; falls back to vsync if unavailable.
                    ChoreographerKick.kickFrame(choreographer)
                    return
                }
                // 4. Optional minimum idle wait when caller passes minIdleWaitMs > 0.
                if (frames == 0 && minIdleWaitMs > 0L) {
                    val now = SystemClock.uptimeMillis()
                    val waitLeft = (start + minIdleWaitMs) - now
                    if (waitLeft > 0L && now < deadline) {
                        asyncHandler.postDelayed(checkRunnable, minOf(waitLeft, 16L))
                        return
                    }
                }
                // 5. Queue is idle, no frame scheduled, no dirty views, no barrier: settled immediately.
                maybeWaitRenderFenceThenFinish(
                    settled = true,
                    signal = if (frames > 0) "frame" else "idle",
                    fences = fences,
                )
            }

            private fun armFallbackIdle() {
                if (!waitingForIdle) {
                    waitingForIdle = true
                    Looper.myQueue().addIdleHandler(this)
                    mainHandler.post { }
                }
            }

            override fun queueIdle(): Boolean {
                if (finished) return false
                waitingForIdle = false
                if (fastPath) {
                    // Re-check via asyncHandler after returning false so IdleHandler removal
                    // completes before checkState() potentially re-adds it.
                    asyncHandler.post(checkRunnable)
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
                return false
            }

            override fun doFrame(frameTimeNanos: Long) {
                if (finished) return
                waitingForFrame = false
                // Post via asyncHandler so check runs right after CALLBACK_TRAVERSAL and
                // CALLBACK_COMMIT without stalling behind a follow-up sync barrier.
                asyncHandler.post(afterFrameCheck)
            }

            private fun onAfterFrame() {
                if (finished) return
                if (fastPath) {
                    checkState()
                    return
                }
                // Public-SDK fallback path when hidden-API reflection is unavailable.
                val fences = activeFences()
                val nowDrawSeq = fenceTracker.globalDrawSeq
                val drewThisFrame = nowDrawSeq > prevDrawSeq
                val anyDirty = fences.any { it.isPendingLayoutOrDraw }
                if (drewThisFrame || anyDirty) {
                    frames++
                    if (drewThisFrame) prevDrawSeq = nowDrawSeq
                    if (frames >= maxFrames) {
                        maybeWaitRenderFenceThenFinish(settled = false, signal = "frame_cap", fences = fences)
                        return
                    }
                    if (SystemClock.uptimeMillis() >= deadline) {
                        finish(settled = false, signal = "timeout", fences = fences)
                        return
                    }
                    armFallbackIdle()
                    return
                }
                if (frames == 0 && minIdleWaitMs > 0L) {
                    val now = SystemClock.uptimeMillis()
                    if (now - start < minIdleWaitMs && now < deadline) {
                        armFallbackIdle()
                        return
                    }
                }
                maybeWaitRenderFenceThenFinish(
                    settled = true,
                    signal = if (frames > 0) "frame" else "idle",
                    fences = fences,
                )
            }

            private fun maybeWaitRenderFenceThenFinish(
                settled: Boolean,
                signal: String,
                fences: List<RenderFence>,
            ) {
                if (!renderFence || fences.none { it.hasUncommittedDraw }) {
                    finish(settled, signal, fences)
                    return
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    finish(settled = false, signal = "timeout", fences = fences)
                    return
                }
                waitingForRender = true
                renderWaitStart = SystemClock.uptimeMillis()
                fenceTracker.onRenderCommit = {
                    if (!finished && waitingForRender) {
                        val currentFences = activeFences()
                        if (currentFences.none { it.hasUncommittedDraw }) {
                            renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                            waitingForRender = false
                            finish(settled, signal, currentFences)
                        }
                    }
                }
                // Overlap in-process accessibility tree build with RenderThread's GPU
                // rasterization/commit (the main-thread UI tree is already final after traversal).
                if (includeTree) {
                    val drawSeqAtBuild = fenceTracker.globalDrawSeq
                    preBuiltSnapshot = runCatching {
                        InProcessTree.capture(resumedActivities, appPackageName())
                    }.getOrNull()
                    preBuiltDrawSeq = drawSeqAtBuild
                    val afterBuildFences = activeFences()
                    if (!finished && waitingForRender && afterBuildFences.none { it.hasUncommittedDraw }) {
                        renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                        waitingForRender = false
                        finish(settled, signal, afterBuildFences)
                    }
                }
            }

            fun cleanup() {
                fenceTracker.fenceArmed = false
                waitingForIdle = false
                waitingForFrame = false
                waitingForRender = false
                waitingForRenderToKick = false
                asyncHandler.removeCallbacks(checkRunnable)
                asyncHandler.removeCallbacks(afterFrameCheck)
                asyncHandler.removeCallbacks(deadlineRunnable)
                runCatching { Looper.myQueue().removeIdleHandler(this) }
                runCatching { Choreographer.getInstance().removeFrameCallback(this) }
                fenceTracker.onRenderCommit = null
            }

            fun finish(
                settled: Boolean,
                signal: String,
                fences: List<RenderFence> = activeFences(),
            ) {
                if (finished) return
                finished = true
                if (waitingForRender && renderWaitStart > 0L) {
                    renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                }
                val snap = if (includeTree) {
                    val pre = preBuiltSnapshot
                    if (pre != null && preBuiltDrawSeq == fenceTracker.globalDrawSeq) {
                        pre
                    } else {
                        runCatching { InProcessTree.capture(resumedActivities, appPackageName()) }.getOrNull()
                    }
                } else {
                    null
                }
                val externalSurface = snap?.hasExternalSurface ?: fenceTracker.hasExternalSurface(fences)
                fenceTracker.markSettled()
                cleanup()
                resultRef.set(
                    IdleResult(
                        settled = settled,
                        signal = signal,
                        waitMs = (SystemClock.uptimeMillis() - start).coerceAtLeast(0L),
                        frames = frames,
                        renderFenceMs = renderFenceMs,
                        resumed = resumedActivities.isNotEmpty(),
                        hasExternalSurface = externalSurface,
                        snapshot = snap,
                        actOutcome = if (preAction != null) InProcessTree.ActOutcome(done = true) else null,
                    ),
                )
                latch.countDown()
            }
        }

        asyncHandler.post { waiter.startOnMain() }

        val completed = latch.await(timeoutMs + 50L, TimeUnit.MILLISECONDS)
        val finalResult = resultRef.get() ?: IdleResult(
            settled = false,
            signal = "timeout",
            waitMs = (SystemClock.uptimeMillis() - start).coerceAtLeast(0L),
            frames = 0,
            renderFenceMs = 0L,
            resumed = hasResumedSnapshot(),
            // Conservative on main-thread timeout so host never reuses a stale screenshot.
            hasExternalSurface = true,
            actOutcome = when {
                preAction == null -> null
                actionDispatched.get() -> InProcessTree.ActOutcome(done = true)
                else -> InProcessTree.ActOutcome(done = false, fallback = true, reason = "timeout")
            },
        )
        if (!completed) {
            asyncHandler.post { waiter.finish(settled = false, signal = "timeout") }
        }
        return finalResult
    }
}
