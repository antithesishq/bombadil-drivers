package me.uzaaft.bombadil.jvmti

import android.app.Activity
import android.app.Application
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.LinkedHashSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Minimal, framework-independent Tier 1 JVMTI helper running inside the target
 * app process (`bombadil-jvmti-helper.dex`).
 *
 * Uses public Android 34/35 SDK APIs for all steady-state operations
 * (`ActivityLifecycleCallbacks`, `Looper.IdleHandler`, `Choreographer`,
 * `SurfaceControl.Transaction`), with a one-time guarded startup lookup to
 * locate the host `Application` instance.
 *
 * Exposes a JSONL server on abstract AF_UNIX socket `bombadil-jvmti-<pid>` for:
 *   - `ping`
 *   - `tree` (in-process `WindowInspector` + direct `View`/`AccessibilityNodeProvider` traversal)
 *   - `idle` (fast `MainQueue`/`Choreographer` settle + API 34 `RenderFence` + optional `includeTree`)
 *   - `act` (single-RTT in-process `performAction` + settle + tree snapshot)
 *   - `drain_exceptions` (uncaught exceptions via `Thread.setDefaultUncaughtExceptionHandler`)
 *   - `drain_coverage` (opt-in one-shot JVMTI breakpoint coverage when `|cov` is enabled)
 */
object JvmtiHelper {
    private const val TAG = "BombadilJvmti"
    private const val MAX_UNCAUGHT_BUFFER = 32
    private const val DEFAULT_TIMEOUT_MS = 500L
    private const val DEFAULT_MAX_FRAMES = 3

    private val started = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    // Async main-thread handler bypasses ViewRootImpl traversal sync barriers so
    // idle startup, post-frame checks, RenderFence commits, and timeouts never
    // stall behind a pending traversal waiting on hardware vsync.
    private val asyncHandler by lazy { Handler.createAsync(Looper.getMainLooper()) }
    private val fenceTracker by lazy { RenderFenceTracker(Executor { asyncHandler.post(it) }) }
    private val idleWaiter by lazy {
        IdleWaiter(
            mainHandler = mainHandler,
            asyncHandler = asyncHandler,
            fenceTracker = fenceTracker,
            resumedActivities = resumedActivities,
            hasResumedSnapshot = { hasResumedActivity },
            appPackageName = { appPackageName },
            ensureLifecycleAttached = { tryAttachApplicationLifecycle() },
            activeFences = { activeFences() },
        )
    }

    // Main-thread state (also read via volatile snapshot for ping).
    @Volatile
    private var lifecycleRegistered = false

    @Volatile
    private var hasResumedActivity = false

    @Volatile
    private var appPackageName = ""

    private val resumedActivities = LinkedHashSet<Activity>()

    private val uncaughtLock = Any()
    private val uncaughtQueue = ArrayDeque<String>()

    /** Packed coverage delta: `[edgeCount, ...edges, ...blocks]`, or empty when none. */
    @JvmStatic
    external fun nativeDrainCoverage(): IntArray

    /** Total app methods armed with one-shot JVMTI breakpoints so far. */
    @JvmStatic
    external fun nativeArmedMethodCount(): Int

    @JvmStatic
    fun start(dexPath: String) {
        start(dexPath, "")
    }

    @JvmStatic
    fun start(dexPath: String, packageName: String) {
        if (!started.compareAndSet(false, true)) return
        appPackageName = packageName
        installUncaughtHandler()
        scheduleLifecycleAttach(attempt = 0)

        val thread = Thread({ serve() }, "bombadil-jvmti-ipc")
        thread.isDaemon = true
        thread.start()
        Log.i(TAG, "started JvmtiHelper (pid=${Process.myPid()} pkg=$packageName dex=$dexPath)")
    }

    private fun installUncaughtHandler() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordUncaught(throwable)
            prev?.uncaughtException(thread, throwable)
        }
    }

    private fun recordUncaught(t: Throwable) {
        val serialized = JvmtiJson.uncaughtException(t)
        synchronized(uncaughtLock) {
            if (uncaughtQueue.size >= MAX_UNCAUGHT_BUFFER) uncaughtQueue.removeFirst()
            uncaughtQueue.addLast(serialized)
        }
    }

    private fun peekExceptionCount(): Int = synchronized(uncaughtLock) { uncaughtQueue.size }

    private fun drainUncaughtItems(): List<String> = synchronized(uncaughtLock) {
        val copy = uncaughtQueue.toList()
        uncaughtQueue.clear()
        copy
    }

    private fun drainCoverageRaw(): IntArray =
        runCatching { nativeDrainCoverage() }.getOrElse { IntArray(0) }

    private fun scheduleLifecycleAttach(attempt: Int) {
        mainHandler.postDelayed({
            if (tryAttachApplicationLifecycle()) return@postDelayed
            if (attempt < 40) scheduleLifecycleAttach(attempt + 1)
        }, if (attempt == 0) 0L else 50L)
    }

    private fun tryAttachApplicationLifecycle(): Boolean {
        if (lifecycleRegistered) return true
        val app = findApplication() ?: return false
        lifecycleRegistered = true
        app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        Log.i(TAG, "registered ActivityLifecycleCallbacks on ${app.javaClass.name}")
        return true
    }

    // Invoked only at startup until `lifecycleRegistered` becomes true so we can
    // attach public `Application.ActivityLifecycleCallbacks` without modifying
    // the target APK; guarded with `runCatching` so hidden-API failures degrade cleanly.
    private fun findApplication(): Application? {
        runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            val app = cls.getMethod("currentApplication").invoke(null) as? Application
            if (app != null) return app
        }
        runCatching {
            val cls = Class.forName("android.app.AppGlobals")
            val app = cls.getMethod("getInitialApplication").invoke(null) as? Application
            if (app != null) return app
        }
        return null
    }

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit

        override fun onActivityResumed(activity: Activity) {
            resumedActivities.add(activity)
            hasResumedActivity = resumedActivities.isNotEmpty()
            fenceTracker.attachForActivity(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            resumedActivities.remove(activity)
            hasResumedActivity = resumedActivities.isNotEmpty()
        }

        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            resumedActivities.remove(activity)
            hasResumedActivity = resumedActivities.isNotEmpty()
            val decor = activity.window?.peekDecorView() ?: return
            fenceTracker.removeForView(decor)
            InProcessTree.clearCacheFor(decor)
        }
    }

    private fun activeFences(): List<RenderFence> {
        if (resumedActivities.isEmpty()) {
            InProcessTree.discoverFocusedActivity()?.let { act ->
                resumedActivities.add(act)
                hasResumedActivity = true
            }
        }
        return fenceTracker.activeFences(resumedActivities)
    }

    private fun serve() {
        val socketName = "bombadil-jvmti-${Process.myPid()}"
        val server = try {
            LocalServerSocket(socketName)
        } catch (t: Throwable) {
            Log.e(TAG, "LocalServerSocket($socketName) failed", t)
            return
        }
        Log.i(TAG, "listening on @$socketName")
        val selfUid = Process.myUid()
        while (true) {
            val client = try {
                server.accept()
            } catch (t: Throwable) {
                Log.w(TAG, "accept failed on @$socketName", t)
                break
            }
            if (!verifyPeer(client, selfUid)) {
                runCatching { client.close() }
                continue
            }
            handleClient(client)
        }
    }

    private fun verifyPeer(client: LocalSocket, selfUid: Int): Boolean {
        val cred = runCatching { client.peerCredentials }.getOrNull() ?: return false
        return cred.uid == 0 || cred.uid == 2000 || cred.uid == selfUid
    }

    private fun handleClient(client: LocalSocket) {
        client.use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
            while (true) {
                val line = try {
                    reader.readLine()
                } catch (_: Throwable) {
                    null
                } ?: break
                if (line.isBlank()) continue
                val response = try {
                    dispatch(JvmtiJson.parseJsonObject(line))
                } catch (t: Throwable) {
                    JvmtiJson.error(t.message ?: t.javaClass.simpleName)
                }
                try {
                    writer.write(response)
                    writer.newLine()
                    writer.flush()
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun dispatch(req: JSONObject): String = when (val cmd = JvmtiJson.string(req, "cmd")) {
        "ping" -> {
            if (!lifecycleRegistered) mainHandler.post { tryAttachApplicationLifecycle() }
            JvmtiJson.ping(
                pid = Process.myPid(),
                api = Build.VERSION.SDK_INT,
                resumed = hasResumedActivity,
                exceptions = peekExceptionCount(),
                armedMethods = runCatching { nativeArmedMethodCount() }.getOrDefault(0),
            )
        }

        "tree" -> captureTreeOnly()

        "drain_exceptions" -> JvmtiJson.drainExceptions(drainUncaughtItems())

        "drain_coverage" -> JvmtiJson.drainCoverage(drainCoverageRaw())

        "idle" -> awaitIdle(
            timeoutMs = JvmtiJson.long(req, "timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(10L, 10_000L),
            renderFence = JvmtiJson.boolean(req, "renderFence", true),
            maxFrames = JvmtiJson.int(req, "maxFrames", DEFAULT_MAX_FRAMES).coerceIn(1, 30),
            minIdleWaitMs = JvmtiJson.long(req, "minIdleWaitMs", 0L).coerceIn(0L, 500L),
            includeTree = JvmtiJson.boolean(req, "includeTree", false),
        )

        "act" -> actAndSettle(
            action = JvmtiJson.string(req, "action"),
            nodeId = JvmtiJson.string(req, "node"),
            text = JvmtiJson.string(req, "text"),
            replace = JvmtiJson.boolean(req, "replace", false),
            direction = JvmtiJson.string(req, "direction"),
            timeoutMs = JvmtiJson.long(req, "timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(10L, 10_000L),
            renderFence = JvmtiJson.boolean(req, "renderFence", true),
            maxFrames = JvmtiJson.int(req, "maxFrames", DEFAULT_MAX_FRAMES).coerceIn(1, 30),
        )

        else -> JvmtiJson.error("unknown cmd: $cmd")
    }

    private fun captureTreeOnly(): String {
        val latch = CountDownLatch(1)
        val snapRef = AtomicReference<InProcessTree.Snapshot?>(null)
        val resumedRef = AtomicBoolean(hasResumedActivity)
        asyncHandler.post {
            try {
                tryAttachApplicationLifecycle()
                activeFences()
                resumedRef.set(resumedActivities.isNotEmpty())
                val snap = InProcessTree.capture(resumedActivities, appPackageName)
                if (snap != null) fenceTracker.markSettled()
                snapRef.set(snap)
            } catch (t: Throwable) {
                Log.w(TAG, "in-process tree capture failed", t)
            } finally {
                latch.countDown()
            }
        }
        val snap = if (latch.await(1_000L, TimeUnit.MILLISECONDS)) snapRef.get() else null
        return JvmtiJson.treeResponse(snap, resumedRef.get())
    }

    private fun actAndSettle(
        action: String,
        nodeId: String,
        text: String,
        replace: Boolean,
        direction: String,
        timeoutMs: Long,
        renderFence: Boolean,
        maxFrames: Int,
    ): String {
        val result = idleWaiter.run(
            timeoutMs = timeoutMs,
            renderFence = renderFence,
            maxFrames = maxFrames,
            minIdleWaitMs = 0L,
            includeTree = true,
            preAction = {
                InProcessTree.performAct(
                    resumedActivities = resumedActivities,
                    action = action,
                    nodeId = nodeId,
                    text = text,
                    replace = replace,
                    direction = direction,
                )
            },
        )
        val outcome = result.actOutcome
        if (outcome != null && !outcome.done) {
            return JvmtiJson.actRefusal(outcome)
        }
        // Single-line response avoids Linux adb-forward 40 ms TCP_DELACK_MIN + Nagle stalls.
        return JvmtiJson.idleOrActResponse(result, includeDone = true, drainUncaughtItems(), drainCoverageRaw())
    }

    private fun awaitIdle(
        timeoutMs: Long,
        renderFence: Boolean,
        maxFrames: Int,
        minIdleWaitMs: Long,
        includeTree: Boolean,
    ): String {
        val result = idleWaiter.run(
            timeoutMs = timeoutMs,
            renderFence = renderFence,
            maxFrames = maxFrames,
            minIdleWaitMs = minIdleWaitMs,
            includeTree = includeTree,
            preAction = null,
        )
        return JvmtiJson.idleOrActResponse(result, includeDone = false, drainUncaughtItems(), drainCoverageRaw())
    }
}
