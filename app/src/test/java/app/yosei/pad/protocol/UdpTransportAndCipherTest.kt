package app.yosei.pad.protocol

import app.yosei.pad.crypto.DatagramCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class UdpTransportAndCipherTest {

    private fun buildVideoChunk(
        frameId: Int,
        chunkIdx: Int,
        chunkCount: Int,
        flags: Int,
        ptsMicros: Long = 1000L,
        sendMicros: Long = 2000L,
        body: ByteArray
    ): ByteArray {
        val bb = ByteBuffer.allocate(27 + body.size).order(ByteOrder.BIG_ENDIAN)
        bb.put(YoseiUdpTransport.MAGIC_V)
        bb.put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
        bb.putInt(frameId)
        bb.putShort(chunkIdx.toShort())
        bb.putShort(chunkCount.toShort())
        bb.put(flags.toByte())
        bb.putLong(ptsMicros)
        bb.putLong(sendMicros)
        bb.put(body)
        return bb.array()
    }

    @Test
    fun reassembler_recovers_after_encoder_frameId_reset_on_keyframe() {
        val reassembler = VideoFrameReassembler()

        // Deliver frame 500
        val f500 = reassembler.onChunk(
            buildVideoChunk(frameId = 500, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(1, 2, 3, 4)),
            nowMicros = 1000L
        )
        assertTrue(f500 is VideoFrameReassembler.Result.Complete)

        // Old non-keyframe frame 499 must still be ignored
        val staleP = reassembler.onChunk(
            buildVideoChunk(frameId = 499, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(5, 6)),
            nowMicros = 2000L
        )
        assertTrue(staleP is VideoFrameReassembler.Result.Ignored)

        // Mac restarts encoder on resolution/canvas change and resets frameId to 0 with keyframe flag
        val resetKey = reassembler.onChunk(
            buildVideoChunk(frameId = 0, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(9, 8, 7, 6)),
            nowMicros = 3000L
        )
        assertTrue("Keyframe with reset frameId=0 must recover stream", resetKey is VideoFrameReassembler.Result.Complete)
        assertArrayEquals(byteArrayOf(9, 8, 7, 6), (resetKey as VideoFrameReassembler.Result.Complete).frame.hvccData)

        // Subsequent frame 1 must also be delivered cleanly
        val f1 = reassembler.onChunk(
            buildVideoChunk(frameId = 1, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(4, 3)),
            nowMicros = 4000L
        )
        assertTrue(f1 is VideoFrameReassembler.Result.Complete)
    }

    @Test
    fun reassembler_bounds_incomplete_assemblies_and_tolerates_brief_reordering() {
        val reassembler = VideoFrameReassembler(maxInFlightAssemblies = 8)

        // Out-of-order: chunk 1 arrives before chunk 0. Allow a short reorder window.
        val inc = reassembler.onChunk(
            buildVideoChunk(frameId = 10, chunkIdx = 1, chunkCount = 2, flags = 0x00, body = byteArrayOf(22, 23)),
            nowMicros = 100L
        )
        assertTrue(inc is VideoFrameReassembler.Result.Incomplete)
        assertTrue((inc as VideoFrameReassembler.Result.Incomplete).extraNacks.isEmpty())

        // Complete frame 10 with chunk 0
        val comp = reassembler.onChunk(
            buildVideoChunk(frameId = 10, chunkIdx = 0, chunkCount = 2, flags = 0x00, body = byteArrayOf(11, 12)),
            nowMicros = 120L
        )
        assertTrue(comp is VideoFrameReassembler.Result.Complete)
        assertArrayEquals(byteArrayOf(11, 12, 22, 23), (comp as VideoFrameReassembler.Result.Complete).frame.hvccData)
        assertTrue(reassembler.onTick(nowMicros = 8_100L).nacks.isEmpty())

        // Feed 50 incomplete frames under continuous packet loss -> map must stay bounded
        for (fid in 20 until 70) {
            reassembler.onChunk(
                buildVideoChunk(frameId = fid, chunkIdx = 0, chunkCount = 3, flags = 0x00, body = byteArrayOf(1)),
                nowMicros = fid.toLong() * 1000L
            )
        }
        assertTrue(
            "In-flight assemblies (${reassembler.activeAssemblyCount()}) must stay bounded <= 8",
            reassembler.activeAssemblyCount() <= 8
        )
    }

    @Test
    fun reassembler_binds_inline_param_sets_atomically_to_completed_multichunk_keyframe() {
        val reassembler = VideoFrameReassembler()
        val vps = byteArrayOf(0x40, 0x01, 0x0c)
        val sps = byteArrayOf(0x42, 0x01, 0x01, 0x02)
        // Inline param sets blob: [psLen:BE u16][count:u8, len0:BE u16, vps, len1:BE u16, sps]
        val psBlob = ByteBuffer.allocate(1 + 2 + vps.size + 2 + sps.size).order(ByteOrder.BIG_ENDIAN).apply {
            put(2.toByte())
            putShort(vps.size.toShort())
            put(vps)
            putShort(sps.size.toShort())
            put(sps)
        }.array()
        val chunk0Body = ByteBuffer.allocate(2 + psBlob.size + 4).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(psBlob.size.toShort())
            put(psBlob)
            put(byteArrayOf(0, 0, 0, 2))
        }.array()
        val chunk1Body = byteArrayOf(0x26, 0x01)

        // Chunk 0 arrives with inline param sets (flags = 0x03 = keyframe | inlineParamSets)
        val c0 = reassembler.onChunk(
            buildVideoChunk(frameId = 50, chunkIdx = 0, chunkCount = 2, flags = 0x03, body = chunk0Body),
            nowMicros = 1_000L
        )
        assertTrue(c0 is VideoFrameReassembler.Result.Incomplete)

        // Chunk 1 finishes the keyframe -> paramSets must be atomically bound onto Result.Complete.frame
        val c1 = reassembler.onChunk(
            buildVideoChunk(frameId = 50, chunkIdx = 1, chunkCount = 2, flags = 0x01, body = chunk1Body),
            nowMicros = 2_000L
        )
        assertTrue(c1 is VideoFrameReassembler.Result.Complete)
        val comp = c1 as VideoFrameReassembler.Result.Complete
        assertEquals(2, comp.inlineParamSets.size)
        assertEquals(2, comp.frame.paramSets.size)
        assertArrayEquals(vps, comp.frame.paramSets[0])
        assertArrayEquals(sps, comp.frame.paramSets[1])
        assertArrayEquals(byteArrayOf(0, 0, 0, 2, 0x26, 0x01), comp.frame.hvccData)
    }

    @Test
    fun reassembler_holds_ahead_pframe_and_proactively_nacks_lost_tail_chunk() {
        val reassembler = VideoFrameReassembler()

        // Deliver initial keyframe 100
        val kf = reassembler.onChunk(
            buildVideoChunk(frameId = 100, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(1, 2)),
            nowMicros = 1_000L
        )
        assertTrue(kf is VideoFrameReassembler.Result.Complete)

        // Frame 101 loses its LAST chunk (chunk 1 of 2 never arrives yet)
        val f101c0 = reassembler.onChunk(
            buildVideoChunk(frameId = 101, chunkIdx = 0, chunkCount = 2, flags = 0x00, body = byteArrayOf(10, 11)),
            nowMicros = 10_000L
        )
        assertTrue(f101c0 is VideoFrameReassembler.Result.Incomplete)
        assertTrue((f101c0 as VideoFrameReassembler.Result.Incomplete).extraNacks.isEmpty())

        // Frame 102 (1-chunk P-frame) arrives while frame 101 is still missing chunk 1:
        // MUST NOT deliver frame 102 across the gap! MUST proactively NACK frame 101 chunk [1]!
        val f102 = reassembler.onChunk(
            buildVideoChunk(frameId = 102, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(20, 21)),
            nowMicros = 26_000L
        )
        assertTrue("Ahead-of-order P-frame 102 must be held while 101 is incomplete", f102 is VideoFrameReassembler.Result.Incomplete)
        val inc102 = f102 as VideoFrameReassembler.Result.Incomplete
        assertFalse(inc102.needKeyframe)
        assertEquals(1, inc102.extraNacks.size)
        assertEquals(101, inc102.extraNacks[0].frameId)
        assertEquals(listOf(1), inc102.extraNacks[0].missing)

        // NACK repair arrives for frame 101 chunk 1 -> delivers 101 AND drains buffered 102 in strict order!
        val f101c1 = reassembler.onChunk(
            buildVideoChunk(frameId = 101, chunkIdx = 1, chunkCount = 2, flags = 0x00, body = byteArrayOf(12, 13)),
            nowMicros = 32_000L
        )
        assertTrue(f101c1 is VideoFrameReassembler.Result.Complete)
        val comp101 = f101c1 as VideoFrameReassembler.Result.Complete
        assertEquals(101, comp101.frameId)
        assertArrayEquals(byteArrayOf(10, 11, 12, 13), comp101.frame.hvccData)
        assertEquals(1, comp101.additionalFrames.size)
        assertEquals(102, comp101.additionalFrames[0].frameId)
        assertArrayEquals(byteArrayOf(20, 21), comp101.additionalFrames[0].frame.hvccData)
    }

    @Test
    fun reassembler_nacks_stalled_tail_on_tick_and_escalates_unrecoverable_gap_to_keyframe() {
        val reassembler = VideoFrameReassembler()

        // Deliver keyframe 10
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 10, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(1)),
                nowMicros = 1_000L
            ) is VideoFrameReassembler.Result.Complete
        )

        // Frame 11 loses its tail chunk and screen goes idle -> onTick after 25ms must NACK chunk [1]
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 11, chunkIdx = 0, chunkCount = 2, flags = 0x00, body = byteArrayOf(2)),
                nowMicros = 10_000L
            ) is VideoFrameReassembler.Result.Incomplete
        )
        val tick = reassembler.onTick(nowMicros = 35_000L)
        assertFalse(tick.needKeyframe)
        assertEquals(1, tick.nacks.size)
        assertEquals(11, tick.nacks[0].frameId)
        assertEquals(listOf(1), tick.nacks[0].missing)

        // Frame 12 arrives and waits; after 150ms timeout without frame 11 completing, MUST request keyframe
        // and NEVER deliver P-frame 12 across the broken reference chain!
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 12, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(3)),
                nowMicros = 40_000L
            ) is VideoFrameReassembler.Result.Incomplete
        )
        val escalate = reassembler.onChunk(
            buildVideoChunk(frameId = 13, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(4)),
            nowMicros = 200_000L
        )
        assertTrue(escalate is VideoFrameReassembler.Result.Incomplete)
        assertTrue("Unrecoverable gap must request keyframe", (escalate as VideoFrameReassembler.Result.Incomplete).needKeyframe)
        assertTrue(reassembler.isAwaitingKeyframe())

        // Subsequent P-frame 14 must NOT be delivered while awaiting keyframe
        val p14 = reassembler.onChunk(
            buildVideoChunk(frameId = 14, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(5)),
            nowMicros = 220_000L
        )
        assertTrue(p14 is VideoFrameReassembler.Result.Incomplete)

        // Fresh multi-chunk keyframe 15 arrives with chunk 0 first, then P-frame 16 arrives before
        // chunk 1 of keyframe 15 finishes NACK repair -> P-frame 16 must be held and drained right after 15!
        val kf15c0 = reassembler.onChunk(
            buildVideoChunk(frameId = 15, chunkIdx = 0, chunkCount = 2, flags = 0x01, body = byteArrayOf(9, 8)),
            nowMicros = 235_000L
        )
        assertTrue(kf15c0 is VideoFrameReassembler.Result.Incomplete)
        val p16 = reassembler.onChunk(
            buildVideoChunk(frameId = 16, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(7, 6)),
            nowMicros = 238_000L
        )
        assertTrue("P-frame 16 must be held until in-flight keyframe 15 completes", p16 is VideoFrameReassembler.Result.Incomplete)
        val kf15c1 = reassembler.onChunk(
            buildVideoChunk(frameId = 15, chunkIdx = 1, chunkCount = 2, flags = 0x01, body = byteArrayOf(5, 4)),
            nowMicros = 240_000L
        )
        assertTrue(kf15c1 is VideoFrameReassembler.Result.Complete)
        assertFalse(reassembler.isAwaitingKeyframe())
        val comp15 = kf15c1 as VideoFrameReassembler.Result.Complete
        assertEquals(15, comp15.frameId)
        assertArrayEquals(byteArrayOf(9, 8, 5, 4), comp15.frame.hvccData)
        assertEquals(1, comp15.additionalFrames.size)
        assertEquals(16, comp15.additionalFrames[0].frameId)
        assertArrayEquals(byteArrayOf(7, 6), comp15.additionalFrames[0].frame.hvccData)
    }

    @Test
    fun reassembler_doesNotPrematurelyNackUnsentPacedTailChunks_and_nacksStalledRecoveryKeyframe() {
        val reassembler = VideoFrameReassembler()

        // Deliver initial keyframe 100
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 100, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(1)),
                nowMicros = 1_000L
            ) is VideoFrameReassembler.Result.Complete
        )

        // Frame 101 has 20 chunks paced smoothly; chunks 0..5 arrive in order by t=15ms
        for (i in 0..5) {
            val res = reassembler.onChunk(
                buildVideoChunk(frameId = 101, chunkIdx = i, chunkCount = 20, flags = 0x00, body = byteArrayOf(i.toByte())),
                nowMicros = 10_000L + i * 1_000L
            )
            assertTrue(res is VideoFrameReassembler.Result.Incomplete)
        }

        // Newer frames 102 and 103 start arriving 2ms later while 101 is STILL actively pacing:
        // MUST NOT NACK unsent tail chunks 6..19!
        val f102 = reassembler.onChunk(
            buildVideoChunk(frameId = 102, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(2)),
            nowMicros = 16_000L
        ) as VideoFrameReassembler.Result.Incomplete
        assertTrue("Must not NACK unsent paced tail chunks", f102.extraNacks.isEmpty())

        val f103 = reassembler.onChunk(
            buildVideoChunk(frameId = 103, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(3)),
            nowMicros = 17_000L
        ) as VideoFrameReassembler.Result.Incomplete
        assertTrue("Must not NACK unsent paced tail chunks even with frameLead>=2", f103.extraNacks.isEmpty())

        // Escalate to awaitingKeyframe after timeout
        val esc = reassembler.onTick(nowMicros = 200_000L)
        assertTrue(esc.needKeyframe)
        assertTrue(reassembler.isAwaitingKeyframe())

        // Recovery keyframe 110 (3 chunks) arrives with chunks 0 and 1, but loses its tail chunk 2!
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 110, chunkIdx = 0, chunkCount = 3, flags = 0x01, body = byteArrayOf(10)),
                nowMicros = 210_000L
            ) is VideoFrameReassembler.Result.Incomplete
        )
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 110, chunkIdx = 1, chunkCount = 3, flags = 0x01, body = byteArrayOf(11)),
                nowMicros = 211_000L
            ) is VideoFrameReassembler.Result.Incomplete
        )

        // Regression test: onTick while awaitingKeyframe MUST NACK stalled recovery keyframe chunk [2]
        // instead of returning empty NACKs and stalling recovery for seconds!
        val keyTick = reassembler.onTick(nowMicros = 240_000L)
        assertEquals(1, keyTick.nacks.size)
        assertEquals(110, keyTick.nacks[0].frameId)
        assertEquals(listOf(2), keyTick.nacks[0].missing)
        assertFalse("Should let active recovery keyframe finish NACK repair before spamming another keyframe", keyTick.needKeyframe)

        // Repair chunk 2 arrives -> completes recovery keyframe immediately!
        val repaired = reassembler.onChunk(
            buildVideoChunk(frameId = 110, chunkIdx = 2, chunkCount = 3, flags = 0x01, body = byteArrayOf(12)),
            nowMicros = 245_000L
        )
        assertTrue(repaired is VideoFrameReassembler.Result.Complete)
        assertFalse(reassembler.isAwaitingKeyframe())
        assertArrayEquals(byteArrayOf(10, 11, 12), (repaired as VideoFrameReassembler.Result.Complete).frame.hvccData)

        // Calm-lane band packet (flags bit 4 = 0x10) must be ignored safely
        val calm = reassembler.onChunk(
            buildVideoChunk(frameId = Int.MIN_VALUE or 1, chunkIdx = 0, chunkCount = 1, flags = 0x11, body = byteArrayOf(99)),
            nowMicros = 250_000L
        )
        assertTrue(calm is VideoFrameReassembler.Result.Ignored)
    }

    @Test
    fun reassembler_preventsKeyframeStorm_and_capsLargePacedTailNacks() {
        val reassembler = VideoFrameReassembler(maxInFlightAssemblies = 8)

        // Deliver initial keyframe 1
        assertTrue(
            reassembler.onChunk(
                buildVideoChunk(frameId = 1, chunkIdx = 0, chunkCount = 1, flags = 0x01, body = byteArrayOf(1)),
                nowMicros = 1_000L
            ) is VideoFrameReassembler.Result.Complete
        )

        // Frame 2 is a 200-chunk Retina still/keyframe; chunks 0..49 arrive smoothly with interior hole at 10
        for (i in 0..49) {
            if (i == 10) continue
            reassembler.onChunk(
                buildVideoChunk(frameId = 2, chunkIdx = i, chunkCount = 200, flags = 0x01, body = byteArrayOf(i.toByte())),
                nowMicros = 10_000L + i * 1_000L
            )
        }
        // Brief 25ms Wi-Fi pause -> MUST NACK ONLY interior hole [10], NOT unsent tail chunks 50..199!
        val tick25 = reassembler.onTick(nowMicros = 59_000L + 25_000L)
        assertEquals(1, tick25.nacks.size)
        assertEquals(listOf(10), tick25.nacks[0].missing)

        // Prolonged 65ms stall -> tail NACK MUST be bounded to <= 24 tail chunks (never 150-chunk NACK bomb!)
        val tick65 = reassembler.onTick(nowMicros = 59_000L + 65_000L)
        assertEquals(1, tick65.nacks.size)
        assertTrue(
            "Tail NACK must be bounded to avoid Wi-Fi NACK bomb (got ${tick65.nacks[0].missing.size})",
            tick65.nacks[0].missing.size <= 25
        )
        assertTrue(tick65.nacks[0].missing.contains(10))

        // Ahead P-frame 3 arrives while frame 2 is stalled; after gap timeout, onTick escalates to awaitingKeyframe
        val f3 = reassembler.onChunk(
            buildVideoChunk(frameId = 3, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(3)),
            nowMicros = 130_000L
        ) as VideoFrameReassembler.Result.Incomplete
        assertFalse(f3.needKeyframe)
        val esc = reassembler.onTick(nowMicros = 500_000L)
        assertTrue(esc.needKeyframe)
        assertTrue(reassembler.isAwaitingKeyframe())

        // Recovery keyframe 20 (3 chunks) arrives with chunk 0 + chunk 1 at t=520ms (missing chunk 2)
        reassembler.onChunk(
            buildVideoChunk(frameId = 20, chunkIdx = 0, chunkCount = 3, flags = 0x01, body = byteArrayOf(1)),
            nowMicros = 520_000L
        )
        reassembler.onChunk(
            buildVideoChunk(frameId = 20, chunkIdx = 1, chunkCount = 3, flags = 0x01, body = byteArrayOf(2)),
            nowMicros = 521_000L
        )

        // Rapid P-frames 21..35 arrive over the next 100ms while recovery keyframe 20 is still active:
        // MUST NOT spam fresh keyframe requests and MUST NOT evict keyframe 20 from the 8-slot table!
        for (fid in 21..35) {
            val res = reassembler.onChunk(
                buildVideoChunk(frameId = fid, chunkIdx = 0, chunkCount = 1, flags = 0x00, body = byteArrayOf(fid.toByte())),
                nowMicros = 525_000L + (fid - 20) * 5_000L
            )
            assertTrue(res is VideoFrameReassembler.Result.Incomplete)
            assertFalse(
                "Must not spam keyframe requests while recovery keyframe 20 is actively in flight (fid=$fid)",
                (res as VideoFrameReassembler.Result.Incomplete).needKeyframe
            )
        }

        // Chunk 2 of recovery keyframe 20 arrives -> keyframe 20 was NOT evicted and completes cleanly!
        val repaired = reassembler.onChunk(
            buildVideoChunk(frameId = 20, chunkIdx = 2, chunkCount = 3, flags = 0x01, body = byteArrayOf(3)),
            nowMicros = 610_000L
        )
        assertTrue("Recovery keyframe 20 must survive P-frame pressure and complete", repaired is VideoFrameReassembler.Result.Complete)
        assertFalse(reassembler.isAwaitingKeyframe())
        assertArrayEquals(byteArrayOf(1, 2, 3), (repaired as VideoFrameReassembler.Result.Complete).frame.hvccData)
    }

    @Test
    fun datagramCipher_handles_counter_jump_greater_than_int_max_value() {
        val secret = ByteArray(32) { (it * 5 + 1).toByte() }
        val salt = byteArrayOf(1, 2, 3, 4)
        val okm = DatagramCipher.hkdfSha256(secret, salt, "MacWorkspace/2 datagram keys".toByteArray(), 64)
        val k0 = okm.copyOfRange(0, 32)
        val receiver = DatagramCipher(secret, salt, isInitiator = true) // receives with k0

        fun sealWithExplicitCounter(counter: Long, msg: ByteArray): ByteArray {
            val header = ByteArray(9)
            header[0] = DatagramCipher.MAGIC_W
            ByteBuffer.wrap(header, 1, 8).order(ByteOrder.BIG_ENDIAN).putLong(counter)
            val nonce = ByteArray(12).also { System.arraycopy(header, 1, it, 4, 8) }
            val aes = Cipher.getInstance("AES/GCM/NoPadding")
            aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k0, "AES"), GCMParameterSpec(128, nonce))
            aes.updateAAD(header)
            return header + aes.doFinal(msg)
        }

        val p0 = sealWithExplicitCounter(0L, "zero".toByteArray())
        assertArrayEquals("zero".toByteArray(), receiver.open(p0))

        // Counter jump > Int.MAX_VALUE (3_000_000_000L) previously overflowed .toInt() to negative!
        val bigCounter = 3_000_000_000L
        val pBig = sealWithExplicitCounter(bigCounter, "big".toByteArray())
        assertArrayEquals("big".toByteArray(), receiver.open(pBig))

        // Replay of bigCounter must be rejected, and old counter 0 must also be rejected
        assertNull(receiver.open(pBig))
        assertNull(receiver.open(p0))

        // Counter bigCounter - 1 is within 64-packet window and not yet seen -> must be accepted once
        val pPrev = sealWithExplicitCounter(bigCounter - 1L, "prev".toByteArray())
        assertArrayEquals("prev".toByteArray(), receiver.open(pPrev))
        assertNull(receiver.open(pPrev))
    }

    @Test
    fun udpTransport_repairsOnlyTheMissingInteriorChunkWhenTheSenderGoesIdle() {
        val secret = ByteArray(32) { it.toByte() }
        val token = 0x12345678
        val salt = ByteBuffer.allocate(4).putInt(token).array()
        val host = DatagramCipher(secret, salt, isInitiator = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val frames = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        val transport = YoseiUdpTransport(scope, { frames.offer(it.hvccData) }, {})
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loopback).use { socket ->
            try {
                socket.soTimeout = 2_000
                transport.start(loopback.hostAddress!!, socket.localPort, secret, token)
                val packet = DatagramPacket(ByteArray(4096), 4096)
                socket.receive(packet)
                val peer = packet.socketAddress
                assertEquals(YoseiUdpTransport.SUB_HELLO, host.open(packet.data, packet.length)!![1])
                fun send(part: Int) {
                    val chunk = buildVideoChunk(10, part, 3, 1, body = byteArrayOf(part.toByte()))
                    val bytes = host.seal(chunk)
                    socket.send(DatagramPacket(bytes, bytes.size, peer))
                }
                send(0)
                send(2)
                // No further video or audio traffic. The receive timeout must drive the repair.
                val deadline = System.nanoTime() + 2_000_000_000L
                var nack: ByteArray? = null
                while (nack == null && System.nanoTime() < deadline) {
                    packet.length = packet.data.size
                    socket.receive(packet)
                    val data = host.open(packet.data, packet.length)!!
                    if (data[1] == YoseiUdpTransport.SUB_NACK) nack = data
                }
                assertArrayEquals(byteArrayOf(0x56, 2, 0, 0, 0, 10, 0, 1, 0, 1), nack)
                send(1)
                assertArrayEquals(byteArrayOf(0, 1, 2), frames.poll(2, TimeUnit.SECONDS))
            } finally {
                transport.stop()
                scope.cancel()
            }
        }
    }

    @Test
    fun udpTransport_delivers_input_and_gamepad_off_caller_thread_and_stops_cleanly() {
        val secret = ByteArray(32) { (it * 11 + 7).toByte() }
        val token = 0x12345678
        val salt = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(token).array()
        val hostCipher = DatagramCipher(secret, salt, isInitiator = false)

        val hostSocket = DatagramSocket(0)
        hostSocket.soTimeout = 3000
        val hostPort = hostSocket.localPort

        val inputReceived = CountDownLatch(2)
        val padReceived = CountDownLatch(1)
        val ackReceived = CountDownLatch(1)
        val receivedTypes = AtomicInteger(0)
        val inputPayloads = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val padPayloads = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val ackPayloads = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        val expectedHostStampNs = 0x1122334455667788L
        val expectedKeyframePtsMicros = 123456789L
        val probeKeyframeSendMicros = 987654321L
        var sentProbeKeyframe = false

        val hostThread = Thread {
            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            while (!hostSocket.isClosed) {
                try {
                    pkt.length = buf.size
                    hostSocket.receive(pkt)
                    val plain = hostCipher.open(pkt.data, pkt.length) ?: continue
                    if (plain.size < 2 || plain[0] != YoseiUdpTransport.MAGIC_V) continue
                    when (plain[1]) {
                        YoseiUdpTransport.SUB_ACK -> {
                            assertEquals(22, plain.size)
                            val recvToken = YoseiWire.getBigEndianInt(plain, 2)
                            val recvStamp = YoseiWire.getBigEndianLong(plain, 6)
                            val recvKf = YoseiWire.getBigEndianLong(plain, 14)
                            assertEquals(token, recvToken)
                            if (recvStamp == 0L) {
                                // Step 1: Reply with Host Hello (0x56 0x07 + BE u64 hostStampNs)
                                val hostHello = ByteArray(10)
                                hostHello[0] = YoseiUdpTransport.MAGIC_V
                                hostHello[1] = YoseiUdpTransport.SUB_HOST_HELLO
                                YoseiWire.putBigEndianLong(hostHello, 2, expectedHostStampNs)
                                val reply = hostCipher.seal(hostHello)
                                hostSocket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                            } else if (!sentProbeKeyframe) {
                                // Step 2: Stamp echoed -> send 1-chunk probe keyframe
                                sentProbeKeyframe = true
                                val kf = buildVideoChunk(
                                    frameId = 42,
                                    chunkIdx = 0,
                                    chunkCount = 1,
                                    flags = 0x01,
                                    ptsMicros = expectedKeyframePtsMicros,
                                    sendMicros = probeKeyframeSendMicros,
                                    body = byteArrayOf(0x26, 0x01)
                                )
                                val kfWire = hostCipher.seal(kf)
                                hostSocket.send(DatagramPacket(kfWire, kfWire.size, pkt.address, pkt.port))
                            } else if (recvKf == expectedKeyframePtsMicros) {
                                // Step 3: Probe keyframe ptsMicros echoed -> DownlinkProof verified!
                                ackPayloads.add(plain.copyOf())
                                ackReceived.countDown()
                            }
                        }
                        YoseiUdpTransport.SUB_INPUT -> {
                            inputPayloads.add(plain.copyOf())
                            receivedTypes.incrementAndGet()
                            inputReceived.countDown()
                        }
                        YoseiUdpTransport.SUB_PAD -> {
                            padPayloads.add(plain.copyOf())
                            receivedTypes.incrementAndGet()
                            padReceived.countDown()
                        }
                    }
                } catch (_: Exception) {
                    if (hostSocket.isClosed) break
                }
            }
        }.apply { isDaemon = true; start() }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transport = YoseiUdpTransport(
            scope = scope,
            onVideoFrame = {},
            onAudioPacket = {}
        )
        try {
            transport.start("127.0.0.1", hostPort, secret, token, downlinkProof = true)

            // Wait for keepalive handshake to activate UDP channel
            val deadline = System.currentTimeMillis() + 3000L
            while (!transport.udpActive.value && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L)
            }
            assertTrue("UDP transport should become active after Host Hello", transport.udpActive.value)

            // Non-blocking sends must succeed and deliver on IO thread (both JSONObject & raw byte fast paths)
            assertTrue(
                transport.sendInputDatagram(
                    JSONObject().put("t", "pointer").put("kind", "move").put("x", 0.25).put("y", 0.75)
                        .put("q", 1L).put("r", 0L)
                )
            )
            assertTrue(
                transport.sendInputDatagramBytes(
                    YoseiWire.appendInputSeqToJsonBytes(
                        YoseiWire.encodePointerJsonBytes("move", 0.6, 0.4),
                        seq = 2L,
                        reliableSeq = 0L
                    )
                )
            )
            assertTrue(transport.sendGamepadDatagram(0x00001234, 0.5f, -0.5f, 1.0f, -1.0f, 1.0f, 0.5f))

            assertTrue("Input datagrams must reach host", inputReceived.await(2, TimeUnit.SECONDS))
            assertTrue("Gamepad datagram must reach host", padReceived.await(2, TimeUnit.SECONDS))
            assertTrue("DownlinkProof ACK must reach host", ackReceived.await(2, TimeUnit.SECONDS))

            // Verify Mac Yosei 0x56 0x09 wire format: MUST include TAG_CONTROL (0x10) at byte 2 and q/r fields!
            assertEquals(2, inputPayloads.size)
            for ((idx, raw) in inputPayloads.withIndex()) {
                assertEquals(YoseiUdpTransport.MAGIC_V, raw[0])
                assertEquals(YoseiUdpTransport.SUB_INPUT, raw[1])
                assertEquals("Byte 2 of 0x56 0x09 MUST be TAG_CONTROL (0x10)", YoseiWire.TAG_CONTROL, raw[2])
                val json = JSONObject(String(raw, 3, raw.size - 3, Charsets.UTF_8))
                assertEquals("pointer", json.getString("t"))
                assertEquals("move", json.getString("kind"))
                assertEquals((idx + 1).toLong(), json.getLong("q"))
                assertEquals(0L, json.getLong("r"))
            }

            // Verify Mac Yosei 0x56 0x06 DownlinkProof wire format:
            // bytes 2..5 = sessionToken, bytes 6..13 = hostStampNs, bytes 14..21 = probe keyframe ptsMicros
            val ack = ackPayloads.first()
            assertEquals(22, ack.size)
            assertEquals(YoseiUdpTransport.MAGIC_V, ack[0])
            assertEquals(YoseiUdpTransport.SUB_ACK, ack[1])
            assertEquals("DownlinkProof bytes 2..5 must be sessionToken", token, YoseiWire.getBigEndianInt(ack, 2))
            assertEquals(expectedHostStampNs, YoseiWire.getBigEndianLong(ack, 6))
            assertEquals(expectedKeyframePtsMicros, YoseiWire.getBigEndianLong(ack, 14))

            // Verify Mac Yosei 0x56 0x05 Gamepad wire format: [0x56, 0x05, padIndex:u8, seq:u32, count:u8, 16B record]
            val pad = padPayloads.first()
            assertEquals(8 + 16, pad.size)
            assertEquals(YoseiUdpTransport.MAGIC_V, pad[0])
            assertEquals(YoseiUdpTransport.SUB_PAD, pad[1])
            assertEquals(0.toByte(), pad[2]) // padIndex
            assertEquals(1, YoseiWire.getBigEndianInt(pad, 3)) // newestSeq
            assertEquals(1.toByte(), pad[7]) // count
            assertEquals(0x00001234, YoseiWire.getBigEndianInt(pad, 8 + 12)) // buttons

            // Stopping must deactivate transport cleanly
            transport.stop()
            assertFalse(transport.udpActive.value)
            assertFalse(transport.sendGamepadDatagram(0x01, 0f, 0f, 0f, 0f, 0f, 0f))
        } finally {
            transport.stop()
            hostSocket.close()
            scope.cancel()
            hostThread.join(500L)
        }
    }
}
