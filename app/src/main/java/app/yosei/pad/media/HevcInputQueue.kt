package app.yosei.pad.media

import app.yosei.pad.protocol.YoseiWire.DecodedVideoFrame
import java.util.concurrent.LinkedBlockingQueue

/** Single decoder consumer. The receive threads never wait for a codec buffer or the codec lock. */
internal class HevcInputQueue(capacity: Int = CAPACITY) {
    enum class Admission { ACCEPTED, OVERFLOW, WAITING, RETRY }

    private val frames = LinkedBlockingQueue<DecodedVideoFrame>(capacity)
    @Volatile private var brokenChain = false
    private var lastRequestNs = 0L

    val backlogged: Boolean get() = frames.size >= 6
    val freshKeyframeQueued: Boolean get() = frames.peek()?.keyframe == true
    val gapReached: Boolean get() = brokenChain && frames.isEmpty()

    @Synchronized
    fun offer(frame: DecodedVideoFrame, nowNs: Long = System.nanoTime()): Admission {
        if (frame.keyframe) {
            // The new independently decodable picture supersedes all queued predecessors.
            frames.clear()
            brokenChain = false
        }
        if (brokenChain) {
            if (nowNs - lastRequestNs < REQUEST_RETRY_NS) return Admission.WAITING
            lastRequestNs = nowNs
            return Admission.RETRY
        }
        if (frames.offer(frame)) return Admission.ACCEPTED
        // Everything queued so far is still decodable. Never let a later P picture
        // fill a newly freed slot across the frame that couldn't be admitted.
        brokenChain = true
        lastRequestNs = nowNs
        return Admission.OVERFLOW
    }

    /** A lost decoder input invalidates the queued dependents, unlike a failed tail offer. */
    @Synchronized
    fun inputFailed(nowNs: Long = System.nanoTime()): Boolean {
        if (freshKeyframeQueued) return false
        frames.clear()
        if (brokenChain && nowNs - lastRequestNs < REQUEST_RETRY_NS) return false
        brokenChain = true
        lastRequestNs = nowNs
        return true
    }

    fun take(): DecodedVideoFrame = frames.take()

    @Synchronized
    fun clear(wake: DecodedVideoFrame? = null) {
        frames.clear()
        brokenChain = false
        if (wake != null) check(frames.offer(wake))
    }

    companion object {
        const val CAPACITY = 24
        private const val REQUEST_RETRY_NS = 700_000_000L
    }
}

/** At most two waits on the input worker. A superseding keyframe can skip the second wait. */
internal inline fun acquireHevcInput(
    retryAllowed: () -> Boolean,
    dequeue: (Long) -> Int
): Int {
    val index = dequeue(10_000L)
    return if (index == -1 && retryAllowed()) dequeue(10_000L) else index
}

/** Look ahead once without waiting. Never discard the last displayable picture in a burst. */
internal inline fun releaseHevcOutput(
    index: Int,
    backlogged: Boolean,
    poll: () -> Int,
    isPicture: () -> Boolean,
    release: (Int, Boolean) -> Unit
): Int {
    val next = if (backlogged) poll() else -1
    val useNext = next >= 0 && isPicture()
    release(index, !useNext)
    if (next >= 0) release(next, useNext)
    return next
}
