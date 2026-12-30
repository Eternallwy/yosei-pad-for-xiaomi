package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class UdpVideoCompatibilityTest {
    @Test
    fun desktopHelloPreservesLegacyTokensAndAdvertisesStaleDropOnlyForUdpVideo() {
        for (mode in SessionMode.entries) for (udp in listOf(true, false)) {
            val hello = JSONObject(YoseiWire.buildHelloControl(
                1440, 900, 2.0, 120, "Tablet", "Xiaomi", true, true, udp,
                QualityMode.AUTOMATIC, mode
            ).toString())
            assertEquals(2, hello.getInt("v"))
            assertEquals(if (udp) 1 else 0, hello.getInt("udp"))
            val knows = hello.getString("knows")
            if (mode == SessionMode.DESKTOP && udp) {
                assertEquals("hello", hello.getString("t"))
                assertEquals(1, knows.split(' ').count { it == "udpStaleDrop" })
                assertEquals(1, knows.split(' ').count { it == "frameParity" })
                assertEquals(YoseiWire.FULL_CAPABILITIES.split(','), knows.split(',').dropLast(1))
                assertTrue("inputDatagrams/1" in knows.split(','))
                assertTrue("windows/1" in knows.split(','))
            } else {
                assertEquals(YoseiWire.FULL_CAPABILITIES, knows)
            }
        }
    }

    private fun chunk(id: Int, sent: Long, key: Boolean, part: Int = 0, total: Int = 1, value: Int = id): ByteArray =
        ByteBuffer.allocate(28).apply {
            put(YoseiUdpTransport.MAGIC_V)
            put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
            putInt(id)
            putShort(part.toShort())
            putShort(total.toShort())
            put(if (key) 1.toByte() else 0.toByte())
            putLong(sent)
            putLong(sent)
            put(value.toByte())
        }.array()

    @Test
    fun trackingSixtyHertzRepairsKeepsItsOriginalReorderDelay() {
        val r = VideoFrameReassembler()
        r.setRecoveryHz(60)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 1, 2), 1_000)
        assertEquals(9_000L, r.nextReorderCheckMicros)
        assertEquals(1, r.onTick(9_000L).nacks.size)
        val window = requireNotNull(r.repairWindow)
        assertNull(r.recoveryEvidence())
        window.noteSent(9_500L)
        assertEquals(9_500L, r.recoveryEvidence())
        r.setRecoveryHz(120)
        window.noteSent(10_000L)
        assertNull(r.recoveryEvidence())
    }

    @Test
    fun highRefreshWaitsForSmallReorderedDeltaHolesOnBothPaths() {
        val r = VideoFrameReassembler()
        r.setRecoveryHz(120)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 1, 2), 1_000)
        assertEquals(17_000L, r.nextReorderCheckMicros)
        val ahead = r.onChunk(chunk(3, 300, false), 10_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(ahead.extraNacks.isEmpty())
        assertTrue(r.onTick(16_998).nacks.isEmpty())
        val complete = r.onChunk(chunk(2, 200, false, 0, 2), 16_999) as VideoFrameReassembler.Result.Complete
        assertEquals(3, complete.additionalFrames.single().frameId)
        assertTrue(r.onTick(17_000).nacks.isEmpty())
        assertNull(r.repairWindow?.lastRepairMicros)

        r.onChunk(chunk(4, 400, false, 4, 5), 20_000)
        assertTrue(r.onTick(35_999).nacks.isEmpty())
        assertEquals((0..3).toList(), r.onTick(36_000).nacks.single().missing)
        assertTrue(r.onTick(65_999).nacks.isEmpty())
        assertEquals((0..3).toList(), r.onTick(66_000).nacks.single().missing)
    }

    @Test
    fun highRefreshSmallTailHonorsLongerIdleStallAndDelaysProactiveNack() {
        val r = VideoFrameReassembler()
        r.setRecoveryHz(120)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 0, 2), 1_000)
        val early = r.onChunk(chunk(3, 300, false), 13_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(early.extraNacks.isEmpty())
        val due = r.onChunk(chunk(4, 400, false), 17_000) as VideoFrameReassembler.Result.Incomplete
        assertEquals(listOf(1), due.extraNacks.single().missing)

        r.reset()
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 0, 2), 1_000)
        assertTrue(r.onTick(20_999).nacks.isEmpty())
        assertEquals(listOf(1), r.onTick(21_000).nacks.single().missing)
    }

    @Test
    fun onlyOptedInSmallDeltaHolesGetLongerGrace() {
        for ((key, missing) in listOf(true to 1, false to 5, false to 1)) {
            val r = VideoFrameReassembler()
            r.onChunk(chunk(1, 100, true), 100)
            r.onChunk(chunk(2, 200, key, missing, missing + 1), 1_000)
            assertEquals(9_000L, r.nextReorderCheckMicros)
            r.setRecoveryHz(120)
            if (!key && missing == 1) {
                assertEquals(17_000L, r.nextReorderCheckMicros)
                r.setRecoveryHz(null)
            }
            assertEquals(9_000L, r.nextReorderCheckMicros)
            assertEquals((0 until missing).toList(), r.onTick(9_000).nacks.single().missing)
        }
    }

    @Test
    fun onlySentRepairsCountAndOldSendsCannotRearmAfterRecovery() {
        val r = VideoFrameReassembler()
        assertNull(r.repairWindow)
        r.setRecoveryHz(120)
        val window = requireNotNull(r.repairWindow)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 1, 2), 1_000)
        assertEquals(1, r.onTick(17_000).nacks.size)
        assertNull(window.lastRepairMicros)
        window.noteSent(17_500)
        r.takeRepairReport()
        r.setRecoveryHz(120)
        assertEquals(17_500L, r.repairWindow?.lastRepairMicros)
        val gap = r.onChunk(chunk(20, 300, false), 21_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(gap.needKeyframe)
        window.noteSent(22_000)
        assertNull(requireNotNull(r.repairWindow).lastRepairMicros)
        requireNotNull(r.repairWindow).noteSent(23_000)
        r.reset()
        assertNull(requireNotNull(r.repairWindow).lastRepairMicros)
        requireNotNull(r.repairWindow).noteSent(24_000)
        r.setRecoveryHz(null)
        assertNull(r.repairWindow)
    }

    @Test
    fun earlyTailAndFollowingFramesCannotRushRepairsForReorderedKeyframe() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 100, true), 100)
        val last = chunk(2, 200, true, 99, 100, 99)
        val first = r.onChunk(last, 1_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(first.extraNacks.isEmpty())
        assertEquals(9_000L, r.nextReorderCheckMicros)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(last, 1_200))
        for (id in 3..4) {
            val ahead = r.onChunk(chunk(id, id * 100L, false), 1_000L + id * 500) as VideoFrameReassembler.Result.Incomplete
            assertTrue(ahead.extraNacks.isEmpty())
        }
        for (i in 0..97) {
            r.onChunk(chunk(2, 200, true, i, 100, i), 5_000L + i)
        }
        assertTrue(r.onTick(8_999).nacks.isEmpty())
        val result = r.onChunk(chunk(2, 200, true, 98, 100, 98), 9_200) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(ByteArray(100) { it.toByte() }, result.frame.hvccData)
        assertEquals(listOf(3, 4), result.additionalFrames.map { it.frameId })
        assertTrue(r.onTick(30_000).nacks.isEmpty())
        assertEquals(Long.MAX_VALUE, r.nextReorderCheckMicros)
    }

    @Test
    fun genuineInteriorLossStillGetsRepairedAndRetriesWaitForTheRoundTrip() {
        val r = VideoFrameReassembler()
        r.updateRoundTripTime(70)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, false, 0, 3, 10), 1_000)
        r.onChunk(chunk(2, 200, false, 2, 3, 12), 2_000)
        assertTrue(r.onTick(9_999).nacks.isEmpty())
        val first = r.onTick(10_000)
        assertEquals(listOf(VideoFrameReassembler.NackRequest(2, listOf(1))), first.nacks)
        val next = r.onChunk(chunk(3, 300, false), 45_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(next.extraNacks.isEmpty())
        assertTrue(r.onTick(89_999).nacks.isEmpty())
        assertEquals(first.nacks, r.onTick(90_000).nacks)
        val repaired = r.onChunk(chunk(2, 200, false, 1, 3, 11), 93_000) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(byteArrayOf(10, 11, 12), repaired.frame.hvccData)
        assertEquals(3, repaired.additionalFrames.single().frameId)
        assertFalse(r.onTick(250_000).needKeyframe)
        r.reset()
        r.onChunk(chunk(1, 0, true, 1, 2), 300_000)
        assertEquals(listOf(0), r.onTick(308_000).nacks.single().missing)
        assertEquals(listOf(0), r.onTick(338_000).nacks.single().missing)
    }

    @Test
    fun aLastRetryOnAnIdleHighLatencyLinkHasTimeToArrive() {
        val r = VideoFrameReassembler()
        r.updateRoundTripTime(70)
        r.onChunk(chunk(10, 100, true), 100)
        r.onChunk(chunk(11, 200, false, 1, 2), 2_000)
        for (time in listOf(10_000L, 90_000L, 170_000L)) {
            assertEquals(listOf(0), r.onTick(time).nacks.single().missing)
        }
        assertFalse(r.onTick(195_000).needKeyframe)
        assertTrue(r.onChunk(chunk(11, 200, false, 0, 2), 240_000) is VideoFrameReassembler.Result.Complete)
        assertFalse(r.onTick(280_000).needKeyframe)
    }

    @Test
    fun firstKeyframeBlocksItsDependentsUntilRepairedOrReplaced() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(80, 100, true, 1, 2), 2_000)
        assertTrue(r.onChunk(chunk(81, 200, false), 4_000) is VideoFrameReassembler.Result.Incomplete)
        assertEquals(listOf(0), r.onTick(10_000).nacks.single().missing)
        val first = r.onChunk(chunk(80, 100, true, 0, 2), 14_000) as VideoFrameReassembler.Result.Complete
        assertEquals(81, first.additionalFrames.single().frameId)
        r.reset()
        r.onChunk(chunk(80, 100, true, 1, 2), 2_000)
        for (i in 0..5) assertEquals(1, r.onTick(10_000L + i * 30_000L).nacks.size)
        assertFalse(r.onTick(175_000).needKeyframe)
        assertTrue(r.onTick(200_000).needKeyframe)
        assertFalse(r.onTick(230_000).needKeyframe)
        assertTrue(r.onChunk(chunk(82, 300, true), 240_000) is VideoFrameReassembler.Result.Complete)
        assertFalse(r.isAwaitingKeyframe())
    }

    @Test
    fun completedKeyframeNeverRequestsObsoleteReferencesAndStaleStillsExpire() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(10, 100, true), 1_000)
        r.onChunk(chunk(11, 110, false, 0, 2), 2_000)
        r.onChunk(chunk(12, 120, true, 0, 2), 3_000)
        val key = r.onChunk(chunk(12, 120, true, 1, 2), 22_000) as VideoFrameReassembler.Result.Complete
        assertTrue(key.extraNacks.isEmpty())
        r.onChunk(chunk(Int.MIN_VALUE + 1, 121, true, 0, 2), 23_000)
        r.onChunk(chunk(13, 130, false), 24_000)
        assertTrue(r.onTick(55_000).nacks.isEmpty())
        assertEquals(0, r.activeAssemblyCount())
        assertFalse(r.onTick(500_000).needKeyframe)
    }

    @Test
    fun largeHolesUseBoundedRequestsAndProgressToTheRestOfTheFrame() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 100, true, 80, 81, 80), 1_000)
        assertEquals((0..63).toList(), r.onTick(9_000).nacks.single().missing)
        for (i in 0..63) r.onChunk(chunk(1, 100, true, i, 81, i), 12_000L + i)
        assertEquals((64..79).toList(), r.onTick(39_000).nacks.single().missing)
        for (i in 64..78) r.onChunk(chunk(1, 100, true, i, 81, i), 43_000L + i)
        val complete = r.onChunk(chunk(1, 100, true, 79, 81, 79), 43_100) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(ByteArray(81) { it.toByte() }, complete.frame.hvccData)
    }

    // One inline HEVC parameter set followed by a single payload byte.
    private fun withSps(id: Int, total: Int, marker: Int, type: Int = 0x42): ByteArray {
        val header = chunk(id, id * 100L, true, 0, total).copyOf(27)
        header[10] = 3
        return header + byteArrayOf(0, 6, 1, 0, 3, type.toByte(), 1, marker.toByte(), 9)
    }

    @Test
    fun changedInlineSpsProtectsTheFirstLargeKeyEvenWhenChunkZeroIsReordered() {
        for (mode in listOf("changed", "same", "otherNal", "reset", "legacy", "swipe")) {
            val r = VideoFrameReassembler()
            if (mode != "legacy") r.setRecoveryHz(60)
            r.onChunk(withSps(1, 1, 1), 100)
            r.onChunk(chunk(2, 200, true, 40, 41), 1_000)
            val head = withSps(2, 41, if (mode == "same") 1 else 2, if (mode == "otherNal") 0x44 else 0x42)
            assertTrue(r.onChunk(head, 1_100) is VideoFrameReassembler.Result.Incomplete)
            if (mode == "reset") r.resetRecoveryEvidence()
            if (mode == "swipe") r.noteSwipe("begin", 1_200)
            r.onChunk(chunk(3, 300, false, 0, 2), 2_000)
            val targets = r.onTick(25_000L).nacks.map { it.frameId }
            assertEquals(mode, if (mode == "changed") listOf(2) else listOf(2, 3), targets)
            for (i in 1..38) r.onChunk(chunk(2, 200, true, i, 41), 26_000L + i)
            val result = r.onChunk(chunk(2, 200, true, 39, 41), 27_000L) as VideoFrameReassembler.Result.Complete
            assertEquals(41, result.frame.hvccData.size)
            assertEquals(9, result.frame.hvccData.first().toInt())
            assertEquals(1, result.frame.paramSets.size)
            if (mode == "changed") assertEquals(3, r.onTick(28_000L).nacks.single().frameId)
        }
    }

    @Test
    fun unsolicitedFormatChangeAvoidsDuplicateIdrOnlyWhileMakingProgress() {
        val r = VideoFrameReassembler()
        r.setRecoveryHz(120)
        r.onChunk(withSps(1, 1, 1), 100)
        r.onChunk(withSps(4, 80, 2), 1_000)
        for (i in 1..6) r.onChunk(chunk(4, 400, true, i, 80), 1_000L + i * 100_000L)
        assertFalse(r.onTick(650_000L).needKeyframe)
        assertTrue(r.onTick(801_000L).needKeyframe)
    }

    @Test
    fun transitionReservesRepairsForAnAdvancingHostKeyAndThenReleasesItsFollowers() {
        val r = VideoFrameReassembler()
        r.setRecoveryHz(60)
        r.beginVideoTransition(0L)
        r.onChunk(chunk(1, 100, true), 100)
        r.onChunk(chunk(2, 200, true, 40, 41), 1_000)
        r.onChunk(chunk(2, 200, true, 0, 41), 1_100)
        r.onChunk(chunk(3, 300, false, 0, 2), 2_000)
        val key = r.onTick(25_000L).nacks.single()
        assertEquals(2, key.frameId)
        assertEquals((1..39).toList(), key.missing)
        for (i in key.missing) r.onChunk(chunk(2, 200, true, i, 41), 26_000L + i)
        assertEquals(3, r.onTick(27_000L).nacks.single().frameId)
        assertTrue(r.takeRepairReport().contains("transitionBatches=1 transitionKeys=1"))
    }

    @Test
    fun encoderRestartClearsTransitionButALateOldIdrCannotCancelIt() {
        for (restart in listOf(false, true)) {
            val r = VideoFrameReassembler()
            r.setRecoveryHz(120)
            r.onChunk(chunk(500, 100, true), 100)
            r.beginVideoTransition(500L)
            r.onChunk(chunk(0, if (restart) 200L else 50L, true), 1_000)
            r.onChunk(chunk(if (restart) 2 else 502, 300, false), 10_000)
            assertTrue(r.onTick(100_000L).needKeyframe)
            r.onKeyframeAttempt(100_000L, 0L)
            assertEquals(restart, r.onTick(450_000L).needKeyframe)
        }
    }

    @Test
    fun delayedLowIdKeyCannotResetStreamButFreshEncoderRestartWorks() {
        val r = VideoFrameReassembler()
        assertTrue(r.onChunk(chunk(500, 2000, true), 1) is VideoFrameReassembler.Result.Complete)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(chunk(0, 1000, true), 2))
        assertTrue(r.onChunk(chunk(501, 2010, false), 3) is VideoFrameReassembler.Result.Complete)
        assertTrue(r.onChunk(chunk(0, 3000, true), 4) is VideoFrameReassembler.Result.Complete)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(chunk(502, 2020, false), 5))
        assertTrue(r.onChunk(chunk(1, 3010, false), 6) is VideoFrameReassembler.Result.Complete)
        r.reset()
        assertTrue(r.onChunk(chunk(0, 100, true), 7) is VideoFrameReassembler.Result.Complete)
    }

    @Test
    fun chunksFromDifferentEncoderRunsNeverCombine() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(4, 1000, true, 0, 2, 1), 1)
        r.onChunk(chunk(4, 2000, true, 0, 2, 2), 2)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(chunk(4, 1000, true, 1, 2, 3), 3))
        val result = r.onChunk(chunk(4, 2000, true, 1, 2, 4), 4) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(byteArrayOf(2, 4), result.frame.hvccData)
        assertEquals(0, r.activeAssemblyCount())
    }

    @Test
    fun delayedBufferedFrameCannotFollowNewerPredecessor() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(10, 1000, true), 1)
        r.onChunk(chunk(12, 1010, false), 2)
        val next = r.onChunk(chunk(11, 2000, false), 3) as VideoFrameReassembler.Result.Complete
        assertTrue(next.additionalFrames.isEmpty())
        assertTrue(r.isAwaitingKeyframe())
        assertTrue(r.onChunk(chunk(13, 2010, true), 4) is VideoFrameReassembler.Result.Complete)
        assertFalse(r.isAwaitingKeyframe())
    }

    @Test
    fun orderedUdpRepairsAdvanceTimeAndRejectLaterStaleKeyframes() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(100, 1000, true), 1)
        r.onChunk(chunk(102, 3000, false), 2)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(chunk(102, 3000, false), 3))
        val repaired = r.onChunk(chunk(101, 2000, false), 4) as VideoFrameReassembler.Result.Complete
        assertEquals(102, repaired.additionalFrames.single().frameId)
        assertSame(VideoFrameReassembler.Result.Ignored, r.onChunk(chunk(0, 2500, true), 5))
    }

    @Test
    fun keyframeAfterBackgroundGapKeepsFollowersAcrossTimerAndReceivePaths() {
        val r = VideoFrameReassembler()
        r.updateRoundTripTime(80)
        r.onChunk(chunk(100, 100, true), 1_000)
        r.onChunk(chunk(200, 200, true, 1, 2), 10_000)
        for (i in 1..12) {
            val f = r.onChunk(chunk(200 + i, 200L + i, false), 10_000L + i * 8_333L)
                as VideoFrameReassembler.Result.Incomplete
            assertFalse(f.needKeyframe)
            if (i == 1) assertEquals(listOf(0), f.extraNacks.single().missing)
        }
        assertFalse(r.onTick(111_000).needKeyframe)
        val repaired = r.onChunk(chunk(200, 200, true, 0, 2), 112_000) as VideoFrameReassembler.Result.Complete
        assertEquals((201..212).toList(), repaired.additionalFrames.map { it.frameId })
        assertEquals(0, r.activeAssemblyCount())
    }

    @Test
    fun firstBlockingTailRepairSurvivesMotionAt60And120Hz() {
        for (hz in listOf(60, 120)) {
            val r = VideoFrameReassembler()
            r.setRecoveryHz(hz)
            r.updateRoundTripTime(25)
            r.onChunk(chunk(1, 1, true), 100)
            val step = 1_000_000L / hz
            fun at(id: Int) = 1_000L + (id - 2) * step
            // P2 stalls with 20 tail pieces missing. At 60 Hz its prefix is still
            // arriving over the first four frame periods. No idle tick at 60 ms.
            val prefix = if (hz == 60) 18 else 20
            for (i in 0 until prefix) r.onChunk(chunk(2, 2, false, i, 40, i), at(2))
            for (id in 3..10) {
                if (hz == 60 && (id == 4 || id == 6)) {
                    val part = if (id == 4) 18 else 19
                    r.onChunk(chunk(2, 2, false, part, 40, part), at(id))
                }
                val ahead = r.onChunk(chunk(id, id.toLong(), false), at(id)) as VideoFrameReassembler.Result.Incomplete
                assertFalse("premature IDR at $hz Hz, P$id", ahead.needKeyframe)
                if (id < 10) assertTrue(ahead.extraNacks.isEmpty())
                else assertEquals((20..35).toList(), ahead.extraNacks.single().missing)
            }
            val reply = at(10) + 25_000
            var next = 11
            while (at(next) < reply) {
                val ahead = r.onChunk(chunk(next, next.toLong(), false), at(next)) as VideoFrameReassembler.Result.Incomplete
                assertFalse(ahead.needKeyframe)
                assertTrue(ahead.extraNacks.isEmpty())
                next++
            }
            // Four delayed originals plus the sixteen repaired pieces release the whole chain in order.
            for (i in 36..39) r.onChunk(chunk(2, 2, false, i, 40, i), reply)
            for (i in 20..34) r.onChunk(chunk(2, 2, false, i, 40, i), reply)
            val done = r.onChunk(chunk(2, 2, false, 35, 40, 35), reply) as VideoFrameReassembler.Result.Complete
            assertArrayEquals(ByteArray(40) { it.toByte() }, done.frame.hvccData)
            assertEquals((3 until next).toList(), done.additionalFrames.map { it.frameId })
            assertEquals(0, r.activeAssemblyCount())
        }
    }

    @Test
    fun firstRepairDoesNotRenewOnRetryOrHideMissingFramesAndSlotPressure() {
        fun pending(missing: Int = 20, slots: Int = 24, skip: Int = -1): VideoFrameReassembler {
            val r = VideoFrameReassembler(maxInFlightAssemblies = slots)
            r.onChunk(chunk(1, 1, true), 100)
            r.onChunk(chunk(2, 2, false, 0, missing + 1), 1_000)
            assertEquals(16, r.onTick(61_000).nacks.single().missing.size)
            for (id in 3..9) if (id != skip) r.onChunk(chunk(id, id.toLong(), false), 61_000L + id)
            return r
        }
        fun escalates(r: VideoFrameReassembler, id: Int, now: Long) =
            (r.onChunk(chunk(id, id.toLong(), false), now) as VideoFrameReassembler.Result.Incomplete).needKeyframe

        val r = pending()
        assertFalse(escalates(r, 10, 90_999))
        assertEquals(1, r.onTick(91_000).nacks.size)
        assertTrue(escalates(r, 11, 91_001))
        assertTrue(escalates(pending(skip = 5), 10, 70_000))
        assertTrue(escalates(pending(missing = 25), 10, 70_000))
        assertTrue(escalates(pending(slots = 9), 10, 70_000))
    }

    @Test
    fun lateFirstNackCannotExtendHardGapDeadline() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 1, true), 100)
        r.onChunk(chunk(2, 2, false, 0, 2), 1_000)
        for (id in 3..9) r.onChunk(chunk(id, id.toLong(), false), 2_000L + id - 3)
        assertEquals(listOf(1), r.onTick(149_000).nacks.single().missing)
        val expired = r.onChunk(chunk(10, 10, false), 152_000) as VideoFrameReassembler.Result.Incomplete
        assertTrue(expired.needKeyframe)
        assertEquals(0, r.activeAssemblyCount())
    }

    @Test
    fun highLatencyRepairSurvivesMoreThanEightFramesAt120Hz() {
        val r = VideoFrameReassembler()
        r.updateRoundTripTime(80)
        r.onChunk(chunk(1, 1, true), 100)
        r.onChunk(chunk(2, 2, false, 1, 2), 1_000)
        assertEquals(listOf(0), r.onTick(9_000).nacks.single().missing)
        for (id in 3..12) {
            val ahead = r.onChunk(chunk(id, id.toLong(), false), 1_000L + (id - 2) * 8_333)
            assertFalse((ahead as VideoFrameReassembler.Result.Incomplete).needKeyframe)
        }
        val done = r.onChunk(chunk(2, 2, false, 0, 2), 88_000) as VideoFrameReassembler.Result.Complete
        assertEquals((3..12).toList(), done.additionalFrames.map { it.frameId })
        assertFalse(r.onTick(205_000).needKeyframe)
    }

    @Test
    fun newlyArrivingKeyframeSupersedesOlderRepairsButCanStillTimeOut() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 1, true), 100)
        r.onChunk(chunk(2, 2, false, 1, 2), 1_000)
        r.onChunk(chunk(30, 30, true, 1, 2), 2_000)
        val next = r.onChunk(chunk(31, 31, false), 11_000) as VideoFrameReassembler.Result.Incomplete
        assertEquals(listOf(30), next.extraNacks.map { it.frameId })
        assertFalse(next.needKeyframe)
        assertFalse(r.onTick(110_000).needKeyframe)
        assertTrue(r.onTick(240_000).needKeyframe)
        assertFalse(r.onTick(250_000).needKeyframe)
    }

    @Test
    fun recoveryKeyframeRetainsMoreThanFourFollowersAndNeverReleasesAcrossAHole() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 1, true), 1_000)
        r.onChunk(chunk(3, 3, false), 2_000)
        assertTrue(r.onTick(100_000).needKeyframe)
        r.updateRoundTripTime(80)
        r.onChunk(chunk(20, 20, true, 1, 2), 110_000)
        for (id in (21..32).filter { it != 31 }) r.onChunk(chunk(id, id.toLong(), false), 112_000L + id)
        val repaired = r.onChunk(chunk(20, 20, true, 0, 2), 199_000) as VideoFrameReassembler.Result.Complete
        assertEquals((21..30).toList(), repaired.additionalFrames.map { it.frameId })
        val done = r.onChunk(chunk(31, 31, false), 200_000) as VideoFrameReassembler.Result.Complete
        assertEquals(32, done.additionalFrames.single().frameId)
    }

    @Test
    fun sharedBudgetProtectsKeyframeAndStopsRepeatingSixtyFourLostChunks() {
        val r = VideoFrameReassembler()
        r.onChunk(chunk(1, 1, true), 1_000)
        r.onChunk(chunk(2, 2, true, 80, 81), 2_000)
        val ahead = r.onChunk(chunk(3, 3, false, 80, 81), 10_000) as VideoFrameReassembler.Result.Incomplete
        assertEquals(64, ahead.extraNacks.single().missing.size)
        // Timer and receive-triggered NACKs share one pool. Followers cannot use the reserve.
        assertTrue(r.onTick(18_000).nacks.isEmpty())
        val again = r.onTick(40_000)
        assertEquals(2, again.nacks.first().frameId)
        assertEquals(8, again.nacks.first().missing.size)
        val report = r.takeRepairReport()
        assertTrue(report.contains("limited=1"))
        assertTrue(report.contains("deferred=2"))
        r.reset()
        r.onChunk(chunk(10, 10, true, 80, 81), 42_000)
        assertEquals(64, r.onTick(50_000).nacks.single().missing.size)
    }

    @Test
    fun successfulRepairBatchesDoNotExhaustTheFailureLimit() {
        for ((key, total) in listOf(true to 161, false to 50)) {
            val r = VideoFrameReassembler()
            if (!key) r.onChunk(chunk(1, 1, true), 0)
            r.onChunk(chunk(2, 2, key, total - 1, total, total - 1), 1_000)
            val seen = mutableSetOf<Int>()
            var assembled: ByteArray? = null
            for (now in 9_000L..600_000L step 15_000L) {
                val tick = r.onTick(now)
                assertFalse("abandoned after ${seen.size} of ${total - 1} missing", tick.needKeyframe)
                for (req in tick.nacks) for (i in req.missing) {
                    assertTrue("duplicate request for $i", seen.add(i))
                    val result = r.onChunk(chunk(2, 2, key, i, total, i), now + i + 1)
                    if (result is VideoFrameReassembler.Result.Complete) assembled = result.frame.hvccData
                }
                if (assembled != null) break
            }
            assertArrayEquals(ByteArray(total) { it.toByte() }, assembled)
            assertFalse(r.onTick(900_000).needKeyframe)
        }
    }

    @Test
    fun sustainedAndBurstLimitsApplyAcrossFramesWithoutStarvingSmallRepairs() {
        val budget = VideoRepairBudget()
        var chunks = 0
        for (i in 0 until 10_000) {
            val n = budget.grant(i * 1_000L, 64, blocking = true, key = true, noProgress = false)
            assertTrue(n in 0..64)
            chunks += n
            assertTrue(chunks <= 80 + i * 1000 / 6250)
        }
        assertTrue(chunks in 1600..1680)
        budget.reset()
        repeat(8) { assertEquals(8, budget.grant(0, 64, false, false, false)) }
        assertEquals(0, budget.grant(0, 1, false, false, false))
        assertEquals(1, budget.grant(0, 1, true, false, false))
        assertEquals(16, budget.grant(1_000_000, 64, true, false, false))
    }

    @Test
    fun concurrentRecoverySourcesShareOneKeyframeRequestWindow() {
        val gate = VideoFrameGate()
        assertTrue(gate.allowKeyframeRequest(0L))
        assertFalse(gate.allowKeyframeRequest(199_999_999L))
        assertFalse(gate.allowKeyframeRequest(500_000_000L, probing = true))
        assertTrue(gate.allowKeyframeRequest(800_000_000L, probing = true))
        assertFalse(gate.allowKeyframeRequest(810_000_000L))
        assertTrue(gate.accept(VideoPath.UDP, YoseiWire.DecodedVideoFrame(true, false, 1, 1, byteArrayOf(1))))
        assertTrue(gate.allowKeyframeRequest(820_000_000L))
        gate.reset()
        assertTrue(gate.allowKeyframeRequest(830_000_000L))
    }

    @Test
    fun tcpFallbackCannotBeUndoneByALateUdpProbe() {
        val gate = VideoFrameGate()
        fun frame(sent: Long, key: Boolean = true) =
            YoseiWire.DecodedVideoFrame(key, false, sent, sent, byteArrayOf(1))
        assertFalse(gate.accept(VideoPath.UDP, frame(100, false)))
        assertNull(gate.path.value)
        assertTrue(gate.accept(VideoPath.TCP, frame(100)))
        assertFalse(gate.accept(VideoPath.UDP, frame(120, false)))
        assertTrue(gate.accept(VideoPath.UDP, frame(150)))
        assertFalse(gate.accept(VideoPath.TCP, frame(120)))
        assertEquals(VideoPath.UDP, gate.path.value)
        assertTrue(gate.accept(VideoPath.TCP, frame(200)))
        assertFalse(gate.accept(VideoPath.UDP, frame(160)))
        assertEquals(VideoPath.TCP, gate.path.value)
        assertTrue(gate.accept(VideoPath.UDP, frame(220)))
        gate.reset()
        assertNull(gate.path.value)
        assertTrue(gate.accept(VideoPath.TCP, frame(0)))
        assertTrue(gate.accept(VideoPath.UDP, frame(20)))
    }
}
