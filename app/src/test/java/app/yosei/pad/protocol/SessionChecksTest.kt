package app.yosei.pad.protocol

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionChecksTest {
    private var time = 11_456_737_602L
    private var active: MacDesktopState? = MacDesktopState(
        generation = 18, pictureKey = "first", framePresented = true, supportsRefresh = true
    )
    private val wire = mutableListOf<JSONObject>()
    private var resizing = false
    private var writable = true
    private val actions = SessionChecks(
        Any(), { active }, { resizing },
        enqueue = { if (writable) wire.add(it) else false },
        micros = { time }, timeoutMillis = 1_000
    )

    @Test fun sendsOnlyOneUnqualifiedRefreshIntoTheAuthenticatedControlFifo() {
        assertEquals(RefreshRequest.QUEUED, actions.refresh(18, "first"))
        val frame = YoseiWire.encodeControl(wire.single())
        assertEquals(YoseiWire.TAG_CONTROL, frame[0])
        assertEquals("""{"t":"refresh"}""", String(frame.drop(1).toByteArray()))
        time += 2_999_999
        assertEquals(RefreshRequest.BUSY, actions.refresh(18, "first"))
        assertEquals(1, wire.size)
        time++
        assertEquals(RefreshRequest.QUEUED, actions.refresh(18, "first"))
        assertEquals(2, wire.size)
    }

    @Test fun stableDesktopAndVerifiedReleaseAreRequiredForRefresh() {
        assertTrue(supportsSessionRefresh("0.9.36", "3500"))
        assertTrue(supportsSessionRefresh("0.9.36", ""))
        assertFalse(supportsSessionRefresh("", "3500"))
        assertFalse(supportsSessionRefresh("0.9.36", "3501"))
        assertFalse(supportsSessionRefresh("0.9.35", ""))
        resizing = true
        assertEquals(RefreshRequest.BUSY, actions.refresh(18, "first"))
        resizing = false
        active = active!!.copy(framePresented = false)
        assertEquals(RefreshRequest.BUSY, actions.refresh(18, "first"))
        active = active!!.copy(framePresented = true, supportsPicture = true, supportsRefresh = false)
        assertEquals(RefreshRequest.UNSUPPORTED, actions.refresh(18, "first"))
        assertTrue(wire.isEmpty())
    }

    @Test fun oldPanelForeignMacAndMissingWriterAreInert() = runBlocking {
        for ((gen, key) in listOf(17L to "first", 18L to "other", 18L to "")) {
            assertEquals(RefreshRequest.UNAVAILABLE, actions.refresh(gen, key))
            assertEquals(LiveResult.Unavailable, actions.check(gen, key))
        }
        writable = false
        assertEquals(RefreshRequest.UNAVAILABLE, actions.refresh(18, "first"))
        assertEquals(LiveResult.Unavailable, actions.check(18, "first"))
        writable = true
        assertTrue(wire.isEmpty())
        assertEquals(RefreshRequest.QUEUED, actions.refresh(18, "first"))
        active = null
        assertEquals(LiveResult.Unavailable, actions.check(18, "first"))
    }

    @Test fun oneFreshReplyMatchesTheSessionAndDoesNotDrivePeriodicVideoTuning() = runBlocking {
        val task = async(start = CoroutineStart.UNDISPATCHED) { actions.check(18, "first") }
        val ping = wire.single()
        assertEquals(setOf("t", "t0"), ping.keys().asSequence().toSet())
        assertEquals("ping", ping.getString("t"))
        val stamp = ping.getLong("t0")
        assertTrue(stamp - time in 0..1)
        val auto = SessionChecks.periodicTimestamp(time)
        assertNotEquals(stamp, auto)
        assertFalse(actions.consume(18, auto, time + 5_000))
        assertTrue(actions.consume(17, stamp, time + 20_000))
        assertTrue(actions.consume(18, stamp + 2, time + 30_000))
        assertFalse(task.isCompleted)
        assertEquals(LiveResult.Busy, actions.check(18, "first"))
        assertTrue(actions.consume(18, stamp, stamp + 45_700))
        assertEquals(LiveResult.Reply(45), task.await())
        assertTrue(actions.consume(18, stamp, stamp + 800_000))
        assertEquals(LiveResult.Busy, actions.check(18, "first"))
        assertEquals(1, wire.size)
    }

    @Test fun dismissedPanelAndResetRetirePendingRequests() = runBlocking {
        val old = async(start = CoroutineStart.UNDISPATCHED) { actions.check(18, "first") }
        val t0 = wire.single().getLong("t0")
        old.cancelAndJoin()
        time += 520_000
        val next = async(start = CoroutineStart.UNDISPATCHED) { actions.check(18, "first") }
        assertTrue(actions.consume(18, t0, time))
        assertFalse(next.isCompleted)
        actions.reset()
        assertEquals(LiveResult.Unavailable, next.await())
        active = active!!.copy(generation = 19, pictureKey = "second")
        assertEquals(RefreshRequest.QUEUED, actions.refresh(19, "second"))
        assertEquals(RefreshRequest.UNAVAILABLE, actions.refresh(18, "first"))
        assertTrue(actions.consume(18, wire[1].getLong("t0"), time + 1_000))
    }

    @Test fun noReplyOrLateReplyCannotShowCachedSuccess() = runBlocking {
        val late = async(start = CoroutineStart.UNDISPATCHED) { actions.check(18, "first") }
        val t0 = wire.single().getLong("t0")
        assertTrue(actions.consume(18, t0, t0 + 1_000_001))
        assertEquals(LiveResult.Timeout, late.await())
        val silent = SessionChecks(Any(), { active }, { false }, { true }, timeoutMillis = 25)
        assertEquals(LiveResult.Timeout, silent.check(18, "first"))
    }
}
