package app.yosei.pad.protocol

import android.util.Log
import app.yosei.pad.crypto.NoiseCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.DataOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

/** Owns one post-handshake socket. The same writer frames all messages, including bye. */
internal class SessionWriter(
    private val socket: Socket,
    private val output: DataOutputStream,
    private val cipher: NoiseCipher,
    private val timeoutMs: Long = 1_200L
) {
    private val frames = LinkedBlockingQueue<ByteArray>(512)
    private val end = ByteArray(0)
    private class Press(val frame: ByteArray, val queuedNs: Long = System.nanoTime()) {
        var localUs = -1L
        var copies = 0
    }
    private class Release(
        val frame: ByteArray, val seq: Long, val press: Press?, val queuedNs: Long = System.nanoTime()
    )
    @Volatile private var press: Press? = null
    @Volatile private var lastTouchEnd: Release? = null
    private class KeyRequest(val frame: ByteArray, val written: (Long) -> Unit)
    @Volatile private var pendingKey: KeyRequest? = null
    private val pendingMotion = ArrayDeque<ByteArray>(4)
    private val readerDone = CompletableDeferred<Unit>()
    private var finishing = false
    @Volatile private var sendBye = false

    // The activity can already be stopping. Only this socket's reader and finish()
    // own the lifetime of the writer, which never publishes state to a new session.
    private val io = CoroutineScope(Dispatchers.IO)
    private val worker = io.launch {
        try {
            while (true) {
                val frame = frames.take()
                if (frame === end) break
                val release = lastTouchEnd?.takeIf { it.frame === frame }
                val key = pendingKey?.takeIf { it.frame === frame }
                val down = press?.takeIf { it.frame === frame }
                    ?: lastTouchEnd?.press?.takeIf { it.frame === frame }
                YoseiWire.writeFrame(output, cipher.encrypt(frame))
                if (down != null) down.localUs = (System.nanoTime() - down.queuedNs) / 1000L
                if (key != null) {
                    key.written(System.nanoTime() / 1_000L)
                    pendingKey = null
                }
                if (release != null && release.seq > 0L) {
                    val us = (System.nanoTime() - release.queuedNs) / 1000L
                    Log.i(TAG, "Test29 native flush q=${release.seq} localUs=$us " +
                        "downLocalUs=${release.press?.localUs ?: -1L} copiesQueued=${release.press?.copies ?: 0}")
                }
            }
            if (sendBye) {
                val bye = YoseiWire.encodeControl(YoseiWire.buildByeControl())
                YoseiWire.writeFrame(output, cipher.encrypt(bye)) // includes flush
                socket.shutdownOutput()
                Log.i(TAG, "Disconnect: bye flushed, output shut down")
                // The reader drains to EOF. For tsnet this lets the bridge forward
                // the last bytes before it closes. EOF is not a host-level ACK.
                readerDone.await()
            }
        } catch (e: Exception) {
            Log.w(TAG, "TCP writer stopped (${e.javaClass.simpleName}, bye=$sendBye)")
        } finally {
            closeSocket()
        }
    }

    @Synchronized
    fun enqueue(frame: ByteArray, touchEnd: Boolean = false, touchSeq: Long = 0L): Boolean {
        if (frame.isEmpty() || finishing || worker.isCompleted) return false
        // An edge closes the replaceable segment. Never merge across a
        // membership change. Keep its endpoint before an empty release.
        if (touchSeq != 0L) pendingMotion.clear()
        if (frames.remainingCapacity() == 0) {
            val protected = lastTouchEnd?.frame
            val key = pendingKey?.frame
            val victim = frames.firstOrNull { it !== protected && it !== key }
            if (victim != null) frames.remove(victim)
        }
        if (touchEnd) {
            lastTouchEnd = Release(frame, touchSeq, press)
            press = null
        } else if (touchSeq > 0L && press == null) {
            press = Press(frame)
        }
        return frames.offer(frame)
    }

    // Keep the control FIFO intact. While a request is queued or being
    // flushed, another attempt cannot displace an input or pile up behind it.
    @Synchronized
    fun enqueueKeyframe(frame: ByteArray, written: (Long) -> Unit): Boolean {
        if (frame.isEmpty() || finishing || worker.isCompleted || pendingKey != null) return false
        pendingKey = KeyRequest(frame, written)
        if (frames.offer(frame)) return true
        pendingKey = null
        return false
    }

    // A protected MOVE has already taken the UDP path. Its identical TCP
    // copy is optional. Never evict input or pile up copies behind a stall.
    @Synchronized
    fun enqueueFingerCopy(frame: ByteArray): Boolean {
        val active = press ?: return false
        if (frames.size >= 4 || !enqueueFingerMotion(frame)) return false
        active.copies++
        return true
    }

    // A blocked socket must not accumulate seconds of obsolete drag positions.
    // Leave small queues alone so short swipes retain their samples.
    @Synchronized
    fun enqueueFingerMotion(frame: ByteArray): Boolean {
        if (frame.isEmpty() || finishing || worker.isCompleted) return false
        // At most the four newest consecutive positions survive backpressure.
        // remove() is a no-op when the writer already owns that sample.
        while (pendingMotion.size >= 4 || (frames.remainingCapacity() == 0 && pendingMotion.isNotEmpty())) {
            frames.remove(pendingMotion.removeFirst())
        }
        if (!frames.offer(frame)) return false
        pendingMotion.addLast(frame)
        return true
    }

    @Synchronized
    fun retireFingerMotion() {
        // Mac withdrew its grant and already released the old contacts.
        press = null
        for (frame in pendingMotion) frames.remove(frame)
        pendingMotion.clear()
    }

    // Never discard a queued input or lock command to request a background.
    @Synchronized
    fun enqueueOptional(frame: ByteArray): Boolean =
        frame.isNotEmpty() && !finishing && !worker.isCompleted && frames.offer(frame)

    // Feedback has a short lifetime. Allow a fine/arrivals pair, but never
    // displace queued user input or build a backlog of stale measurements.
    @Synchronized
    fun enqueueFeedback(frame: ByteArray): Boolean =
        frame.isNotEmpty() && !finishing && !worker.isCompleted && frames.size < 4 && frames.offer(frame)

    // A speculative video adjustment must never displace queued input.
    @Synchronized
    fun enqueueIfIdle(frame: ByteArray): Boolean {
        if (frame.isEmpty() || finishing || worker.isCompleted || frames.isNotEmpty()) return false
        return frames.offer(frame)
    }

    @Synchronized
    fun finish(graceful: Boolean): Job {
        if (finishing || worker.isCompleted) return worker
        finishing = true
        sendBye = graceful
        // Keep just the last still-queued release before bye. remove() wins
        // against take() or returns false if the writer already owns that frame.
        // Never replay input, contacts, feedback or media during teardown.
        val release = lastTouchEnd?.frame?.takeIf { graceful && frames.remove(it) }
        pendingMotion.clear()
        lastTouchEnd = null
        press = null
        pendingKey = null
        frames.clear()
        if (release != null) frames.offer(release)
        frames.offer(end)
        val deadline = io.launch {
            if (graceful) {
                delay(timeoutMs)
                Log.w(TAG, "Disconnect deadline reached, closing old socket")
            }
            // Cancellation alone cannot unblock a blocking TCP read or write.
            closeSocket()
            readerDone.complete(Unit)
        }
        worker.invokeOnCompletion { deadline.cancel() }
        return worker
    }

    fun readerFinished() {
        readerDone.complete(Unit)
    }

    private fun closeSocket() {
        try {
            socket.close()
        } catch (e: IOException) {
            Log.w(TAG, "Socket close failed (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val TAG = "YoseiSession"
    }
}
