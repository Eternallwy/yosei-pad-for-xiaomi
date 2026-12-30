package app.yosei.pad.media

import app.yosei.pad.media.HevcInputQueue.Admission.*
import app.yosei.pad.protocol.YoseiWire.DecodedVideoFrame
import org.junit.Assert.*
import org.junit.Test

class HevcInputQueueTest {
    private fun frame(id: Int, key: Boolean = false) =
        DecodedVideoFrame(key, false, id.toLong(), id.toLong(), byteArrayOf(id.toByte()))

    @Test fun saturationPreservesTheUnbrokenPrefixAndNeverBridgesTheGap() {
        val queue = HevcInputQueue()
        val prefix = (1..24).map { frame(it, key = it == 1) }
        prefix.forEach { assertEquals(ACCEPTED, queue.offer(it)) }
        assertTrue(queue.backlogged)
        assertEquals(OVERFLOW, queue.offer(frame(25), 1_000L))
        assertSame(prefix.first(), queue.take())
        assertEquals(WAITING, queue.offer(frame(26), 2_000L))
        assertFalse(queue.gapReached)
        prefix.drop(1).forEach { assertSame(it, queue.take()) }
        assertTrue(queue.gapReached)
        assertEquals(WAITING, queue.offer(frame(27), 700_000_999L))
        assertEquals(RETRY, queue.offer(frame(28), 700_001_000L))
        assertEquals(WAITING, queue.offer(frame(29), 700_001_001L))
        val key = frame(30, true)
        assertEquals(ACCEPTED, queue.offer(key))
        assertFalse(queue.gapReached)
        assertEquals(ACCEPTED, queue.offer(frame(31)))
        assertSame(key, queue.take())
        assertEquals(31L, queue.take().ptsMicros)
    }

    @Test fun aNewKeyframeSupersedesTheBacklogEvenIfTheCurrentDecodeFails() {
        val queue = HevcInputQueue(2)
        queue.offer(frame(1, true))
        queue.offer(frame(2))
        assertEquals(OVERFLOW, queue.offer(frame(3)))
        val replacement = frame(4, true)
        assertEquals(ACCEPTED, queue.offer(replacement))
        assertTrue(queue.freshKeyframeQueued)
        queue.offer(frame(5))
        assertFalse(queue.inputFailed())
        assertSame(replacement, queue.take())
        assertEquals(5L, queue.take().ptsMicros)
    }

    @Test fun codecFailureInvalidatesAllQueuedDependentsUntilFreshKeyframe() {
        val queue = HevcInputQueue()
        queue.offer(frame(1, true))
        queue.take()
        queue.offer(frame(2))
        queue.offer(frame(3))
        assertTrue(queue.inputFailed(100L))
        assertTrue(queue.gapReached)
        assertEquals(WAITING, queue.offer(frame(4), 101L))
        assertFalse(queue.inputFailed(102L))
        val key = frame(5, true)
        queue.offer(key)
        assertSame(key, queue.take())
        queue.inputFailed()
        queue.clear()
        assertFalse(queue.gapReached)
        assertFalse(queue.backlogged)
    }

    @Test fun stopWakeupBypassesABrokenChainAndCanBeClearedBeforeRestart() {
        val queue = HevcInputQueue(1)
        val wake = frame(0)
        queue.offer(frame(1))
        assertEquals(OVERFLOW, queue.offer(frame(2)))
        queue.clear(wake)
        assertSame(wake, queue.take())
        queue.clear(wake)
        queue.clear()
        assertEquals(ACCEPTED, queue.offer(frame(3)))
        assertEquals(3L, queue.take().ptsMicros)
    }

    @Test fun inputWaitRetriesOnlyOneTemporaryMissAndYieldsToAFreshKeyframe() {
        val waits = mutableListOf<Long>()
        val queue = HevcInputQueue()
        fun waitForInput(): Int = acquireHevcInput({ !queue.freshKeyframeQueued }) {
            waits.add(it)
            if (waits.size == 2) 7 else -1
        }
        assertEquals(7, waitForInput())
        assertEquals(listOf(10_000L, 10_000L), waits)
        waits.clear()
        queue.offer(frame(1, true))
        assertEquals(-1, waitForInput())
        assertEquals(listOf(10_000L), waits)
        waits.clear()
        assertEquals(-1, acquireHevcInput({ true }) {
            waits.add(it)
            -1
        })
        assertEquals(20_000L, waits.sum())
        assertEquals(0, acquireHevcInput({ error("no retry on success") }) { 0 })
    }

    @Test fun outputPollIsBoundedAndAlwaysRendersOnePictureEvenOnFormatChange() {
        fun drain(backlogged: Boolean, next: Int, picture: Boolean): List<Pair<Int, Boolean>> {
            var polls = 0
            val released = mutableListOf<Pair<Int, Boolean>>()
            val status = releaseHevcOutput(
                index = 7, backlogged = backlogged,
                poll = {
                    polls++
                    next
                },
                isPicture = { picture },
                release = { index, render -> released.add(index to render) }
            )
            assertEquals(if (backlogged) 1 else 0, polls)
            assertEquals(if (backlogged) next else -1, status)
            assertEquals(1, released.count { it.second })
            return released
        }
        assertEquals(listOf(7 to true), drain(false, 8, true))
        assertEquals(listOf(7 to true), drain(true, -1, false))
        assertEquals(listOf(7 to true), drain(true, -2, false))
        assertEquals(listOf(7 to true, 8 to false), drain(true, 8, false))
        assertEquals(listOf(7 to false, 8 to true), drain(true, 8, true))
    }
}
