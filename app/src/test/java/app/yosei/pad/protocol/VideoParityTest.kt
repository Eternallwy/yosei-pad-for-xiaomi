package app.yosei.pad.protocol

import app.yosei.pad.protocol.VideoFrameReassembler.Result
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class VideoParityTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Fixed vectors from an offline evaluation of Mac 3500's formatter (+2570bc),
    // using synthetic bytes only. Three parts of lengths 18, 8, 2. The first
    // includes the exact length-prefixed VPS, SPS and PPS removed before decode.
    private val seed = hex("56010000000100000001010000000000bc81db000665172898a08d6b")
    private val a = hex("56010000000200000003030000000000bca268000665172898c11a000d03000240010002420100024401616263")
    private val b = hex("56010000000200010003010000000000bca268000665172898c11a3132333435363738")
    private val c = hex("56010000000200020003010000000000bca268000665172898c11a7a7a")
    private val parity = hex("560800000002000000010003030000000000bca268000665172898c11a00184b4530343776363802420100024401616263")
    private val single = hex("560800000002000000010001000000000000bca268000665172898c11a000653696e676c65")

    private fun receiver(path: () -> RecoveryRoad = { RecoveryRoad.TAILSCALE }) =
        VideoFrameReassembler(road = path).also {
            it.setRecoveryHz(120)
            it.updateRoundTripTime(80)
            assertTrue(it.onChunk(seed, 100) is Result.Complete)
        }

    private fun verify(result: Result) {
        val r = result as Result.Complete
        assertEquals(2, r.frameId)
        assertTrue(r.frame.keyframe)
        assertEquals(3, r.chunkCount)
        assertEquals(12_362_344L, r.frame.ptsMicros)
        assertEquals(1_800_000_000_016_666L, r.frame.sendMicros)
        assertArrayEquals("abc12345678zz".toByteArray(), r.frame.hvccData)
        assertEquals(3, r.inlineParamSets.size)
        for (i in 0..2) assertArrayEquals(byteArrayOf((0x40 + 2 * i).toByte(), 1), r.frame.paramSets[i])
        assertTrue(r.extraNacks.isEmpty())
    }

    @Test fun missingInlineHeadMiddleOrShortTailAndLateOriginal() {
        for (parts in listOf(listOf(b, c, a), listOf(a, c, b), listOf(a, b, c))) {
            val r = receiver()
            r.onChunk(parts[0], 1000)
            r.onChunk(parts[1], 1100)
            verify(r.onChunk(parity, 1200))
            assertSame(Result.Ignored, r.onChunk(parts[2], 1300))
            assertSame(Result.Ignored, r.onChunk(parity, 1350))
            assertTrue(r.onTick(100_000).nacks.isEmpty())
            assertEquals(0, r.activeAssemblyCount())
            val report = r.takeRepairReport()
            assertTrue(report.contains("reorderedWithoutNack=0"))
            assertTrue(report.contains("parityRestored=1"))
            assertTrue(r.takeRepairReport().contains("parityRestored=0"))
        }
    }

    @Test fun earlyParityDoesNotAllocateFrameOrTriggerNackAndSurvivesBufferReuse() {
        val r = receiver { RecoveryRoad.LOCAL }
        val buf = parity.copyOf(2048)
        assertSame(Result.Ignored, r.onChunk(buf, parity.size, 500))
        buf.fill(0)
        assertEquals(0, r.activeAssemblyCount())
        assertTrue(r.onTick(100_000).nacks.isEmpty())
        r.onChunk(c, 101_000)
        verify(r.onChunk(b, 102_000))
    }

    @Test fun twoMissingRequireOriginalRepairThenOneReturnIsEnough() {
        val r = receiver()
        r.onChunk(c, 1000)
        r.onChunk(parity, 1100)
        r.onChunk(parity, 1200)
        assertEquals(listOf(0, 1), r.onTick(50_000).nacks.single().missing)
        verify(r.onChunk(a, 90_000))
        assertSame(Result.Ignored, r.onChunk(b, 91_000))
    }

    @Test fun interleavedStripesUseHeaderNotAFixedGroupSize() {
        val r = receiver()
        val parts = (0..8).map { i ->
            ByteBuffer.allocate(28).put(0x56).put(1).putInt(2).putShort(i.toShort()).putShort(9)
                .put(0).putLong(16_000_000L).putLong(1_800_000_000_020_000L).put(i.toByte()).array()
        }
        // even stripe = 0 xor 2 xor 4 xor 6 xor 8 = 8, odd stripe = 1 xor 3 xor 5 xor 7 = 0
        fun stripe(i: Int) = ByteBuffer.allocate(32).put(0x56).put(8).putInt(2).putShort(i.toShort())
            .putShort(2).putShort(9).put(0).putLong(16_000_000L).putLong(1_800_000_000_020_000L)
            .putShort((1 - i).toShort()).put((8 - 8 * i).toByte()).array()
        r.onChunk(stripe(1), 900)
        for (i in listOf(0, 1, 4, 5, 6, 7, 8)) r.onChunk(parts[i], 1000L + i)
        val result = r.onChunk(stripe(0), 1100) as Result.Complete
        assertArrayEquals(ByteArray(9) { it.toByte() }, result.frame.hvccData)
        assertTrue(r.takeRepairReport().contains("parityRestored=2"))
    }

    @Test fun noFictitiousNetworkReceiptOrDuplicateFrameInFeedback() {
        val r = receiver()
        val reports = mutableListOf<JSONObject>()
        val feedback = VideoReceiveFeedback({ true }, { reports.add(it) })
        for ((i, packet) in listOf(c, parity, b, a).withIndex()) {
            val now = 1000L + i
            feedback.datagram(41L + i, now, true)
            val result = r.onChunk(packet, packet.size, now, feedback)
            if (i == 2) verify(result)
        }
        feedback.poll(51_000, 33)
        assertEquals("51000 4 44 4 33|2 1000 1002 13", reports.single().getString("fine"))
    }

    @Test fun parityOnlySingletonRequiresLiveMainStreamAndCannotRestartAnEncoder() {
        val r = VideoFrameReassembler(road = { RecoveryRoad.TAILSCALE })
        assertSame(Result.Ignored, r.onChunk(single, 50))
        r.onChunk(seed, 100)
        val result = r.onChunk(single, 150) as Result.Complete
        assertArrayEquals("Single".toByteArray(), result.frame.hvccData)
        assertSame(Result.Ignored, r.onChunk(single, 200))
        val oldKey = single.copyOf().apply { this[12] = 1 }
        val recent = seed.copyOf().apply {
            ByteBuffer.wrap(this).putInt(2, 50).putLong(19, 1_800_000_000_043_000L)
        }
        assertTrue(r.onChunk(recent, 240) is Result.Complete)
        ByteBuffer.wrap(oldKey).putLong(21, 1_800_000_000_044_000L)
        assertSame(Result.Ignored, r.onChunk(oldKey, 250))
    }

    @Test fun malformedHeadersWrongPictureAndInvalidPaddingStayOnRetransmissionPath() {
        val bad = mutableListOf(parity.copyOf(30), parity.copyOf(1207), parity.copyOf(32))
        for ((offset, value) in listOf(0 to 0, 1 to 9, 7 to 1, 9 to 0, 9 to 65, 11 to 4, 12 to 2,
            12 to 1, 12 to 7, 12 to 19, 12 to 35, 20 to 1, 28 to 0x1b, 29 to 32, 30 to 0x1a, 48 to 0)) {
            bad.add(parity.copyOf().apply { this[offset] = value.toByte() })
        }
        for (packet in bad) {
            val r = receiver()
            r.onChunk(a, 1000)
            r.onChunk(b, 1100)
            assertSame(Result.Ignored, r.onChunk(packet, 1200))
            assertSame(Result.Ignored, r.onChunk(parity, parity.size + 1, 1300))
            verify(r.onChunk(c, 1400))
            assertTrue(r.takeRepairReport().contains("parityRestored=0"))
        }
    }

    @Test fun invalidRestoredParametersCannotReconfigureDecoder() {
        val r = receiver()
        r.onChunk(b, 1000)
        r.onChunk(c, 1010)
        val invalid = parity.copyOf().apply { this[31] = 0x7f }
        assertSame(Result.Ignored, r.onChunk(invalid, 1100))
        verify(r.onChunk(a, 1200))
    }

    @Test fun invalidEarlyHeaderLeavesTheOriginalRepairClockRunning() {
        val r = receiver()
        val invalid = parity.copyOf().apply { this[31] = 0x7f }
        r.onChunk(invalid, 900)
        r.onChunk(b, 1000)
        assertTrue(r.onChunk(c, 1100) is Result.Incomplete)
        assertEquals(listOf(0), r.onTick(50_000).nacks.single().missing)
        verify(r.onChunk(a, 51_000))
    }

    @Test fun keyframeRecoveredDuringAGapUnblocksItsFollowerOnce() {
        val r = receiver()
        val follower = seed.copyOf().apply {
            ByteBuffer.wrap(this).putInt(2, 3).putLong(11, 13_000_000L).putLong(19, 1_800_000_000_025_000L)
            this[10] = 0
        }
        r.onChunk(follower, 10_000)
        assertTrue(r.onTick(100_000).needKeyframe)
        r.onKeyframeAttempt(100_000, 0)
        r.onChunk(b, 110_000)
        r.onChunk(follower, 111_000)
        r.onChunk(c, 112_000)
        val result = r.onChunk(parity, 113_000)
        verify(result)
        assertEquals(listOf(3), (result as Result.Complete).additionalFrames.map { it.frameId })
        assertFalse(r.isAwaitingKeyframe())
        assertSame(Result.Ignored, r.onChunk(a, 114_000))
        assertFalse(r.onTick(1_000_000).needKeyframe)
    }

    @Test fun mixedCaptureTimeWithinAFrameDisablesXorWithoutChangingNormalDelivery() {
        val r = receiver()
        r.onChunk(a, 1000)
        r.onChunk(b.copyOf().apply { this[26] = 0x22 }, 1100)
        assertSame(Result.Ignored, r.onChunk(parity, 1150))
        verify(r.onChunk(c, 1200))
        assertTrue(r.takeRepairReport().contains("parityRestored=0"))
    }

    @Test fun profileResetTransportResetAndLegacyDiscardPendingStripes() {
        for (mode in 0..4) {
            var road = RecoveryRoad.TAILSCALE
            val r = receiver { road }
            r.onChunk(a, 1000)
            if (mode == 0) road = RecoveryRoad.LEGACY
            r.onChunk(parity, 1050)
            when (mode) {
                1 -> r.resetRecoveryEvidence()
                2 -> r.setRecoveryHz(60)
                3 -> road = RecoveryRoad.LEGACY
                4 -> { r.reset(); r.onChunk(seed, 1070); r.onChunk(a, 1080) }
            }
            assertTrue(r.onChunk(b, 1100) is Result.Incomplete)
            verify(r.onChunk(c, 1200))
            assertTrue(r.takeRepairReport().contains("parityRestored=0"))
        }
    }
}
