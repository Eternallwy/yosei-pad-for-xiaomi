package app.yosei.pad.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class FirstPieceWaitTest {
    private val events = mutableListOf<String>()
    private var road = RecoveryRoad.TAILSCALE
    private val frames = VideoFrameReassembler(road = { road }, traceRecovery = { events += it })
    private val epoch = 1_800_000_000_000_000L

    private fun put(
        id: Int, us: Long, key: Boolean = false, index: Int = 0, count: Int = 1,
        stamp: Long = epoch + id * 10_000L, flags: Int = 0, pts: Long = id.toLong()
    ) = frames.onChunk(ByteBuffer.allocate(28).apply {
        put(YoseiUdpTransport.MAGIC_V)
        put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
        putInt(id)
        putShort(index.toShort())
        putShort(count.toShort())
        put((flags or if (key) 1 else 0).toByte())
        putLong(pts)
        putLong(stamp)
        put(index.toByte())
    }.array(), us)

    private fun start(hz: Int? = 120, rtt: Int = 80) {
        frames.reset()
        events.clear()
        frames.setRecoveryHz(hz)
        frames.updateRoundTripTime(rtt)
        assertTrue(put(1, 1, true) is VideoFrameReassembler.Result.Complete)
    }

    private fun gap(hz: Int? = 120, rtt: Int = 80, flushed: Long = 100_100L): KeyframeWrite {
        start(hz, rtt)
        put(3, 10_000)
        assertTrue(frames.onTick(100_000).needKeyframe)
        val write = KeyframeWrite(100_000)
        frames.onKeyframeAttempt(100_000, 0, write)
        if (flushed > 0) write.flushed(flushed)
        return write
    }

    private fun motion() {
        for ((id, us) in listOf(23 to 230_000L, 41 to 410_000L, 68 to 680_000L)) {
            val f = put(id, us)
            assertTrue(f is VideoFrameReassembler.Result.Incomplete)
            assertFalse((f as VideoFrameReassembler.Result.Incomplete).needKeyframe)
        }
    }

    @Test fun oneOrdinaryRetryCanBeAdvancedButTheNextSlotStaysFixed() {
        for (hz in listOf(60, 120)) {
            gap(hz)
            motion()
            assertFalse(frames.onTick(710_099).needKeyframe)
            assertTrue(frames.onTick(710_100).needKeyframe)
            assertEquals(false, frames.lossTagFor(710_100))
            frames.onKeyframeAttempt(710_100, 0)
            assertFalse(frames.onTick(850_000).needKeyframe)
            assertFalse(frames.onTick(1_599_999).needKeyframe)
            assertTrue(frames.onTick(1_600_000).needKeyframe)
            frames.onKeyframeAttempt(1_600_000, 0)
            assertTrue(frames.takeRepairReport().contains("advancedRetries=1"))
            assertFalse(frames.onTick(2_349_999).needKeyframe)
            assertTrue(frames.onTick(2_350_000).needKeyframe)
        }
    }

    @Test fun incomingMotionAndTimerShareOneRetryAndNeverReleaseFollowersAcrossLoss() {
        gap()
        motion()
        val last = put(72, 720_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(last.needKeyframe)
        assertEquals(false, frames.lossTagFor(720_000))
        frames.onKeyframeAttempt(720_000, 0)
        assertFalse(frames.onTick(720_001).needKeyframe)
        assertEquals(0, frames.activeAssemblyCount())
        val key = put(80, 820_000, true) as VideoFrameReassembler.Result.Complete
        assertTrue(key.additionalFrames.isEmpty())
        assertTrue(events.any { "advanced=true" in it && "sameKey=true" in it && "motionFrames=4" in it })
        assertFalse(frames.onTick(1_600_000).needKeyframe)
    }

    @Test fun noEarlierRetryWithoutFlushFreshVideoStableRttAndSameProfile() {
        for (case in 0..10) {
            gap(if (case == 0) null else 120, when (case) { 1 -> 0; 2 -> 190; else -> 80 },
                if (case == 3) 0L else 100_100L)
            when (case) {
                4 -> Unit
                5 -> repeat(9) { put(32, 180_000L + 67_000L * it) }
                6 -> { put(19, 190_000); put(25, 250_000); put(31, 310_000) }
                7 -> { put(20, 680_000); put(40, 680_010); put(68, 680_020) }
                else -> motion()
            }
            when (case) {
                8 -> { frames.setRecoveryHz(60); frames.setRecoveryHz(120) }
                9 -> frames.beginVideoTransition(690_000)
                10 -> frames.resetRecoveryEvidence()
            }
            assertFalse("case=$case", frames.onTick(720_000).needKeyframe)
            assertTrue("case=$case", frames.onTick(850_000).needKeyframe)
        }
    }

    @Test fun blockedOptionalRetryDoesNotPostponeTheNormalDeadline() {
        gap()
        motion()
        assertTrue(frames.onTick(710_100).needKeyframe)
        frames.onKeyframeAttempt(710_100, 200_000)
        assertNull(frames.lossTagFor(710_100))
        assertFalse(frames.onTick(849_999).needKeyframe)
        assertTrue(frames.onTick(850_000).needKeyframe)
        assertEquals(false, frames.lossTagFor(850_000))
        frames.onKeyframeAttempt(850_000, 0)
        assertTrue(frames.takeRepairReport().contains("advancedRetries=0"))
        assertTrue(frames.onTick(1_600_000).needKeyframe)
    }

    @Test fun writerBacklogAndRepeatedCaptureTimesCannotQualifyAsFreshVideo() {
        gap(flushed = 240_000L)
        put(31, 310_000)
        put(57, 570_000)
        put(83, 830_000)
        assertFalse(frames.onTick(849_999).needKeyframe)
        assertTrue(frames.onTick(850_000).needKeyframe)
        frames.onKeyframeAttempt(850_000, 0)
        assertTrue(frames.takeRepairReport().contains("advancedRetries=0"))
        gap()
        for (id in listOf(23, 41, 68)) put(id, id * 10_000L, stamp = epoch + 222_222)
        assertFalse(frames.onTick(720_000).needKeyframe)
        assertTrue(frames.onTick(850_000).needKeyframe)
    }

    @Test fun fullWriterCannotConsumeARequestSlotOrBypassAnExistingCooldown() {
        val gate = VideoFrameGate()
        assertTrue(gate.queueKeyframeRequest(0L) { true })
        assertFalse(gate.queueKeyframeRequest(1L) { error("gate should be closed") })
        assertFalse(gate.queueKeyframeRequest(610_000_000L) { false })
        assertTrue(gate.queueKeyframeRequest(750_000_000L) { true })
        assertFalse(gate.allowKeyframeRequest(750_000_001L))
        assertFalse(gate.allowKeyframeRequest(1_549_999_999L, probing = true))
        assertTrue(gate.allowKeyframeRequest(1_550_000_000L, probing = true))
    }

    @Test fun outOfOrderKeyTailCountsAsFirstPieceAndProhibitsEarlyRetry() {
        gap()
        motion()
        put(70, 690_000, true, 2, 3)
        assertFalse(frames.onTick(720_000).needKeyframe)
        put(71, 740_000)
        assertFalse(frames.onTick(850_000).needKeyframe)
        put(70, 850_001, true, 0, 3)
        val done = put(70, 862_000, true, 1, 3) as VideoFrameReassembler.Result.Complete
        assertEquals(71, done.additionalFrames.single().frameId)
        assertTrue(events.any { "seenFirstMs=590 firstIndex=2 sameKey=true" in it && "writeUs=100" in it })
        assertTrue(events.any { "firstMs=590 assembleMs=172 totalMs=762" in it })
    }

    @Test fun abandonedIDRIsDistinguishedFromTheFirstPartOfTheCompletedIDR() {
        gap()
        put(19, 190_000, true, 3, 8)
        motion()
        assertFalse(frames.onTick(720_000).needKeyframe)
        assertTrue(frames.onTick(850_000).needKeyframe)
        frames.onKeyframeAttempt(850_000, 0)
        put(103, 1_125_000, true, 1, 2)
        put(103, 1_169_000, true, 0, 2)
        assertTrue(events.any { "seenFirstMs=90 firstIndex=3 sameKey=false" in it })
        assertTrue(events.any { "queued=2 firstMs=1025 assembleMs=44 totalMs=1069" in it })
    }

    @Test fun restartsIsolateReceiptsAndLocalTrafficKeepsItsOriginalDeadline() {
        val old = gap(flushed = 0)
        gap(flushed = 0)
        old.flushed(101_000L)
        motion()
        assertFalse(frames.onTick(720_000).needKeyframe)
        frames.reset()
        assertFalse(frames.onTick(3_000_000).needKeyframe)
        assertNull(frames.lossTagFor(100_000))
        for (path in listOf(RecoveryRoad.LOCAL, RecoveryRoad.LEGACY)) {
            road = path
            gap()
            assertFalse(frames.onTick(449_999).needKeyframe)
            assertTrue(frames.onTick(450_000).needKeyframe)
        }
    }

    private fun partial(chain: Int = 3, hz: Int? = 120, extra: Int = 0, jump: Boolean = false) {
        start(hz)
        put(2, 5_000, count = 3, flags = extra)
        for (id in 3..chain) put(id, 10_000L + id - 3, stamp = epoch + (if (jump) 15_000L else id * 10_000L))
        assertEquals(listOf(1, 2), frames.onTick(26_000).nacks.single().missing)
        assertEquals(listOf(1, 2), frames.onTick(116_000).nacks.single().missing)
        assertFalse(frames.onTick(159_999).needKeyframe)
        assertTrue(frames.onTick(160_000).needKeyframe)
        frames.onKeyframeAttempt(160_000, 0, KeyframeWrite(160_000).apply { flushed(160_600) })
    }

    @Test fun lateReplyCompletesTheEntireConsecutiveChainWithoutDelayingFirstRequest() {
        for (hz in listOf(60, 120)) for (chain in 3..5) {
            partial(chain, hz)
            assertEquals(chain - 1, frames.activeAssemblyCount())
            assertTrue(frames.isAwaitingKeyframe())
            assertTrue(frames.onTick(181_000).nacks.isEmpty())
            assertTrue(put(2, 185_000, index = 2, count = 3) is VideoFrameReassembler.Result.Incomplete)
            val done = put(2, 200_000, index = 1, count = 3) as VideoFrameReassembler.Result.Complete
            assertEquals(2, done.frameId)
            assertFalse(done.frame.keyframe)
            assertArrayEquals(byteArrayOf(0, 1, 2), done.frame.hvccData)
            assertEquals((3..chain).toList(), done.additionalFrames.map { it.frameId })
            assertFalse(frames.isAwaitingKeyframe())
            assertEquals(0, frames.activeAssemblyCount())
            assertTrue(events.single().startsWith("UDP late reference waitMs=40"))
            assertTrue(frames.takeRepairReport().contains("lateReferences=1"))
            assertTrue(put(chain + 1, 210_000) is VideoFrameReassembler.Result.Complete)
            assertFalse(frames.onTick(910_000).needKeyframe)
            assertTrue(put(99, 930_000, true) is VideoFrameReassembler.Result.Complete)
        }
    }

    @Test fun noResumeThroughAnExpiredMismatchedOrIncompleteDependency() {
        for (case in 0..10) {
            road = if (case == 1) RecoveryRoad.LOCAL else RecoveryRoad.TAILSCALE
            partial(if (case == 3) 6 else 3, if (case == 2) null else 120,
                extra = if (case == 4) 4 else 0, jump = case == 10)
            when (case) {
                0 -> frames.onTick(220_001)
                5 -> frames.beginVideoTransition(165_000)
                6 -> frames.setRecoveryHz(60)
                7 -> road = RecoveryRoad.LEGACY
                8 -> put(8, 169_000)
                9 -> frames.resetRecoveryEvidence()
            }
            val arrival = if (case == 0) 220_002L else 170_000L
            put(2, arrival, index = 2, count = 3, flags = if (case == 4) 4 else 0)
            val result = put(2, arrival + 5, index = 1, count = 3, flags = if (case == 4) 4 else 0)
            assertFalse("case=$case", result is VideoFrameReassembler.Result.Complete)
            assertTrue("case=$case", frames.isAwaitingKeyframe())
            assertTrue(put(11, 242_000, true) is VideoFrameReassembler.Result.Complete)
            assertFalse(events.any { "late reference" in it })
        }
    }

    @Test fun duplicateAndMismatchedChunksCannotBridgeOrExtendTheRescueWindow() {
        partial()
        put(2, 170_000, index = 2, count = 3)
        assertSame(VideoFrameReassembler.Result.Ignored, put(2, 180_000, index = 1, count = 3, pts = 33))
        assertSame(VideoFrameReassembler.Result.Ignored, put(2, 190_000, index = 2, count = 3))
        assertTrue(put(2, 220_001, index = 1, count = 3) is VideoFrameReassembler.Result.Incomplete)
        assertTrue(frames.isAwaitingKeyframe())
        assertTrue(frames.onTick(910_000).needKeyframe)
    }

    @Test fun firstIndependentPiecePreemptsLateRepairAndOnlyItsFollowersDrain() {
        partial()
        put(50, 166_000, true, 1, 2)
        put(51, 167_000)
        put(2, 172_000, index = 2, count = 3)
        assertTrue(put(2, 174_000, index = 1, count = 3) is VideoFrameReassembler.Result.Incomplete)
        val complete = put(50, 180_000, true, 0, 2) as VideoFrameReassembler.Result.Complete
        assertEquals(listOf(51), complete.additionalFrames.map { it.frameId })
        assertTrue(complete.frame.keyframe)
        assertFalse(frames.isAwaitingKeyframe())
        assertTrue(events.any { "firstIndex=1 sameKey=true" in it })
    }
}
