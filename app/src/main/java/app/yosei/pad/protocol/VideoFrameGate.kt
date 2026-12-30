package app.yosei.pad.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class VideoPath { TCP, UDP }

/** One Mac session, serialized with decoder input by YoseiSession. */
internal class VideoFrameGate {
    private val active = MutableStateFlow<VideoPath?>(null)
    val path = active.asStateFlow()
    private var newestSendMicros = 0L
    private var lastRequestNs: Long? = null

    /** Coalesce simultaneous Surface, decoder and reassembler requests per missing picture. */
    fun allowKeyframeRequest(nowNs: Long, probing: Boolean = false): Boolean =
        queueKeyframeRequest(nowNs, probing) { true }

    // Caller holds videoDispatchLock. A full writer is not a sent request.
    fun queueKeyframeRequest(nowNs: Long, probing: Boolean = false, enqueue: () -> Boolean): Boolean {
        val minInterval = if (probing) 800_000_000L else 200_000_000L
        val last = lastRequestNs
        if (last != null && nowNs - last < minInterval) return false
        if (!enqueue()) return false
        lastRequestNs = nowNs
        return true
    }

    fun reset() {
        lastRequestNs = null
        newestSendMicros = 0L
        active.value = null
    }

    fun accept(source: VideoPath, frame: YoseiWire.DecodedVideoFrame): Boolean {
        val previous = active.value
        // A P-frame needs its reference chain on this same transport.
        if (source != previous && !frame.keyframe) return false
        // A UDP probe can arrive after TCP fallback reset the reassembler.
        // The probe was already acknowledged. Don't let an old keyframe
        // switch paths or clear newer frames in the HEVC decoder queue.
        if (frame.sendMicros > 0 && frame.sendMicros < newestSendMicros &&
            (source == VideoPath.UDP || previous == VideoPath.UDP)
        ) return false
        newestSendMicros = maxOf(newestSendMicros, frame.sendMicros)
        if (frame.keyframe) lastRequestNs = null
        if (source != previous) active.value = source
        return true
    }
}
