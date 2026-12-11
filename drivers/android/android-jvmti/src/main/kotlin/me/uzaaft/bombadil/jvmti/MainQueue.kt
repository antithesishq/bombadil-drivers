package me.uzaaft.bombadil.jvmti

import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.os.SystemClock

/** Inspects due messages in the main Looper's [MessageQueue] via `mMessages`/`Message.next` (main thread only). */
internal object MainQueue {
    class Due(val async: Boolean, val sync: Boolean, val barrier: Boolean, val nearFutureDelayMs: Long = -1L)

    private val headField = runCatching { MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true } }.getOrNull()
    private val nextField = runCatching { Message::class.java.getDeclaredField("next").apply { isAccessible = true } }.getOrNull()

    fun due(graceMs: Long = 0L, ignoreCallbacks: Set<Runnable> = emptySet()): Due? {
        val head = headField ?: return null
        val next = nextField ?: return null
        val queue = Looper.getMainLooper().queue
        val now = SystemClock.uptimeMillis()
        val graceCutoff = now + graceMs.coerceAtLeast(0L)
        return runCatching {
            var async = false; var sync = false; var barrier = false
            var nearFutureDelayMs = -1L
            synchronized(queue) {
                var m = head.get(queue) as Message?
                while (m != null && m.`when` <= graceCutoff) {
                    val cb = m.callback
                    val ignored = cb != null && cb in ignoreCallbacks
                    if (!ignored) {
                        if (m.`when` <= now) {
                            when {
                                m.target == null -> barrier = true
                                m.isAsynchronous -> async = true
                                !barrier -> sync = true
                            }
                        } else if (m.target != null && nearFutureDelayMs < 0L) {
                            nearFutureDelayMs = (m.`when` - now).coerceAtLeast(1L)
                        }
                    }
                    m = next.get(m) as Message?
                }
            }
            Due(async, sync, barrier, nearFutureDelayMs)
        }.getOrNull()
    }
}
