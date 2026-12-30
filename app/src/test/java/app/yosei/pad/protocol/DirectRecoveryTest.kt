package app.yosei.pad.protocol

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class DirectRecoveryTest {
    private var road = RecoveryRoad.TAILSCALE
    private val trace = mutableListOf<String>()
    private val frames = VideoFrameReassembler(road = { road }, traceRecovery = { trace += it })

    private fun put(
        id: Int, us: Long, key: Boolean = false, part: Int = 0, count: Int = 1, stamp: Long = id.toLong()
    ) = frames.onChunk(ByteBuffer.allocate(28).apply {
        put(0x56).put(1).putInt(id).putShort(part.toShort()).putShort(count.toShort())
        put(if (key) 1.toByte() else 0.toByte()).putLong(id.toLong()).putLong(stamp).put(part.toByte())
    }.array(), us)

    private fun start() {
        put(10, 1, true)
        put(12, 10_000)
    }

    @Test fun wholeReferenceRecoveredByIndexZeroWithoutKeyframeOrDuplicate() {
        for (hz in listOf(60, 120)) for (path in listOf(RecoveryRoad.LOCAL, RecoveryRoad.TAILSCALE)) {
            road = path
            frames.reset()
            frames.setRecoveryHz(hz)
            start()
            assertEquals(26_000L, frames.nextReorderCheckMicros)
            assertTrue(frames.onTick(25_999).nacks.isEmpty())
            val first = frames.onTick(26_000)
            assertFalse(first.needKeyframe)
            assertEquals(VideoFrameReassembler.NackRequest(11, listOf(0)), first.nacks.single())
            put(13, 28_000)
            for (us in 30_000L..70_000L step 1_000) assertTrue(frames.onTick(us).nacks.isEmpty())
            val done = put(11, 75_000) as VideoFrameReassembler.Result.Complete
            assertEquals(11, done.frameId)
            assertEquals(listOf(12, 13), done.additionalFrames.map { it.frameId })
            assertTrue(put(11, 77_000) is VideoFrameReassembler.Result.Ignored)
            assertFalse(frames.onTick(300_000).needKeyframe)
            assertEquals(0, frames.activeAssemblyCount())
            assertTrue(frames.takeRepairReport().contains("headProbes=1 headReturns=1"))
        }
    }

    @Test fun onlyAnEntirelyMissingTailnetPictureCanUseTheShorterProbeGrace() {
        for (path in listOf(RecoveryRoad.LOCAL, RecoveryRoad.TAILSCALE)) {
            for (rtt in listOf(73, 74, 80, 90)) {
                frames.reset()
                road = path
                frames.setRecoveryHz(120)
                frames.updateRoundTripTime(rtt)
                start()
                val early = rtt >= 74 && path == RecoveryRoad.TAILSCALE
                val whenUs = if (early) 18_000L else 26_000L
                assertEquals(whenUs, frames.nextReorderCheckMicros)
                assertTrue(frames.onTick(whenUs - 1).nacks.isEmpty())
                assertEquals(listOf(0), frames.onTick(whenUs).nacks.single().missing)
                val reply = whenUs + rtt * 1000L
                if (reply < 100_000L) {
                    assertTrue(put(11, reply) is VideoFrameReassembler.Result.Complete)
                    assertFalse(frames.onTick(100_000).needKeyframe)
                } else {
                    assertTrue(frames.onTick(100_000).needKeyframe)
                }
            }
        }
        frames.reset()
        frames.setRecoveryHz(120)
        frames.updateRoundTripTime(80)
        put(10, 1, true)
        put(11, 9_000, part = 1, count = 2)
        put(12, 10_000)
        assertTrue(frames.onTick(18_000).nacks.isEmpty())
        assertEquals(listOf(0), frames.onTick(25_000).nacks.single().missing)
        assertTrue(frames.takeRepairReport().contains("headProbes=0"))
    }

    @Test fun probeIsSuppressedForReorderingTransitionsUnsignedWrapAndUnconfirmedPaths() {
        for (case in 0..7) {
            frames.reset()
            road = if (case == 0) RecoveryRoad.LEGACY else RecoveryRoad.TAILSCALE
            frames.setRecoveryHz(120)
            put(10, 1, true, stamp = if (case == 7) 0 else 10)
            if (case == 1) frames.beginVideoTransition(2)
            when (case) {
                2 -> put(13, 10_000) // no evidence for the immediate successor
                3 -> put(12, 10_000, stamp = 10) // ambiguous sender time
                4 -> put(12, 10_000, true, 0, 96) // independent key already on its way
                5 -> put(Int.MIN_VALUE + 12, 10_000, stamp = 12)
                else -> put(12, 10_000)
            }
            if (case == 6) put(11, 25_999)
            assertTrue("case $case", frames.onTick(26_000).nacks.isEmpty())
            assertTrue(frames.takeRepairReport().contains("headProbes=0"))
        }
        frames.reset()
        put(Int.MAX_VALUE - 1, 1, true, stamp = 1)
        put(Int.MIN_VALUE, 10_000, stamp = 2)
        assertTrue(frames.onTick(30_000).nacks.isEmpty())
    }

    @Test fun unansweredOrPartialHeadNeverDelaysTheOriginalRecoveryDeadline() {
        for (partial in listOf(false, true)) {
            frames.reset()
            start()
            assertEquals(listOf(0), frames.onTick(26_000).nacks.single().missing)
            if (partial) put(11, 74_000, count = 3)
            assertFalse(frames.onTick(99_999).needKeyframe)
            assertTrue(frames.onTick(100_000).needKeyframe)
            assertEquals(true, frames.lossTagFor(100_000))
            frames.onKeyframeAttempt(100_000, 0)
            assertTrue(put(11, 101_000) is VideoFrameReassembler.Result.Incomplete)
            assertFalse(frames.onTick(849_999).needKeyframe)
            assertTrue(frames.onTick(850_000).needKeyframe)
            assertEquals(false, frames.lossTagFor(850_000))
        }
    }

    @Test fun multiChunkReplyNeedsARealHeaderAndMissingPiecesBeforeFollowersAreReleased() {
        start()
        assertEquals(listOf(0), frames.onTick(26_000).nacks.single().missing)
        assertTrue(put(11, 38_000, count = 3) is VideoFrameReassembler.Result.Incomplete)
        val missing = frames.onTick(58_000).nacks.single()
        assertEquals(VideoFrameReassembler.NackRequest(11, listOf(1, 2)), missing)
        put(11, 72_000, part = 2, count = 3)
        val end = put(11, 73_000, part = 1, count = 3) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(byteArrayOf(0, 1, 2), end.frame.hvccData)
        assertEquals(12, end.additionalFrames.single().frameId)
        assertFalse(frames.onTick(102_000).needKeyframe)
    }

    @Test fun largeKeyTailNeedsTheImmediateSuccessorAndAQuietPeriod() {
        for (case in 0..4) {
            frames.reset()
            road = if (case == 1) RecoveryRoad.LEGACY else RecoveryRoad.TAILSCALE
            start()
            assertTrue(frames.onTick(100_000).needKeyframe)
            frames.onKeyframeAttempt(100_000, 0L)
            for (i in 0..19) put(20, 120_000 + i.toLong(), true, i, 40)
            when (case) {
                2 -> put(22, 125_000)
                3 -> put(21, 125_000, stamp = 20)
                4 -> Unit
                else -> put(21, 125_000)
            }
            assertTrue(frames.onTick(140_999).nacks.isEmpty())
            val first = frames.onTick(141_000)
            assertFalse(first.needKeyframe)
            if (case == 0) {
                assertEquals((20..39).toList(), first.nacks.single().missing)
                assertTrue(frames.onTick(150_000).nacks.isEmpty())
                for (i in 20..38) put(20, 165_000L + i, true, i, 40)
                val end = put(20, 165_040, true, 39, 40) as VideoFrameReassembler.Result.Complete
                assertTrue(end.frame.keyframe)
                assertEquals(21, end.additionalFrames.single().frameId)
                assertTrue(trace.last().contains("keyChunks=40 keyNacks=1"))
                assertTrue(frames.takeRepairReport().contains("earlyKeyTails=1"))
            } else {
                assertTrue("case $case", first.nacks.isEmpty())
                assertEquals((20..39).toList(), frames.onTick(180_019).nacks.single().missing)
            }
        }
    }

    @Test fun pacedKeyframeRestartsTailGraceAndKeepsThe24PieceCap() {
        start()
        frames.onTick(100_000)
        frames.onKeyframeAttempt(100_000, 0)
        put(20, 110_000, true, 0, 110)
        put(21, 112_000)
        for (part in 1..12) {
            val us = 112_000L + 3_000L * part
            put(20, us, true, part, 110)
            assertTrue(frames.onTick(us).nacks.isEmpty())
        }
        assertTrue(frames.onTick(163_999).nacks.isEmpty())
        assertEquals((13..36).toList(), frames.onTick(164_000).nacks.single().missing)
    }
}
