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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class IdleResult(
    val settled: Boolean, val signal: String, val waitMs: Long, val frames: Int,
    val renderFenceMs: Long, val resumed: Boolean, val hasExternalSurface: Boolean,
    val snapshot: InProcessTree.Snapshot? = null, val actOutcome: InProcessTree.ActOutcome? = null,
)

/** Main-thread frame/queue/render-fence settle engine backing `idle` and `act`. */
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
    fun run(
        timeoutMs: Long, renderFence: Boolean, maxFrames: Int, minIdleWaitMs: Long,
        includeTree: Boolean, preAction: (() -> InProcessTree.ActOutcome)?,
    ): IdleResult {
        val start = SystemClock.uptimeMillis()
        val deadline = start + timeoutMs
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<IdleResult?>(null)
        // 0 = pending, 1 = dispatched, 2 = cancelled before dispatch, 3 = refused
        val actionState = AtomicInteger(0)

        val waiter = object : MessageQueue.IdleHandler, Choreographer.FrameCallback {
            var finished = false; var fastPath = false
            var frames = 0; var frameTicks = 0; var consecutiveEmptyTicks = 0; var lastTickWasFrame = false
            var prevDrawSeq = 0L
            var waitingForIdle = false; var waitingForFrame = false
            var waitingForRender = false; var waitingForRenderToKick = false
            var renderWaitStart = 0L; var renderFenceMs = 0L
            var preBuiltSnapshot: InProcessTree.Snapshot? = null; var preBuiltDrawSeq = -1L

            val checkRunnable = Runnable { checkState() }
            val afterFrameCheck = Runnable { onAfterFrame() }
            val deadlineRunnable = Runnable { finish(false, "timeout") }
            val internalCallbacks by lazy { setOf(checkRunnable, afterFrameCheck, deadlineRunnable) }

            fun startOnMain() {
                if (finished) return
                ensureLifecycleAttached()
                fenceTracker.fenceArmed = renderFence
                activeFences()
                if (preAction == null && fenceTracker.hasUnsettledDraw()) frames = 1
                prevDrawSeq = fenceTracker.globalDrawSeq
                if (preAction != null) {
                    if (!actionState.compareAndSet(0, 1)) {
                        finished = true; cleanup(); latch.countDown(); return
                    }
                    val outcome = try { preAction.invoke() } catch (t: Throwable) {
                        Log.w("BombadilJvmti", "in-process act threw; falling back", t)
                        InProcessTree.ActOutcome(done = false, fallback = true, reason = "exception")
                    }
                    if (!outcome.done) {
                        actionState.set(3)
                        finished = true; cleanup()
                        resultRef.set(IdleResult(true, "act_refused", (SystemClock.uptimeMillis() - start).coerceAtLeast(0L),
                            0, 0L, resumedActivities.isNotEmpty(), false, actOutcome = outcome))
                        latch.countDown(); return
                    }
                }
                asyncHandler.postDelayed(deadlineRunnable, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1L))
                checkState()
            }

            private fun checkState() {
                if (finished || waitingForFrame) return
                val fences = activeFences()
                val nowDrawSeq = fenceTracker.globalDrawSeq
                val drew = nowDrawSeq > prevDrawSeq
                if (drew) {
                    frames++; prevDrawSeq = nowDrawSeq; consecutiveEmptyTicks = 0
                } else if (lastTickWasFrame) {
                    consecutiveEmptyTicks++
                }
                lastTickWasFrame = false
                if (frames >= maxFrames) { maybeWaitRenderFenceThenFinish(false, "frame_cap", fences); return }
                if (SystemClock.uptimeMillis() >= deadline) { finish(false, "timeout", fences); return }

                val graceMs = if (frames == 0 && minIdleWaitMs > 0L) {
                    minOf(35L, ((start + minIdleWaitMs) - SystemClock.uptimeMillis()).coerceAtLeast(0L))
                } else 0L
                val due = MainQueue.due(graceMs, internalCallbacks)
                val scheduled = ChoreographerKick.isFrameScheduled()
                if (due == null || scheduled == null) { fastPath = false; armFallbackIdle(); return }
                fastPath = true

                if (due.async) { asyncHandler.post(checkRunnable); return }
                if (due.sync) { armFallbackIdle(); return }
                val pendingLayoutOrDraw = fences.any { it.isPendingLayoutOrDraw }
                if (scheduled || pendingLayoutOrDraw || due.barrier) {
                    if (!drew && !pendingLayoutOrDraw && !due.barrier && consecutiveEmptyTicks >= 2) {
                        if (frames == 0 && minIdleWaitMs > 0L) {
                            val now = SystemClock.uptimeMillis()
                            val waitLeft = (start + minIdleWaitMs) - now
                            if (waitLeft > 0L && now < deadline) { asyncHandler.postDelayed(checkRunnable, minOf(waitLeft, 12L)); return }
                        }
                        maybeWaitRenderFenceThenFinish(true, if (frames > 0) "frame" else "idle", fences)
                        return
                    }
                    val maxTicks = maxOf(maxFrames * 2, maxFrames + 4)
                    if (frameTicks >= maxTicks) { maybeWaitRenderFenceThenFinish(false, "frame_cap", fences); return }
                    if (renderFence && fences.any { it.hasUncommittedDraw }) {
                        waitingForRenderToKick = true
                        fenceTracker.onRenderCommit = {
                            if (!finished && waitingForRenderToKick && activeFences().none { it.hasUncommittedDraw }) {
                                waitingForRenderToKick = false; fenceTracker.onRenderCommit = null; asyncHandler.post(checkRunnable)
                            }
                        }
                        return
                    }
                    frameTicks++; waitingForFrame = true
                    val choreographer = Choreographer.getInstance()
                    choreographer.postFrameCallback(this)
                    ChoreographerKick.kickFrame(choreographer)
                    return
                }
                if (due.nearFutureDelayMs > 0L) {
                    val now = SystemClock.uptimeMillis()
                    if (now + due.nearFutureDelayMs < deadline) {
                        asyncHandler.postDelayed(checkRunnable, due.nearFutureDelayMs)
                        return
                    }
                }
                if (frames == 0 && minIdleWaitMs > 0L) {
                    val now = SystemClock.uptimeMillis()
                    val waitLeft = (start + minIdleWaitMs) - now
                    if (waitLeft > 0L && now < deadline) { asyncHandler.postDelayed(checkRunnable, minOf(waitLeft, 12L)); return }
                }
                maybeWaitRenderFenceThenFinish(true, if (frames > 0) "frame" else "idle", fences)
            }

            private fun armFallbackIdle() {
                if (!waitingForIdle) {
                    waitingForIdle = true; Looper.myQueue().addIdleHandler(this); mainHandler.post { }
                }
            }

            override fun queueIdle(): Boolean {
                if (finished) return false
                waitingForIdle = false
                if (fastPath) asyncHandler.post(checkRunnable) else Choreographer.getInstance().postFrameCallback(this)
                return false
            }

            override fun doFrame(frameTimeNanos: Long) {
                if (finished) return
                waitingForFrame = false
                lastTickWasFrame = true
                asyncHandler.post(afterFrameCheck)
            }

            private fun onAfterFrame() {
                if (finished) return
                if (fastPath) { checkState(); return }
                lastTickWasFrame = false
                val fences = activeFences()
                val nowDrawSeq = fenceTracker.globalDrawSeq
                val drew = nowDrawSeq > prevDrawSeq
                if (drew || fences.any { it.isPendingLayoutOrDraw }) {
                    frames++; if (drew) prevDrawSeq = nowDrawSeq
                    if (frames >= maxFrames) { maybeWaitRenderFenceThenFinish(false, "frame_cap", fences); return }
                    if (SystemClock.uptimeMillis() >= deadline) { finish(false, "timeout", fences); return }
                    armFallbackIdle(); return
                }
                if (frames == 0 && minIdleWaitMs > 0L) {
                    val now = SystemClock.uptimeMillis()
                    if (now - start < minIdleWaitMs && now < deadline) { armFallbackIdle(); return }
                }
                maybeWaitRenderFenceThenFinish(true, if (frames > 0) "frame" else "idle", fences)
            }

            private fun maybeWaitRenderFenceThenFinish(settled: Boolean, signal: String, fences: List<RenderFence>) {
                if (!renderFence || fences.none { it.hasUncommittedDraw }) { finish(settled, signal, fences); return }
                if (SystemClock.uptimeMillis() >= deadline) { finish(false, "timeout", fences); return }
                waitingForRender = true; renderWaitStart = SystemClock.uptimeMillis()
                fenceTracker.onRenderCommit = {
                    if (!finished && waitingForRender) {
                        val cur = activeFences()
                        if (cur.none { it.hasUncommittedDraw }) {
                            renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                            waitingForRender = false; finish(settled, signal, cur)
                        }
                    }
                }
                if (includeTree) {
                    val drawSeq = fenceTracker.globalDrawSeq
                    preBuiltSnapshot = runCatching { InProcessTree.capture(resumedActivities, appPackageName()) }.getOrNull()
                    preBuiltDrawSeq = drawSeq
                    val after = activeFences()
                    if (!finished && waitingForRender && after.none { it.hasUncommittedDraw }) {
                        renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                        waitingForRender = false; finish(settled, signal, after)
                    }
                }
            }

            fun cleanup() {
                fenceTracker.fenceArmed = false; waitingForIdle = false; waitingForFrame = false
                waitingForRender = false; waitingForRenderToKick = false
                asyncHandler.removeCallbacks(checkRunnable); asyncHandler.removeCallbacks(afterFrameCheck)
                asyncHandler.removeCallbacks(deadlineRunnable)
                runCatching { Looper.myQueue().removeIdleHandler(this) }
                runCatching { Choreographer.getInstance().removeFrameCallback(this) }
                fenceTracker.onRenderCommit = null
            }

            fun finish(settled: Boolean, signal: String, fences: List<RenderFence> = activeFences()) {
                if (finished) return
                finished = true
                if (!settled && signal == "timeout") fenceTracker.clearUncommitted()
                if (waitingForRender && renderWaitStart > 0L) renderFenceMs = (SystemClock.uptimeMillis() - renderWaitStart).coerceAtLeast(0L)
                val snap = if (!includeTree) null else preBuiltSnapshot?.takeIf { preBuiltDrawSeq == fenceTracker.globalDrawSeq }
                    ?: runCatching { InProcessTree.capture(resumedActivities, appPackageName()) }.getOrNull()
                val external = snap?.hasExternalSurface ?: fenceTracker.hasExternalSurface(fences)
                fenceTracker.markSettled(); cleanup()
                resultRef.set(IdleResult(
                    settled, signal, (SystemClock.uptimeMillis() - start).coerceAtLeast(0L), frames, renderFenceMs,
                    resumedActivities.isNotEmpty(), external, snap,
                    if (preAction != null) InProcessTree.ActOutcome(done = true) else null,
                ))
                latch.countDown()
            }
        }

        asyncHandler.post { waiter.startOnMain() }
        val completed = latch.await(timeoutMs + 50L, TimeUnit.MILLISECONDS)
        val cancelledBeforeDispatch = !completed && preAction != null && actionState.compareAndSet(0, 2)
        val result = resultRef.get() ?: IdleResult(
            false, "timeout", (SystemClock.uptimeMillis() - start).coerceAtLeast(0L), 0, 0L, hasResumedSnapshot(), true,
            actOutcome = when {
                preAction == null -> null
                cancelledBeforeDispatch -> InProcessTree.ActOutcome(done = false, fallback = true, reason = "timeout")
                actionState.get() == 1 -> InProcessTree.ActOutcome(done = true)
                else -> InProcessTree.ActOutcome(done = false, fallback = false, reason = "timeout")
            },
        )
        if (!completed) asyncHandler.post { waiter.finish(false, "timeout") }
        return result
    }
}
