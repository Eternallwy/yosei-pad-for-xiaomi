package app.yosei.pad.protocol

import app.yosei.pad.media.VideoStats

/**
 * Evidence for a stalled ramp, sampled on the existing two-second ping loop.
 * The decoder measures actual traffic, not the Mac's target. A low rate alone
 * is normal on a still desktop, and the host starts at half size even on LAN.
 */
internal class HighRefreshRecovery(private val startedUs: Long) {
    private var previousTimeUs = 0L
    private var previousFrames = 0L
    private var previousRepairUs: Long? = null
    private var previousRate = 0f
    private var previousInputUs: Long? = null
    private var interactiveRepairUs: Long? = null
    private var stableIntervals = 0

    fun stalled(
        nowUs: Long,
        lastRepairUs: Long?,
        rttMs: Int,
        canvas: DisplayConfig,
        video: VideoStats?,
        lastInputUs: Long? = null
    ): Boolean {
        // Test7's idle desktop was still producing 9 fps at 158 kbps. Low
        // frame rates count only while input continues after an actual loss.
        val recentInput = lastInputUs != null && lastInputUs >= startedUs &&
            nowUs - lastInputUs in 0L..4_000_000L
        if (recentInput && lastInputUs != null && lastRepairUs != null &&
            lastInputUs - lastRepairUs in -6_000_000L..6_000_000L
        ) interactiveRepairUs = lastRepairUs
        val interactive = video != null && recentInput && lastRepairUs == interactiveRepairUs &&
            video.fps in 4..19 && video.bitrateMbps in 0.01f..1.2f
        if (lastRepairUs == null || lastRepairUs < startedUs ||
            nowUs - lastRepairUs !in 0L..40_000_000L || rttMs !in 1..120 ||
            (canvas.hz != 60 && canvas.hz != 120) || !canvas.udpEnabled || canvas.sessionMode != SessionMode.DESKTOP ||
            canvas.qualityMode != QualityMode.AUTOMATIC || video == null ||
            (!interactive && (video.fps < 20 || video.bitrateMbps !in 0.5f..5f)) ||
            !video.isReducedFor(canvas)
        ) {
            previousRepairUs = null
            previousInputUs = null
            interactiveRepairUs = null
            stableIntervals = 0
            return false
        }

        // Never count an idle/stale decoder snapshot, a new loss, a gap in
        // pongs, or a rate already climbing rapidly as evidence of a stall.
        val steady = previousRepairUs == lastRepairUs &&
            nowUs - previousTimeUs in 1_000_000L..3_500_000L &&
            (!interactive || lastInputUs != previousInputUs) &&
            video.framesDecoded - previousFrames >= (if (interactive) 5L else 10L) &&
            video.bitrateMbps <= maxOf(0.15f, previousRate * 1.6f)
        stableIntervals = if (steady) stableIntervals + 1 else 0
        previousTimeUs = nowUs
        previousRepairUs = lastRepairUs
        previousInputUs = lastInputUs
        previousFrames = video.framesDecoded
        previousRate = video.bitrateMbps

        return stableIntervals >= 2 && nowUs - startedUs >= 12_000_000L &&
            nowUs - lastRepairUs >= 8_000_000L
    }
}

internal fun VideoStats.isReducedFor(canvas: DisplayConfig): Boolean {
    // Allow codec alignment around half size. Require both dimensions:
    // changing orientation or letterboxing alone is not sufficient.
    return width > 0 && height > 0 &&
        width <= canvas.widthPoints * canvas.scale * 0.5 + 16 &&
        height <= canvas.heightPoints * canvas.scale * 0.5 + 16
}
