package app.yosei.pad.input

import kotlin.math.abs
import kotlin.math.sign

/** One horizontal three-finger gesture. Coordinates are relative to the initial centroid. */
internal class SpacesSwipe(private val send: (kind: String, dx: Double?, vx: Double?) -> Unit) {
    var active = false
        private set
    private var tracking = false
    private var travel = 1.0
    private var lastX = 0.0
    private var peakDistance = 0.0
    private var lastMs = 0L
    private var speed = 0.0 // pixels/ms, smoothed over the last few motion events
    private var lastSentMs = 0L
    private var lastSentProgress = 0.0

    fun start(width: Int, timeMs: Long) {
        cancel()
        tracking = true
        // A deliberate slide of about 9% of the wide tablet commits at rest.
        travel = (width * 0.18).coerceIn(280.0, 520.0)
        lastX = 0.0
        peakDistance = 0.0
        lastMs = timeMs
        speed = 0.0
    }

    fun move(dx: Float, dy: Float, timeMs: Long) {
        if (!tracking) return
        val elapsed = (timeMs - lastMs).coerceAtLeast(1L)
        speed += ((dx - lastX) / elapsed - speed) * (elapsed / 40.0).coerceAtMost(1.0)
        if (dx * lastX <= 0.0) peakDistance = 0.0
        lastX = dx.toDouble()
        peakDistance = maxOf(peakDistance, abs(lastX))
        lastMs = timeMs
        if (!active) {
            // Leave taps and vertical gestures to the controller. Lock the axis
            // once a horizontal gesture has actually started on the Mac.
            if (abs(dx) <= 22f || abs(dx) <= abs(dy) * 1.15f) return
            active = true
            send("begin", null, null)
        } else if (timeMs - lastSentMs < 8L) return

        // Absolute progress makes coalescing safe, even when reversing direction.
        val progress = (lastX / travel).coerceIn(-1.0, 1.0)
        if (progress == lastSentProgress) return
        lastSentMs = timeMs
        lastSentProgress = progress
        send("change", progress, null)
    }

    /** ACTION_POINTER_UP still contains all three coordinates, including a possible last flick. */
    fun finish(dx: Float, dy: Float, timeMs: Long): Boolean {
        move(dx, dy, timeMs)
        tracking = false
        if (!active) return false
        val direction = sign(lastX)
        val forwardSpeed = speed * direction
        val distance = abs(lastX) / travel
        // A rapid reversal may still have positive smoothed velocity.
        val flick = abs(lastX) >= 88.0 && forwardSpeed >= 0.55 && peakDistance - abs(lastX) <= 22.0
        if ((!flick && distance < 0.5) || forwardSpeed < -0.4) {
            cancel()
            return false
        }
        // The host commits at half a screen with matching velocity sign. Only
        // project a short, quick flick across that boundary at finger release.
        val progress = distance.coerceIn(if (flick) 0.55 else 0.5, 1.0) * direction
        val velocity = (forwardSpeed * 1000.0 / travel).coerceIn(0.01, 4.0) * direction
        active = false
        lastSentProgress = 0.0
        send("end", progress, velocity)
        return true
    }

    fun cancel() {
        tracking = false
        lastSentProgress = 0.0
        if (!active) return
        active = false
        send("cancel", null, null)
    }
}
