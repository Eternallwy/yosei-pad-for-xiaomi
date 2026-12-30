package app.yosei.pad.protocol

import app.yosei.pad.crypto.DatagramCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class VideoReceiveFeedbackTest {
    private var active = true
    private var writable = true
    private val sent = mutableListOf<JSONObject>()
    private val feedback = VideoReceiveFeedback({ active }, {
        if (writable) sent.add(it) else false
    })

    private fun chunk(id: Int, index: Int = 0, count: Int = 1, key: Boolean = false, n: Int = 1): ByteArray =
        ByteBuffer.allocate(27 + n).apply {
            put(0x56)
            put(YoseiUdpTransport.SUB_VIDEO_CHUNK)
            putInt(id)
            putShort(index.toShort())
            putShort(count.toShort())
            put(if (key) 1.toByte() else 0.toByte())
            putLong(500L)
            putLong(900L)
            repeat(n) { put(index.toByte()) }
        }.array()

    @Test fun authenticatedSequenceCountHighestTotalAndUnsignedFrameIdHaveDifferentMeanings() {
        feedback.datagram(0, 10_000, false)
        feedback.datagram(3, 14_000, true)
        feedback.datagram(1, 14_800, true)
        feedback.frame(-1, 14_000, 14_800, 9_500, 1200)
        feedback.poll(59_999, 55)
        assertTrue(sent.isEmpty())
        feedback.poll(60_000, 55)
        assertEquals("fine", sent.single().getString("t"))
        assertEquals("60000 3 3 3 55|4294967295 14000 14800 1200", sent.single().getString("fine"))
        feedback.datagram(2, 82_800, true)
        feedback.poll(110_000, 75)
        assertEquals("110000 1 3 4 75", sent.last().getString("fine"))
    }

    @Test fun completeSuccessorIsReportedBeforeRepairAndExactlyOnce() {
        val reassembler = VideoFrameReassembler()
        var seq = 0L
        fun receive(packet: ByteArray, time: Long): VideoFrameReassembler.Result {
            feedback.datagram(seq++, time, true)
            return reassembler.onChunk(packet, packet.size, time, feedback)
        }
        receive(chunk(10, key = true), 1000)
        receive(chunk(11, 0, 3, n = 10), 1200)
        receive(chunk(11, 2, 3, n = 4), 1300)
        receive(chunk(11, 2, 3, n = 4), 1400) // duplicate piece in a new datagram
        val held = receive(chunk(12, n = 30), 1500)
        assertTrue(held !is VideoFrameReassembler.Result.Complete)
        val done = receive(chunk(11, 1, 3, n = 6), 4500) as VideoFrameReassembler.Result.Complete
        assertEquals(20, done.frame.hvccData.size)
        assertEquals(12, done.additionalFrames.single().frameId)
        feedback.poll(51_000, 7)
        assertEquals("51000 6 5 6 7|10 1000 1000 1|12 1500 1500 30|11 1200 4500 20",
            sent.single().getString("fine"))
    }

    @Test fun receiverClockOffsetCancelsAndRatesUseRealElapsedTime() {
        fun replay(hostOffset: Long): JSONObject {
            val output = mutableListOf<JSONObject>()
            val fb = VideoReceiveFeedback({ true }, { output.add(it) })
            repeat(4) { i ->
                val time = 1_000_000L + 250_000L * i
                fb.datagram(i.toLong(), time, true)
                fb.frame(i, time, time + i * 2_000L, time + hostOffset, (i + 1) * 125_000)
                fb.poll(time + 250_000L, 9)
            }
            assertEquals(4, output.count { it.getString("t") == "fine" })
            return output.single { it.getString("t") == "arrivals" }
        }
        for (offset in listOf(-800_000L, 0L, 1_700_000_000_000_000L)) {
            val arrivals = replay(offset)
            assertEquals(10_000, arrivals.getInt("kbps"))
            assertEquals(16_000, arrivals.getInt("pk"))
            assertEquals(4, arrivals.getInt("code"))
            assertEquals(3, arrivals.getInt("dly"))
        }
    }

    @Test fun fineIsBoundedAndFullSecondStillCountsEveryGoodFrame() {
        val start = 900_000_000_000_000L
        repeat(100) { i ->
            feedback.datagram(200_000_000_000_000L + i, start + i, true)
            feedback.frame(-1 - i, start + i, start + i + 1, 0, 64_000_000)
        }
        feedback.frame(2, start + 20, start + 10, 1, 20)
        feedback.frame(3, start, start, 1, 64_000_001)
        feedback.poll(start + 50_000, 66_666)
        val fine = sent.single().getString("fine")
        assertTrue(fine.length <= 2624)
        val groups = fine.split('|')
        assertEquals(33, groups.size)
        assertEquals("900000000050000 100 200000000000099 100 60000", groups.first())
        assertTrue(groups.drop(1).all { it.split(' ').size == 4 })
        feedback.poll(start + 1_000_000, 1)
        assertEquals(100, sent.last().getInt("code"))
        assertEquals(1_000_000, sent.last().getInt("kbps"))
    }

    @Test fun noReportsForProbesTcpOrStaleWindowsAndNoReplayAfterBackpressure() {
        feedback.datagram(0, 0, false)
        feedback.poll(50_000, 3)
        active = false
        feedback.datagram(1, 60_000, true)
        feedback.frame(51, 60_000, 60_000, 1, 128)
        feedback.poll(100_000, 3)
        active = true
        writable = false
        feedback.datagram(2, 120_000, true)
        feedback.frame(52, 120_000, 125_000, 10, 150)
        feedback.poll(150_000, 3)
        assertTrue(sent.isEmpty())
        writable = true
        feedback.datagram(3, 182_000, true)
        feedback.frame(53, 182_000, 182_000, 30, 64)
        feedback.poll(200_000, 3)
        assertEquals("200000 1 3 4 3|53 182000 182000 64", sent.single().getString("fine"))
        feedback.datagram(4, 220_000, true)
        feedback.poll(3_000_000, 3)
        assertEquals(1, sent.size)
    }

    @Test fun actualUdpLoopOnlyCountsAcceptedPacketsAndResetsAcrossSessions() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val video = LinkedBlockingQueue<ByteArray>()
        val reports = LinkedBlockingQueue<JSONObject>()
        val transport = YoseiUdpTransport(scope, { video.offer(it.hvccData) }, {})
        val address = InetAddress.getByName("127.0.0.1")
        try {
            repeat(2) { run ->
                DatagramSocket(0, address).use { socket ->
                    socket.soTimeout = 2500
                    val secret = ByteArray(32) { (it + run).toByte() }
                    val token = 1500 + run
                    val host = DatagramCipher(secret, ByteBuffer.allocate(4).putInt(token).array(), false)
                    transport.start("127.0.0.1", socket.localPort, secret, token,
                        feedbackActive = { true }, sendFeedback = { reports.offer(it) })
                    val hello = DatagramPacket(ByteArray(4096), 4096)
                    socket.receive(hello)
                    transport.updateRoundTripTime(41)
                    fun send(b: ByteArray) = socket.send(DatagramPacket(b, b.size, hello.socketAddress))
                    val probe = host.seal(byteArrayOf(0x56, YoseiUdpTransport.SUB_HELLO))
                    send(probe)
                    send(probe) // replay, ignored by openInto
                    val id = 50 + run
                    val a = host.seal(chunk(id, 0, 2, true, 4))
                    val b = host.seal(chunk(id, 1, 2, true, 3))
                    send(b)
                    send(a)
                    assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 1, 1), video.poll(2, TimeUnit.SECONDS))
                    val body = checkNotNull(reports.poll(2, TimeUnit.SECONDS)).getString("fine")
                    val header = body.substringBefore('|').split(' ').map { it.toLong() }
                    assertEquals(listOf(3L, 2L, 3L, 41L), header.drop(1))
                    val entry = body.substringAfter('|').split(' ').map { it.toLong() }
                    assertEquals(id.toLong(), entry.first())
                    assertTrue(entry[1] <= entry[2] && entry[2] <= header[0])
                    assertEquals(7L, entry[3])

                    // Real V/08 dispatch, with the same session and a missing V/01.
                    // The sequence space includes the delayed original. The
                    // reconstructed part must never be counted as a new datagram.
                    val first = host.seal(chunk(id + 1, 0, 2, false, 4))
                    val second = host.seal(chunk(id + 1, 1, 2, false, 3))
                    val stripe = host.seal(ByteBuffer.allocate(35).apply {
                        put(0x56).put(8).putInt(id + 1).putShort(0).putShort(1).putShort(2)
                        put(0).putLong(500).putLong(900).putShort(7).put(byteArrayOf(1, 1, 1, 0))
                    }.array())
                    send(second)
                    send(stripe)
                    assertArrayEquals(byteArrayOf(0, 0, 0, 0, 1, 1, 1), video.poll(2, TimeUnit.SECONDS))
                    val next = checkNotNull(reports.poll(2, TimeUnit.SECONDS)).getString("fine")
                    assertEquals(listOf("2", "5", "5", "41"), next.substringBefore('|').split(' ').drop(1))
                    assertEquals((id + 1).toString(), next.substringAfter('|').substringBefore(' '))
                    send(first)
                    send(stripe)
                    val late = checkNotNull(reports.poll(2, TimeUnit.SECONDS)).getString("fine")
                    assertEquals(listOf("1", "5", "6", "41"), late.split(' ').drop(1))
                    assertNull(video.poll())
                    transport.stop()
                }
            }
        } finally {
            transport.stop()
            scope.cancel()
        }
    }

    @Test fun subIntervalTcpFallbackDropsOldFramesButKeepsTheUdpCounterSpace() {
        feedback.datagram(345L, 100L, true)
        feedback.frame(50, 100, 120, 2, 1530)
        feedback.clearWindows(1_000L)
        feedback.datagram(347L, 1_000L, true)
        feedback.frame(51, 1_000, 1_200, 900, 1024)
        feedback.poll(51_000, 25)
        assertEquals("51000 1 347 2 25|51 1000 1200 1024", sent.single().getString("fine"))
    }
}
