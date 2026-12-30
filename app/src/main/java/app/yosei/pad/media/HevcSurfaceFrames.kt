package app.yosei.pad.media

/**
 * One drain loop, one Surface. An output-format event can lead an actual texture
 * update by several buffers. Retain only the PTS and immutable size of pictures
 * submitted for display. The decoder thread never holds this monitor across a
 * codec call, and the UI only consults it during a resize.
 */
internal class HevcSurfaceFrames {
    private val timestamps = LongArray(HevcInputQueue.CAPACITY)
    private val sizes = arrayOfNulls<VideoStats>(timestamps.size)
    private var cursor = 0
    private var format: VideoStats? = null

    // Written and used on the drain thread. Allocate only at format changes.
    fun outputFormat(width: Int, height: Int) {
        format = if (width > 0 && height > 0) VideoStats(width, height) else null
    }

    @Synchronized
    fun submitted(ptsUs: Long) {
        val size = format ?: return
        if (ptsUs <= 0L || ptsUs > Long.MAX_VALUE / 1_000L) return
        timestamps[cursor] = ptsUs * 1_000L
        sizes[cursor] = size
        cursor = (cursor + 1) % timestamps.size
    }

    @Synchronized
    fun lookup(timestampNs: Long): VideoStats? {
        if (timestampNs <= 0L) return null
        var match: VideoStats? = null
        for (index in timestamps.indices) {
            if (timestamps[index] != timestampNs) continue
            // Reused PTS across a format change is ambiguous. Never guess.
            if (match != null && match != sizes[index]) return null
            match = sizes[index]
        }
        return match
    }
}
