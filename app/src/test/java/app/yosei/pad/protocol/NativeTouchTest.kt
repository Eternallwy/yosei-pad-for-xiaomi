package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeTouchTest {
    private var gen = 11L
    private var now = 4_100_000L
    private val frames = mutableListOf<JSONObject>()
    private val moves = mutableListOf<Boolean>()
    private val trace = mutableListOf<String>()
    private val channel = NativeTouchChannel(Any(), { it == gen }, { frame, move ->
        frames += frame
        moves += move == NativeRoute.MOTION
        frames.size.toLong()
    }, { trace += it }, { now })
    private val first = "17,10300,44999"
    private val second = "2,65535,0"

    private fun advertise(cfg: DisplayConfig = DisplayConfig(1280, 800, 2.0, 120)): JSONObject {
        val hello = cfg.hello("device", "model")
        InitialDesktopHandoff.advertise(hello)
        channel.hello(gen, hello, cfg.sessionMode == SessionMode.DESKTOP)
        return hello
    }

    private fun ready() {
        advertise()
        channel.host(gen, true)
        channel.acknowledge(gen, true)
    }

    @Test fun desktopOnlyTokensPreserveLegacyCapabilitiesAnd120Hz() {
        for (udp in listOf(false, true)) for (beside in listOf(false, true)) {
            val cfg = DisplayConfig(1280, 800, 2.0, 120, beside = beside, udpEnabled = udp)
            val hello = advertise(cfg)
            val knows = hello.getString("knows")
            assertTrue(knows.startsWith(YoseiWire.FULL_CAPABILITIES + ", "))
            assertEquals(udp, "udpStaleDrop" in knows.split(' '))
            assertEquals(!beside, "screenEdgeState" in knows.split(' '))
            for (token in listOf("touchScreen", "fingerBeat")) {
                assertEquals(1, knows.split(' ').count { it == token })
            }
            assertEquals(udp, "frameParity" in knows.split(' '))
            assertFalse(knows.contains("calmLane"))
            assertFalse(knows.contains("stillsApart"))
            assertEquals(120, hello.getInt("hz"))
            assertEquals(120, cfg.canvas().getInt("hz"))
            assertEquals(1280, hello.getInt("w"))
            assertEquals(800, hello.getInt("h"))
        }
        for (mode in listOf(SessionMode.KEYS_ONLY, SessionMode.CONTROLLER_ONLY)) {
            val hello = advertise(DisplayConfig(1280, 800, 2.0, 120, sessionMode = mode))
            assertFalse(hello.getString("knows").contains("touchScreen"))
            channel.host(gen, true)
            channel.acknowledge(gen, true)
            assertNull(channel.begin(first))
        }
    }

    @Test fun requiresKnownHostAndStrictAuthenticatedGrantInEitherOrder() {
        for (version in listOf("", "0.9.29", "0.9.32", "0.9.35", "0.9.360")) {
            assertFalse(supportsNativeViewer(version, "3500"))
        }
        assertFalse(supportsNativeViewer("0.9.36", "3497"))
        assertTrue(supportsNativeViewer("0.9.36", "3500"))
        assertTrue(supportsNativeViewer("0.9.36", ""))
        channel.acknowledge(gen, true)
        advertise()
        channel.host(gen, true)
        for (fake in listOf(null, "true", 1, false, JSONObject.NULL)) {
            channel.acknowledge(gen, fake)
            assertNull(channel.begin(first))
        }
        channel.acknowledge(gen - 1L, true)
        assertNull(channel.begin(first))
        channel.host(gen, false)
        channel.acknowledge(gen, true)
        assertNull(channel.begin(first))
        assertTrue(frames.isEmpty())
        channel.host(gen, true)
        assertNotNull(channel.begin(first))
        assertFalse(trace.any { it.contains(first) })
    }

    @Test fun cursorIsHiddenOnlyWithAConfirmedGrantAndDirectInput() {
        fun hides(direct: Boolean = true, lifted: Boolean = false) =
            channel.cursorMode.value.hidesCursor(direct, lifted)
        advertise()
        channel.acknowledge(gen, true)
        assertFalse(hides())
        channel.host(gen, true)
        assertTrue(hides())
        assertFalse(hides(direct = false))
        assertFalse(hides(lifted = true))
        channel.pointerInput()
        channel.acknowledge(gen, true)
        channel.host(gen, true)
        assertFalse(hides())
        val touch = channel.begin(first)!!
        assertTrue(hides())
        assertTrue(hides(direct = false)) // Real mouse connected, touch override won DOWN.
        touch.lift(first, 1)
        assertTrue(hides())
        channel.inputModeChanged()
        assertFalse(hides(direct = false))
        assertTrue(hides())
        channel.acknowledge(gen, false)
        assertFalse(hides())
        channel.acknowledge(gen - 1, true)
        assertFalse(hides())
        channel.acknowledge(gen, true)
        assertTrue(hides())
        channel.host(gen, false)
        assertFalse(hides())
        channel.reset()
        assertEquals(NativeCursorMode.INACTIVE, channel.cursorMode.value)
        assertEquals(listOf(first, ""), frames.map { it.getString("msg") })
    }

    @Test fun lateGrantCannotHideCurrentSimulatedGestureAndNewSessionDropsPointerOverride() {
        advertise()
        channel.host(gen, true)
        channel.pointerInput()
        channel.acknowledge(gen, true)
        assertEquals(NativeCursorMode.POINTER, channel.cursorMode.value)
        gen++
        ready()
        assertEquals(NativeCursorMode.READY, channel.cursorMode.value)
        channel.acknowledge(gen - 1, false)
        assertTrue(channel.cursorMode.value.hidesCursor(direct = true, lifted = false))
        assertTrue(frames.isEmpty())
    }

    @Test fun actionIndexNotPointerIdIsRemovedAndCoordinatesAreUnsigned() {
        val ids = intArrayOf(31, 0, 17, 9, 24)
        val xs = floatArrayOf(-32f, 640f, 1280f, 1600f, 320f)
        val ys = floatArrayOf(800f, 400f, -2f, 900f, 200f)
        fun pack(n: Int, lifted: Int = -1, width: Int = 1280) =
            NativeContacts.snapshot(n, lifted, width, 800, { ids[it] }, { xs[it] }, { ys[it] })
        assertEquals("31,0,65535;0,32768,32768;17,65535,0;9,65535,65535;24,16384,16384", pack(5))
        assertEquals("0,32768,32768;17,65535,0", pack(3, 0))
        assertEquals("31,0,65535;17,65535,0", pack(3, 1))
        assertEquals("", pack(1, 0))
        assertNull(pack(1, 1))
        assertNull(pack(1, width = 0))
        assertNull(pack(6))
        ids[1] = 31
        assertNull(pack(2))
        ids[1] = -1
        assertNull(pack(2))
        xs[0] = Float.NaN
        assertNull(pack(1))
    }

    @Test fun movesOnlyUseDatagramsAndHeldFingersHaveReliableBeats() {
        ready()
        val gesture = channel.begin(first)!!
        gesture.update(first, move = true) // Same quantized location.
        val both = "$first;$second"
        gesture.update(both, move = false)
        val moved = "17,1,2;$second"
        gesture.update(moved, move = true)
        repeat(5) {
            now += 200_000
            assertTrue(gesture.beat())
        }
        gesture.update(second, move = false)
        assertTrue(gesture.update("", move = false))
        assertFalse(gesture.beat())
        assertFalse(gesture.finish(cancel = true))
        assertEquals(listOf(first, both, moved) + List(5) { moved } + listOf(second, ""),
            frames.map { it.getString("msg") })
        assertEquals(listOf(2), moves.indices.filter { moves[it] })
        assertTrue(frames.all { it.getString("t") == "fingers" && !it.has("kind") })
        assertTrue(frames.zipWithNext().all { (a, b) -> a.getLong("ts") < b.getLong("ts") })
    }

    @Test fun revokeResizeDisconnectAndLateEventsNeverResurrectContacts() {
        ready()
        val one = channel.begin(first)!!
        channel.acknowledge(gen, false)
        assertFalse(one.update(second, true))
        assertNull(channel.begin(second))
        channel.acknowledge(gen, true)
        val two = channel.begin(second)!!
        assertFalse(one.beat())
        channel.cancel()
        channel.cancel()
        assertFalse(two.beat())
        assertEquals("cancel", frames.last().getString("kind"))
        assertEquals("", frames.last().getString("msg"))
        val three = channel.begin(first)!!
        advertise()
        assertNull(channel.begin(second))
        assertFalse(three.finish(cancel = false))
        channel.acknowledge(gen, true)
        val four = channel.begin(first)!!
        gen++
        channel.reset()
        ready()
        val five = channel.begin(second)!!
        channel.acknowledge(gen - 1L, false)
        assertFalse(four.update(first, move = true))
        assertFalse(four.finish(cancel = false))
        assertTrue(five.finish(cancel = false))
        assertEquals(listOf(first, second, "", first, "", first, second, ""), frames.map { it.getString("msg") })
    }

    @Test fun overdueBeatCancelsInsteadOfCreatingAnotherTouch() {
        ready()
        val gesture = channel.begin(first)!!
        now += 750_000
        assertFalse(gesture.beat())
        assertFalse(gesture.update(first, true))
        assertEquals(2, frames.size)
        assertEquals("cancel", frames.last().getString("kind"))
        assertFalse(moves.last())
    }

    @Test fun motionAfterMainThreadStallCancelsBeforeAnyLateBeat() {
        ready()
        val gesture = channel.begin(first)!!
        now += 720_000
        assertFalse(gesture.update(second, move = true))
        assertFalse(gesture.beat())
        assertEquals(listOf(first, ""), frames.map { it.getString("msg") })
        assertEquals("cancel", frames.last().getString("kind"))
    }
}
