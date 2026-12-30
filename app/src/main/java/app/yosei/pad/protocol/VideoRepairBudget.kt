package app.yosei.pad.protocol

/**
 * Per-stream budget, charged in requested fragments, not NACK datagrams. A single
 * datagram can make the Mac send 64 full packets. Only the reassembler owns this.
 */
internal class VideoRepairBudget {
    private var credit = BURST
    private var refillAt: Long? = null

    fun reset() {
        credit = BURST
        refillAt = null
    }

    fun grant(now: Long, missing: Int, blocking: Boolean, key: Boolean, noProgress: Boolean): Int {
        val last = refillAt ?: now.also { refillAt = it }
        val earned = (now - last) / MICROS_PER_CHUNK
        if (earned > 0) {
            credit = minOf(BURST.toLong(), credit + earned).toInt()
            refillAt = last + earned * MICROS_PER_CHUNK
        }
        val available = if (blocking) credit else (credit - RESERVED).coerceAtLeast(0)
        val limit = when {
            noProgress -> 8
            key -> YoseiUdpTransport.MAX_NACK_CHUNKS
            blocking -> 16
            else -> 8
        }
        // Do not waste a retry on one fragment of a large hole.
        if (available < minOf(missing, 8)) return 0
        val count = minOf(available, limit, missing)
        credit -= count
        return count
    }

    private companion object {
        const val BURST = 80
        const val RESERVED = 16
        const val MICROS_PER_CHUNK = 6_250L // sustained 160 fragments/s, independent of frame rate
    }
}
