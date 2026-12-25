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
