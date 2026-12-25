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
