package app.yosei.pad.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class KeyframeRecoveryTest {
    private val frames = VideoFrameReassembler()

    private fun receive(id: Int, time: Long, key: Boolean, part: Int = 0, total: Int = 1) =
        frames.onChunk(ByteBuffer.allocate(28).apply {
            put(YoseiUdpTransport.MAGIC_V)
            put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
            putInt(id)
            putShort(part.toShort())
            putShort(total.toShort())
            put(if (key) 1.toByte() else 0.toByte())
            putLong(id.toLong())
            putLong(id.toLong())
            put(1.toByte())
        }.array(), time)

    private fun gap() {
        receive(1, 1L, true)
        receive(3, 10_000L, false)
        assertTrue(frames.onTick(100_000L).needKeyframe)
    }

    @Test fun transitionBackoffOnlyCountsQueuedRequestsAndRemainsBounded() {
        frames.setRecoveryHz(60)
        frames.beginVideoTransition(0L)
        gap()
        frames.onKeyframeAttempt(100_000L, 90_000L)
        assertTrue(frames.onTick(190_000L).needKeyframe)
        var signal = 190_000L
        for (wait in listOf(550_000L, 850_000L, 1_100_000L, 1_100_000L)) {
            frames.onKeyframeAttempt(signal, 0L)
            assertFalse(frames.onTick(signal + wait - 2).needKeyframe)
            val pending = receive(10, signal + wait - 1, false) as VideoFrameReassembler.Result.Incomplete
            assertFalse(pending.needKeyframe)
            signal += wait
            assertTrue(frames.onTick(signal).needKeyframe)
        }
        // Receiver and timer count each held signal once.
        assertTrue(frames.takeRepairReport().contains("transitionHolds=4"))
        assertTrue(frames.takeRepairReport().contains("transitionHolds=0"))
    }

    @Test fun slowlyProgressingLargeKeyUsesTheExistingBudgetAndCompletesWithoutAnotherIdr() {
        frames.setRecoveryHz(120)
        frames.updateRoundTripTime(80)
        frames.beginVideoTransition(0L)
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        receive(9, 110_000L, true, 80, 81)
        assertEquals((0..63).toList(), frames.onTick(118_000L).nacks.single().missing)
        for (i in 0..63) receive(9, 122_000L, true, i, 81)
        assertTrue(frames.onTick(147_999L).nacks.isEmpty())
        assertEquals((64..79).toList(), frames.onTick(148_000L).nacks.single().missing)
        for (i in 64..67) receive(9, 225_000L + (i - 64) * 150_000L, true, i, 81)
        assertFalse(frames.onTick(710_000L).needKeyframe)
        val future = receive(40, 735_000L, false) as VideoFrameReassembler.Result.Incomplete
        assertFalse(future.needKeyframe)
        for (i in 68..78) receive(9, 800_000L, true, i, 81)
        assertTrue(receive(9, 880_000L, true, 79, 81) is VideoFrameReassembler.Result.Complete)
        val report = frames.takeRepairReport()
        assertTrue(report.contains("maxKeyframeWaitMs=780 firstPieceMs=10 keyframeQueued=1"))
        assertTrue(report.contains("transitionHolds=1"))
        assertTrue(report.contains("transitionKeys=1"))
        assertTrue(report.contains("earlyKeyBatches=1"))
    }

    @Test fun duplicatePiecesCannotExtendAStallAndProgressCannotExtendTheHardLimit() {
        frames.setRecoveryHz(120)
        for (stalled in listOf(true, false)) {
            frames.reset()
            frames.beginVideoTransition(0L)
            gap()
            frames.onKeyframeAttempt(100_000L, 0L)
            receive(9, 110_000L, true, 0, 80)
            if (stalled) {
                receive(9, 250_000L, true, 1, 80)
                receive(9, 440_000L, true, 1, 80)
                assertTrue(frames.onTick(450_000L).needKeyframe)
            } else {
                for (i in 1..11) receive(9, 110_000L + i * 100_000L, true, i, 80)
                assertFalse(frames.onTick(1_309_999L).needKeyframe)
                assertTrue(frames.onTick(1_310_000L).needKeyframe)
            }
        }
    }

    @Test fun transitionRequiresSupportedProfileAndNeverOverridesSwipeOrSurvivesReset() {
        for (mode in listOf("legacy", "off", "switch", "reset", "evidence", "expired", "swipe")) {
            frames.reset()
            frames.setRecoveryHz(if (mode == "legacy") null else 60)
            frames.beginVideoTransition(if (mode == "expired") -11_550_000L else 0L)
            when (mode) {
                "off" -> frames.endVideoTransition()
                "switch" -> frames.setRecoveryHz(120)
                "reset" -> frames.reset()
                "evidence" -> frames.resetRecoveryEvidence()
                "expired" -> frames.beginVideoTransition(0L) // repeated call cannot renew the original window
                "swipe" -> frames.noteSwipe("begin", 0L)
            }
            gap()
            frames.onKeyframeAttempt(100_000L, 0L)
            assertTrue(mode, frames.onTick(if (mode == "swipe") 350_000L else 450_000L).needKeyframe)
        }
    }

    @Test fun localSwipeDeadlineRequiresASupportedProfileAndExpiresWithoutATimer() {
        frames.noteSwipe("begin", 0L)
        assertFalse(frames.swiping(1L))
        for (hz in listOf(60, 120)) {
            frames.setRecoveryHz(hz)
            frames.noteSwipe("end", 1L)
            assertFalse(frames.swiping(2L))
            frames.noteSwipe("begin", 100L)
            frames.noteSwipe("change", 300L)
            frames.noteSwipe("end", 900L)
            assertTrue(frames.swiping(2_000_899L))
            assertFalse(frames.swiping(2_000_900L))
            frames.noteSwipe("begin", 3_000_000L)
            frames.noteSwipe("cancel", 3_100_000L)
            assertTrue(frames.swiping(3_599_999L))
            assertFalse(frames.swiping(3_600_000L))
            frames.noteSwipe("begin", 4_000_000L)
            frames.reset()
            assertFalse(frames.swiping(4_000_001L))
        }
    }

    @Test fun recoveryEvidenceRequiresACompletedGapInThisProfile() {
        for (hz in listOf(60, 120)) {
            frames.reset()
            frames.setRecoveryHz(hz)
            val original = frames.repairWindow!!
            original.noteSent(1L)
            gap()
            frames.onKeyframeAttempt(100_000L, 0L)
            frames.clearLastRepair() // transport also invalidates older queued NACKs
            original.noteSent(105_000L)
            receive(9, 150_000L, true, 0, 2)
            assertNull(frames.recoveryEvidence())
            receive(9, 206_000L, true, 1, 2)
            assertEquals(206_000L, frames.recoveryEvidence())
            receive(10, 220_000L, true)
            assertEquals(206_000L, frames.recoveryEvidence())
            frames.repairWindow!!.noteSent(240_000L)
            assertEquals(240_000L, frames.recoveryEvidence())
            frames.reset()
            assertNull(frames.recoveryEvidence())
        }
    }

    @Test fun deferredRequestsResetsAndOldProfilesCannotArmRecovery() {
        for (scenario in 0..3) {
            frames.reset()
            frames.setRecoveryHz(120)
            gap()
            frames.onKeyframeAttempt(100_000L, if (scenario == 0) 80_000L else 0L)
            when (scenario) {
                1 -> { frames.setRecoveryHz(60); frames.setRecoveryHz(120) }
                2 -> frames.reset()
                3 -> frames.resetRecoveryEvidence()
            }
            receive(9, 160_000L, true)
            assertNull(frames.recoveryEvidence())
        }
    }

    @Test fun swipeRetriesLostRequestsWithOneSharedCooldownAndBoundedBackoff() {
        frames.setRecoveryHz(60)
        frames.noteSwipe("begin", 0L)
        frames.updateRoundTripTime(25)
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        assertFalse(frames.onTick(349_999L).needKeyframe)
        val next = receive(10, 350_000L, false) as VideoFrameReassembler.Result.Incomplete
        assertTrue(next.needKeyframe)
        frames.onKeyframeAttempt(350_000L, 0L)
        frames.noteSwipe("cancel", 380_000L)
        frames.noteSwipe("begin", 390_000L)
        frames.takeRepairReport()
        assertFalse(frames.onTick(849_999L).needKeyframe)
        assertTrue(frames.onTick(850_000L).needKeyframe)
        frames.onKeyframeAttempt(850_000L, 0L)
        assertFalse(frames.onTick(1_549_999L).needKeyframe)
        assertTrue(frames.onTick(1_550_000L).needKeyframe)
    }

    @Test fun swipeHonorsDeferredRequestsRttAndReset() {
        frames.setRecoveryHz(60)
        for ((rtt, wait) in listOf(70 to 320_000L, 120 to 350_000L)) {
            frames.reset()
            frames.updateRoundTripTime(rtt)
            gap()
            frames.onKeyframeAttempt(100_000L, 90_000L)
            frames.noteSwipe("begin", 120_000L)
            assertFalse(frames.onTick(189_999L).needKeyframe)
            assertTrue(frames.onTick(190_000L).needKeyframe)
            frames.onKeyframeAttempt(190_000L, 0L)
            assertFalse(frames.onTick(190_000L + wait - 1).needKeyframe)
            assertTrue(frames.onTick(190_000L + wait).needKeyframe)
        }
        frames.reset()
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        assertFalse(frames.onTick(350_000L).needKeyframe)
        assertTrue(frames.onTick(450_000L).needKeyframe)
    }

    @Test fun activeSwipeKeyframeGetsMissingPieceInsteadOfAnotherRequest() {
        frames.setRecoveryHz(60)
        frames.noteSwipe("begin", 0L)
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        receive(9, 340_000L, true, 0, 2)
        receive(10, 341_000L, false, 0, 2)
        val tick = frames.onTick(365_000L)
        assertFalse(tick.needKeyframe)
        assertEquals(listOf(VideoFrameReassembler.NackRequest(9, listOf(1))), tick.nacks)
        assertTrue(receive(9, 400_000L, true, 1, 2) is VideoFrameReassembler.Result.Complete)
        val report = frames.takeRepairReport()
        assertTrue(report.contains("maxKeyframeWaitMs=300 firstPieceMs=240 keyframeQueued=1"))
        assertFalse(frames.isAwaitingKeyframe())
    }

    @Test fun onlyAFullyReturnedKeyframeBatchMayAdvanceDuringSwipe() {
        frames.setRecoveryHz(60)
        frames.noteSwipe("begin", 0L)
        frames.updateRoundTripTime(80)
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        receive(9, 110_000L, true, 80, 81)
        assertEquals((0..63).toList(), frames.onTick(118_000L).nacks.single().missing)
        receive(10, 119_000L, false)
        for (i in 0..62) receive(9, 122_000L, true, i, 81)
        receive(9, 123_000L, true, 62, 81) // duplicate cannot stand in for the missing piece
        assertTrue(frames.onTick(148_000L).nacks.isEmpty())
        receive(9, 149_000L, true, 63, 81)
        assertTrue(frames.onTick(156_999L).nacks.isEmpty())
        assertEquals((64..79).toList(), frames.onTick(157_000L).nacks.single().missing)
        for (i in 64..78) receive(9, 159_000L, true, i, 81)
        val done = receive(9, 160_000L, true, 79, 81) as VideoFrameReassembler.Result.Complete
        assertEquals(10, done.additionalFrames.single().frameId)
        assertTrue(frames.takeRepairReport().contains("earlyKeyBatches=1"))
    }

    @Test fun leavingSwipeRestoresOrdinaryBatchAndRequestTiming() {
        frames.setRecoveryHz(60)
        frames.noteSwipe("begin", -1_852_000L)
        frames.updateRoundTripTime(80)
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        receive(9, 110_000L, true, 80, 81)
        assertEquals(64, frames.onTick(118_000L).nacks.single().missing.size)
        for (i in 0..63) receive(9, 122_000L, true, i, 81)
        assertTrue(frames.onTick(147_999L).nacks.isEmpty())
        assertFalse(frames.swiping(148_000L))
        assertTrue(frames.onTick(207_999L).nacks.isEmpty())
        assertEquals((64..79).toList(), frames.onTick(208_000L).nacks.single().missing)
        assertFalse(frames.onTick(449_999L).needKeyframe)
        assertTrue(frames.onTick(450_000L).needKeyframe)
    }

    @Test fun suppressedAttemptDoesNotStartALongWaitAndCannotBypassCooldown() {
        gap()
        frames.onKeyframeAttempt(100_000L, 90_000L)
        assertFalse(frames.onTick(189_999L).needKeyframe)
        assertTrue(frames.onTick(190_000L).needKeyframe)
        frames.onKeyframeAttempt(190_000L, 0L)
        frames.onKeyframeAttempt(100_000L, 10_000L) // stale result
        assertFalse(frames.onTick(539_999L).needKeyframe)
        assertTrue(frames.onTick(540_000L).needKeyframe)
        frames.onKeyframeAttempt(540_000L, 0L)
        assertFalse(frames.onTick(1_239_999L).needKeyframe)
        assertTrue(frames.onTick(1_240_000L).needKeyframe)
    }

    @Test fun bothReceiveAndTickShareOneEarlyRetryPerGap() {
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        assertFalse(frames.onTick(449_999L).needKeyframe)
        val later = receive(10, 450_000L, false) as VideoFrameReassembler.Result.Incomplete
        assertTrue(later.needKeyframe)
        frames.onKeyframeAttempt(450_000L, 0L)
        assertFalse(frames.onTick(450_001L).needKeyframe)
        assertFalse(frames.onTick(800_000L).needKeyframe)
        assertTrue(frames.onTick(1_150_000L).needKeyframe)
    }

    @Test fun receivingAKeyframeSuppressesTheRetryUntilComplete() {
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        receive(9, 410_000L, true, 0, 2)
        assertFalse(frames.onTick(450_000L).needKeyframe)
        assertTrue(receive(9, 470_000L, true, 1, 2) is VideoFrameReassembler.Result.Complete)
        assertFalse(frames.isAwaitingKeyframe())
        assertFalse(frames.onTick(1_000_000L).needKeyframe)
        assertTrue(frames.takeRepairReport().contains("maxKeyframeWaitMs=370"))
        assertTrue(frames.takeRepairReport().contains("maxKeyframeWaitMs=0"))
    }

    @Test fun resetWhileWaitingDiscardsAllPendingAttempts() {
        gap()
        frames.onKeyframeAttempt(100_000L, 0L)
        frames.reset()
        frames.onKeyframeAttempt(100_000L, 5_000L)
        assertFalse(frames.onTick(1_800_000L).needKeyframe)
        assertTrue(frames.takeRepairReport().contains("maxKeyframeWaitMs=0"))
    }
}
