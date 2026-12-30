package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeDragTest {
    private var now = 4_000_000L
    private val frames = ArrayList<Pair<JSONObject, NativeRoute>>()
    private val notes = ArrayList<String>()
    private val first = "5,500,501"
    private val moved = "5,780,555"
    private val last = "5,812,564"
    private var retired = 0
    private val channel = NativeTouchChannel(
        lock = Any(), current = { it == 7L },
        send = { frame, route ->
            frames.add(frame to route)
            frames.size.toLong()
        },
        trace = { notes += it }, clock = { now }, orderLock = Any(),
        retireMotion = { retired++ }
    )

    private fun begin(): NativeTouchChannel.Gesture {
        channel.hello(7L, DisplayConfig(1280, 800, 2.0, 120).hello("pad", "model"), true)
        channel.host(7L, true)
        channel.acknowledge(7L, true)
        return channel.begin(first)!!
    }

    @Test fun sustainedDragReplacesBeatsWithRealSamplesAndKeepsTcpWatchdogCoverage() {
        val g = begin()
        val start = now
        var nextTick = start + 200_000L
        // Same duration and approximate sampling density as the observed long drag.
        repeat(1547) { i ->
            val due = start + (i + 1L) * 15_650_000L / 1547L
            while (nextTick <= due) {
                now = nextTick
                assertTrue(g.beat())
                nextTick += 200_000L
            }
            now = due
            assertTrue(g.update("5,$i,120", true))
        }
        now = start + 15_660_000L
        assertTrue(g.lift(last, 4))
        assertFalse(g.beat())
        val tcp = frames.filter { it.second != NativeRoute.MOTION }
        assertEquals(1550, frames.size) // down, real moves, endpoint, up
        assertEquals(3, tcp.count { it.second == NativeRoute.EDGE })
        assertTrue(tcp.count { it.second == NativeRoute.REFRESH } in 49..53)
        assertTrue(tcp.zipWithNext().all { (a, b) -> b.first.getLong("ts") - a.first.getLong("ts") <= 320_000 })
        assertTrue(frames.zipWithNext().all { (a, b) -> a.first.getLong("ts") < b.first.getLong("ts") })
        assertEquals(listOf(last, ""), frames.takeLast(2).map { it.first.getString("msg") })
        assertTrue(notes.last().contains("skipped=78"))
        assertTrue(notes.last().contains("upAgeMs=4"))
        assertTrue(notes.none { it.contains(first) || it.contains(last) })
    }

    @Test fun idleThenMovingThenIdleKeepsContactWithoutAdvancingMembership() {
        val g = begin()
        now += 200_000
        g.beat()
        now += 170_000
        g.update(moved, true)
        now += 30_000
        g.beat()
        assertEquals(3, frames.size)
        repeat(10) {
            now += 20_000
            assertTrue(g.update(moved, true)) // unchanged position does not renew the deadline
        }
        g.beat()
        g.lift(moved, 0)
        assertEquals(listOf(NativeRoute.EDGE, NativeRoute.REFRESH, NativeRoute.MOTION,
            NativeRoute.REFRESH, NativeRoute.EDGE), frames.map { it.second })
        assertEquals(listOf(first, first, moved, moved, ""), frames.map { it.first.getString("msg") })
    }

    @Test fun lateOrLostFinalDatagramCannotRemoveReliableEndpoint() {
        for (position in listOf(last, moved)) {
            frames.clear()
            val g = begin()
            now += 11_000
            g.update(moved, true)
            now += 7_000
            assertTrue(g.lift(position, 2))
            assertFalse(g.lift(position, 3))
            assertFalse(g.update(first, true))
            assertEquals(listOf(first, position, ""), frames.filter { it.second == NativeRoute.EDGE }
                .map { it.first.getString("msg") })
            assertTrue(frames.none { it.first.has("kind") })
        }
    }

    @Test fun tapHasNoSyntheticMotionAndIdMismatchCancels() {
        assertTrue(begin().lift(first, 0))
        assertEquals(listOf(first, ""), frames.map { it.first.getString("msg") })
        frames.clear()
        begin().lift("6,311,14", 10)
        assertEquals(2, frames.size)
        assertEquals("cancel", frames.last().first.getString("kind"))
        assertEquals("", frames.last().first.getString("msg"))
    }

    @Test fun watchdogRevocationAndCancelDoNotReplayAnEndpoint() {
        for (scenario in 0..2) {
            frames.clear()
            val g = begin()
            g.update(moved, true)
            when (scenario) {
                0 -> now += 600_000
                1 -> channel.acknowledge(7L, false)
                else -> channel.cancel()
            }
            assertFalse(g.lift(last, 750))
            assertFalse(g.beat())
            if (scenario == 1) {
                assertEquals(1, retired)
                assertEquals(2, frames.size)
            } else {
                assertEquals(3, frames.size)
                assertEquals("cancel", frames.last().first.optString("kind"))
            }
            assertFalse(frames.any { it.first.getString("msg") == last })
        }
    }

    @Test fun addingAndDroppingAContactAreSeparateReliableBarriers() {
        val g = begin()
        g.update("$first;2,131,515", false)
        g.update("2,131,515;$moved", true)
        g.update(moved, false)
        g.lift(moved, 0)
        assertEquals(listOf(first, "$first;2,131,515", moved, ""), frames
            .filter { it.second == NativeRoute.EDGE }.map { it.first.getString("msg") })
    }

    @Test fun partialLiftCommitsTheLastSwipePositionBeforeChangingMembership() {
        val g = begin()
        g.update("$first;2,130,515", false)
        g.update("$moved;2,220,515", true)
        val endpoint = "2,240,518;$last" // Android reordered pointer indices
        assertTrue(g.lift(endpoint, 1L, 0))
        assertTrue(g.lift(last, 2L))
        assertEquals(listOf(first, "$first;2,130,515", endpoint, last, ""), frames
            .filter { it.second == NativeRoute.EDGE }.map { it.first.getString("msg") })
    }

    @Test fun slowDatagramSenderKeepsLatestMotionAndAllRepairs() {
        class Item(val motion: Boolean = false)
        val q = DatagramQueue<Item>(3) { it.motion }
        val nack = Item()
        val mic = Item()
        val end = Item()
        assertTrue(q.offer(nack))
        repeat(1_000) { assertTrue(q.offer(Item(true))) }
        assertTrue(q.offer(mic))
        val lastMove = Item(true)
        assertTrue(q.offer(lastMove))
        assertSame(nack, q.take())
        assertSame(mic, q.take())
        assertSame(lastMove, q.take())
        q.offer(Item(true))
        q.retireMotion()
        q.offer(nack)
        assertSame(nack, q.take())
        repeat(3) { assertTrue(q.offer(mic)) }
        assertFalse(q.offer(Item(true)))
        repeat(3) { assertSame(mic, q.take()) }
        q.offer(Item(true))
        q.close(end)
        assertFalse(q.offer(Item(true)))
        assertSame(end, q.take())
    }
}
