package app.yosei.pad.protocol

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.roundToInt

/** Wire formats validated against Mac Yosei 0.9.36 (3500). A missing build is common on older hellos. */
internal fun supportsNativeViewer(version: String, build: String): Boolean =
    version.trim() == "0.9.36" && (build.isBlank() || build.trim() == "3500")

/** Coordinates are local to the (already fitted and transformed) video view. */
internal object NativeContacts {
    const val MAX = 5

    private fun axis(x: Float, size: Int): Int =
        (x.toDouble().coerceIn(0.0, size.toDouble()) * 65535.0 / size).roundToInt()

    // Mac 3500 +674bec. A snapshot contains only fingers still DOWN. In particular
    // Android includes the lifted finger in a POINTER_UP event, possibly at index 0.
    inline fun snapshot(
        count: Int, lifted: Int, width: Int, height: Int,
        id: (Int) -> Int, x: (Int) -> Float, y: (Int) -> Float
    ): String? {
        if (count !in 1..MAX || lifted !in -1 until count || width <= 0 || height <= 0) return null
        var ids = 0
        val out = StringBuilder(16 * count)
        for (i in 0 until count) {
            val key = id(i)
            // Android pointer IDs are stable for the life of a contact, indices aren't.
            if (key !in 0..31 || ids and (1 shl key) != 0) return null
            ids = ids or (1 shl key)
            if (i == lifted) continue
            val px = x(i)
            val py = y(i)
            if (!px.isFinite() || !py.isFinite()) return null
            if (out.isNotEmpty()) out.append(';')
            out.append(key).append(',').append(axis(px, width)).append(',').append(axis(py, height))
        }
        return out.toString()
    }
}

// Only a change in membership is a mandatory ordering dependency. Snapshots
// of the same contacts are supersedable even on the reliable stream (3500).
internal enum class NativeRoute { EDGE, MOTION, PROTECTED_MOTION, REFRESH }

/** Local presentation only. A Mac cursor image/shape update never changes the input source. */
internal enum class NativeCursorMode {
    INACTIVE, READY, FINGERS, POINTER;

    // READY hides the parked cursor even before the first DOWN in Direct.
    // FINGERS also covers the hardware-mouse override for direct finger input.
    fun hidesCursor(direct: Boolean, lifted: Boolean): Boolean =
        !lifted && (this == FINGERS || this == READY && direct)
}

/**
 * A gesture is a capability tied to one session and one host grant. All writes and
 * revocations are serialized under the session lock, before the input order lock.
 * No job or delayed UI callback can create a gesture on a replacement session.
 */
class NativeTouchChannel internal constructor(
    private val lock: Any,
    private val current: (Long) -> Boolean,
    private val send: (JSONObject, NativeRoute) -> Long,
    private val trace: (String) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1000L },
    private val orderLock: Any = lock,
    private val retireMotion: () -> Unit = {}
) {
    private var generation = -1L
    private var advertised = false
    private var compatible = false
    private var granted = false
    private var active: Gesture? = null
    private var lastTimestamp = 0L
    private var starts = 0
    private val _cursorMode = MutableStateFlow(NativeCursorMode.INACTIVE)
    internal val cursorMode = _cursorMode.asStateFlow()
    private var source = NativeCursorMode.READY

    private fun available() = advertised && compatible && granted && current(generation)

    // Called under the same lock as the grant. Restore the stored cursor on a
    // revocation, including when an older host never acknowledged touchScreen.
    private fun publishCursor(next: NativeCursorMode = source) {
        source = next
        val mode = if (available()) next else NativeCursorMode.INACTIVE
        if (mode != _cursorMode.value) {
            _cursorMode.value = mode
            trace("native cursor mode=$mode")
        }
    }

    internal fun pointerInput() {
        if (_cursorMode.value == NativeCursorMode.POINTER) return
        synchronized(lock) {
            if (advertised && source != NativeCursorMode.POINTER) publishCursor(NativeCursorMode.POINTER)
        }
    }

    internal fun inputModeChanged() = synchronized(lock) {
        publishCursor(NativeCursorMode.READY)
    }

    internal fun hello(gen: Long, hello: JSONObject, desktop: Boolean) = synchronized(lock) {
        cancel()
        if (generation != gen) {
            compatible = false
            starts = 0
        }
        generation = gen
        granted = false
        advertised = desktop && hello.optString("t") == "hello"
        publishCursor(NativeCursorMode.READY)
        if (advertised) {
            val knows = hello.getString("knows")
            val separator = if (knows == YoseiWire.FULL_CAPABILITIES) ", " else " "
            hello.put("knows", knows + separator + "touchScreen fingerBeat")
        }
        Unit
    }

    internal fun host(gen: Long, supported: Boolean) = synchronized(lock) {
        if (generation != gen) return@synchronized
        if (!supported) cancel()
        compatible = supported
        publishCursor(if (supported) source else NativeCursorMode.READY)
    }

    internal fun acknowledge(gen: Long, down: Any?) = synchronized(lock) {
        if (gen != generation || !advertised || !current(gen) || down !is Boolean) return@synchronized
        if (!down) {
            // Mac already released its contacts. Never send another edge now.
            active = null
            retireMotion()
        }
        if (granted != down) trace("touchScreen down=$down hostVerified=$compatible")
        granted = down
        publishCursor(if (down) source else NativeCursorMode.READY)
    }

    internal fun reset() = synchronized(lock) {
        cancel()
        generation = -1L
        advertised = false
        compatible = false
        granted = false
        publishCursor(NativeCursorMode.READY)
    }

    internal fun cancel() = synchronized(lock) {
        active?.finish(cancel = true)
        Unit
    }

    internal fun begin(snapshot: String, sample: NativeSample? = null): Gesture? = synchronized(lock) {
        if (!available() || snapshot.isEmpty()) {
            return@synchronized null
        }
        cancel()
        val downSeq = transmit(snapshot, NativeRoute.EDGE, sampleUs = sample?.us)
        if (downSeq < 0L) return@synchronized null
        val next = Gesture(snapshot, downSeq, sample)
        active = next
        publishCursor(NativeCursorMode.FINGERS)
        if (++starts == 1) trace("native fingers started")
        next
    }

    internal inner class Gesture internal constructor(
        private var contacts: String, private val downSeq: Long, down: NativeSample?
    ) {
        private val startUs = clock()
        private val downUs = down?.us ?: startUs
        private var latestUs = downUs
        private var swipe = if (down != null && ';' !in contacts) NativeSwipe(down) else null
        private var maxAgeUs = (startUs - downUs).coerceAtLeast(0L)
        private var stale = 0
        private var reversals = 0
        private var protectedMoves = 0
        private var sentUs = startUs
        private var refreshedUs = startUs
        private var lastWasMotion = false
        private var moves = 0
        private var idleBeats = 0
        private var movingRefreshes = 0
        private var skippedBeats = 0
        private var endpoints = 0
        private var refreshSeq = -1L
        private var unsent = 0

        private fun ready(now: Long): Boolean {
            if (active !== this || !current(generation)) return false
            // Mac 3500 expires contacts after 700 ms. Do not revive a press
            // after a suspended main looper, even if the next event is UP.
            if (now - sentUs < 600_000L) return true
            finish(cancel = true)
            return false
        }

        internal fun update(
            snapshot: String, move: Boolean, sample: NativeSample? = null
        ): Boolean = synchronized(lock) {
            val now = clock()
            if (!ready(now)) return@synchronized false
            if (snapshot.isEmpty()) return@synchronized finish(cancel = false, sampleUs = sample?.us)
            val at = sample?.us ?: now
            maxAgeUs = maxOf(maxAgeUs, now - at)
            // A delayed older MOVE must never acquire a newer q. Membership
            // changes are mandatory even if timestamps tie or the clock jitters.
            if (move && sample != null) swipe?.observe(sample)
            if (move && at < latestUs) {
                stale++
                return@synchronized true
            }
            latestUs = maxOf(latestUs, at)
            if (!move || ';' in snapshot) swipe = null
            if (move && snapshot == contacts) return@synchronized true
            if (sample != null && swipe?.skipReversal(sample) == true) {
                reversals++
                return@synchronized true
            }
            contacts = snapshot
            if (move) moves++
            // Use one real movement as a sequenced TCP refresh. This bounds
            // silence if only UDP input fails, without a second timer packet.
            val route = when {
                !move -> NativeRoute.EDGE
                now - refreshedUs >= MOVING_REFRESH_US -> {
                    NativeRoute.REFRESH
                }
                sample != null && swipe?.protect(sample, now) == true -> NativeRoute.PROTECTED_MOTION
                else -> NativeRoute.MOTION
            }
            val seq = transmit(snapshot, route, sampleUs = at)
            if (seq < 0L) {
                unsent++
                lastWasMotion = true
                return@synchronized route != NativeRoute.EDGE
            }
            if (route == NativeRoute.REFRESH) {
                movingRefreshes++
                refreshSeq = seq
            }
            if (move && sample != null) swipe?.submitted(sample)
            if (route == NativeRoute.PROTECTED_MOTION) protectedMoves++
            lastWasMotion = route == NativeRoute.MOTION || route == NativeRoute.PROTECTED_MOTION
            if (!lastWasMotion) refreshedUs = now
            sentUs = now
            true
        }

        internal fun beat(): Boolean = synchronized(lock) {
            val now = clock()
            if (!ready(now)) return@synchronized false
            // A timer just before the next MOVE must not inject an extra
            // sample at the moving refresh boundary. Allow 50 ms of jitter.
            if (now - sentUs < IDLE_US && now - refreshedUs < MOVING_REFRESH_US + 50_000L) {
                skippedBeats++
                return@synchronized true
            }
            // A stationary hold still needs a refresh even when Android sends
            // no MOVE. Equal quantized samples do not postpone this deadline.
            val seq = transmit(contacts, NativeRoute.REFRESH)
            if (seq < 0L) {
                unsent++
                return@synchronized true
            }
            refreshSeq = seq
            idleBeats++
            refreshedUs = now
            sentUs = now
            lastWasMotion = false
            true
        }

        // UP still includes the lifted finger. Commit the last real location
        // before reducing membership. The two q values must stay adjacent.
        internal fun lift(
            finalContacts: String, eventAgeMs: Long, index: Int = 0, sample: NativeSample? = null
        ): Boolean = synchronized(lock) {
            val now = clock()
            if (!ready(now)) return@synchronized false
            val at = sample?.us ?: now
            maxAgeUs = maxOf(maxAgeUs, now - at)
            val points = finalContacts.split(';')
            // The view has already checked uniqueness and range. Pointer indices
            // may change but a lift must not introduce a new contact ID.
            val ids = contacts.split(';').map { it.substringBefore(',') }.toSet()
            if (index !in points.indices || points.size != ids.size ||
                points.any { it.substringBefore(',') !in ids }
            ) {
                finish(cancel = true)
                return@synchronized false
            }
            // Honor the lift even when its position predates a delivered MOVE.
            // Android may have reindexed contacts, so remove by ID in that case.
            val lifted = points[index].substringBefore(',')
            val endpoint = if (at < latestUs) {
                stale++
                contacts
            } else finalContacts
            val remaining = endpoint.split(';').filterNot { it.substringBefore(',') == lifted }.joinToString(";")
            synchronized(orderLock) {
                if (lastWasMotion || endpoint != contacts) {
                    if (transmit(endpoint, NativeRoute.EDGE, sampleUs = at) >= 0L) endpoints++ else unsent++
                }
                if (remaining.isEmpty()) finish(cancel = false, eventAgeMs = eventAgeMs, sampleUs = at)
                else update(remaining, move = false, sample = sample)
            }
        }

        internal fun finish(cancel: Boolean, eventAgeMs: Long = -1L, sampleUs: Long? = null): Boolean = synchronized(lock) {
            if (active !== this) return@synchronized false
            active = null
            if (!current(generation)) return@synchronized false
            val seq = transmit("", NativeRoute.EDGE, cancel, sampleUs)
            val durationMs = (clock() - startUs) / 1000L
            if (cancel || moves > 0 || durationMs >= 200L || eventAgeMs >= 32L || seq < 0L) {
                trace("native end q=$seq downQ=$downSeq cancel=$cancel durationMs=$durationMs moves=$moves " +
                    "idle=$idleBeats refresh=$movingRefreshes refreshQ=$refreshSeq skipped=$skippedBeats " +
                    "endpoints=$endpoints unsent=$unsent upAgeMs=$eventAgeMs " +
                    "sampleUs=${maxOf(latestUs, sampleUs ?: latestUs) - downUs} maxAgeUs=$maxAgeUs " +
                    "protected=$protectedMoves stale=$stale reverseSkipped=$reversals" +
                    (swipe?.let { " " + it.summary() } ?: ""))
            }
            true
        }
    }

    private fun transmit(
        msg: String, route: NativeRoute, cancel: Boolean = false, sampleUs: Long? = null
    ): Long {
        // Mac 3500 FingerSpacing (+25644c) reads deltas in microseconds.
        // Retain real sampling intervals and serialize ties, including endpoint/UP.
        val now = clock()
        lastTimestamp = maxOf((sampleUs ?: now).coerceIn(0L, now), lastTimestamp + 1)
        val json = JSONObject().put("t", "fingers").put("ts", lastTimestamp).put("msg", msg)
        if (cancel) json.put("kind", "cancel")
        return send(json, route)
    }

    private companion object {
        const val IDLE_US = 150_000L
        const val MOVING_REFRESH_US = 300_000L
    }
}
