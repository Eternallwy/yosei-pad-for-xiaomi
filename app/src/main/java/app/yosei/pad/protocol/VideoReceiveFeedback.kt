package app.yosei.pad.protocol

import org.json.JSONObject

/**
 * One instance per UDP receive loop, used only by that loop. All times on the
 * wire are receiver monotonic microseconds. No payloads or frame objects escape.
 *
 * Mac 3500: Control.fine -> FineReport (+59e164); Control.arrivals -> RoadRate
 * (+5b600c). The sampling windows and delay estimator below are Pad policy.
 */
internal class VideoReceiveFeedback(
    private val active: () -> Boolean,
    private val send: (JSONObject) -> Boolean,
    private val trace: (String) -> Unit = {}
) {
    private var highest = 0L
    private var total = 0L
    private var received = 0
    private var fineStart = -1L
    private var reportStart = -1L
    private var sampleStart = -1L
    private var seenVideo = false
    private val entries = StringBuilder(512)
    private var count = 0
    private var bytes = 0L
    private var frames = 0
    private var sampleBytes = 0L
    private var peak = 0
    private var delaySumUs = 0L
    private var delayCount = 0
    private var floorStart = -1L
    private var floor = Long.MAX_VALUE
    private var previousFloor = Long.MAX_VALUE
    private var sentFine = 0
    private var sentArrivals = 0
    private var skipped = 0

    /** Only accepted, authenticated outer datagrams, including audio and probes. */
    fun datagram(sequence: Long, nowUs: Long, video: Boolean) {
        if (sequence !in 0..MAX_COUNTER || nowUs !in 0..MAX_TIME) return
        if (fineStart < 0L) clearWindows(nowUs)
        highest = maxOf(highest, sequence) // a late packet fills a gap, never rolls back the high-water mark
        total++
        received++
        if (video) seenVideo = true
    }

    /** Called exactly once as soon as the final missing fragment arrives, before reorder or decode. */
    fun frame(id: Int, firstUs: Long, wholeUs: Long, sendUs: Long, size: Int) {
        if (firstUs !in 0..MAX_TIME || wholeUs !in firstUs..MAX_TIME || size !in 1..64_000_000) return
        if (count < MAX_FRAMES) {
            entries.append('|').append(id.toLong() and 0xffffffffL).append(' ').append(firstUs)
                .append(' ').append(wholeUs).append(' ').append(size)
            count++
        }
        frames++
        bytes += size
        sampleBytes += size
        // Estimate excess transit and assembly time relative to the best observed
        // transit. Clock origins cancel. Age the baseline to account for drift.
        if (sendUs in 1..(Long.MAX_VALUE / 4)) {
            val transit = wholeUs - sendUs
            if (floorStart < 0 || wholeUs - floorStart >= FLOOR_WINDOW_US) {
                previousFloor = if (floorStart >= 0 && wholeUs - floorStart < 2 * FLOOR_WINDOW_US)
                    floor else Long.MAX_VALUE
                floor = Long.MAX_VALUE
                floorStart = wholeUs
            }
            floor = minOf(floor, transit)
            delaySumUs += (transit - minOf(floor, previousFloor)).coerceIn(0L, 60_000_000L)
            delayCount++
        }
    }

    fun poll(nowUs: Long, rttMs: Int) {
        if (fineStart < 0 || nowUs !in 0..MAX_TIME || nowUs - fineStart < FINE_US) return
        if (!active() || nowUs - fineStart > REPORT_US || total > MAX_COUNTER) {
            clearWindows(nowUs)
            return
        }
        if (seenVideo && received in 1..1_000_000) {
            val body = buildString(80 + entries.length) {
                append(nowUs).append(' ').append(received).append(' ').append(highest)
                append(' ').append(total).append(' ').append(rttMs.coerceIn(0, 60_000))
                append(entries)
            }
            if (body.length <= 2624 && send(JSONObject().put("t", "fine").put("fine", body))) {
                if (++sentFine == 1) trace("fine started frames=$count rttMs=$rttMs")
            } else skipped++
        }
        resetFine(nowUs)
        val sampleUs = nowUs - sampleStart
        if (sampleUs >= PEAK_US) {
            peak = maxOf(peak, kbps(sampleBytes, sampleUs))
            sampleBytes = 0
            sampleStart = nowUs
        }
        val elapsedUs = nowUs - reportStart
        if (elapsedUs < REPORT_US) return
        if (frames > 0) {
            val rate = kbps(bytes, elapsedUs)
            val delayMs = if (delayCount > 0) ((delaySumUs / delayCount + 500L) / 1000L).toInt() else 0
            val report = JSONObject().put("t", "arrivals").put("kbps", rate).put("dly", delayMs)
                .put("code", frames).put("pk", maxOf(rate, peak))
            if (send(report)) {
                sentArrivals++
                if (sentArrivals == 1 || sentArrivals % 10 == 0) {
                    trace("fine=$sentFine arrivals=$sentArrivals skipped=$skipped frames=$frames kbps=$rate dly=$delayMs")
                }
            } else skipped++
        }
        resetReport(nowUs)
    }

    private fun resetFine(nowUs: Long) {
        fineStart = nowUs
        received = 0
        seenVideo = false
        entries.setLength(0)
        count = 0
    }

    private fun resetReport(nowUs: Long) {
        reportStart = nowUs
        sampleStart = nowUs
        sampleBytes = 0L
        frames = 0
        bytes = 0L
        peak = 0
        delaySumUs = 0L
        delayCount = 0
    }

    fun clearWindows(nowUs: Long) {
        resetFine(nowUs)
        resetReport(nowUs)
        floorStart = -1L
        floor = Long.MAX_VALUE
        previousFloor = Long.MAX_VALUE
    }

    companion object {
        private const val MAX_TIME = 1_000_000_000_000_000L
        private const val MAX_COUNTER = 1L shl 48
        private const val MAX_FRAMES = 32
        private const val FINE_US = 50_000L
        private const val REPORT_US = 1_000_000L
        private const val PEAK_US = 250_000L
        private const val FLOOR_WINDOW_US = 10_000_000L
        private fun kbps(size: Long, us: Long): Int =
            ((size * 8000L + us / 2L) / us).coerceIn(0L, 1_000_000L).toInt()
    }
}
