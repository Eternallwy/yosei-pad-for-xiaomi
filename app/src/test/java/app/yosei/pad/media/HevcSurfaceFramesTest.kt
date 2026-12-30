package app.yosei.pad.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HevcSurfaceFramesTest {
    @Test fun delayedSurfaceUpdatesKeepTheirOwnFormatEvenAcrossTwoPixelChanges() {
        val frames = HevcSurfaceFrames()
        frames.outputFormat(2244, 1402)
        frames.submitted(41)
        frames.outputFormat(2242, 1400)
        assertNull(frames.lookup(42_000))
        frames.submitted(42)
        frames.submitted(43)
        assertEquals(VideoStats(2244, 1402), frames.lookup(41_000))
        assertEquals(VideoStats(2242, 1400), frames.lookup(42_000))
        assertSame(frames.lookup(42_000), frames.lookup(43_000))
        assertNull(frames.lookup(42_001))
    }

    @Test fun missingFormatInvalidTimesAndAmbiguousTimestampsDoNotMatch() {
        val frames = HevcSurfaceFrames()
        frames.submitted(1)
        frames.outputFormat(2176, 1360)
        frames.submitted(0)
        frames.submitted(-1)
        frames.submitted(Long.MAX_VALUE)
        frames.submitted(2)
        frames.outputFormat(0, 1360)
        frames.submitted(3)
        frames.outputFormat(2242, 1400)
        frames.submitted(2)
        assertNull(frames.lookup(0))
        assertNull(frames.lookup(-1_000))
        assertNull(frames.lookup(1_000))
        assertNull(frames.lookup(2_000))
        assertNull(frames.lookup(3_000))
    }

    @Test fun lookaheadOnlyTracksTheRenderedPictureAndUsesTheOldFormatBeforeAFormatEvent() {
        val frames = HevcSurfaceFrames()
        frames.outputFormat(2176, 1360)
        fun drain(first: Int, next: Int) {
            releaseHevcOutput(
                index = first, backlogged = true, poll = { next }, isPicture = { true },
                release = { index, render -> if (render) frames.submitted(index.toLong()) }
            )
        }
        drain(1, 2)
        drain(3, -2)
        frames.outputFormat(2242, 1400)
        assertNull(frames.lookup(1_000))
        assertEquals(VideoStats(2176, 1360), frames.lookup(2_000))
        assertEquals(VideoStats(2176, 1360), frames.lookup(3_000))
    }

    @Test fun historyIsBoundedAndAReplacementDecoderStartsEmpty() {
        val frames = HevcSurfaceFrames()
        frames.outputFormat(2560, 1600)
        frames.submitted(1)
        repeat(HevcInputQueue.CAPACITY) { frames.submitted(2L + it) }
        assertNull(frames.lookup(1_000))
        assertEquals(VideoStats(2560, 1600), frames.lookup(2_000))
        assertNull(HevcSurfaceFrames().lookup(2_000))
    }
}
