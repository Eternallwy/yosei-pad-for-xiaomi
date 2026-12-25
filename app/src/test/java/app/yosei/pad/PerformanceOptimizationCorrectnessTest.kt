package app.yosei.pad

import app.yosei.pad.crypto.Curve25519
import app.yosei.pad.crypto.DatagramCipher
import app.yosei.pad.crypto.NoiseCipher
import app.yosei.pad.media.HevcVideoDecoder
import app.yosei.pad.protocol.VideoFrameReassembler
import app.yosei.pad.protocol.YoseiUdpTransport
import app.yosei.pad.protocol.YoseiWire
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random

/**
 * Verifies exact mathematical & wire-protocol equivalence of every performance-optimized hot path
 * against independent reference implementations.
 */
class PerformanceOptimizationCorrectnessTest {

    // Independent BigInteger reference implementations for Curve25519 X25519 & Elligator2
    private val refP = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val refPMinus2 = refP.subtract(BigInteger.valueOf(2))
    private val refPMinus1Half = refP.subtract(BigInteger.ONE).shiftRight(1)
    private val refA = BigInteger.valueOf(486662)
    private val refA24 = BigInteger.valueOf(121665)

    private fun refFromLE(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size) { i -> bytes[bytes.size - 1 - i] }
        return BigInteger(1, be)
    }

    private fun refToLE32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(32)
        var dst = 0
        var src = be.size - 1
        while (src >= 0 && dst < 32) out[dst++] = be[src--]
        return out
    }

    private fun refScalarMult(scalar: ByteArray, uBytes: ByteArray): ByteArray {
        val k = scalar.copyOf()
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
        val u = uBytes.copyOf()
        u[31] = (u[31].toInt() and 127).toByte()
        val x1 = refFromLE(u).mod(refP)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = (k[t ushr 3].toInt() ushr (t and 7)) and 1
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt
            val a = x2.add(z2).mod(refP)
            val aa = a.multiply(a).mod(refP)
            val b = x2.subtract(z2).mod(refP)
            val bb = b.multiply(b).mod(refP)
            val e = aa.subtract(bb).mod(refP)
            val c = x3.add(z3).mod(refP)
            val d = x3.subtract(z3).mod(refP)
            val da = d.multiply(a).mod(refP)
            val cb = c.multiply(b).mod(refP)
            val sum = da.add(cb).mod(refP)
            val diff = da.subtract(cb).mod(refP)
            x3 = sum.multiply(sum).mod(refP)
            z3 = x1.multiply(diff.multiply(diff).mod(refP)).mod(refP)
            x2 = aa.multiply(bb).mod(refP)
            z2 = e.multiply(aa.add(refA24.multiply(e).mod(refP)).mod(refP)).mod(refP)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        return refToLE32(x2.multiply(z2.modPow(refPMinus2, refP)).mod(refP))
    }

    private fun refElligator2(uniform32: ByteArray): ByteArray {
        val clamped = uniform32.copyOf()
        clamped[31] = (clamped[31].toInt() and 0x7f).toByte()
        val r = refFromLE(clamped).mod(refP)
        val r2 = r.multiply(r).mod(refP)
        val denom = BigInteger.ONE.add(r2.shiftLeft(1)).mod(refP)
        val v = if (denom == BigInteger.ZERO) BigInteger.ZERO else refP.subtract(refA).multiply(denom.modPow(refPMinus2, refP)).mod(refP)
        val v2 = v.multiply(v).mod(refP)
        val v3 = v2.multiply(v).mod(refP)
        val rhs = v3.add(refA.multiply(v2)).add(v).mod(refP)
        val legendre = rhs.modPow(refPMinus1Half, refP)
        val u = if (legendre == refP.subtract(BigInteger.ONE)) refP.subtract(v).subtract(refA).mod(refP) else v
        return refToLE32(u)
    }

    @Test
    fun curve25519_matchesBigIntegerReference_onRandomAndEdgeVectors() {
        val rng = Random(20261209L)
        // Edge cases for Elligator2 (zero, all-ones, p-1, etc.)
        val edgeInputs = listOf(
            ByteArray(32),
            ByteArray(32) { 0xff.toByte() },
            ByteArray(32) { if (it == 0) 0xed.toByte() else if (it == 31) 0x7f.toByte() else 0xff.toByte() },
            ByteArray(32) { if (it == 0) 0xec.toByte() else if (it == 31) 0x7f.toByte() else 0xff.toByte() }
        )
        for (input in edgeInputs) {
            assertArrayEquals(refElligator2(input), Curve25519.elligator2(input))
        }
        // 30 random vectors for both scalarMult and elligator2
        repeat(30) {
            val s = ByteArray(32).also { rng.nextBytes(it) }
            val u = ByteArray(32).also { rng.nextBytes(it) }
            assertArrayEquals(refScalarMult(s, u), Curve25519.scalarMult(s, u))
            assertArrayEquals(refElligator2(u), Curve25519.elligator2(u))
        }
    }

    @Test
    fun datagramCipher_sealInto_openInto_and_recoveryAfterBadTag() {
        val secret = ByteArray(32) { (it * 19 + 3).toByte() }
        val salt = byteArrayOf(0x0a, 0x0b, 0x0c, 0x0d)
        val sender = DatagramCipher(secret, salt, isInitiator = true)
        val receiver = DatagramCipher(secret, salt, isInitiator = false)

        val sealBuf = ByteArray(2048)
        val openBuf = ByteArray(2048)

        for (i in 0 until 200) {
            val payload = ByteArray(64 + (i % 500)) { ((it + i) and 0xff).toByte() }
            val wireLen = sender.sealInto(payload, 0, payload.size, sealBuf)
            assertEquals(DatagramCipher.HEADER_SIZE + payload.size + DatagramCipher.TAG_SIZE, wireLen)

            // Tamper copy first and ensure receiver rejects it AND recovers for the valid packet
            if (i % 10 == 0) {
                val bad = sealBuf.copyOf(wireLen)
                bad[wireLen - 1] = (bad[wireLen - 1].toInt() xor 0x55).toByte()
                assertEquals(-1, receiver.openInto(bad, wireLen, openBuf))
                assertNull(receiver.open(bad, wireLen))
            }

            val ptLen = receiver.openInto(sealBuf, wireLen, openBuf)
            assertEquals(payload.size, ptLen)
            assertArrayEquals(payload, openBuf.copyOf(ptLen))
        }
    }

    @Test
    fun noiseCipher_recoveryAfterBadTag_preservesNonceCounter() {
        val key = ByteArray(32) { (it * 3 + 7).toByte() }
        val enc = NoiseCipher(key)
        val dec = NoiseCipher(key)

        val ct0 = enc.encrypt("frame-0".toByteArray())
        val ct1 = enc.encrypt("frame-1".toByteArray())
        assertArrayEquals("frame-0".toByteArray(), dec.decrypt(ct0))

        // Corrupt ct1: decrypt throws and must NOT advance dec's nonce counter
        val bad = ct1.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() }
        var threw = false
        try {
            dec.decrypt(bad)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue(threw)
        // Valid ct1 must still decrypt cleanly on the reused cipher
        assertArrayEquals("frame-1".toByteArray(), dec.decrypt(ct1))
    }

    @Test
    fun videoFrameReassembler_inOrder_outOfOrder_duplicates_and_inlineParamSets() {
        val reassembler = VideoFrameReassembler()

        fun makeChunk(
            frameId: Int,
            idx: Int,
            count: Int,
            flags: Int,
            body: ByteArray
        ): ByteArray {
            val out = ByteArray(27 + body.size)
            out[0] = YoseiUdpTransport.MAGIC_V
            out[1] = YoseiUdpTransport.SUB_VIDEO_CHUNK
            YoseiWire.putBigEndianInt(out, 2, frameId)
            out[6] = (idx ushr 8).toByte()
            out[7] = idx.toByte()
            out[8] = (count ushr 8).toByte()
            out[9] = count.toByte()
            out[10] = flags.toByte()
            YoseiWire.putBigEndianLong(out, 11, 1000L)
            YoseiWire.putBigEndianLong(out, 19, 900L)
            System.arraycopy(body, 0, out, 27, body.size)
            return out
        }

        // 1. In-order 4-chunk frame with duplicate chunk 1 and shorter final chunk
        val p0 = ByteArray(100) { 1 }
        val p1 = ByteArray(100) { 2 }
        val p2 = ByteArray(100) { 3 }
        val p3 = ByteArray(37) { 4 }
        assertTrue(reassembler.onChunk(makeChunk(1, 0, 4, 0x01, p0), 10L) is VideoFrameReassembler.Result.Incomplete)
        assertTrue(reassembler.onChunk(makeChunk(1, 1, 4, 0x01, p1), 11L) is VideoFrameReassembler.Result.Incomplete)
        // Duplicate chunk 1 must be ignored
        assertTrue(reassembler.onChunk(makeChunk(1, 1, 4, 0x01, p1), 12L) is VideoFrameReassembler.Result.Ignored)
        assertTrue(reassembler.onChunk(makeChunk(1, 2, 4, 0x01, p2), 13L) is VideoFrameReassembler.Result.Incomplete)
        val r1 = reassembler.onChunk(makeChunk(1, 3, 4, 0x01, p3), 14L) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(p0 + p1 + p2 + p3, r1.frame.hvccData)

        // 2. Partial in-order prefix (0, 1) then out-of-order (3, then 2) with NACK check
        assertTrue(reassembler.onChunk(makeChunk(2, 0, 4, 0x00, p0), 20L) is VideoFrameReassembler.Result.Incomplete)
        assertTrue(reassembler.onChunk(makeChunk(2, 1, 4, 0x00, p1), 21L) is VideoFrameReassembler.Result.Incomplete)
        val inc3 = reassembler.onChunk(makeChunk(2, 3, 4, 0x00, p3), 22L) as VideoFrameReassembler.Result.Incomplete
        assertTrue(inc3.extraNacks.isEmpty())
        val r2 = reassembler.onChunk(makeChunk(2, 2, 4, 0x00, p2), 23L) as VideoFrameReassembler.Result.Complete
        assertArrayEquals(p0 + p1 + p2 + p3, r2.frame.hvccData)
        assertTrue(reassembler.onTick(8_100L).nacks.isEmpty())

        // 3. Inline param sets on chunk 0 (flags & 0x02 != 0)
        val vps = byteArrayOf(0x40, 0x01, 0x0c)
        val paramBlob = byteArrayOf(1, 0, vps.size.toByte()) + vps
        val body0 = byteArrayOf(0, paramBlob.size.toByte()) + paramBlob + byteArrayOf(0x26, 0x01)
        val r3 = reassembler.onChunk(makeChunk(3, 0, 1, 0x03, body0), 30L) as VideoFrameReassembler.Result.Complete
        assertEquals(1, r3.inlineParamSets.size)
        assertArrayEquals(vps, r3.inlineParamSets[0])
        assertArrayEquals(byteArrayOf(0x26, 0x01), r3.frame.hvccData)
    }

    @Test
    fun hevcDecoder_writeHvccToAnnexBBuffer_matchesHvccToAnnexB() {
        val nal1 = byteArrayOf(0x40, 0x01, 0x0c, 0x01, 0x77)
        val nal2 = byteArrayOf(0x26, 0x01, 0xaf.toByte(), 0x11, 0x22, 0x33)
        val hvcc = ByteBuffer.allocate(4 + nal1.size + 4 + nal2.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(nal1.size); put(nal1)
            putInt(nal2.size); put(nal2)
        }.array()

        val expected = HevcVideoDecoder.hvccToAnnexB(hvcc)
        val buf = ByteBuffer.allocate(expected.size + 16)
        val written = HevcVideoDecoder.writeHvccToAnnexBBuffer(hvcc, buf)
        assertEquals(expected.size, written)
        val actual = ByteArray(written)
        buf.flip()
        buf.get(actual)
        assertArrayEquals(expected, actual)
    }

    @Test
    fun hevcDecoder_hvccNalLength256To511_neverMisclassifiedAs3ByteAnnexB() {
        // Regression test: HVCC 4-byte BE lengths 256..511 start with bytes 00 00 01 XX!
        // Previously isAlreadyAnnexB() mistook them for 3-byte Annex-B start codes and fed
        // raw HVCC bytes directly into MediaCodec, causing black screen / garbled HEVC output.
        for (nalLen in listOf(256, 300, 406, 511)) {
            val payload = ByteArray(nalLen) { idx ->
                when (idx) {
                    0 -> 0x02 // HEVC TRAIL_R NAL header byte 0
                    1 -> 0x01 // HEVC NAL header byte 1
                    else -> ((idx * 7 + 3) and 0xff).toByte()
                }
            }
            val hvcc = ByteBuffer.allocate(4 + nalLen).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(nalLen)
                put(payload)
            }.array()
            assertEquals(0x00.toByte(), hvcc[0])
            assertEquals(0x00.toByte(), hvcc[1])
            assertEquals(0x01.toByte(), hvcc[2])

            val converted = HevcVideoDecoder.hvccToAnnexB(hvcc)
            assertEquals(4 + nalLen, converted.size)
            // Must start with 4-byte Annex-B start code 00 00 00 01 followed by exact payload!
            assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x01), converted.copyOfRange(0, 4))
            assertArrayEquals(payload, converted.copyOfRange(4, converted.size))

            // Direct ByteBuffer path must produce identical bytes
            val direct = ByteBuffer.allocate(4 + nalLen)
            val written = HevcVideoDecoder.writeHvccToAnnexBBuffer(hvcc, direct)
            assertEquals(converted.size, written)
            val directBytes = ByteArray(written).also { direct.flip(); direct.get(it) }
            assertArrayEquals(converted, directBytes)
        }

        // Multi-NAL HVCC where first NAL is 300B (00 00 01 2C) and second NAL is 400B (00 00 01 90)
        val n1 = ByteArray(300) { 0x11 }
        val n2 = ByteArray(400) { 0x22 }
        val multi = ByteBuffer.allocate(4 + n1.size + 4 + n2.size).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(n1.size); put(n1)
            putInt(n2.size); put(n2)
        }.array()
        val multiOut = HevcVideoDecoder.hvccToAnnexB(multi)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), multiOut.copyOfRange(0, 4))
        assertArrayEquals(n1, multiOut.copyOfRange(4, 304))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), multiOut.copyOfRange(304, 308))
        assertArrayEquals(n2, multiOut.copyOfRange(308, 708))

        // True Annex-B input (invalid as HVCC) must still pass through unchanged
        val realAnnexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xaa.toByte(), 0xbb.toByte())
        assertArrayEquals(realAnnexB, HevcVideoDecoder.hvccToAnnexB(realAnnexB))
    }

    @Test
    fun yoseiWire_fastJsonEncoders_produceExactSchemaMatchingJsonObject() {
        val ptrBytes = YoseiWire.encodePointerJsonBytes(
            kind = "drag",
            x = 0.25,
            y = 0.75,
            button = 1,
            mods = 0x100000L,
            pen = true,
            pressure = 0.5,
            tilt = 0.2,
            azimuth = 1.5
        )
        val ptrObj = JSONObject(String(ptrBytes, Charsets.UTF_8))
        val ptrRef = YoseiWire.buildPointerControl("drag", 0.25, 0.75, 1, 0x100000L, true, 0.5, 0.2, 1.5)
        assertEquals(ptrRef.getString("t"), ptrObj.getString("t"))
        assertEquals(ptrRef.getString("kind"), ptrObj.getString("kind"))
        assertEquals(ptrRef.getDouble("x"), ptrObj.getDouble("x"), 1e-12)
        assertEquals(ptrRef.getDouble("y"), ptrObj.getDouble("y"), 1e-12)
        assertEquals(ptrRef.getInt("button"), ptrObj.getInt("button"))
        assertEquals(ptrRef.getLong("mods"), ptrObj.getLong("mods"))
        assertEquals(ptrRef.getInt("pen"), ptrObj.getInt("pen"))
        assertEquals(ptrRef.getDouble("p"), ptrObj.getDouble("p"), 1e-12)
        assertEquals(ptrRef.getDouble("tilt"), ptrObj.getDouble("tilt"), 1e-12)
        assertEquals(ptrRef.getDouble("az"), ptrObj.getDouble("az"), 1e-12)

        val scrObj = JSONObject(String(YoseiWire.encodeScrollJsonBytes(0.4, 0.6, -12.5, 24.0, "change"), Charsets.UTF_8))
        assertEquals("scroll", scrObj.getString("t"))
        assertEquals(-12.5, scrObj.getDouble("dx"), 1e-12)
        assertEquals(24.0, scrObj.getDouble("dy"), 1e-12)

        val keyObj = JSONObject(String(YoseiWire.encodeKeyJsonBytes(0x09, true, 0x100000L), Charsets.UTF_8))
        assertEquals("key", keyObj.getString("t"))
        assertEquals(0x09, keyObj.getInt("code"))
        assertEquals(true, keyObj.getBoolean("down"))
        assertEquals(0x100000L, keyObj.getLong("mods"))
    }
}
