package app.yosei.pad.input

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SpacesSwipeTest {
    private data class Event(val kind: String, val dx: Double?, val vx: Double?)
    private val events = mutableListOf<Event>()
    private val swipe = SpacesSwipe { kind, dx, vx -> events += Event(kind, dx, vx) }

    @Test fun followsTheFingerPastTheOldThresholdUntilFirstLift() {
        swipe.start(2880, 0)
        for (x in listOf(30, 90, 170, 300, 400)) swipe.move(x.toFloat(), 10f, x.toLong())
        assertEquals(listOf("begin") + List(5) { "change" }, events.map { it.kind })
        assertEquals(90.0 / (2880 * 0.18), events[2].dx!!, 1e-6)
        assertTrue(events.drop(1).zipWithNext().all { (a, b) -> a.dx!! < b.dx!! })
        assertTrue(swipe.finish(400f, 10f, 420))
        assertFalse(swipe.finish(400f, 10f, 425))
        swipe.cancel()
        assertEquals(1, events.count { it.kind == "end" })
        assertTrue(events.last().vx!! > 0)
    }

    @Test fun shortFastFlickWorksInEitherDirectionEvenWithOnlyALiftSample() {
        for (direction in listOf(-1, 1)) {
            events.clear()
            swipe.start(2880, 100)
            assertTrue(swipe.finish(90f * direction, 0f, 220))
            assertEquals(listOf("begin", "change", "end"), events.map { it.kind })
            assertTrue(events.last().dx!! * direction >= 0.5)
            assertTrue(events.last().vx!! * direction > 0)
        }
    }

    @Test fun restingAtShortDistanceCancelsButHoldingPastHalfStillCommits() {
        swipe.start(2880, 0)
        swipe.move(-110f, 0f, 60)
        assertFalse(swipe.finish(-110f, 0f, 460))
        assertEquals("cancel", events.last().kind)
        swipe.start(2880, 500)
        swipe.move(-320f, 0f, 580)
        assertTrue(swipe.finish(-320f, 0f, 1200))
        assertEquals("end", events.last().kind)
        assertTrue(events.last().vx!! in -0.1..0.0)
    }

    @Test fun undoAndFourthFingerCancelWithoutSwitchingOrLeakingIntoANewGesture() {
        swipe.start(2880, 0)
        swipe.move(380f, 2f, 200)
        swipe.move(135f, 2f, 340)
        assertFalse(swipe.finish(7f, 0f, 400))
        swipe.start(2880, 500)
        swipe.move(-390f, 0f, 670)
        swipe.cancel()
        swipe.cancel()
        assertFalse(swipe.finish(-500f, 0f, 720))
        assertEquals(2, events.count { it.kind == "cancel" })
        assertFalse(events.any { it.kind == "end" })
        assertFalse(swipe.active)
    }

    @Test fun aFastRetreatIsNotMistakenForAForwardFlick() {
        swipe.start(2880, 0)
        swipe.move(200f, 0f, 35)
        assertFalse(swipe.finish(160f, 0f, 39))
        assertEquals("cancel", events.last().kind)
    }

    @Test fun tapsAndVerticalGesturesAreLeftForTheController() {
        swipe.start(2880, 0)
        swipe.move(12f, 3f, 42)
        assertFalse(swipe.finish(18f, 5f, 90))
        swipe.start(2880, 200)
        swipe.move(30f, 68f, 230)
        assertFalse(swipe.finish(110f, 210f, 300))
        assertTrue(events.isEmpty())
    }

    @Test fun changesAreRateLimitedAndAbsoluteEvenWhenMotionIsBatched() {
        swipe.start(2880, 0)
        for (ms in 1L..100L) swipe.move(ms * 4f, 0f, ms)
        val changes = events.filter { it.kind == "change" }
        assertEquals(12, changes.size) // 6 ms, 14 ms, ..., 94 ms
        assertEquals(376.0 / (2880 * 0.18), changes.last().dx!!, 1e-6)
        swipe.move(1100f, 0f, 110)
        swipe.move(1300f, 0f, 120)
        assertTrue(swipe.finish(1300f, 0f, 130))
        assertEquals(1, events.count { it.kind == "change" && it.dx == 1.0 })
        assertTrue(events.all { abs(it.dx ?: 0.0) <= 1.0 })
    }
}
