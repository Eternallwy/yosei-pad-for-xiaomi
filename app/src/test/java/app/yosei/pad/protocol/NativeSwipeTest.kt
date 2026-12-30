package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeSwipeTest {
    private val base = 2_000_000L
    private var now = base
    private val frames = mutableListOf<Pair<JSONObject, NativeRoute>>()
    private val trace = mutableListOf<String>()
    private val channel = NativeTouchChannel(
        Any(), { it == 1L }, { json, route ->
            frames.add(json to route)
            frames.size.toLong()
        }, trace::add, { now }
    )
    private val messages get() = frames.map { it.first.getString("msg") }
    private val times get() = frames.map { it.first.getLong("ts") }
    private val protected get() = frames.count { it.second == NativeRoute.PROTECTED_MOTION }
    private fun point(y: Int, x: Int = 1_000) = "3,$x,$y"
    private fun event(ms: Int, y: Int, x: Int = 1_000) =
        NativeSample(base + ms * 1000L, x / 65535f, y / 65535f)

    private fun begin(y: Int = 10_000): NativeTouchChannel.Gesture {
        channel.hello(1L, DisplayConfig(1280, 800, 2.0, 120).hello("pad", "model"), true)
        channel.host(1L, true)
        channel.acknowledge(1L, true)
        return channel.begin(point(y), event(0, y))!!
    }

    private fun NativeTouchChannel.Gesture.move(ms: Int, y: Int, x: Int = 1_000) {
        now = maxOf(now, base + ms * 1_000L)
        assertTrue(update(point(y, x), true, event(ms, y, x)))
    }

    @Test fun callbackBunchingPreservesSampleTimeAndIncreasingRelease() {
        now += 22_000
        val g = begin()
        g.move(8, 11_000)
        g.move(17, 12_000)
        g.move(17, 12_010)
        assertTrue(g.lift(point(13_000), 2, sample = event(20, 13_000)))
        assertEquals(listOf(0L, 8_000L, 17_000L, 17_001L, 20_000L, 20_001L), times.map { it - base })
        assertTrue(trace.last().contains("sampleUs=20000"))
        assertTrue(trace.last().contains("maxAgeUs=22000"))
        assertTrue(trace.none { it.contains(point(10_000)) || it.contains(point(12_010)) })
    }

    @Test fun outOfOrderMoveAndOlderUpCannotRewindButReleaseStillArrives() {
        val g = begin()
        g.move(15, 13_000)
        g.move(11, 10_000)
        g.move(22, 15_000)
        assertTrue(g.lift(point(14_000), 3L, sample = event(19, 14_000)))
        assertEquals(listOf(point(10_000), point(13_000), point(15_000), point(15_000), ""), messages)
        assertTrue(times.zipWithNext().all { (a, b) -> a < b })
        assertTrue(trace.last().contains("stale=2"))
        assertFalse(g.beat())
    }

    @Test fun shortIsolatedOppositeMotionIsSkippedInBothDirections() {
        for (sign in listOf(1, -1)) {
            frames.clear()
            val g = begin()
            for ((i, offset) in listOf(1300, 2500, 2250, 3000, 4400).withIndex()) {
                g.move((i + 1) * 9, 10_000 + sign * offset)
            }
            assertTrue(g.lift(point(10_000 + sign * 4400), 0, sample = event(45, 10_000 + sign * 4400)))
            assertEquals(listOf(0, 1300, 2500, 3000, 4400, 4400).map { point(10_000 + sign * it) } + "", messages)
            assertTrue(trace.last().contains("reverseSkipped=1"))
            assertTrue(trace.last().contains("turnsIn=2 turnsQueued=0"))
        }
    }

    @Test fun realReversalIsNotDirectionLockedAndFinalPositionIsExact() {
        val g = begin()
        g.move(10, 11_000)
        g.move(20, 12_000)
        g.move(30, 11_900)
        g.move(40, 11_870) // second, still on the reverse side
        g.move(50, 10_000)
        g.move(60, 9_000)
        g.move(70, 11_000) // large turn, immediate
        g.move(80, 12_100)
        g.move(90, 12_000) // small turn just before UP
        g.lift(point(11_990), 0, sample = event(90, 11_990))
        assertEquals(listOf(10000, 11000, 12000, 11870, 10000, 9000, 11000, 12100, 11990)
            .map { point(it) } + "", messages)
    }

    @Test fun slowMotionDiagonalAndHeldDragNeverArmVerticalSuppression() {
        val g = begin()
        g.move(10, 10_100)
        g.move(20, 10_200)
        g.move(30, 10_110)
        g.move(40, 11_300, 2_500)
        g.move(50, 12_500, 4_000)
        g.move(60, 12_400, 4_000)
        val before = protected
        g.move(210, 14_500)
        g.move(220, 16_000)
        g.move(230, 15_800)
        assertEquals(10, frames.size)
        assertEquals(before, protected)
        g.lift(point(15_800), 0, sample = event(230, 15_800))
        assertTrue(trace.last().contains("reverseSkipped=0"))
    }

    @Test fun shortSwipeProtectsSpacedRealMovesOnlyWithinABoundedWindow() {
        val g = begin()
        for (i in 1..260) g.move(i, 10_000 + i * 10)
        val copied = frames.filter { it.second == NativeRoute.PROTECTED_MOTION }
        assertEquals(7, copied.size)
        assertEquals(listOf(1L, 9L, 17L, 49L, 81L, 113L, 145L),
            copied.map { (it.first.getLong("ts") - base) / 1000L })
        assertTrue(g.lift(point(12_600), 0, sample = event(260, 12_600)))
        assertEquals(263, frames.size)
        assertEquals(listOf(point(12_600), ""), messages.takeLast(2))
        assertTrue(frames.takeLast(2).all { it.second == NativeRoute.EDGE })
        assertTrue(trace.last().contains("refresh=0"))
    }

    @Test fun oldBatchIsNotMultipliedAndPressDeadlineUsesRealTime() {
        val g = begin()
        now += 120_000
        g.move(10, 11_000)
        g.move(20, 12_000)
        assertEquals(0, protected)
        assertEquals(20_000L, times.last() - times.first())
        now += 600_000
        assertFalse(g.update(point(13_000), true, event(30, 13_000)))
        assertEquals("cancel", frames.last().first.getString("kind"))
        assertEquals(1, messages.count(String::isEmpty))
    }

    @Test fun survivingFingerNeverRearmsTheSingleFingerPolicy() {
        val g = begin()
        val second = "6,2000,2000"
        now += 8_000
        g.update(point(10_000) + ";" + second, false, event(8, 10_000))
        now += 8_000
        g.update("$second;" + point(12_000), true, event(16, 12_000))
        assertTrue(g.lift(point(11_000) + ";" + second, 1, 1, event(15, 11_000)))
        assertEquals(point(12_000), messages.last()) // stale lift, index reordered
        g.move(24, 13_000)
        g.move(32, 14_000)
        g.move(40, 13_890)
        assertEquals(point(13_890), messages.last())
        assertEquals(0, protected)
        assertTrue(g.lift(point(13_890), 0, sample = event(40, 13_890)))
        assertEquals("", messages.last())
    }

    @Test fun revocationOrCancellationCannotFlushAHiddenReversal() {
        for (revoke in listOf(true, false)) {
            val g = begin()
            g.move(10, 11_000)
            g.move(20, 12_000)
            g.move(30, 11_900)
            if (revoke) channel.acknowledge(1L, false) else channel.cancel()
            assertFalse(g.beat())
            assertFalse(g.lift(point(11_900), 0, sample = event(30, 11_900)))
            assertFalse(messages.contains(point(11_900)))
            assertEquals(if (revoke) point(12_000) else "", messages.last())
            if (!revoke) assertEquals("cancel", frames.last().first.getString("kind"))
        }
    }
}
