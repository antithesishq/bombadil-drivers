package me.uzaaft.bombadil.controller

import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import org.json.JSONObject

/**
 * Resolved Binder transaction codes for `android.app.IActivityController$Stub`.
 *
 * Looked up reflectively from the framework's `IActivityController$Stub` at
 * startup so transaction-code reordering across Android versions never breaks
 * dispatch, with standard AIDL declaration-order fallbacks.
 */
internal data class TransactionCodes(
    val descriptor: String,
    val activityStarting: Int,
    val activityResuming: Int,
    val appCrashed: Int,
    val appEarlyNotResponding: Int,
    val appNotResponding: Int,
    val systemNotResponding: Int,
) {
    companion object {
        const val DEFAULT_DESCRIPTOR = "android.app.IActivityController"

        fun resolve(controllerInterface: Class<*>, stubClass: Class<*>): TransactionCodes {
            val descriptor = resolveDescriptor(controllerInterface, stubClass)
            return TransactionCodes(
                descriptor = descriptor,
                activityStarting = resolveCode(stubClass, "TRANSACTION_activityStarting", 0),
                activityResuming = resolveCode(stubClass, "TRANSACTION_activityResuming", 1),
                appCrashed = resolveCode(stubClass, "TRANSACTION_appCrashed", 2),
                appEarlyNotResponding = resolveCode(stubClass, "TRANSACTION_appEarlyNotResponding", 3),
                appNotResponding = resolveCode(stubClass, "TRANSACTION_appNotResponding", 4),
                systemNotResponding = resolveCode(stubClass, "TRANSACTION_systemNotResponding", 5),
            )
        }

        private fun resolveDescriptor(controllerInterface: Class<*>, stubClass: Class<*>): String {
            for (cls in arrayOf(controllerInterface, stubClass)) {
                try {
                    val f = cls.getDeclaredField("DESCRIPTOR")
                    f.isAccessible = true
                    val v = f.get(null) as? String
                    if (!v.isNullOrEmpty()) return v
                } catch (_: Throwable) {
                }
            }
            return DEFAULT_DESCRIPTOR
        }

        private fun resolveCode(stubClass: Class<*>, fieldName: String, fallbackOffset: Int): Int {
            return try {
                val f = stubClass.getDeclaredField(fieldName)
                f.isAccessible = true
                f.getInt(null)
            } catch (_: Throwable) {
                IBinder.FIRST_CALL_TRANSACTION + fallbackOffset
            }
        }
    }
}

/**
 * Policy & JSONL emitter for `IActivityController` callbacks.
 */
internal class ControllerHandler(
    private val targetPackage: String,
    private val allowlist: Set<String>,
    private val emit: (JSONObject) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun onActivityStarting(intent: Intent?, pkg: String?): Boolean {
        if (pkg != null && (pkg == targetPackage || pkg in allowlist)) {
            return true
        }
        runCatching {
            val event = JSONObject()
                .put("type", "blocked_intent")
                .put("action", nonEmptyOrNull(intent?.action))
                .put("data", nonEmptyOrNull(intent?.dataString))
                .put("package", nonEmptyOrNull(pkg))
                .put("component", nonEmptyOrNull(intent?.component?.flattenToShortString()))
                .put("tsMs", clock())
            emit(event)
        }
        return false
    }

    fun onActivityResuming(pkg: String?): Boolean {
        // Observe only: never block Launcher/SystemUI resume.
        runCatching {
            val event = JSONObject()
                .put("type", "activity_resuming")
                .put("package", pkg ?: JSONObject.NULL)
                .put("tsMs", clock())
            emit(event)
        }
        return true
    }

    fun onAppCrashed(
        processName: String?,
        pid: Int,
        shortMsg: String?,
        longMsg: String?,
        timeMillis: Long,
        stackTrace: String?,
    ): Boolean {
        runCatching {
            val event = JSONObject()
                .put("type", "crash")
                .put("process", processName ?: JSONObject.NULL)
                .put("pid", pid)
                .put("shortMsg", shortMsg ?: JSONObject.NULL)
                .put("longMsg", longMsg ?: JSONObject.NULL)
                .put("timeMs", timeMillis)
                .put("stackTrace", truncate(stackTrace, MAX_TRACE_CHARS) ?: JSONObject.NULL)
            emit(event)
        }
        // Kill immediately without showing the "App keeps stopping" dialog.
        return false
    }

    fun onAppEarlyNotResponding(processName: String?, pid: Int, annotation: String?): Int {
        runCatching {
            val event = JSONObject()
                .put("type", "anr_early")
                .put("process", processName ?: JSONObject.NULL)
                .put("pid", pid)
                .put("annotation", annotation ?: JSONObject.NULL)
                .put("tsMs", clock())
            emit(event)
        }
        // Proceed to appNotResponding so full process stats/trace are captured.
        return 0
    }

    fun onAppNotResponding(processName: String?, pid: Int, processStats: String?): Int {
        runCatching {
            val event = JSONObject()
                .put("type", "anr")
                .put("process", processName ?: JSONObject.NULL)
                .put("pid", pid)
                .put("stats", truncate(processStats, MAX_TRACE_CHARS) ?: JSONObject.NULL)
                .put("tsMs", clock())
            emit(event)
        }
        // Kill immediately without showing the ANR dialog.
        return -1
    }

    fun onSystemNotResponding(msg: String?): Int {
        runCatching {
            val event = JSONObject()
                .put("type", "system_not_responding")
                .put("message", msg ?: JSONObject.NULL)
                .put("tsMs", clock())
            emit(event)
        }
        return -1
    }

    companion object {
        const val MAX_TRACE_CHARS = 4096

        val DEFAULT_ALLOWLIST: Set<String> = setOf(
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
        )

        private fun nonEmptyOrNull(value: String?): Any =
            if (value.isNullOrEmpty()) JSONObject.NULL else value

        internal fun truncate(value: String?, maxChars: Int = MAX_TRACE_CHARS): String? {
            if (value == null || value.length <= maxChars) return value
            val end = if (maxChars > 0 && Character.isHighSurrogate(value[maxChars - 1])) {
                maxChars - 1
            } else {
                maxChars
            }
            return value.substring(0, end)
        }
    }
}

/**
 * Direct `android.os.Binder` server implementing the `IActivityController`
 * AIDL wire protocol without compile-time `@hide` stub dependencies.
 *
 * Pass this binder to `IActivityController$Stub.asInterface(binder)` to obtain
 * an `android.app.IActivityController` reference accepted by
 * `IActivityManager.setActivityController(watcher, false)`. Because
 * `queryLocalInterface` returns `null`, `asInterface` wraps this binder in a
 * framework `Proxy` whose `asBinder()` returns this `Binder` directly across
 * Binder IPC into `system_server`.
 */
internal class ActivityControllerBinder(
    private val tx: TransactionCodes,
    private val handler: ControllerHandler,
) : Binder(tx.descriptor) {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply?.writeString(tx.descriptor)
            return true
        }
        return when (code) {
            tx.activityStarting -> {
                data.enforceInterface(tx.descriptor)
                val intent: Intent? = data.readTypedObject(Intent.CREATOR)
                val pkg: String? = data.readString()
                val allow = handler.onActivityStarting(intent, pkg)
                reply?.writeNoException()
                reply?.writeInt(if (allow) 1 else 0)
                true
            }

            tx.activityResuming -> {
                data.enforceInterface(tx.descriptor)
                val pkg: String? = data.readString()
                val allow = handler.onActivityResuming(pkg)
                reply?.writeNoException()
                reply?.writeInt(if (allow) 1 else 0)
                true
            }

            tx.appCrashed -> {
                data.enforceInterface(tx.descriptor)
                val processName: String? = data.readString()
                val pid: Int = data.readInt()
                val shortMsg: String? = data.readString()
                val longMsg: String? = data.readString()
                val timeMillis: Long = data.readLong()
                val stackTrace: String? = data.readString()
                val showDialog = handler.onAppCrashed(
                    processName = processName,
                    pid = pid,
                    shortMsg = shortMsg,
                    longMsg = longMsg,
                    timeMillis = timeMillis,
                    stackTrace = stackTrace,
                )
                reply?.writeNoException()
                reply?.writeInt(if (showDialog) 1 else 0)
                true
            }

            tx.appEarlyNotResponding -> {
                data.enforceInterface(tx.descriptor)
                val processName: String? = data.readString()
                val pid: Int = data.readInt()
                val annotation: String? = data.readString()
                val decision = handler.onAppEarlyNotResponding(processName, pid, annotation)
                reply?.writeNoException()
                reply?.writeInt(decision)
                true
            }

            tx.appNotResponding -> {
                data.enforceInterface(tx.descriptor)
                val processName: String? = data.readString()
                val pid: Int = data.readInt()
                val processStats: String? = data.readString()
                val decision = handler.onAppNotResponding(processName, pid, processStats)
                reply?.writeNoException()
                reply?.writeInt(decision)
                true
            }

            tx.systemNotResponding -> {
                data.enforceInterface(tx.descriptor)
                val msg: String? = data.readString()
                val decision = handler.onSystemNotResponding(msg)
                reply?.writeNoException()
                reply?.writeInt(decision)
                true
            }

            else -> super.onTransact(code, data, reply, flags)
        }
    }
}
