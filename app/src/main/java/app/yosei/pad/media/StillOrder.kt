package app.yosei.pad.media

import app.yosei.pad.protocol.StillPicture

/**
 * The Mac paints an entire quiet screen through several dependent passes.
 * Decode every pass. Only release a final output with a matching timestamp.
 * Motion and quiet pictures use the same host clock; Android's clock is unrelated.
 */
internal class StillOrder {
    private val ready = LinkedHashMap<Long, Long>()
    private var activeBands: Boolean? = null
    private var latestPicture = 0L
    private var latestSent = 0L
    private var lastPresented = 0L
    private var lastSubmitted = 0L
    private var pendingOutput = 0L
    private var pendingSent = 0L

    @Synchronized fun motion(pts: Long, sent: Long) {
        latestPicture = maxOf(latestPicture, pts)
        latestSent = maxOf(latestSent, sent)
        if (pendingOutput < latestPicture || pendingSent < latestSent) pendingOutput = 0L
    }

    @Synchronized fun admit(picture: StillPicture): Boolean {
        val f = picture.frame
        if (f.ptsMicros <= 0 || f.ptsMicros > Long.MAX_VALUE / 1000L || f.sendMicros <= 0 ||
            f.hvccData.isEmpty() || (!picture.bands && (!f.keyframe || !picture.final))) return false
        if (f.ptsMicros <= lastSubmitted) return false
        // The auxiliary codec may change from an independent still to successive bands.
        // Never use the preceding encoder's VPS/SPS/PPS or a lost reference.
        if (f.keyframe) {
            if (f.paramSets.isEmpty()) {
                activeBands = null
                return false
            }
            activeBands = picture.bands
        } else if (activeBands != picture.bands) return false
        lastSubmitted = f.ptsMicros
        if (picture.final && fresh(f.ptsMicros, f.sendMicros)) {
            if (ready.size >= HevcInputQueue.CAPACITY) ready.remove(ready.keys.first())
            ready[f.ptsMicros] = f.sendMicros
        }
        return true
    }

    private fun fresh(pts: Long, sent: Long) = latestPicture > 0L && pts >= latestPicture &&
        sent >= latestSent && pts > lastPresented

    @Synchronized fun release(pts: Long): Boolean {
        val sent = ready.remove(pts) ?: return false
        if (!fresh(pts, sent)) return false
        pendingOutput = pts
        pendingSent = sent
        return true
    }

    @Synchronized fun show(pts: Long): Boolean {
        if (pts != pendingOutput || pts <= 0 || !fresh(pts, pendingSent)) return false
        lastPresented = pts
        pendingOutput = 0L
        return true
    }

    @Synchronized fun coveredByMotion(textureNs: Long): Boolean {
        if (lastPresented == 0L || latestPicture <= lastPresented) return false
        return textureNs <= 0 || textureNs / 1_000L > lastPresented
    }

    @Synchronized fun invalidate() {
        ready.clear()
        activeBands = null
        pendingOutput = 0L
    }
}
