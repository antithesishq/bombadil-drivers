package me.uzaaft.bombadil.controller

import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.Process
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UID 2000 `app_process` daemon registering an `IActivityController` with
 * `ActivityManager` (`imAMonkey = false`), streaming JSONL events to stdout
 * until `{"cmd":"stop"}` or EOF on stdin.
 */
object ControllerMain {
    private const val MAX_TRACE_CHARS = 4096
    private const val OWNER_FILE = "/data/local/tmp/bombadil-controller.owner"
    private val DEFAULT_ALLOWLIST = setOf(
        "com.google.android.permissioncontroller", "com.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller",
    )
    private val DEFAULT_ALLOWED_ACTIONS = setOf(
        "android.intent.action.OPEN_DOCUMENT",
        "android.provider.action.PICK_IMAGES",
        "android.intent.action.GET_CONTENT",
        "android.intent.action.CREATE_DOCUMENT",
    )

    private val outLock = Any()
    private val outQueue = LinkedBlockingQueue<ByteArray>(512)
    private val writerStarted = AtomicBoolean(false)
    @Volatile private var activeBinder: IBinder? = null
    @Volatile private var activeProxy: Any? = null

    private fun ensureWriterThread() {
        if (!writerStarted.compareAndSet(false, true)) return
        Thread({
            while (true) {
                val bytes = try { outQueue.take() } catch (_: InterruptedException) { break }
                synchronized(outLock) { System.out.write(bytes); System.out.flush() }
            }
        }, "controller-stdout").apply { isDaemon = true; start() }
    }

    private fun parseCsv(raw: String): Set<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "-") return emptySet()
        return trimmed.split(',').map(String::trim).filter(String::isNotEmpty).toSet()
    }

    internal fun isTargetRelatedProcess(proc: String?, targetPackage: String): Boolean {
        if (proc.isNullOrEmpty()) return false
        if (proc == targetPackage || proc.startsWith("$targetPackage:")) return true
        if ((proc.startsWith("com.google.android.webview:") || proc.startsWith("com.android.webview:")) &&
            ":sandboxed_process" in proc
        ) return true
        return false
    }

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty() || args[0].isBlank()) {
            emit(JSONObject().put("type", "error").put("message", "Usage: ControllerMain <targetPackage> [allowPackagesCsv] [--allow-packages <csv>] [--allow-actions <csv>]"))
            System.exit(1)
            return
        }
        val targetPackage = args[0].trim()
        var allowlist: Set<String> = DEFAULT_ALLOWLIST
        var allowActions: Set<String> = DEFAULT_ALLOWED_ACTIONS

        var i = 1
        while (i < args.size) {
            val arg = args[i]
            when {
                arg == "--allow-packages" && i + 1 < args.size -> allowlist = parseCsv(args[++i])
                arg.startsWith("--allow-packages=") -> allowlist = parseCsv(arg.substringAfter('='))
                arg == "--allow-actions" && i + 1 < args.size -> allowActions = parseCsv(args[++i])
                arg.startsWith("--allow-actions=") -> allowActions = parseCsv(arg.substringAfter('='))
                i == 1 && !arg.startsWith("--") -> allowlist = parseCsv(arg)
            }
            i++
        }

        ensureWriterThread()
        val unregister = try {
            @Suppress("DEPRECATION")
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
            registerController(targetPackage, allowlist, allowActions)
        } catch (t: Throwable) {
            val cause = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
            cause.printStackTrace(System.err)
            emit(JSONObject().put("type", "error").put("message", "${cause.javaClass.simpleName}: ${cause.message ?: "registration failed"}"))
            System.exit(1)
            return
        }

        val done = AtomicBoolean(false)
        fun cleanup() { if (done.compareAndSet(false, true)) runCatching { unregister() } }
        Runtime.getRuntime().addShutdownHook(Thread(::cleanup, "controller-shutdown"))

        try {
            emit(JSONObject().put("type", "ready").put("api", Build.VERSION.SDK_INT).put("pid", Process.myPid()))
            val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
            while (true) {
                val line = try { reader.readLine() } catch (_: IOException) { null } ?: break
                val t = line.trim()
                if (t.isNotEmpty() && runCatching { JSONObject(t).optString("cmd") == "stop" }.getOrDefault(false)) break
            }
        } finally {
            cleanup()
        }
        System.exit(0)
    }

    private fun registerController(targetPackage: String, allowlist: Set<String>, allowActions: Set<String>): () -> Unit {
        val am = getActivityManagerService()
        val iface = Class.forName("android.app.IActivityController")
        val stub = Class.forName("android.app.IActivityController\$Stub")
        val descriptor = listOf(iface, stub).firstNotNullOfOrNull { c ->
            runCatching { c.getDeclaredField("DESCRIPTOR").apply { isAccessible = true }.get(null) as? String }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        } ?: "android.app.IActivityController"
        fun tx(name: String, offset: Int) = runCatching {
            stub.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
        }.getOrDefault(IBinder.FIRST_CALL_TRANSACTION + offset)

        val txStarting = tx("TRANSACTION_activityStarting", 0)
        val txResuming = tx("TRANSACTION_activityResuming", 1)
        val txCrashed = tx("TRANSACTION_appCrashed", 2)
        val txEarlyAnr = tx("TRANSACTION_appEarlyNotResponding", 3)
        val txAnr = tx("TRANSACTION_appNotResponding", 4)
        val txSysAnr = tx("TRANSACTION_systemNotResponding", 5)

        val binder = object : Binder(descriptor) {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(descriptor); return true }
                when (code) {
                    txStarting -> {
                        data.enforceInterface(descriptor)
                        val intent = data.readTypedObject(Intent.CREATOR)
                        val pkg = data.readString()
                        val action = intent?.action
                        val allowedByPackage = pkg != null && (pkg == targetPackage || pkg in allowlist)
                        val allowedByAction = !allowedByPackage && action != null && action in allowActions
                        val allow = allowedByPackage || allowedByAction
                        if (!allow) runCatching {
                            emitAsync(JSONObject().put("type", "blocked_intent")
                                .put("action", nonEmpty(action))
                                .put("data", nonEmpty(intent?.dataString))
                                .put("package", nonEmpty(pkg))
                                .put("component", nonEmpty(intent?.component?.flattenToShortString()))
                                .put("tsMs", System.currentTimeMillis()))
                        } else if (allowedByAction && !pkg.isNullOrEmpty()) runCatching {
                            emitAsync(JSONObject().put("type", "allowed_action")
                                .put("action", nonEmpty(action))
                                .put("package", nonEmpty(pkg))
                                .put("tsMs", System.currentTimeMillis()))
                        }
                        reply?.writeNoException(); reply?.writeInt(if (allow) 1 else 0)
                    }
                    txResuming -> {
                        data.enforceInterface(descriptor)
                        val pkg = data.readString()
                        runCatching { emitAsync(JSONObject().put("type", "activity_resuming").put("package", pkg ?: JSONObject.NULL).put("tsMs", System.currentTimeMillis())) }
                        reply?.writeNoException(); reply?.writeInt(1)
                    }
                    txCrashed -> {
                        data.enforceInterface(descriptor)
                        val proc = data.readString(); val pid = data.readInt()
                        val shortMsg = data.readString(); val longMsg = data.readString()
                        val timeMs = data.readLong(); val stack = data.readString()
                        runCatching {
                            emitAsync(JSONObject().put("type", "crash").put("process", proc ?: JSONObject.NULL).put("pid", pid)
                                .put("shortMsg", shortMsg ?: JSONObject.NULL).put("longMsg", longMsg ?: JSONObject.NULL)
                                .put("timeMs", timeMs).put("stackTrace", truncate(stack) ?: JSONObject.NULL))
                        }
                        val kill = isTargetRelatedProcess(proc, targetPackage)
                        reply?.writeNoException(); reply?.writeInt(if (kill) 0 else 1)
                    }
                    txEarlyAnr -> {
                        data.enforceInterface(descriptor)
                        val proc = data.readString(); val pid = data.readInt(); val ann = data.readString()
                        runCatching {
                            emitAsync(JSONObject().put("type", "anr_early").put("process", proc ?: JSONObject.NULL).put("pid", pid)
                                .put("annotation", ann ?: JSONObject.NULL).put("tsMs", System.currentTimeMillis()))
                        }
                        val target = isTargetRelatedProcess(proc, targetPackage)
                        reply?.writeNoException(); reply?.writeInt(if (target) 0 else 1)
                    }
                    txAnr -> {
                        data.enforceInterface(descriptor)
                        val proc = data.readString(); val pid = data.readInt(); val stats = data.readString()
                        runCatching {
                            emitAsync(JSONObject().put("type", "anr").put("process", proc ?: JSONObject.NULL).put("pid", pid)
                                .put("stats", truncate(stats) ?: JSONObject.NULL).put("tsMs", System.currentTimeMillis()))
                        }
                        val kill = isTargetRelatedProcess(proc, targetPackage)
                        reply?.writeNoException(); reply?.writeInt(if (kill) -1 else 1)
                    }
                    txSysAnr -> {
                        data.enforceInterface(descriptor)
                        val msg = data.readString()
                        runCatching { emitAsync(JSONObject().put("type", "system_not_responding").put("message", msg ?: JSONObject.NULL).put("tsMs", System.currentTimeMillis())) }
                        reply?.writeNoException(); reply?.writeInt(1) // keep waiting; never kill system_server
                    }
                    else -> return super.onTransact(code, data, reply, flags)
                }
                return true
            }
        }

        val proxy = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("IActivityController\$Stub.asInterface returned null")
        val setController: Method = am.javaClass.getMethod("setActivityController", iface, Boolean::class.javaPrimitiveType)
        val ownerToken = "${Process.myPid()}:${System.nanoTime()}"
        activeBinder = binder; activeProxy = proxy
        try {
            runCatching { File(OWNER_FILE).writeText(ownerToken, StandardCharsets.UTF_8) }
            setController.invoke(am, proxy, false)
        } catch (t: Throwable) {
            activeBinder = null; activeProxy = null; throw t
        }
        return {
            try {
                val currentOwner = runCatching {
                    File(OWNER_FILE).takeIf { it.exists() }?.readText(StandardCharsets.UTF_8)?.trim()
                }.getOrNull()
                if (currentOwner == null || currentOwner == ownerToken) {
                    setController.invoke(am, null, false)
                    if (currentOwner == ownerToken) runCatching { File(OWNER_FILE).delete() }
                }
            } finally {
                activeBinder = null; activeProxy = null
            }
        }
    }

    private fun getActivityManagerService(): Any {
        val candidates = listOf("android.app.ActivityManager" to "getService", "android.app.ActivityManagerNative" to "getDefault")
        var primaryError: Throwable? = null
        for ((cls, method) in candidates) {
            try {
                val svc = Class.forName(cls).getDeclaredMethod(method).apply { isAccessible = true }.invoke(null)
                if (svc != null) return svc
            } catch (t: Throwable) {
                val err = if (t is InvocationTargetException && t.cause != null) t.cause!! else t
                if (primaryError == null) primaryError = err else primaryError.addSuppressed(err)
            }
        }
        throw IllegalStateException("ActivityManager service unavailable", primaryError)
    }

    private fun emit(obj: JSONObject) {
        val bytes = (obj.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        synchronized(outLock) { System.out.write(bytes); System.out.flush() }
    }

    /** Enqueues JSONL output off the Binder thread to avoid StrictMode DiskWrite violations in callers. */
    private fun emitAsync(obj: JSONObject) {
        val bytes = (obj.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        outQueue.offer(bytes)
    }

    private fun nonEmpty(v: String?): Any = if (v.isNullOrEmpty()) JSONObject.NULL else v

    private fun truncate(v: String?): String? {
        if (v == null || v.length <= MAX_TRACE_CHARS) return v
        val end = if (Character.isHighSurrogate(v[MAX_TRACE_CHARS - 1])) MAX_TRACE_CHARS - 1 else MAX_TRACE_CHARS
        return v.substring(0, end)
    }
}
