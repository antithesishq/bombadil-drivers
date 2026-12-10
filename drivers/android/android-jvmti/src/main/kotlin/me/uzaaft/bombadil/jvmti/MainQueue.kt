package me.uzaaft.bombadil.jvmti

import android.os.Looper
import android.os.Message
import android.os.MessageQueue
import android.os.SystemClock
import android.util.Log

/**
 * Inspects due work in the main Looper's [MessageQueue] via `mMessages` and
 * `Message.next` (same pattern as Espresso's `Interrogator` and `android-agent`).
 *
 * Degrades cleanly to `null` if hidden-API access is unavailable so callers
 * fall back to public [MessageQueue.isIdle] + [android.view.Choreographer].
 * Main thread only.
 */
internal object MainQueue {
    private const val TAG = "BombadilJvmti"

    class Due(val async: Boolean, val sync: Boolean, val barrier: Boolean)

    private val headField = runCatching {
        MessageQueue::class.java.getDeclaredField("mMessages").apply { isAccessible = true }
    }.onFailure { Log.w(TAG, "MainQueue: mMessages unavailable (${it.message})") }.getOrNull()

    private val nextField = runCatching {
        Message::class.java.getDeclaredField("next").apply { isAccessible = true }
    }.onFailure { Log.w(TAG, "MainQueue: Message.next unavailable (${it.message})") }.getOrNull()

    /** What's due right now on the main queue, or `null` if reflection is unavailable. */
    fun due(): Due? {
        val head = headField ?: return null
        val next = nextField ?: return null
        val queue = Looper.getMainLooper().queue
        val now = SystemClock.uptimeMillis()
        var async = false
        var sync = false
        var barrier = false
        return runCatching {
            synchronized(queue) {
                var m = head.get(queue) as Message?
                // Queue is ordered by `when`: nothing after a future message is due.
                while (m != null && m.`when` <= now) {
                    when {
                        m.target == null -> barrier = true
                        m.isAsynchronous -> async = true
                        !barrier -> sync = true
                    }
                    m = next.get(m) as Message?
                }
            }
            Due(async = async, sync = sync, barrier = barrier)
        }.getOrNull()
    }
}
