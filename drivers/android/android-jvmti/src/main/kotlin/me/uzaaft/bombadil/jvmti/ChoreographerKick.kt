package me.uzaaft.bombadil.jvmti

import android.util.Log
import android.view.Choreographer
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Main-thread OS-level [Choreographer] reflection helper:
 *  - [isFrameScheduled]: reads `Choreographer.mFrameScheduled` (`boolean`) to
 *    avoid burning unnecessary confirmation vsyncs when idle.
 *  - [kickFrame]: immediate frame kick (Android equivalent of Chromium's
 *    `BeginFrameControl`). Invokes `mDisplayEventReceiver.onVsync(now, 0L, 0, ...)`
 *    with real `System.nanoTime()` so an already-scheduled frame runs immediately
 *    instead of sleeping 8–16.7 ms for hardware 60 Hz vsync.
 *
 * Every lookup is cached once with `runCatching`; if any member is unavailable,
 * callers degrade transparently to public `Choreographer.postFrameCallback`.
 * Main thread only.
 */
internal object ChoreographerKick {
    private const val TAG = "BombadilJvmti"

    private val frameScheduledField: Field? by lazy {
        runCatching {
            Choreographer::class.java.getDeclaredField("mFrameScheduled").apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "Choreographer.mFrameScheduled unavailable (${it.message})") }.getOrNull()
    }

    private val lockField: Field? by lazy {
        runCatching {
            Choreographer::class.java.getDeclaredField("mLock").apply { isAccessible = true }
        }.getOrNull()
    }

    private val displayReceiverField: Field? by lazy {
        runCatching {
            Choreographer::class.java.getDeclaredField("mDisplayEventReceiver").apply { isAccessible = true }
        }.onFailure { Log.w(TAG, "Choreographer.mDisplayEventReceiver unavailable (${it.message})") }.getOrNull()
    }

    private class KickHandle(
        val onVsync: Method,
        val lastVsyncDataField: Field?,  // non-null iff API 33–35 4-arg onVsync(..., VsyncEventData)
        val havePendingVsyncField: Field?,
    )

    private var kickResolved = false
    private var kickHandle: KickHandle? = null

    private fun resolveMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return runCatching {
            cls.getDeclaredMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull() ?: runCatching {
            cls.getMethod(name, *paramTypes).apply { isAccessible = true }
        }.getOrNull()
    }

    private fun resolveKick(receiver: Any): KickHandle? {
        if (kickResolved) return kickHandle
        kickResolved = true
        val cls = receiver.javaClass
        val pendingField = runCatching {
            cls.getDeclaredField("mHavePendingVsync").apply { isAccessible = true }
        }.getOrNull()

        // API 33–35: onVsync(long timestampNanos, long physicalDisplayId, int frame, VsyncEventData vsyncEventData)
        val dataField = runCatching {
            cls.getDeclaredField("mLastVsyncEventData").apply { isAccessible = true }
        }.getOrNull()

        if (dataField != null) {
            val method4 = resolveMethod(
                cls,
                "onVsync",
                Long::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                dataField.type,
            )
            if (method4 != null) {
                kickHandle = KickHandle(method4, dataField, pendingField)
                return kickHandle
            }
        }

        // Older fallback: onVsync(long timestampNanos, long physicalDisplayId, int frame)
        val method3 = resolveMethod(
            cls,
            "onVsync",
            Long::class.javaPrimitiveType!!,
            Long::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        if (method3 != null) {
            kickHandle = KickHandle(method3, null, pendingField)
        } else {
            Log.w(TAG, "FrameDisplayEventReceiver.onVsync unavailable on ${cls.name}")
        }
        return kickHandle
    }

    /**
     * Returns whether [Choreographer] currently has a frame scheduled, or `null`
     * if `mFrameScheduled` reflection is unavailable.
     */
    fun isFrameScheduled(choreographer: Choreographer = Choreographer.getInstance()): Boolean? {
        val field = frameScheduledField ?: return null
        return runCatching {
            val lock = lockField?.get(choreographer)
            if (lock != null) {
                synchronized(lock) { field.getBoolean(choreographer) }
            } else {
                field.getBoolean(choreographer)
            }
        }.getOrNull()
    }

    /**
     * Kicks an already-scheduled [Choreographer] frame immediately using real
     * `System.nanoTime()`.
     *
     * Returns `true` if a vsync runnable is queued to execute immediately
     * (either kicked now or already pending via `mHavePendingVsync`), or `false`
     * if reflection is unavailable (caller keeps waiting on normal vsync).
     */
    fun kickFrame(choreographer: Choreographer = Choreographer.getInstance()): Boolean {
        val receiverField = displayReceiverField ?: return false
        return runCatching {
            val receiver = receiverField.get(choreographer) ?: return false
            val handle = resolveKick(receiver) ?: return false
            if (handle.havePendingVsyncField?.getBoolean(receiver) == true) {
                return true
            }
            val now = System.nanoTime()
            val dataField = handle.lastVsyncDataField
            if (dataField != null) {
                val vsyncData = dataField.get(receiver) ?: return false
                handle.onVsync.invoke(receiver, now, 0L, 0, vsyncData)
            } else {
                handle.onVsync.invoke(receiver, now, 0L, 0)
            }
            true
        }.onFailure {
            Log.w(TAG, "Choreographer kickFrame failed; falling back to vsync (${it.message})")
            kickHandle = null
        }.getOrDefault(false)
    }
}
