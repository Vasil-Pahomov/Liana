package io.github.vasilpahomov.lianamapper.app.camera

import io.github.vasilpahomov.lianamapper.base.model.LumaFrame
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Hands frames from the analyzer thread of the camera to the coroutine that asks for them.
 *
 * The camera delivers 30 frames a second and each is 2 MB of luma; the capture wants one now and then. So a
 * frame is copied only when somebody is waiting in [frameAfter] and the frame is one it can use; every other
 * frame costs a comparison. The copies go into a few buffers that come back through [recycle].
 *
 * One consumer: the capture asks for one frame at a time.
 */
internal class FrameHandoff(private val poolSize: Int = 4) {

    private class Waiter(val afterNs: Long, val continuation: CancellableContinuation<LumaFrame>)

    private val lock = Any()

    // ---- guarded by lock ----
    private var waiter: Waiter? = null
    private val pool = ArrayDeque<ByteArray>()
    private var floorNs = Long.MIN_VALUE
    private var held = false
    private var closedWith: Throwable? = null

    /**
     * The first frame offered from now on whose timestamp is later than [afterNs].
     *
     * @throws IllegalStateException when another call is waiting
     */
    suspend fun frameAfter(afterNs: Long): LumaFrame = suspendCancellableCoroutine { continuation ->
        val mine = Waiter(afterNs, continuation)
        val refusal = synchronized(lock) {
            val closed = closedWith
            when {
                closed != null -> closed
                waiter != null -> IllegalStateException("frameAfter() is already waiting for a frame")
                else -> {
                    waiter = mine
                    null
                }
            }
        }
        if (refusal != null) {
            continuation.resumeWithException(refusal)
        } else {
            continuation.invokeOnCancellation { synchronized(lock) { if (waiter === mine) waiter = null } }
        }
    }

    /**
     * Frames stamped earlier than [timestampNs] are not handed out any more: they were exposed before a change
     * of the camera settings took effect.
     */
    fun notBefore(timestampNs: Long) {
        synchronized(lock) { if (timestampNs > floorNs) floorNs = timestampNs }
    }

    /** Forgets [notBefore]: the timestamps were moved to another base, where the old floor means nothing. */
    fun clearFloor() {
        synchronized(lock) { floorNs = Long.MIN_VALUE }
    }

    /**
     * No frame is handed out until [release]: the camera is finding its exposure, focus and white balance again,
     * and nothing it delivers meanwhile is held fixed. A consumer that waits keeps waiting.
     */
    fun hold() {
        synchronized(lock) { held = true }
    }

    /** Ends [hold]; give the frames from before the settings took effect a floor with [notBefore] first. */
    fun release() {
        synchronized(lock) { held = false }
    }

    /**
     * A frame of the stream has arrived; analyzer thread only. [fill] copies its luma plane into the buffer it is
     * given, and is called only when the frame is wanted.
     *
     * @return true when the frame went to the waiting consumer
     */
    fun offer(timestampNs: Long, width: Int, height: Int, fill: (ByteArray) -> Unit): Boolean {
        val size = width * height
        val wanting: Waiter
        var pooled: ByteArray? = null
        synchronized(lock) {
            wanting = waiter ?: return false
            if (held || timestampNs <= wanting.afterNs || timestampNs < floorNs) return false
            while (pooled == null && pool.isNotEmpty()) {
                // buffers of another size are left over from a stream that is gone
                val buffer = pool.removeLast()
                if (buffer.size == size) pooled = buffer
            }
        }
        // Copied outside the lock: recycle() and a cancellation must not wait for 2 MB to move.
        val data = pooled ?: ByteArray(size)
        try {
            fill(data)
        } catch (e: Throwable) {
            // A plane that cannot be copied will not copy next time either: the consumer hears of it rather
            // than waiting for a frame that never comes.
            val stillWaiting = synchronized(lock) {
                giveBack(data)
                if (waiter === wanting) {
                    waiter = null
                    true
                } else {
                    false
                }
            }
            if (stillWaiting) wanting.continuation.resumeWithException(e)
            return false
        }
        val stillWaiting = synchronized(lock) {
            if (waiter === wanting) {
                waiter = null
                true
            } else {
                // cancelled during the copy
                giveBack(data)
                false
            }
        }
        if (!stillWaiting) return false
        // cancelled between here and its resumption: the buffer comes back all the same
        wanting.continuation.resume(LumaFrame(width, height, data, timestampNs)) { _, frame, _ -> recycle(frame) }
        return true
    }

    /** Takes the buffer of a frame back. The frame must not be used afterwards. */
    fun recycle(frame: LumaFrame) {
        synchronized(lock) { giveBack(frame.data) }
    }

    /** No more frames: a waiting consumer and every later call fail with [cause]. */
    fun close(cause: Throwable) {
        val waiting = synchronized(lock) {
            closedWith = cause
            pool.clear()
            val w = waiter
            waiter = null
            w
        }
        waiting?.continuation?.resumeWithException(cause)
    }

    /** A new stream begins. */
    fun reopen() {
        synchronized(lock) {
            closedWith = null
            floorNs = Long.MIN_VALUE
            held = false
        }
    }

    /** Must hold [lock]. */
    private fun giveBack(data: ByteArray) {
        if (closedWith != null || pool.size >= poolSize) return
        // given back twice: two frames must never end up sharing a buffer
        for (buffer in pool) if (buffer === data) return
        pool.addLast(data)
    }
}
