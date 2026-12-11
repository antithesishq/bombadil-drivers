package me.uzaaft.bombadil.jvmti

import android.util.Log
import android.view.Choreographer
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Main-thread [Choreographer] reflection helper for `mFrameScheduled` checks and immediate frame kicks. */
internal object ChoreographerKick {
    private const val TAG = "BombadilJvmti"

    private fun field(cls: Class<*>, name: String): Field? =
        runCatching { cls.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()

    private fun method(cls: Class<*>, name: String, vararg types: Class<*>): Method? =
        runCatching { cls.getDeclaredMethod(name, *types).apply { isAccessible = true } }.getOrNull()
            ?: runCatching { cls.getMethod(name, *types).apply { isAccessible = true } }.getOrNull()

    private val frameScheduledField by lazy { field(Choreographer::class.java, "mFrameScheduled") }
    private val lastFrameTimeNanosField by lazy { field(Choreographer::class.java, "mLastFrameTimeNanos") }
    private val lockField by lazy { field(Choreographer::class.java, "mLock") }
    private val displayReceiverField by lazy { field(Choreographer::class.java, "mDisplayEventReceiver") }
    private var lastKickedFrameTimeNanos = 0L

    private class KickHandle(val onVsync: Method, val lastVsyncDataField: Field?, val havePendingVsyncField: Field?)
    private var kickResolved = false
    private var kickHandle: KickHandle? = null

    private fun resolveKick(receiver: Any): KickHandle? {
        if (kickResolved) return kickHandle
        kickResolved = true
        val cls = receiver.javaClass
        val pending = field(cls, "mHavePendingVsync")
        val data = field(cls, "mLastVsyncEventData")
        val m4 = data?.let { method(cls, "onVsync", Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, it.type) }
        kickHandle = if (m4 != null) KickHandle(m4, data, pending) else {
            method(cls, "onVsync", Long::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!)
                ?.let { KickHandle(it, null, pending) }
        }
        return kickHandle
    }

    fun isFrameScheduled(choreographer: Choreographer = Choreographer.getInstance()): Boolean? {
        val f = frameScheduledField ?: return null
        return runCatching {
            val lock = lockField?.get(choreographer)
            if (lock != null) synchronized(lock) { f.getBoolean(choreographer) } else f.getBoolean(choreographer)
        }.getOrNull()
    }

    fun kickFrame(choreographer: Choreographer = Choreographer.getInstance()): Boolean {
        val rf = displayReceiverField ?: return false
        return runCatching {
            val receiver = rf.get(choreographer) ?: return false
            val h = resolveKick(receiver) ?: return false
            if (h.havePendingVsyncField?.getBoolean(receiver) == true) return true
            val lastChoreographer = runCatching {
                val f = lastFrameTimeNanosField ?: return@runCatching 0L
                val lock = lockField?.get(choreographer)
                if (lock != null) synchronized(lock) { f.getLong(choreographer) } else f.getLong(choreographer)
            }.getOrDefault(0L)
            val minNext = maxOf(lastChoreographer, lastKickedFrameTimeNanos) + 1L
            val frameTime = maxOf(System.nanoTime(), minNext)
            lastKickedFrameTimeNanos = frameTime
            if (h.lastVsyncDataField != null) {
                h.onVsync.invoke(receiver, frameTime, 0L, 0, h.lastVsyncDataField.get(receiver) ?: return false)
            } else {
                h.onVsync.invoke(receiver, frameTime, 0L, 0)
            }
            true
        }.onFailure {
            Log.w(TAG, "Choreographer kickFrame failed; falling back to vsync (${it.message})")
            kickHandle = null
        }.getOrDefault(false)
    }
}
