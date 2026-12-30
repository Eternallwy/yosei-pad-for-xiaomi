package app.yosei.pad.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class NativeRecoveryTest {
    private var road = RecoveryRoad.TAILSCALE
    private val log = mutableListOf<String>()
    private val frames = VideoFrameReassembler(road = { road }, traceRecovery = { log += it })

    private fun put(id: Int, us: Long, key: Boolean = false, part: Int = 0, total: Int = 1) =
        frames.onChunk(ByteBuffer.allocate(28).apply {
            put(YoseiUdpTransport.MAGIC_V)
            put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
            putInt(id)
            putShort(part.toShort())
            putShort(total.toShort())
            put(if (key) 1.toByte() else 0.toByte())
            putLong(id.toLong())
            putLong(id.toLong())
            put(part.toByte())
        }.array(), us)

    private fun gap(queued: Boolean = true) {
        put(1, 1L, true)
        put(3, 10_000L)
        assertFalse(frames.onTick(99_999L).needKeyframe)
        assertTrue(frames.onTick(100_000L).needKeyframe)
        if (queued) frames.onKeyframeAttempt(100_000L, 0)
    }

    @Test fun lossIsMsgOnlyOnTheFirstQueuedRequestForLiveUdp() {
        val ordinary = YoseiWire.buildKeyframeRequest()
        assertEquals(1, ordinary.length())
        assertEquals("keyframe", ordinary.getString("t"))
        val loss = YoseiWire.buildKeyframeRequest(udpLoss = true)
        assertEquals(2, loss.length())
        assertEquals("keyframe", loss.getString("t"))
        assertEquals("loss", loss.getString("msg"))
        gap(queued = false)
        assertNull(frames.lossTagFor(99_999L))
        assertEquals(true, frames.lossTagFor(100_000L))
        frames.onKeyframeAttempt(100_000L, 60_000L)
        assertFalse(frames.onTick(159_999L).needKeyframe)
        assertTrue(frames.onTick(160_000L).needKeyframe)
        assertEquals(true, frames.lossTagFor(160_000L))
        frames.onKeyframeAttempt(160_000L, 0L)
        assertNull(frames.lossTagFor(160_000L))
        assertFalse(frames.onTick(909_999L).needKeyframe)
        assertTrue(frames.onTick(910_000L).needKeyframe)
        assertEquals(false, frames.lossTagFor(910_000L))
        frames.reset()
        assertNull(frames.lossTagFor(910_000L))
    }

    @Test fun tailnetSlowFirstPieceHasOneRequestAndNoBrokenFollowers() {
        // Timing model, not captured packets. 558 ms until the first piece,
        // a further 357 ms of active assembly, as in the slow Test24 window.
        gap()
        for (ms in 350L..550L step 10) {
            assertFalse(frames.onTick(100_000 + ms * 1000).needKeyframe)
        }
        put(9, 658_000L, true, 0, 4)
        assertTrue(put(10, 670_000) is VideoFrameReassembler.Result.Incomplete)
        put(9, 780_000L, true, 1, 4)
        assertFalse(frames.onTick(850_000L).needKeyframe)
        put(9, 900_000L, true, 2, 4)
        val key = put(9, 1_015_000L, true, 3, 4) as VideoFrameReassembler.Result.Complete
        assertEquals(9, key.frameId)
        assertEquals(10, key.additionalFrames.single().frameId)
        assertTrue(log.single().contains("queued=1 firstMs=558 assembleMs=357 totalMs=915"))
        assertFalse(frames.isAwaitingKeyframe())
    }

    @Test fun localLegacyAndChangedRoadKeepTheirOwnRetryRules() {
        for (mode in RecoveryRoad.entries) {
            frames.reset()
            road = mode
            gap(queued = false)
            assertEquals(mode != RecoveryRoad.LEGACY, frames.lossTagFor(100_000L))
            if (mode == RecoveryRoad.TAILSCALE) road = RecoveryRoad.LEGACY
            if (mode != RecoveryRoad.LOCAL) assertEquals(false, frames.lossTagFor(100_000L))
            frames.onKeyframeAttempt(100_000L, 0)
            assertFalse(frames.onTick(449_999L).needKeyframe)
            assertTrue(frames.onTick(450_000L).needKeyframe)
        }
    }

    @Test fun onlyAnEntireMissingPictureWithThreeReadyFollowersGetsFastRecovery() {
        for (scenario in 0..5) {
            frames.reset()
            road = if (scenario == 4) RecoveryRoad.LEGACY else RecoveryRoad.TAILSCALE
            put(1, 1L, true)
            if (scenario != 1) frames.noteFingerMotion(2_000L)
            if (scenario == 2) put(2, 5_000L, false, 0, 2)
            if (scenario == 5) frames.updateRoundTripTime(200)
            put(3, 10_000L)
            put(4, 22_000L)
            if (scenario != 3) put(5, 34_000L)
            assertFalse(frames.onTick(54_999L).needKeyframe)
            assertEquals(scenario == 0, frames.onTick(55_000L).needKeyframe)
            if (scenario != 0) {
                val recovered = put(2, 56_000L, false, if (scenario == 2) 1 else 0,
                    if (scenario == 2) 2 else 1) as VideoFrameReassembler.Result.Complete
                assertEquals(if (scenario == 3) 2 else 3, recovered.additionalFrames.size)
            } else assertTrue(frames.takeRepairReport().contains("fastGaps=1"))
        }
    }

    @Test fun askOnlyForAgedInteriorHoleWhileKeyIsStillFlowing() {
        gap()
        put(9, 108_000L, true, 0, 96)
        put(9, 110_000L, true, 2, 96)
        for (i in 3..11) put(9, 108_000L + i * 1000L, true, i, 96)
        put(9, 121_000L, true, 13, 96) // newly missing 12 is too young
        assertTrue(frames.onTick(121_999L).nacks.isEmpty())
        assertEquals(listOf(1), frames.onTick(122_000L).nacks.single().missing)
        put(9, 125_000L, true, 12, 96)
        put(9, 128_000L, true, 1, 96)
        for (i in 14..94) put(9, 128_000L + i * 1000L, true, i, 96)
        assertTrue(frames.onTick(223_000L).nacks.isEmpty())
        val key = put(9, 224_000L, true, 95, 96) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(ByteArray(96) { it.toByte() }, key.frame.hvccData)
        assertTrue(frames.takeRepairReport().contains("flowingRepairs=1"))
    }

    @Test fun reorderingAndInOrderPacingNeverNackUnsentTail() {
        gap()
        put(10, 108_000L, true, 0, 96)
        put(10, 110_000L, true, 2, 96)
        put(10, 121_000L, true, 1, 96)
        assertTrue(frames.onTick(122_000L).nacks.isEmpty())
        for (i in 3..95) {
            val now = 121_000L + i * 1_000L
            put(10, now, true, i, 96)
            assertTrue(frames.onTick(now).nacks.isEmpty())
        }
        assertFalse(frames.isAwaitingKeyframe())
    }

    @Test fun nextBatchAfterThirtyMsOnlyWhenTheFirstBatchArrivedCompletely() {
        for (complete in listOf(false, true)) {
            frames.reset()
            frames.updateRoundTripTime(120)
            gap()
            put(9, 110_000L, true, 80, 81)
            assertEquals((0..63).toList(), frames.onTick(118_000L).nacks.single().missing)
            for (i in 0..62) put(9, 122_000L, true, i, 81)
            if (complete) put(9, 123_000L, true, 63, 81)
            assertTrue(frames.onTick(147_999L).nacks.isEmpty())
            val requests = frames.onTick(148_000L).nacks
            if (complete) assertEquals((64..79).toList(), requests.single().missing)
            else assertTrue(requests.isEmpty())
        }
    }

    @Test fun lostRequestAndStalledKeyStillHaveFiniteRetries() {
        gap()
        put(7, 600_000L, true, 0, 80)
        put(7, 840_000L, true, 0, 80) // duplicate cannot extend active lifetime
        assertFalse(frames.onTick(849_999L).needKeyframe)
        assertTrue(frames.onTick(850_000L).needKeyframe)
        frames.onKeyframeAttempt(850_000L, 0L)
        assertFalse(frames.onTick(1_599_999L).needKeyframe)
        assertTrue(frames.onTick(1_600_000L).needKeyframe)
    }
}
