package me.uzaaft.bombadil.controller

import android.os.Build
import android.os.IBinder
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tier 0 UID 2000 (`app_process`) daemon registering an `IActivityController`
 * with `ActivityManager` (`imAMonkey = false`).
 *
 * Invocation:
 * ```
 * CLASSPATH=/data/local/tmp/bombadil-controller.dex app_process /system/bin \
 *   me.uzaaft.bombadil.controller.ControllerMain <targetPackage> [allowlistCsv]
 * ```
 *
 * Streams single-line JSONL events to stdout while Binder threads service
 * `IActivityController` callbacks, and blocks reading stdin until
 * `{"cmd":"stop"}` or EOF, then unregisters the controller cleanly.
 */
object ControllerMain {
    private val outLock = Any()

    // Strong GC roots keeping the registered Binder + AIDL proxy alive until unregister.
    @Volatile
    private var activeBinder: IBinder? = null

    @Volatile
    private var activeProxy: Any? = null

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isEmpty() || args[0].isBlank()) {
            emitError("Usage: ControllerMain <targetPackage> [allowlistCsv]")
            System.exit(1)
            return
        }

        val targetPackage = args[0].trim()
        val allowlist = parseAllowlist(args.getOrNull(1))

        val registration: Registration = try {
            prepareMainLooper()
            registerController(targetPackage, allowlist)
        } catch (t: Throwable) {
            val cause = unwrap(t)
            cause.printStackTrace(System.err)
            emitError("${cause.javaClass.simpleName}: ${cause.message ?: "registration failed"}")
            System.exit(1)
            return
        }

        val unregistered = AtomicBoolean(false)
        fun unregisterOnce() {
            if (unregistered.compareAndSet(false, true)) {
                runCatching { registration.unregister() }
            }
        }

        Runtime.getRuntime().addShutdownHook(Thread({ unregisterOnce() }, "controller-shutdown"))

        try {
            emit(
                JSONObject()
                    .put("type", "ready")
                    .put("api", Build.VERSION.SDK_INT),
            )
            readControlLoop()
        } finally {
            unregisterOnce()
        }
        // Explicitly exit so Binder pool threads cannot keep the process alive.
        System.exit(0)
    }

    private fun parseAllowlist(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return ControllerHandler.DEFAULT_ALLOWLIST
        val parsed = raw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        return parsed.ifEmpty { ControllerHandler.DEFAULT_ALLOWLIST }
    }

    @Suppress("DEPRECATION")
    private fun prepareMainLooper() {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }
    }

    private fun registerController(targetPackage: String, allowlist: Set<String>): Registration {
        val am = getActivityManagerService()
        val controllerInterface = Class.forName("android.app.IActivityController")
        val stubClass = Class.forName("android.app.IActivityController\$Stub")
        val txCodes = TransactionCodes.resolve(controllerInterface, stubClass)

        val handler = ControllerHandler(
            targetPackage = targetPackage,
            allowlist = allowlist,
            emit = ::emit,
        )
        val binder = ActivityControllerBinder(txCodes, handler)
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        val controllerProxy = asInterface.invoke(null, binder)
            ?: error("IActivityController\$Stub.asInterface returned null")

        val setController = am.javaClass.getMethod(
            "setActivityController",
            controllerInterface,
            Boolean::class.javaPrimitiveType,
        )
        activeBinder = binder
        activeProxy = controllerProxy
        try {
            // Always pass imAMonkey = false so SUTs do not suppress destructive paths.
            setController.invoke(am, controllerProxy, false)
        } catch (t: Throwable) {
            activeBinder = null
            activeProxy = null
            throw t
        }

        return Registration(am = am, setController = setController)
    }

    private fun getActivityManagerService(): Any {
        var primaryError: Throwable? = null
        try {
            val amClass = Class.forName("android.app.ActivityManager")
            val getService = amClass.getDeclaredMethod("getService")
            getService.isAccessible = true
            val service = getService.invoke(null)
            if (service != null) return service
        } catch (t: Throwable) {
            primaryError = unwrap(t)
        }

        try {
            val amNative = Class.forName("android.app.ActivityManagerNative")
            val getDefault = amNative.getDeclaredMethod("getDefault")
            getDefault.isAccessible = true
            val service = getDefault.invoke(null)
            if (service != null) return service
        } catch (t: Throwable) {
            val fallbackError = unwrap(t)
            if (primaryError != null) {
                fallbackError.addSuppressed(primaryError)
            }
            throw fallbackError
        }

        throw IllegalStateException(
            "ActivityManager service unavailable",
            primaryError,
        )
    }

    private fun readControlLoop() {
        val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
        while (true) {
            val line = try {
                reader.readLine()
            } catch (_: IOException) {
                null
            } ?: break

            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val isStop = runCatching {
                JSONObject(trimmed).optString("cmd") == "stop"
            }.getOrDefault(false)
            if (isStop) break
        }
    }

    private fun emit(obj: JSONObject) {
        val bytes = (obj.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
        synchronized(outLock) {
            System.out.write(bytes)
            System.out.flush()
        }
    }

    private fun emitError(message: String) {
        emit(
            JSONObject()
                .put("type", "error")
                .put("message", message),
        )
    }

    private fun unwrap(t: Throwable): Throwable =
        if (t is InvocationTargetException && t.cause != null) t.cause!! else t

    private class Registration(
        private val am: Any,
        private val setController: Method,
    ) {
        fun unregister() {
            try {
                setController.invoke(am, null, false)
            } finally {
                activeBinder = null
                activeProxy = null
            }
        }
    }
}
