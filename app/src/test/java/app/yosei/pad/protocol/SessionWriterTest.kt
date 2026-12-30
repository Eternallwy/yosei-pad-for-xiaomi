package app.yosei.pad.protocol

import app.yosei.pad.crypto.NoiseCipher
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SessionWriterTest {
    private val key = ByteArray(32) { it.toByte() }
    private val bye = YoseiWire.encodeControl(YoseiWire.buildByeControl())

    private fun Job.awaitClose() = runBlocking { withTimeout(3_000L) { join() } }

    private fun loopback(test: (Socket, DataInputStream) -> Unit) {
        val address = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, address).use { server ->
            Socket(address, server.localPort).use { client ->
                server.accept().use { peer ->
                    peer.soTimeout = 3_000
                    test(client, DataInputStream(peer.getInputStream()))
                }
            }
        }
    }

    @Test
    fun keyframeCompletionFollowsFlushAndCannotOvertakeOrMultiply() = loopback { socket, peer ->
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val flushed = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                blocked.countDown()
                check(release.await(4, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key))
        val first = byteArrayOf(3, 1)
        val request = YoseiWire.encodeControl(YoseiWire.buildKeyframeRequest(true))
        val last = byteArrayOf(3, 2)
        val receipt = KeyframeWrite(System.nanoTime() / 1_000)
        try {
            assertTrue(writer.enqueue(first))
            assertTrue(blocked.await(2, TimeUnit.SECONDS))
            assertTrue(writer.enqueueKeyframe(request) { receipt.flushed(it); flushed.countDown() })
            assertFalse(writer.enqueueKeyframe(request.copyOf()) { error("duplicate") })
            assertTrue(writer.enqueue(last))
            assertEquals(0L, receipt.flushedUs)
            release.countDown()
            val receiver = NoiseCipher(key)
            for (item in listOf(first, request, last)) {
                assertArrayEquals(item, receiver.decrypt(YoseiWire.readFrame(peer)))
            }
            assertTrue(flushed.await(2, TimeUnit.SECONDS))
            assertTrue(receipt.flushedUs >= receipt.signalUs)
            val closing = writer.finish(graceful = true)
            assertFalse(writer.enqueueKeyframe(request) { error("after bye") })
            assertArrayEquals(bye, receiver.decrypt(YoseiWire.readFrame(peer)))
            writer.readerFinished()
            closing.awaitClose()
        } finally {
            release.countDown()
            writer.readerFinished()
            writer.finish(graceful = false)
        }
    }

    @Test
    fun singleRecoveryControlPrecedesLaterInputAndCannotFollowBye() = loopback { socket, peer ->
        val writer = SessionWriter(socket, DataOutputStream(socket.getOutputStream()), NoiseCipher(key))
        val restore = byteArrayOf(3, 4)
        val after = byteArrayOf(5)
        try {
            assertFalse(writer.enqueueIfIdle(ByteArray(0)))
            assertTrue(writer.enqueueIfIdle(restore))
            assertTrue(writer.enqueue(after))
            val receiver = NoiseCipher(key)
            for (expected in listOf(restore, after)) {
                assertArrayEquals(expected, receiver.decrypt(YoseiWire.readFrame(peer)))
            }
            writer.finish(graceful = true)
            assertFalse(writer.enqueueIfIdle(restore))
            assertArrayEquals(bye, receiver.decrypt(YoseiWire.readFrame(peer)))
        } finally {
            writer.readerFinished()
            writer.finish(graceful = false).awaitClose()
        }
    }

    @Test
    fun inFlightFrameThenSingleByeThenFinEvenWithFullQueue() = loopback { socket, peer ->
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key), 5_000L)
        val first = YoseiWire.encodeControl(YoseiWire.buildPingControl(1L))
        try {
            assertTrue(writer.enqueue(first))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            repeat(4) { assertTrue(writer.enqueueFeedback(first)) }
            assertFalse(writer.enqueueFeedback(first))
            repeat(1_024) { writer.enqueue(byteArrayOf(42)) }
            assertFalse(writer.enqueueIfIdle(first))
            assertFalse(writer.enqueueOptional(first))
            assertFalse(writer.enqueueKeyframe(first) { error("full queue") })
            val closing = writer.finish(graceful = true)
            writer.finish(graceful = true)
            assertFalse(writer.enqueue(first))
            resume.countDown()

            val receiver = NoiseCipher(key)
            assertArrayEquals(first, receiver.decrypt(YoseiWire.readFrame(peer)))
            assertArrayEquals(bye, receiver.decrypt(YoseiWire.readFrame(peer)))
            assertEquals(-1, peer.read())
            assertFalse(socket.isClosed)
            writer.readerFinished()
            closing.awaitClose()
            assertTrue(socket.isClosed)
        } finally {
            resume.countDown()
            writer.readerFinished()
            writer.finish(graceful = false)
        }
    }

    @Test
    fun lateCloseOfOldConnectionDoesNotInterruptNewWriter() = loopback { old, peer ->
        val first = SessionWriter(old, DataOutputStream(old.getOutputStream()), NoiseCipher(key))
        val pending = first.finish(graceful = true)
        assertArrayEquals(bye, NoiseCipher(key).decrypt(YoseiWire.readFrame(peer)))
        assertEquals(-1, peer.read())
        loopback { current, nextPeer ->
            val next = SessionWriter(current, DataOutputStream(current.getOutputStream()), NoiseCipher(key))
            try {
                first.readerFinished()
                pending.awaitClose()
                assertTrue(old.isClosed)
                assertFalse(current.isClosed)
                val ping = YoseiWire.encodeControl(YoseiWire.buildPingControl(2L))
                assertTrue(next.enqueue(ping))
                val receiver = NoiseCipher(key)
                assertArrayEquals(ping, receiver.decrypt(YoseiWire.readFrame(nextPeer)))
                next.finish(graceful = true)
                assertArrayEquals(bye, receiver.decrypt(YoseiWire.readFrame(nextPeer)))
                assertEquals(-1, nextPeer.read())
            } finally {
                next.readerFinished()
                next.finish(graceful = false).awaitClose()
            }
        }
    }

    @Test
    fun unauthenticatedCloseDoesNotSendBye() = loopback { socket, peer ->
        val writer = SessionWriter(socket, DataOutputStream(socket.getOutputStream()), NoiseCipher(key))
        writer.finish(graceful = false).awaitClose()
        assertTrue(socket.isClosed)
        assertEquals(-1, peer.read())
        assertFalse(writer.enqueue(bye))
    }

    @Test
    fun missingReaderCompletionCannotHoldSocketOpen() = loopback { socket, peer ->
        val writer = SessionWriter(socket, DataOutputStream(socket.getOutputStream()), NoiseCipher(key), 250L)
        val closing = writer.finish(graceful = true)
        assertArrayEquals(bye, NoiseCipher(key).decrypt(YoseiWire.readFrame(peer)))
        closing.awaitClose()
        assertTrue(socket.isClosed)
    }

    @Test
    fun deadlineClosesSocketEvenWhenAnInFlightWriteIsBlocked() {
        val writing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket = object : Socket() {
            override fun close() {
                super.close()
                closed.countDown()
            }
        }
        val blocked = object : OutputStream() {
            override fun write(b: Int) {
                writing.countDown()
                check(closed.await(5, TimeUnit.SECONDS))
                throw IOException("Socket closed during write")
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(blocked), NoiseCipher(key), 250L)
        try {
            assertTrue(writer.enqueue(byteArrayOf(1)))
            assertTrue(writing.await(3, TimeUnit.SECONDS))
            writer.finish(graceful = true).awaitClose()
            assertTrue(socket.isClosed)
        } finally {
            socket.close()
        }
    }

    @Test
    fun failedByeWriteClosesSocketWithoutWaitingForReader() {
        val failed = object : OutputStream() {
            override fun write(b: Int) = throw IOException("Disconnected")
        }
        Socket().use { socket ->
            val writer = SessionWriter(socket, DataOutputStream(failed), NoiseCipher(key), 10_000L)
            writer.finish(graceful = true).awaitClose()
            assertTrue(socket.isClosed)
        }
    }

    @Test
    fun queuedNativeCancelSurvivesGracefulCloseBeforeByeAndFeedbackDoesNot() = loopback { socket, peer ->
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key), 5_000L)
        val down = YoseiWire.encodeControl(org.json.JSONObject().put("t", "fingers").put("msg", "0,10,20"))
        val cancel = YoseiWire.encodeControl(org.json.JSONObject().put("t", "fingers")
            .put("kind", "cancel").put("msg", ""))
        val feedback = YoseiWire.encodeControl(org.json.JSONObject().put("t", "fine").put("fine", "1 1 0 1 0"))
        try {
            assertTrue(writer.enqueue(down))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(writer.enqueueFeedback(feedback))
            assertTrue(writer.enqueue(cancel, touchEnd = true))
            assertTrue(writer.enqueueFeedback(feedback))
            val closing = writer.finish(graceful = true)
            assertFalse(writer.enqueueFeedback(feedback))
            resume.countDown()
            val receiver = NoiseCipher(key)
            for (frame in listOf(down, cancel, bye)) {
                assertArrayEquals(frame, receiver.decrypt(YoseiWire.readFrame(peer)))
            }
            assertEquals(-1, peer.read())
            writer.readerFinished()
            closing.awaitClose()
        } finally {
            resume.countDown()
            writer.readerFinished()
            writer.finish(graceful = false)
        }
    }

    @Test
    fun anAlreadySentReleaseIsNeverReplayedAtClose() = loopback { socket, peer ->
        val writer = SessionWriter(socket, DataOutputStream(socket.getOutputStream()), NoiseCipher(key))
        val receiver = NoiseCipher(key)
        val up = YoseiWire.encodeControl(org.json.JSONObject().put("t", "fingers").put("msg", ""))
        try {
            assertTrue(writer.enqueue(up, touchEnd = true))
            assertArrayEquals(up, receiver.decrypt(YoseiWire.readFrame(peer)))
            val closing = writer.finish(graceful = true)
            assertArrayEquals(bye, receiver.decrypt(YoseiWire.readFrame(peer)))
            assertEquals(-1, peer.read())
            writer.readerFinished()
            closing.awaitClose()
        } finally {
            writer.readerFinished()
            writer.finish(graceful = false)
        }
    }

    @Test
    fun blockedSocketCoalescesOnlyMovesAndKeepsLastPositionBeforeRelease() = loopback { socket, peer ->
        val stalled = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                stalled.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key), 5_000L)
        fun bytes(q: Int) = byteArrayOf((q ushr 8).toByte(), q.toByte())
        try {
            assertTrue(writer.enqueue(bytes(1), touchSeq = 1))
            assertTrue(stalled.await(3, TimeUnit.SECONDS))
            for (i in 2..1_000) assertTrue(writer.enqueueFingerMotion(bytes(i)))
            assertTrue(writer.enqueue(bytes(1_001), touchSeq = 1_001))
            assertTrue(writer.enqueue(bytes(1_002), touchEnd = true, touchSeq = 1_002))
            for (i in 1_003..1_009) assertTrue(writer.enqueueFingerMotion(bytes(i)))
            writer.retireFingerMotion()
            assertTrue(writer.enqueue(bytes(1_010)))
            resume.countDown()
            val receiver = NoiseCipher(key)
            for (i in listOf(1, 997, 998, 999, 1_000, 1_001, 1_002, 1_010)) {
                assertArrayEquals(bytes(i), receiver.decrypt(YoseiWire.readFrame(peer)))
            }
        } finally {
            resume.countDown()
            writer.readerFinished()
            writer.finish(graceful = false).awaitClose()
        }
    }

    @Test
    fun protectedMovesAreOptionalAndRetiredWithTheGrant() = loopback { socket, peer ->
        val stalled = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                stalled.countDown()
                check(resume.await(4, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key))
        fun frame(i: Int) = byteArrayOf(i.toByte())
        try {
            assertFalse(writer.enqueueFingerCopy(frame(0))) // no press
            assertTrue(writer.enqueue(frame(1), touchSeq = 1))
            assertTrue(stalled.await(3, TimeUnit.SECONDS))
            assertTrue(writer.enqueueFingerCopy(frame(2)))
            assertTrue(writer.enqueue(frame(3))) // other command
            assertTrue(writer.enqueueFingerCopy(frame(4)))
            assertTrue(writer.enqueueFingerCopy(frame(5)))
            assertFalse(writer.enqueueFingerCopy(frame(6))) // queue busy
            assertTrue(writer.enqueue(frame(7), touchSeq = 7)) // endpoint
            assertTrue(writer.enqueue(frame(8), touchEnd = true))
            assertFalse(writer.enqueueFingerCopy(frame(9)))
            assertTrue(writer.enqueue(frame(10), touchSeq = 10))
            assertFalse(writer.enqueueFingerCopy(frame(11)))
            resume.countDown()
            val receiver = NoiseCipher(key)
            for (i in listOf(1, 2, 3, 4, 5, 7, 8, 10)) {
                assertArrayEquals(frame(i), receiver.decrypt(YoseiWire.readFrame(peer)))
            }
            writer.retireFingerMotion()
            assertFalse(writer.enqueueFingerCopy(frame(12)))
            assertTrue(writer.enqueue(frame(13), touchSeq = 13))
            assertTrue(writer.enqueueFingerCopy(frame(14)))
            assertTrue(writer.enqueue(frame(15), touchEnd = true))
            for (i in 13..15) assertArrayEquals(frame(i), receiver.decrypt(YoseiWire.readFrame(peer)))
        } finally {
            resume.countDown()
            writer.finish(graceful = false).awaitClose()
        }
    }

    @Test
    fun fullQueueCannotEvictPendingReleaseBeforeBye() = loopback { socket, peer ->
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stream = object : FilterOutputStream(socket.getOutputStream()) {
            override fun flush() {
                started.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                super.flush()
            }
        }
        val writer = SessionWriter(socket, DataOutputStream(stream.buffered()), NoiseCipher(key), 5_000L)
        val first = byteArrayOf(1)
        val release = byteArrayOf(2)
        try {
            assertTrue(writer.enqueue(first, touchSeq = 1L))
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertTrue(writer.enqueue(release, touchEnd = true, touchSeq = 2L))
            repeat(1_024) { assertTrue(writer.enqueue(byteArrayOf(4))) }
            assertFalse(writer.enqueueFingerMotion(byteArrayOf(5)))
            val closing = writer.finish(graceful = true)
            resume.countDown()
            val receiver = NoiseCipher(key)
            for (expected in listOf(first, release, bye)) {
                assertArrayEquals(expected, receiver.decrypt(YoseiWire.readFrame(peer)))
            }
            assertEquals(-1, peer.read())
            writer.readerFinished()
            closing.awaitClose()
        } finally {
            resume.countDown()
            writer.readerFinished()
            writer.finish(graceful = false)
        }
    }
}
