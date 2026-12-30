package app.yosei.pad.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import org.json.JSONObject

// Verified control dispatcher in the local 0.9.36 release. Some hostInfo reports omit the build.
internal fun supportsSessionRefresh(version: String, build: String): Boolean =
    version.trim() == "0.9.36" && (build.isBlank() || build.trim() == "3500")

internal enum class RefreshRequest { QUEUED, BUSY, UNSUPPORTED, UNAVAILABLE }

internal sealed interface LiveResult {
    data class Reply(val millis: Int) : LiveResult
    data object Timeout : LiveResult
    data object Busy : LiveResult
    data object Unavailable : LiveResult
}

/**
 * One-shot checks borrow the authenticated FIFO. No new session, UDP path, hello or canvas.
 * The Mac echoes t0 verbatim in microseconds. Reserve the low bit of *our own* timestamps
 * for user probes, so late/duplicated replies cannot tune video recovery or trigger handoff.
 * Both kinds remain real monotonic timestamps, rounded by at most one microsecond.
 */
internal class SessionChecks(
    private val lock: Any,
    private val current: () -> MacDesktopState?,
    private val resizing: () -> Boolean,
    private val enqueue: (JSONObject) -> Boolean,
    private val micros: () -> Long = { System.nanoTime() / 1_000L },
    private val timeoutMillis: Long = 4_000
) {
    private class Probe(val generation: Long, val t0: Long) {
        val result = CompletableDeferred<LiveResult>()
    }

    private var pending: Probe? = null
    private var lastRefresh: Long? = null
    private var lastPing: Long? = null

    private fun active(generation: Long, key: String): MacDesktopState? =
        current()?.takeIf { generation >= 0 && key.isNotBlank() && it.generation == generation && it.pictureKey == key }

    fun refresh(generation: Long, key: String): RefreshRequest = synchronized(lock) {
        val mac = active(generation, key) ?: return RefreshRequest.UNAVAILABLE
        if (!mac.supportsRefresh) return RefreshRequest.UNSUPPORTED
        val now = micros()
        if (!mac.framePresented || resizing() || lastRefresh?.let { now - it < 3_000_000 } == true) return RefreshRequest.BUSY
        // 0.9.36 (3500) branches on refresh with kind absent. It has no completion ACK.
        if (!enqueue(YoseiWire.buildRefreshControl())) return RefreshRequest.UNAVAILABLE
        lastRefresh = now
        RefreshRequest.QUEUED
    }

    suspend fun check(generation: Long, key: String): LiveResult {
        coroutineContext.ensureActive()
        val probe = synchronized(lock) {
            if (active(generation, key) == null) return LiveResult.Unavailable
            val now = micros()
            if (pending != null || lastPing?.let { now - it < 500_000 } == true) return LiveResult.Busy
            val next = Probe(generation, now or 1L)
            pending = next
            if (!enqueue(YoseiWire.buildPingControl(next.t0))) {
                pending = null
                return LiveResult.Unavailable
            }
            lastPing = now
            next
        }
        return try {
            withTimeoutOrNull(timeoutMillis) { probe.result.await() } ?: LiveResult.Timeout
        } finally {
            synchronized(lock) { if (pending === probe) pending = null }
        }
    }

    /** True includes stale user replies. Never pass them to the periodic RTT sampler. */
    fun consume(generation: Long, t0: Long, nowUs: Long): Boolean {
        if ((t0 and 1L) == 0L) return false
        synchronized(lock) {
            val p = pending
            if (p != null && p.generation == generation && p.t0 == t0) {
                val elapsed = (nowUs - t0).coerceAtLeast(0L)
                p.result.complete(if (elapsed >= timeoutMillis * 1_000L) LiveResult.Timeout
                    else LiveResult.Reply((elapsed / 1_000L).toInt()))
            }
        }
        return true
    }

    fun reset() = synchronized(lock) {
        val old = pending
        pending = null
        lastRefresh = null
        lastPing = null
        old?.result?.complete(LiveResult.Unavailable)
        Unit
    }

    companion object {
        fun periodicTimestamp(nowUs: Long) = nowUs and -2L
    }
}
