package app.yosei.pad.protocol

/**
 * One token per request. The writer can finish even after a TCP handoff.
 * A late callback only updates its own token, never the current gap.
 */
internal class KeyframeWrite(val signalUs: Long) {
    @Volatile var flushedUs: Long = 0L
        private set

    fun flushed(atUs: Long) {
        if (atUs >= signalUs && flushedUs == 0L) flushedUs = atUs
    }
}

/**
 * Mac 3500 +41dfd8 / +337450: at most one pending request. An early
 * request is serviced at the remaining deadline, not by a second encoder.
 * +5e9820 also arranges a 60 ms capture check after forceKey is set.
 * All other thresholds below are local receiver policy, not wire constants.
 */
internal class FirstPieceWait(
    private val originUs: Long,
    private val previousStamp: Long,
    private val write: KeyframeWrite,
    rttMs: Int
) {
    // Reserve one bounded RTT and the first capture check. Never advance
    // a second retry or keep probing at this shorter interval.
    private val leadUs = if (rttMs in 1..150) (rttMs * 1_000L + CAPTURE_CHECK_US)
        .coerceIn(90_000L, 150_000L) else 0L

    private var firstArrivalUs = 0L
    private var firstStamp = 0L
    private var latestId = -1
    private var lastArrivalUs = 0L
    private var lastStamp = 0L
    private var movingFrames = 0
    private var firstKeyUs = 0L
    private var firstIndex = -1
    private var firstKeyId = -1
    private var invalid = false
    var advanced = false
        private set

    fun invalidate() {
        invalid = true
    }

    fun keyPiece(id: Int, index: Int, nowUs: Long) {
        if (firstKeyUs != 0L) return
        firstKeyUs = nowUs
        firstIndex = index
        firstKeyId = id
    }

    // Only headers of authenticated, otherwise discarded main P pictures.
    // Mac +3fabbc / +69cdb4 carries captureMicros here. Compare deltas,
    // never compare host and viewer clock origins or infer a socket send.
    fun motion(id: Int, stamp: Long, nowUs: Long) {
        if (invalid || firstKeyUs != 0L || advanced || id <= latestId ||
            stamp <= previousStamp || stamp <= lastStamp || previousStamp <= 0L) return
        val sent = write.flushedUs
        if (sent == 0L || nowUs - sent < CAPTURE_CHECK_US) return
        if (movingFrames == 0) {
            firstArrivalUs = nowUs
            firstStamp = stamp
        }
        latestId = id
        lastStamp = stamp
        lastArrivalUs = nowUs
        movingFrames++
    }

    val firstSignalUs: Long get() = write.signalUs

    fun canAdvance(nowUs: Long): Boolean {
        // Waiting in the writer must never turn an ordinary retry into an
        // "early" one. The original deadline still runs from the signal.
        if (nowUs - firstSignalUs !in 0L until INTERVAL_US) return false
        if (invalid || advanced || leadUs == 0L || firstKeyUs != 0L || movingFrames < 3) return false
        val written = write.flushedUs
        if (written == 0L || nowUs - written !in (INTERVAL_US - leadUs) until INTERVAL_US ||
            nowUs - lastArrivalUs !in 0L..90_000L) return false
        val localSpan = lastArrivalUs - firstArrivalUs
        val captureSpan = lastStamp - firstStamp
        // Exclude old bursts, duplicates, a silent path and clock jumps.
        return localSpan >= 120_000L && captureSpan >= 120_000L &&
            captureSpan - localSpan in -90_000L..90_000L
    }

    fun markAdvanced() { advanced = true }

    // If the host deferred the advanced retry, keep the following deadline
    // at or after the original second full interval.
    fun nextDelayUs(lastAskUs: Long): Long = if (advanced) {
        maxOf(INTERVAL_US, 2 * INTERVAL_US - (lastAskUs - write.signalUs))
    } else INTERVAL_US

    fun summary(completedId: Int, recoveredStamp: Long): String {
        val flushed = write.flushedUs
        val writerUs = if (flushed > 0) flushed - write.signalUs else -1L
        val firstMs = if (firstKeyUs > 0) (firstKeyUs - originUs) / 1_000 else -1L
        val stampDelta = if (previousStamp > 0 && recoveredStamp > previousStamp)
            (recoveredStamp - previousStamp) / 1_000 else -1L
        return "writeUs=$writerUs enqueueMs=${(write.signalUs - originUs) / 1_000} " +
            "seenFirstMs=$firstMs firstIndex=$firstIndex sameKey=${firstKeyId == completedId} " +
            "motionFrames=$movingFrames captureSpanMs=$stampDelta advanced=$advanced"
    }

    companion object {
        const val INTERVAL_US = 750_000L
        private const val CAPTURE_CHECK_US = 60_000L
    }
}
