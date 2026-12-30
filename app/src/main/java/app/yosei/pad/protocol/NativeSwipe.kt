package app.yosei.pad.protocol

import kotlin.math.abs
import kotlin.math.min

/**
 * Android uptime, in microseconds. The axes are fractions of the short side of
 * the DOWN viewport, not the Mac's wire coordinates. Never log either axis.
 */
internal class NativeSample(val us: Long, val x: Float, val y: Float, val history: Int = 0)

/**
 * Only the first, uninterrupted single finger uses this policy. It never invents
 * a position, a scroll command, or a delayed callback. The Mac remains the
 * recognizer. Window sizes are Pad policy, not inferred iOS constants.
 */
internal class NativeSwipe(private val down: NativeSample) {
    private var last = down
    private var step = 0f
    private var consistent = 0
    private var tentative = false
    private var lastCopy = down.us
    private var copies = 0

    // Count sign changes without recording coordinates or which way the
    // finger moved. These counters concern MOVE only, not rendered frames.
    private class Turns(private var y: Float) {
        private var previous = 0f
        var count = 0
        fun record(sample: NativeSample) {
            val delta = sample.y - y
            if (delta == 0f) return
            if (previous * delta < 0f) count++
            previous = delta
            y = sample.y
        }
    }

    private val observed = Turns(down.y)
    private val submitted = Turns(down.y)
    private var batched = 0
    fun observe(sample: NativeSample) {
        observed.record(sample)
        batched += sample.history
    }
    fun submitted(sample: NativeSample) = submitted.record(sample)

    fun summary() = "turnsIn=${observed.count} turnsQueued=${submitted.count} history=$batched"

    // Only skip ONE small sample. A second point on
    // the reverse side or a substantial turn must pass immediately.
    fun skipReversal(next: NativeSample): Boolean {
        val dt = next.us - last.us
        val dy = next.y - last.y
        val dx = next.x - last.x
        val reversing = step * dy < 0f
        if (!tentative && consistent >= 2 && reversing &&
            dt in 1..24_000L && next.us - down.us <= START_US &&
            abs(dy) <= min(0.005f, abs(step) * 0.5f) && abs(dx) <= 0.005f
        ) {
            tentative = true
            return true
        }
        tentative = false
        // At least one short side / second, with a dominant vertical axis.
        // Stationary holds, horizontal pans and slow drags never arm the filter.
        val fast = dt in 1..24_000L && abs(dy) >= dt / 1_000_000f && abs(dy) > 2 * abs(dx)
        consistent = when {
            !fast -> 0
            reversing -> 1
            else -> consistent + 1
        }
        step = dy
        last = next
        return false
    }

    // Sparse insurance while UDP moves may overtake the reliable press.
    // Cover the start, then only occasional positions. Do not double
    // an old batch, a tap with no motion, or the start of a held drag.
    fun protect(next: NativeSample, nowUs: Long): Boolean {
        if (copies >= 7 || next.us - down.us !in 1..START_US || nowUs - next.us > 32_000L) return false
        val interval = if (copies < 3) 8_000L else 32_000L
        if (copies > 0 && next.us - lastCopy < interval) return false
        copies++
        lastCopy = next.us
        return true
    }

    private companion object {
        const val START_US = 180_000L
    }
}
