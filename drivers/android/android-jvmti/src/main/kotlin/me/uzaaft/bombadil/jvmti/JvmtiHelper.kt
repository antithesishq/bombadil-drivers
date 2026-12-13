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
import org.json.JSONArray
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

/** Framework-independent in-process JVMTI helper (`@bombadil-jvmti-<pid>`). */
object JvmtiHelper {
    private const val TAG = "BombadilJvmti"
    private const val MAX_UNCAUGHT = 32
    private val started = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val asyncHandler by lazy { Handler.createAsync(Looper.getMainLooper()) }
    private val fenceTracker by lazy { RenderFenceTracker(Executor { asyncHandler.post(it) }) }
    private val idleWaiter by lazy {
        IdleWaiter(mainHandler, asyncHandler, fenceTracker, resumedActivities, { hasResumedActivity }, { appPackageName },
            { tryAttachApplicationLifecycle() }, { activeFences() })
    }

    @Volatile private var lifecycleRegistered = false
    @Volatile private var hasResumedActivity = false
    @Volatile private var appPackageName = ""
    private val resumedActivities = LinkedHashSet<Activity>()
    private val uncaughtLock = Any()
    private val uncaughtQueue = ArrayDeque<String>()

    @JvmStatic fun start(dexPath: String) = start(dexPath, "")

    @JvmStatic
    fun start(dexPath: String, packageName: String) {
        if (!started.compareAndSet(false, true)) return
        appPackageName = packageName
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            try {
                val frame = t.stackTrace.firstOrNull()?.let { "${it.className}.${it.methodName}" } ?: ""
                val json = JSONObject().put("type", t.javaClass.name).put("message", (t.message ?: "").take(160))
                    .put("frame", frame.take(160)).put("uncaught", true).toString()
                synchronized(uncaughtLock) {
                    if (uncaughtQueue.size >= MAX_UNCAUGHT) uncaughtQueue.removeFirst()
                    uncaughtQueue.addLast(json)
                }
            } catch (_: Throwable) {
            } finally {
                prev?.uncaughtException(thread, t)
            }
        }
        scheduleLifecycleAttach(0)
        Thread(::serve, "bombadil-jvmti-ipc").apply { isDaemon = true; start() }
        Log.i(TAG, "started JvmtiHelper (pid=${Process.myPid()} pkg=$packageName dex=$dexPath)")
    }

    private fun drainUncaught(): JSONArray {
        val items = synchronized(uncaughtLock) { uncaughtQueue.toList().also { uncaughtQueue.clear() } }
        return JSONArray().apply { items.forEach { raw -> runCatching { put(JSONObject(raw)) } } }
    }

    private fun scheduleLifecycleAttach(attempt: Int) {
        mainHandler.postDelayed({
            if (!tryAttachApplicationLifecycle() && attempt < 40) scheduleLifecycleAttach(attempt + 1)
        }, if (attempt == 0) 0L else 50L)
    }

    private fun tryAttachApplicationLifecycle(): Boolean {
        if (lifecycleRegistered) return true
        val app = listOf("android.app.ActivityThread" to "currentApplication", "android.app.AppGlobals" to "getInitialApplication")
            .firstNotNullOfOrNull { (cls, m) -> runCatching { Class.forName(cls).getMethod(m).invoke(null) as? Application }.getOrNull() }
            ?: return false
        lifecycleRegistered = true
        app.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        return true
    }

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(a: Activity, s: Bundle?) = Unit
        override fun onActivityStarted(a: Activity) = Unit
        override fun onActivityResumed(a: Activity) { resumedActivities.add(a); hasResumedActivity = true; fenceTracker.attachForActivity(a) }
        override fun onActivityPaused(a: Activity) { resumedActivities.remove(a); hasResumedActivity = resumedActivities.isNotEmpty() }
        override fun onActivityStopped(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) {
            resumedActivities.remove(a); hasResumedActivity = resumedActivities.isNotEmpty()
            a.window?.peekDecorView()?.let { fenceTracker.removeForView(it); InProcessTree.clearCacheFor(it) }
        }
    }

    private fun activeFences(): List<RenderFence> {
        if (resumedActivities.isEmpty()) InProcessTree.discoverFocusedActivity()?.let { resumedActivities.add(it); hasResumedActivity = true }
        return fenceTracker.activeFences(resumedActivities)
    }

    private fun serve() {
        val socketName = "bombadil-jvmti-${Process.myPid()}"
        val server = runCatching { LocalServerSocket(socketName) }.onFailure { Log.e(TAG, "LocalServerSocket($socketName) failed", it) }.getOrNull() ?: return
        Log.i(TAG, "listening on @$socketName")
        val selfUid = Process.myUid()
        while (true) {
            val client = try { server.accept() } catch (t: Throwable) { Log.w(TAG, "accept failed", t); break }
            val uid = runCatching { client.peerCredentials.uid }.getOrNull()
            if (uid != 0 && uid != 2000 && uid != selfUid) { runCatching { client.close() }; continue }
            client.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.inputStream, StandardCharsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, StandardCharsets.UTF_8))
                while (true) {
                    val line = runCatching { reader.readLine() }.getOrNull() ?: break
                    if (line.isBlank()) continue
                    val response = try { dispatch(JSONObject(line)) } catch (t: Throwable) {
                        JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName).toString()
                    }
                    if (runCatching { writer.write(response); writer.newLine(); writer.flush() }.isFailure) break
                }
            }
        }
    }

    private fun dispatch(req: JSONObject): String = when (val cmd = req.optString("cmd", "")) {
        "ping" -> {
            if (!lifecycleRegistered) mainHandler.post { tryAttachApplicationLifecycle() }
            JSONObject().put("ok", true).put("pid", Process.myPid()).put("api", Build.VERSION.SDK_INT)
                .put("resumed", hasResumedActivity).put("exceptions", synchronized(uncaughtLock) { uncaughtQueue.size }).toString()
        }
        "tree" -> {
            val latch = CountDownLatch(1)
            val snapRef = AtomicReference<InProcessTree.Snapshot?>(null)
            val resumedRef = AtomicBoolean(hasResumedActivity)
            asyncHandler.post {
                try {
                    tryAttachApplicationLifecycle(); activeFences(); resumedRef.set(resumedActivities.isNotEmpty())
                    InProcessTree.capture(resumedActivities, appPackageName)?.also { fenceTracker.markSettled(); snapRef.set(it) }
                } catch (t: Throwable) { Log.w(TAG, "in-process tree capture failed", t) } finally { latch.countDown() }
            }
            val snap = if (latch.await(1_000L, TimeUnit.MILLISECONDS)) snapRef.get() else null
            if (snap == null) JSONObject().put("ok", true).put("inProcess", false).put("resumed", resumedRef.get()).toString()
            else spliceState(JSONObject().put("ok", true).put("inProcess", true).put("buildMs", snap.buildMs)
                .put("resumed", resumedRef.get()).put("hasExternalSurface", snap.hasExternalSurface).toString(), snap.stateJson)
        }
        "drain_exceptions" -> JSONObject().put("ok", true).put("exceptions", drainUncaught()).toString()
        "idle" -> {
            val r = idleWaiter.run(
                req.optLong("timeoutMs", 500L).coerceIn(10L, 10_000L), req.optBoolean("renderFence", true),
                req.optInt("maxFrames", 8).coerceIn(1, 30), req.optLong("minIdleWaitMs", 0L).coerceIn(0L, 500L),
                req.optBoolean("includeTree", false), null,
            )
            formatIdleOrAct(r, includeDone = false)
        }
        "act" -> {
            val progressVal = if (req.has("value") && !req.isNull("value")) {
                req.optDouble("value", Double.NaN).takeIf { it.isFinite() }?.toFloat()
            } else null
            val r = idleWaiter.run(
                req.optLong("timeoutMs", 500L).coerceIn(10L, 10_000L), req.optBoolean("renderFence", true),
                req.optInt("maxFrames", 8).coerceIn(1, 30), req.optLong("minIdleWaitMs", 35L).coerceIn(0L, 500L),
                true,
            ) {
                InProcessTree.performAct(resumedActivities, req.optString("action", ""), req.optString("node", ""),
                    req.optString("text", ""), req.optBoolean("replace", false), req.optString("direction", ""), progressVal)
            }
            val o = r.actOutcome
            if (o != null && !o.done) {
                val obj = JSONObject().put("ok", true).put("done", false).put("exceptions", drainUncaught())
                when {
                    o.fallback -> obj.put("fallback", true).apply { o.reason?.let { put("reason", it) } }.toString()
                    o.fallbackTap -> obj.put("fallbackTap", true).apply { o.reason?.let { put("reason", it) } }.toString()
                    else -> obj.put("reason", o.reason ?: "refused").put("settled", true).put("frames", 0).put("waitMs", 0L).put("inProcess", false).toString()
                }
            } else formatIdleOrAct(r, includeDone = true)
        }
        else -> JSONObject().put("ok", false).put("error", "unknown cmd: $cmd").toString()
    }

    private fun formatIdleOrAct(r: IdleResult, includeDone: Boolean): String {
        val snap = r.snapshot
        val head = JSONObject().put("ok", true).apply { if (includeDone) put("done", true) }
            .put("inProcess", snap != null).put("settled", r.settled).put("signal", r.signal)
            .put("waitMs", r.waitMs).put("frames", r.frames).put("renderFenceMs", r.renderFenceMs)
            .put("buildMs", snap?.buildMs ?: 0L).put("resumed", r.resumed)
            .put("hasExternalSurface", r.hasExternalSurface).put("exceptions", drainUncaught()).toString()
        return if (snap != null) spliceState(head, snap.stateJson) else head
    }

    private fun spliceState(head: String, stateJson: String): String =
        head.substring(0, head.length - 1) + ",\"state\":" + stateJson + "}"
}
