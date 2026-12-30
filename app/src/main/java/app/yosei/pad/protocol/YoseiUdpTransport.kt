package app.yosei.pad.protocol

import android.util.Log
import app.yosei.pad.crypto.DatagramCipher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

/**
 * Yosei UDP 7703 encrypted datagram transport matching VideoDatagramSender + Datagrams.swift:
 * - 0x56 0x01: Video chunk reassembly (frameId, chunkIdx, chunkCount, flags, pts, sendMicros)
 * - 0x56 0x02: NACK / missing chunk repair request
 * - 0x56 0x03: Viewer Hello / Keepalive ([0x56, 0x03, sessionToken: BE u32])
 * - 0x56 0x04: Redundant Opus audio / viewer mic datagrams (deduplicated by sequence)
 * - 0x56 0x05: Redundant game controller state datagrams (padIndex, newestSeq, count, count * 16B)
 * - 0x56 0x06: Keyframe downlink receipt proof ACK ([0x56, 0x06, sessionToken: BE u32, hostStampNs: BE u64, keyframePtsMicros: BE u64])
 * - 0x56 0x07: Host Hello / monotonic stamp reply ([0x56, 0x07, hostStampNs: BE u64])
 * - 0x56 0x09: Ultra-low-latency encrypted input datagrams ([0x56, 0x09, TAG_CONTROL (0x10), UTF-8 Control JSON])
 * - 0x56 0x0a: Secondary road probe ([0x56, 0x0a, sessionToken: BE u32])
 *
 * Threading invariant:
 * - Public send* methods are non-blocking and safe to call from the Android Main Thread.
 * - All DatagramSocket.send/receive I/O runs strictly on Dispatchers.IO via a dedicated sender loop.
 * - Generation tokens prevent stale async start() coroutines from leaking sockets or clobbering newer sessions.
 */
class YoseiUdpTransport(
    private val scope: CoroutineScope,
    private val onVideoFrame: (YoseiWire.DecodedVideoFrame) -> Unit,
    private val onAudioPacket: (YoseiWire.DecodedAudioPacket) -> Unit
) {
    private val _udpActive = MutableStateFlow(false)
    val udpActive: StateFlow<Boolean> = _udpActive.asStateFlow()

    private val _datagramsReceived = MutableStateFlow(0L)
    val datagramsReceived: StateFlow<Long> = _datagramsReceived.asStateFlow()

    private val stateLock = Any()
    private val micLock = Any()
    private val padLock = Any()
    private val transportGen = AtomicLong(0L)
    private val videoEpoch = AtomicLong(0L)

    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var hostAddress: InetAddress? = null
    @Volatile private var hostPort: Int = DEFAULT_UDP_PORT
    @Volatile private var cipher: DatagramCipher? = null
    @Volatile private var token: Int = 0
    @Volatile private var useDownlinkProof: Boolean = false
    @Volatile private var lastHostHeardNs: Long = 0L
    @Volatile private var lastHostStampNs: Long = 0L
    @Volatile private var lastKeyframePtsMicros: Long = 0L
    @Volatile private var lastAckSentNs: Long = 0L

    private var startJob: Job? = null
    private var sendJob: Job? = null
    private var recvJob: Job? = null
    private var keepaliveJob: Job? = null

    private class Outbound(
        val plain: ByteArray,
        val repair: VideoFrameReassembler.RepairWindow? = null,
        val motion: Boolean = false
    )
    @Volatile private var activeOutboundQueue: DatagramQueue<Outbound>? = null

    internal fun retireFingerMotion() {
        activeOutboundQueue?.retireMotion()
    }

    private var lastAudioSeq: Int = 0
    private var hasAudioSeq: Boolean = false
    private var micSeq: Int = 0
    private var prevMicPts: Long = 0L
    private var prevMicOpus: ByteArray? = null
    private var padSeq: Int = 0
    private var prevPadRecord: ByteArray? = null
    @Volatile private var udpVideoFramesAssembled: Long = 0L
    private var udpAudioPacketsDelivered: Long = 0L
    @Volatile private var lastKeyframeAskNs: Long = 0L

    @Volatile private var recoveryRoad: () -> RecoveryRoad = { RecoveryRoad.LEGACY }
    @Volatile private var askForKey: ((Boolean, (Long) -> Unit) -> Boolean)? = null
    private val reassembler = VideoFrameReassembler(
        road = { recoveryRoad() },
        traceRecovery = { Log.i(TAG, "Test29 $it") }
    )

    /** Only an actual NACK send or a completed UDP gap recovery can arm a retune. */
    val lastRepairMicros: Long? get() = reassembler.recoveryEvidence()

    fun setRecoveryHz(hz: Int?) = reassembler.setRecoveryHz(hz)

    fun beginVideoTransition(nowUs: Long) = reassembler.beginVideoTransition(nowUs)

    fun noteSwipe(phase: String, nowUs: Long) = reassembler.noteSwipe(phase, nowUs)

    fun swiping(nowUs: Long) = reassembler.swiping(nowUs)

    fun clearLastRepair() = reassembler.clearLastRepair()

    fun resetRecoveryEvidence() = reassembler.resetRecoveryEvidence()

    fun hasDeliveredVideoFrame(): Boolean = udpVideoFramesAssembled > 0L

    fun resetVideoReassembler() {
        reassembler.reset()
        videoEpoch.incrementAndGet()
    }

    @Volatile private var feedbackRttMs = 0

    fun updateRoundTripTime(rttMs: Int) {
        feedbackRttMs = rttMs.coerceIn(0, 60_000)
        reassembler.updateRoundTripTime(rttMs)
    }

    fun start(
        host: String,
        udpPort: Int,
        datagramSecret: ByteArray,
        sessionToken: Int,
        downlinkProof: Boolean = false,
        feedbackActive: () -> Boolean = { false },
        tailnet: Boolean = false,
        onKeyframeNeeded: ((Boolean, (Long) -> Unit) -> Boolean)? = null,
        sendFeedback: ((JSONObject) -> Boolean)? = null,
        onStill: ((StillPicture) -> Unit)? = null,
        bindNetwork: ((DatagramSocket) -> Unit)? = null
    ) {
        val myGen = stopInternal()
        val secretCopy = datagramSecret.copyOf()
        val job = scope.launch(Dispatchers.IO) {
            var createdSock: DatagramSocket? = null
            try {
                val addr = InetAddress.getByName(host)
                if (!isActive || transportGen.get() != myGen) return@launch

                val sock = DatagramSocket()
                createdSock = sock
                bindNetwork?.invoke(sock)
                sock.receiveBufferSize = 2 * 1024 * 1024
                sock.sendBufferSize = 512 * 1024
                // Short poll timeout so VideoFrameReassembler can NACK stalled tail-chunk losses
                // and trigger fast keyframe recovery even when incoming motion stops.
                sock.soTimeout = IDLE_POLL_MS

                val tokenSalt = ByteArray(4)
                YoseiWire.putBigEndianInt(tokenSalt, 0, sessionToken)
                val c = DatagramCipher(
                    datagramSecret = secretCopy,
                    salt = tokenSalt,
                    isInitiator = true
                )

                synchronized(stateLock) {
                    if (!isActive || transportGen.get() != myGen) {
                        try { sock.close() } catch (_: Exception) {}
                        return@launch
                    }
                    socket = sock
                    createdSock = null
                    hostAddress = addr
                    hostPort = udpPort
                    cipher = c
                    token = sessionToken
                    useDownlinkProof = downlinkProof
                    lastHostHeardNs = 0L
                    lastHostStampNs = 0L
                    lastKeyframePtsMicros = 0L
                    lastAckSentNs = 0L
                    lastAudioSeq = 0
                    hasAudioSeq = false
                    synchronized(micLock) {
                        micSeq = 0
                        prevMicPts = 0L
                        prevMicOpus = null
                    }
                    synchronized(padLock) {
                        padSeq = 0
                        prevPadRecord = null
                    }
                    udpVideoFramesAssembled = 0L
                    udpAudioPacketsDelivered = 0L
                    lastKeyframeAskNs = 0L
                    reassembler.reset()
                    recoveryRoad = {
                        when {
                            transportGen.get() != myGen || !feedbackActive() -> RecoveryRoad.LEGACY
                            tailnet -> RecoveryRoad.TAILSCALE
                            else -> RecoveryRoad.LOCAL
                        }
                    }
                    askForKey = { loss, written ->
                        transportGen.get() == myGen && onKeyframeNeeded?.invoke(loss, written) == true
                    }
                    val localQueue = DatagramQueue<Outbound>(OUTBOUND_QUEUE_CAPACITY) { it.motion }
                    activeOutboundQueue = localQueue

                    sendJob = startSendLoop(sock, addr, udpPort, c, localQueue, myGen)
                    val feedback = sendFeedback?.let { deliver ->
                        VideoReceiveFeedback(
                            active = { transportGen.get() == myGen && feedbackActive() },
                            send = { transportGen.get() == myGen && deliver(it) },
                            trace = { Log.i(TAG, "Test29 $it") }
                        )
                    }
                    val quiet = onStill?.let { deliver ->
                        StillPictures(
                            deliver = { if (transportGen.get() == myGen) deliver(it) },
                            nack = { id, missing ->
                                if (transportGen.get() == myGen && feedbackActive()) sendNack(id, missing, true)
                            }
                        )
                    }
                    recvJob = startReceiveLoop(sock, c, myGen, feedback, quiet)
                    keepaliveJob = startKeepaliveLoop(myGen)
                }
                Log.i(TAG, "UDP transport started (downlinkProof=$downlinkProof)")
            } catch (e: Exception) {
                try { createdSock?.close() } catch (_: Exception) {}
                if (transportGen.get() == myGen) {
                    Log.w(TAG, "Failed to start UDP transport: ${e.message}")
                }
            }
        }
        synchronized(stateLock) {
            if (transportGen.get() == myGen) {
                startJob = job
            } else {
                job.cancel()
            }
        }
    }

    fun stop() {
        stopInternal()
    }

    private fun stopInternal(): Long {
        val nextGen = transportGen.incrementAndGet()
        val queueToWake: DatagramQueue<Outbound>?
        synchronized(stateLock) {
            startJob?.cancel()
            startJob = null
            keepaliveJob?.cancel()
            keepaliveJob = null
            recvJob?.cancel()
            recvJob = null
            queueToWake = activeOutboundQueue
            activeOutboundQueue = null
            sendJob?.cancel()
            sendJob = null
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            socket = null
            feedbackRttMs = 0
            recoveryRoad = { RecoveryRoad.LEGACY }
            askForKey = null
            hostAddress = null
            cipher = null
            udpVideoFramesAssembled = 0L
            _udpActive.value = false
            reassembler.reset()
        }
        if (queueToWake != null) {
            queueToWake.close(POISON_PILL)
        }
        return nextGen
    }

    fun sendInputDatagram(controlJson: JSONObject): Boolean {
        if (!_udpActive.value) return false
        // Mac Yosei Datagrams.swift (0x56 0x09): drops 2-byte header and passes remaining slice to
        // decodeControl(), which requires leading TAG_CONTROL (0x10) followed by UTF-8 JSON (max total 4095B).
        val payload = YoseiWire.encodeThreeByteTaggedAsciiFast(
            MAGIC_V,
            SUB_INPUT,
            YoseiWire.TAG_CONTROL,
            controlJson.toString()
        )
        if (payload.size > MAX_INPUT_DATAGRAM_BYTES) return false
        val motion = controlJson.optString("t") == "fingers"
        val queued = enqueueEncrypted(payload, motion = motion)
        if (queued && motion) reassembler.noteFingerMotion(System.nanoTime() / 1_000L)
        return queued
    }

    /** Zero-JSONObject fast path for pre-encoded UTF-8 JSON input payloads. */
    fun sendInputDatagramBytes(jsonBytes: ByteArray): Boolean {
        if (!_udpActive.value) return false
        if (3 + jsonBytes.size > MAX_INPUT_DATAGRAM_BYTES) return false
        val payload = ByteArray(3 + jsonBytes.size)
        payload[0] = MAGIC_V
        payload[1] = SUB_INPUT
        payload[2] = YoseiWire.TAG_CONTROL
        System.arraycopy(jsonBytes, 0, payload, 3, jsonBytes.size)
        return enqueueEncrypted(payload)
    }

    fun sendMicDatagram(ptsMicros: Long, opusBytes: ByteArray): Boolean {
        if (!_udpActive.value) return false
        val packet = synchronized(micLock) {
            val seq = ++micSeq
            // Match Mac Yosei Datagrams.swift (0x56 0x04):
            // [0x56, 0x04, newestSeq: BE uint32, count: uint8, (pts: BE uint64, len: BE uint16, opusBytes)...]
            // Include 1 previous packet copy for zero-glitch packet-loss redundancy.
            val prev = prevMicOpus
            val includePrev = prev != null && prev.size + opusBytes.size < 1100
            val count = if (includePrev) 2 else 1
            val totalSize = 7 + (if (includePrev) 10 + prev!!.size else 0) + 10 + opusBytes.size
            val out = ByteArray(totalSize)
            out[0] = MAGIC_V
            out[1] = SUB_AUDIO
            YoseiWire.putBigEndianInt(out, 2, seq)
            out[6] = count.toByte()
            var pos = 7
            if (includePrev && prev != null) {
                YoseiWire.putBigEndianLong(out, pos, prevMicPts)
                out[pos + 8] = (prev.size ushr 8).toByte()
                out[pos + 9] = prev.size.toByte()
                System.arraycopy(prev, 0, out, pos + 10, prev.size)
                pos += 10 + prev.size
            }
            YoseiWire.putBigEndianLong(out, pos, ptsMicros)
            out[pos + 8] = (opusBytes.size ushr 8).toByte()
            out[pos + 9] = opusBytes.size.toByte()
            System.arraycopy(opusBytes, 0, out, pos + 10, opusBytes.size)
            prevMicPts = ptsMicros
            prevMicOpus = opusBytes.copyOf()
            out
        }
        return enqueueEncrypted(packet)
    }

    fun sendGamepadDatagram(
        buttons: Int,
        leftX: Float,
        leftY: Float,
        rightX: Float,
        rightY: Float,
        leftTrigger: Float,
        rightTrigger: Float,
        padIndex: Int = 0
    ): Boolean {
        if (!_udpActive.value) return false
        // Mac Yosei Datagrams.swift (0x56 0x05):
        // [0x56, 0x05, padIndex: u8, newestSeq: BE u32, count: u8, count * 16B record]
        // Each 16B record: lx: BE i16, ly: BE i16, rx: BE i16, ry: BE i16,
        //                  lt: BE u16, rt: BE u16, buttons: BE u32
        val record = encodeGamepadRecord(buttons, leftX, leftY, rightX, rightY, leftTrigger, rightTrigger)
        val packet = synchronized(padLock) {
            val seq = ++padSeq
            val prev = prevPadRecord
            val count = if (prev != null) 2 else 1
            val out = ByteArray(8 + count * 16)
            out[0] = MAGIC_V
            out[1] = SUB_PAD
            out[2] = (padIndex and 0xff).toByte()
            YoseiWire.putBigEndianInt(out, 3, seq)
            out[7] = count.toByte()
            var pos = 8
            if (prev != null) {
                System.arraycopy(prev, 0, out, pos, 16)
                pos += 16
            }
            System.arraycopy(record, 0, out, pos, 16)
            prevPadRecord = record
            out
        }
        return enqueueEncrypted(packet)
    }

    private fun startSendLoop(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        c: DatagramCipher,
        outboundQueue: DatagramQueue<Outbound>,
        gen: Long
    ): Job = scope.launch(Dispatchers.IO) {
        var sealBuf = ByteArray(4096)
        val outPkt = DatagramPacket(sealBuf, 0, addr, port)
        try {
            while (isActive && !sock.isClosed && transportGen.get() == gen) {
                val outbound = outboundQueue.take()
                val plain = outbound.plain
                if (plain.isEmpty() || !isActive || sock.isClosed || transportGen.get() != gen) break
                try {
                    val needed = DatagramCipher.HEADER_SIZE + plain.size + DatagramCipher.TAG_SIZE
                    if (sealBuf.size < needed) {
                        sealBuf = ByteArray(needed)
                    }
                    val sealedLen = c.sealInto(plain, 0, plain.size, sealBuf)
                    outPkt.setData(sealBuf, 0, sealedLen)
                    outPkt.address = addr
                    outPkt.port = port
                    sock.send(outPkt)
                    if (outbound.repair != null && transportGen.get() == gen) {
                        outbound.repair.noteSent(System.nanoTime() / 1_000L)
                    }
                } catch (e: Exception) {
                    if (sock.isClosed || transportGen.get() != gen) break
                    Log.w(TAG, "UDP send error: ${e.message}")
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown on stop()
        }
    }

    /** Queue the usual proof immediately on return, even after the OS suspended the timer. */
    fun refreshDownlink(gen: Long = transportGen.get()) {
        synchronized(stateLock) {
            if (transportGen.get() != gen || activeOutboundQueue == null) return
            if (useDownlinkProof) {
                sendDownlinkProofAck(lastHostStampNs, lastKeyframePtsMicros)
            } else {
                sendViewerHello()
            }
        }
    }

    private fun startKeepaliveLoop(gen: Long): Job = scope.launch(Dispatchers.IO) {
        while (isActive && transportGen.get() == gen) {
            refreshDownlink(gen)
            val lastNs = lastHostHeardNs
            if (lastNs != 0L && (System.nanoTime() - lastNs) > 4_000_000_000L) {
                _udpActive.value = false
            }
            delay(if (_udpActive.value) 750L else 400L)
        }
    }

    private fun sendViewerHello() {
        val out = ByteArray(6)
        out[0] = MAGIC_V
        out[1] = SUB_HELLO
        YoseiWire.putBigEndianInt(out, 2, token)
        enqueueEncrypted(out)
    }

    private fun sendDownlinkProofAck(hostStampNs: Long, keyframePtsMicros: Long) {
        // Mac Yosei VideoDatagramSender (0x56 0x06): exact 22 bytes
        // [0x56, 0x06, sessionToken: BE u32, hostStampNs: BE u64, keyframePtsMicros: BE u64]
        // CRITICAL: bytes 2..5 MUST be sessionToken (otherwise Mac cancels the NWConnection),
        // and bytes 14..21 MUST match the probe keyframe's ptsMicros (bytes 11..18 of 0x56 0x01).
        val out = ByteArray(22)
        out[0] = MAGIC_V
        out[1] = SUB_ACK
        YoseiWire.putBigEndianInt(out, 2, token)
        YoseiWire.putBigEndianLong(out, 6, hostStampNs)
        YoseiWire.putBigEndianLong(out, 14, keyframePtsMicros)
        enqueueEncrypted(out)
    }

    private fun sendNack(frameId: Int, missing: List<Int>, separate: Boolean = false) {
        if (missing.isEmpty()) return
        val count = missing.size.coerceAtMost(MAX_NACK_CHUNKS)
        val out = ByteArray(8 + count * 2)
        out[0] = MAGIC_V
        out[1] = SUB_NACK
        YoseiWire.putBigEndianInt(out, 2, frameId)
        out[6] = (count ushr 8).toByte()
        out[7] = count.toByte()
        var pos = 8
        for (i in 0 until count) {
            val m = missing[i]
            out[pos] = (m ushr 8).toByte()
            out[pos + 1] = m.toByte()
            pos += 2
        }
        enqueueEncrypted(out, if (separate) null else reassembler.repairWindow)
    }

    /**
     * Non-blocking enqueue onto the dedicated Dispatchers.IO sender queue.
     * Safe to invoke from the Android Main Thread (never triggers NetworkOnMainThreadException).
     */
    private fun enqueueEncrypted(
        plain: ByteArray,
        repair: VideoFrameReassembler.RepairWindow? = null,
        motion: Boolean = false
    ): Boolean {
        if (plain.isEmpty()) return false
        val sock = socket ?: return false
        val q = activeOutboundQueue ?: return false
        if (sock.isClosed || hostAddress == null || cipher == null) return false
        return q.offer(Outbound(plain, repair, motion))
    }

    private fun startReceiveLoop(
        sock: DatagramSocket, c: DatagramCipher, gen: Long, feedback: VideoReceiveFeedback?,
        quiet: StillPictures?
    ): Job = scope.launch(Dispatchers.IO) {
        val wireBuf = ByteArray(4096)
        val plainBuf = ByteArray(4096)
        val pkt = DatagramPacket(wireBuf, wireBuf.size)
        var recvCount = _datagramsReceived.value
        var feedbackEpoch = videoEpoch.get()
        var lastTickMicros = System.nanoTime() / 1000L
        var lastReportMicros = lastTickMicros
        var pollMs = IDLE_POLL_MS
        while (isActive && !sock.isClosed && transportGen.get() == gen) {
            try {
                // Only shorten the normal idle poll while an early tail has left a hole.
                // In-order frames never wait for a timer or change the socket timeout.
                val deadline = reassembler.nextReorderCheckMicros
                val waitMs = if (deadline == Long.MAX_VALUE) IDLE_POLL_MS else {
                    ((deadline - System.nanoTime() / 1000L + 999L) / 1000L)
                        .coerceIn(1L, IDLE_POLL_MS.toLong()).toInt()
                }
                if (waitMs != pollMs) {
                    sock.soTimeout = waitMs
                    pollMs = waitMs
                }
                // CRITICAL: Reset pkt.length before every receive() so a small packet never truncates larger video chunks!
                pkt.length = wireBuf.size
                sock.receive(pkt)
                if (transportGen.get() != gen) break
                val plainLen = c.openInto(wireBuf, pkt.length, plainBuf)
                if (plainLen < 2 || plainBuf[0] != MAGIC_V) continue
                val nowNs = System.nanoTime()
                val nowMicros = nowNs / 1000L
                lastHostHeardNs = nowNs
                recvCount++
                _datagramsReceived.value = recvCount
                if (!_udpActive.value) {
                    _udpActive.value = true
                    Log.i(TAG, "UDP 7703 channel verified active (first sub=0x${(plainBuf[1].toInt() and 0xff).toString(16)}, len=$plainLen)")
                }
                // Even a TCP detour shorter than one report interval starts a
                // fresh video sample. The UDP sequence space is still the same.
                val epoch = videoEpoch.get()
                if (epoch != feedbackEpoch) {
                    feedback?.clearWindows(nowMicros)
                    quiet?.reset()
                    feedbackEpoch = epoch
                }
                // The authenticated outer sequence, never the frame ID or chunk index.
                feedback?.datagram(YoseiWire.getBigEndianLong(wireBuf, 1), nowMicros,
                    plainBuf[1] == SUB_VIDEO_CHUNK || plainBuf[1] == SUB_VIDEO_PARITY)
                if (quiet != null && StillPictures.owns(plainBuf, plainLen)) {
                    quiet.accept(plainBuf, plainLen, nowMicros, feedback)
                } else handleDatagram(plainBuf, plainLen, nowMicros, feedback)
                feedback?.poll(nowMicros, feedbackRttMs)
                // Audio datagrams arrive every ~10ms, preventing SocketTimeoutException; run periodic tick here too.
                if (nowMicros - lastTickMicros >= TICK_INTERVAL_MICROS ||
                    nowMicros >= reassembler.nextReorderCheckMicros
                ) {
                    lastTickMicros = nowMicros
                    handleReassemblerTick(nowMicros)
                    quiet?.tick(nowMicros, feedbackRttMs)
                }
                if (nowMicros - lastReportMicros >= 10_000_000L) {
                    lastReportMicros = nowMicros
                    Log.i(TAG, reassembler.takeRepairReport())
                    if (quiet != null) Log.i(TAG, "Test30 stills=${quiet.full} bands=${quiet.passes} " +
                        "complete=${quiet.complete} parity=${quiet.restored} repairs=${quiet.repairs}")
                }
            } catch (_: java.net.SocketTimeoutException) {
                if (!isActive || sock.isClosed || transportGen.get() != gen) break
                val nowMicros = System.nanoTime() / 1000L
                lastTickMicros = nowMicros
                handleReassemblerTick(nowMicros)
                quiet?.tick(nowMicros, feedbackRttMs)
                feedback?.poll(nowMicros, feedbackRttMs)
            } catch (_: Exception) {
                if (sock.isClosed || transportGen.get() != gen) break
            }
        }
    }

    private fun handleDatagram(plain: ByteArray, length: Int, nowMicros: Long, feedback: VideoReceiveFeedback?) {
        when (plain[1]) {
            SUB_VIDEO_CHUNK, SUB_VIDEO_PARITY -> handleVideoChunk(plain, length, nowMicros, feedback)
            SUB_AUDIO -> handleAudioDatagram(plain, length)
            SUB_HOST_HELLO -> {
                if (length >= 10) {
                    val prevStamp = lastHostStampNs
                    val stamp = YoseiWire.getBigEndianLong(plain, 2)
                    lastHostStampNs = stamp
                    val nowNs = System.nanoTime()
                    if (useDownlinkProof && stamp != 0L &&
                        (prevStamp == 0L || nowNs - lastAckSentNs >= 250_000_000L)
                    ) {
                        // Echo host monotonic stamp promptly so Mac keeps UDP downlink confirmed
                        lastAckSentNs = nowNs
                        sendDownlinkProofAck(stamp, lastKeyframePtsMicros)
                    }
                }
            }
            SUB_HELLO -> { /* host echoed 0x56 0x03 token keepalive */ }
        }
    }

    private fun triggerKeyframeRecovery(signalMicros: Long) {
        val nowNs = System.nanoTime()
        val remainingNs = KEYFRAME_COOLDOWN_MICROS * 1000L - (nowNs - lastKeyframeAskNs)
        // A suppressed request is not an in-flight keyframe. Revisit the same
        // gap on the receive loop when the limiter opens, without a timer job.
        val ask = askForKey
        val loss = reassembler.lossTagFor(signalMicros) ?: return
        val write = KeyframeWrite(signalMicros)
        val queued = remainingNs <= 0 && ask?.invoke(loss, write::flushed) == true
        if (queued) lastKeyframeAskNs = nowNs
        val delayUs = when {
            queued -> 0L
            remainingNs > 0 -> (remainingNs + 999L) / 1000L
            else -> 200_000L // shared decoder/transport request gate
        }
        reassembler.onKeyframeAttempt(signalMicros, delayUs, write)
        Log.i(TAG, "UDP video frame gap/loss detected: keyframe queued=$queued deferredMs=${delayUs / 1000} udpLoss=$loss")
    }

    private fun handleReassemblerTick(nowMicros: Long) {
        val tick = reassembler.onTick(nowMicros)
        for (req in tick.nacks) {
            sendNack(req.frameId, req.missing)
        }
        if (tick.needKeyframe) {
            triggerKeyframeRecovery(nowMicros)
        }
    }

    private fun handleVideoChunk(plain: ByteArray, length: Int, nowMicros: Long, feedback: VideoReceiveFeedback?) {
        when (val result = reassembler.onChunk(plain, length, nowMicros, feedback)) {
            is VideoFrameReassembler.Result.Complete -> {
                for (req in result.extraNacks) {
                    sendNack(req.frameId, req.missing)
                }
                // Keep SPS/PPS bound to the frame until it passes the TCP/UDP
                // ordering check. A late UDP probe must never reconfigure HEVC.
                deliverCompletedVideoFrame(result.frameId, result.chunkCount, result.frame)
                for (extra in result.additionalFrames) {
                    deliverCompletedVideoFrame(extra.frameId, extra.chunkCount, extra.frame)
                }
            }
            is VideoFrameReassembler.Result.Incomplete -> {
                // Do NOT apply inlineParamSets before the keyframe finishes assembling:
                // applying new-resolution SPS/PPS while an older-resolution frame is still in flight
                // causes MediaCodec resolution mismatches and visual corruption.
                for (req in result.extraNacks) {
                    sendNack(req.frameId, req.missing)
                }
                if (result.needKeyframe) {
                    triggerKeyframeRecovery(nowMicros)
                }
            }
            VideoFrameReassembler.Result.Ignored -> Unit
        }
    }

    private fun deliverCompletedVideoFrame(
        frameId: Int,
        chunkCount: Int,
        frame: YoseiWire.DecodedVideoFrame
    ) {
        if (frame.keyframe) {
            lastKeyframePtsMicros = frame.ptsMicros
            if (useDownlinkProof) {
                sendDownlinkProofAck(lastHostStampNs, frame.ptsMicros)
            }
        }
        val assembledCount = ++udpVideoFramesAssembled
        if (assembledCount == 1L) {
            Log.i(TAG, "First UDP HEVC frame assembled! id=$frameId chunks=$chunkCount bytes=${frame.hvccData.size} key=${frame.keyframe}")
        }
        onVideoFrame(frame)
    }

    private fun handleAudioDatagram(plain: ByteArray, length: Int) {
        // Real Mac Yosei Datagrams.swift format:
        // [0x56, 0x04, newestSeq: BE uint32, count: uint8, count * (ptsMicros: BE uint64, len: BE uint16, opusBytes)]
        if (length < 7) return
        val newestSeq = YoseiWire.getBigEndianInt(plain, 2)
        val count = plain[6].toInt() and 0xff
        if (count <= 0) return
        val firstSeq = newestSeq - count + 1
        var off = 7
        for (i in 0 until count) {
            if (off + 10 > length) break
            val pts = YoseiWire.getBigEndianLong(plain, off)
            val len = ((plain[off + 8].toInt() and 0xff) shl 8) or (plain[off + 9].toInt() and 0xff)
            off += 10
            if (off + len > length) break
            val seq = firstSeq + i
            if (!hasAudioSeq || (seq - lastAudioSeq) > 0) {
                hasAudioSeq = true
                lastAudioSeq = seq
                val cnt = ++udpAudioPacketsDelivered
                if (cnt == 1L) {
                    Log.i(TAG, "First UDP Opus audio packet decoded! seq=$seq len=$len")
                }
                onAudioPacket(YoseiWire.DecodedAudioPacket(pts, plain.copyOfRange(off, off + len)))
            }
            off += len
        }
    }

    companion object {
        private const val TAG = "YoseiUdpTransport"
        private const val OUTBOUND_QUEUE_CAPACITY = 256
        private const val MAX_INPUT_DATAGRAM_BYTES = 4095
        private const val TICK_INTERVAL_MICROS = 15_000L
        private const val IDLE_POLL_MS = 25
        internal const val KEYFRAME_COOLDOWN_MICROS = 250_000L
        internal const val MAX_NACK_CHUNKS = 64
        private val POISON_PILL = Outbound(ByteArray(0))
        const val DEFAULT_UDP_PORT = 7703
        const val MAGIC_V: Byte = 0x56 // 'V'
        const val SUB_VIDEO_CHUNK: Byte = 0x01
        const val SUB_NACK: Byte = 0x02
        const val SUB_HELLO: Byte = 0x03
        const val SUB_AUDIO: Byte = 0x04
        const val SUB_PAD: Byte = 0x05
        const val SUB_ACK: Byte = 0x06
        const val SUB_HOST_HELLO: Byte = 0x07
        const val SUB_VIDEO_PARITY: Byte = 0x08
        const val SUB_INPUT: Byte = 0x09
        const val SUB_SECOND_ROAD: Byte = 0x0a

        internal fun encodeGamepadRecord(
            buttons: Int,
            leftX: Float,
            leftY: Float,
            rightX: Float,
            rightY: Float,
            leftTrigger: Float,
            rightTrigger: Float
        ): ByteArray {
            val out = ByteArray(16)
            putBigEndianShort(out, 0, floatAxisToSignedShort(leftX))
            putBigEndianShort(out, 2, floatAxisToSignedShort(leftY))
            putBigEndianShort(out, 4, floatAxisToSignedShort(rightX))
            putBigEndianShort(out, 6, floatAxisToSignedShort(rightY))
            putBigEndianShort(out, 8, floatTriggerToUnsignedShort(leftTrigger))
            putBigEndianShort(out, 10, floatTriggerToUnsignedShort(rightTrigger))
            YoseiWire.putBigEndianInt(out, 12, buttons)
            return out
        }

        private fun floatAxisToSignedShort(v: Float): Int {
            val clamped = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f
            return (clamped * 32767f).toInt().coerceIn(-32767, 32767)
        }

        private fun floatTriggerToUnsignedShort(v: Float): Int {
            val clamped = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
            return (clamped * 65535f).toInt().coerceIn(0, 65535)
        }

        private fun putBigEndianShort(dst: ByteArray, offset: Int, v: Int) {
            dst[offset] = (v ushr 8).toByte()
            dst[offset + 1] = v.toByte()
        }
    }
}

internal enum class RecoveryRoad { LEGACY, LOCAL, TAILSCALE }

/**
 * Pure JVM-testable HEVC UDP chunk reassembler with:
 * - Strict HEVC reference-frame continuity: NEVER delivers a P-frame across a missing predecessor
 *   (holds ahead-of-order completed frames while waiting briefly for NACK repair, and triggers
 *   fast keyframe recovery instead of feeding broken inter-frames into MediaCodec!)
 * - Allow brief reordering before requesting missing chunks, even when the last chunk arrived first.
 * - Automatic recovery if host resets frameId sequence on a new keyframe (e.g. resolution/canvas change)
 * - Bounded in-flight assembly slot table (zero boxing / zero ConcurrentHashMap churn)
 * - Single-copy contiguous fast path for in-order chunk arrival
 */
internal class VideoFrameReassembler(
    private val maxInFlightAssemblies: Int = 24,
    private val road: () -> RecoveryRoad = { RecoveryRoad.LEGACY },
    private val traceRecovery: ((String) -> Unit)? = null
) {
    data class NackRequest(
        val frameId: Int,
        val missing: List<Int>
    )

    data class ReadyFrame(
        val frameId: Int,
        val chunkCount: Int,
        val paramSets: List<ByteArray>,
        val frame: YoseiWire.DecodedVideoFrame
    )

    data class TickResult(
        val nacks: List<NackRequest>,
        val needKeyframe: Boolean
    )

    sealed class Result {
        data object Ignored : Result()
        data class Incomplete(
            val frameId: Int,
            val inlineParamSets: List<ByteArray>,
            val extraNacks: List<NackRequest> = emptyList(),
            val needKeyframe: Boolean = false
        ) : Result()
        data class Complete(
            val frameId: Int,
            val chunkCount: Int,
            val firstArrivalMicros: Long,
            val inlineParamSets: List<ByteArray>,
            val frame: YoseiWire.DecodedVideoFrame,
            val additionalFrames: List<ReadyFrame> = emptyList(),
            val extraNacks: List<NackRequest> = emptyList()
        ) : Result()
    }

    private class FrameAssembly(
        val frameId: Int,
        val chunkCount: Int,
        val flags: Int,
        val ptsMicros: Long,
        val sendMicros: Long,
        val firstArrivalMicros: Long
    ) : VideoParity.Parts {
        var lastArrivalMicros: Long = firstArrivalMicros
        var receivedCount = 0
        var highestReceivedChunkIdx = -1
        var nackCount = 0
        var lastNackMicros = 0L
        var firstBlockingRepairUntilMicros = Long.MIN_VALUE
        var deferUntilMicros = 0L
        // Freeze the upper bound of observed holes while a large key is
        // flowing. Newly exposed holes get their own reorder grace.
        var interiorEnd = 0
        var interiorDue = Long.MAX_VALUE

        fun trackHoles(nowUs: Long) {
            if (receivedCount == highestReceivedChunkIdx + 1) {
                interiorEnd = 0
                interiorDue = Long.MAX_VALUE
            } else if (interiorEnd == 0) {
                interiorEnd = highestReceivedChunkIdx + 1
                interiorDue = nowUs + PROACTIVE_NACK_GRACE_MICROS
            }
        }

        private var lastRequested: List<Int>? = null
        private var pendingPieces = 0
        val keyBatchComplete: Boolean get() = isKeyframe && nackCount > 0 && pendingPieces == 0
        var unanswered = 0
            private set
        var inlineParamSets: List<ByteArray> = emptyList()
        var formatChangeWindow: RepairWindow? = null
        var completedFrame: YoseiWire.DecodedVideoFrame? = null

        val isKeyframe: Boolean get() = (flags and 0x01) != 0
        val isCompleted: Boolean get() = completedFrame != null
        val isCalmLane: Boolean get() = frameId < 0
        // Large pictures can need several successful batches. Keep both the failure
        // limit and an absolute ceiling even when only one chunk trickles in per batch.
        val exhausted: Boolean get() = if (isKeyframe) {
            unanswered >= MAX_NACKS_PER_KEYFRAME || nackCount >= 16
        } else {
            unanswered >= MAX_NACKS_PER_FRAME || nackCount >= 6
        }

        fun noteRequest(nowMicros: Long, indices: List<Int>) {
            nackCount++
            unanswered++
            lastNackMicros = nowMicros
            lastRequested = indices
            pendingPieces = if (isKeyframe) indices.size else 1
        }

        fun noteProgress(index: Int) {
            val indices = lastRequested ?: return
            if (indices.binarySearch(index) >= 0) {
                unanswered = 0
                // addChunk filters duplicates. Only a fully returned keyframe batch
                // permits an earlier request for a different set of pieces.
                if (--pendingPieces == 0) lastRequested = null
            }
        }

        // In-order contiguous fast path (zero per-chunk array allocations & zero assembly copy!)
        var outOfOrderMode = false
        var inOrderExpected = 0
        var inOrderWritePos = 0
        var inOrderBuf: ByteArray? = null

        // Out-of-order fallback (allocated lazily only when a packet arrives out of order)
        var inOrderPrefix: ByteArray? = null
        var inOrderPrefixCount = 0
        var oooChunks: Array<ByteArray?>? = null
        var oooTotalBytes = 0

        // The fast path strips inline parameters and stores a contiguous prefix.
        // Keep only its boundaries and the exact bytes stripped from chunk zero.
        private val prefixEnds = IntArray(chunkCount)
        private var inlineHeader: ByteArray? = null
        private var firstFlags: Int? = null
        private var consistent = true
        var parity: VideoParity? = null
        var restored = false

        fun recordHeader(packet: ByteArray, index: Int, start: Int, size: Int, sent: Long) {
            val bits = packet[10].toInt() and 0xff
            if (sent != sendMicros || (bits and 2.inv()) != (flags and 2.inv()) ||
                (bits and 2 != 0 && (index != 0 || start == 27)) ||
                size + start - 27 !in 1..VideoParity.MAX_BODY) {
                consistent = false
                parity = null
            }
            if (index == 0 && consistent) {
                firstFlags = bits
                if (start > 27) inlineHeader = packet.copyOfRange(27, start)
            }
        }

        fun matches(p: VideoParity): Boolean =
            consistent && p.id == frameId && p.count == chunkCount && p.pts == ptsMicros &&
                p.sent == sendMicros && (p.firstFlags and 2.inv()) == (flags and 2.inv()) &&
                (firstFlags == null || p.firstFlags == firstFlags)

        override fun present(index: Int): Boolean =
            index < inOrderExpected || oooChunks?.get(index) != null

        override fun xorInto(index: Int, dest: ByteArray, offset: Int): Int {
            val src: ByteArray
            val from: Int
            val end: Int
            if (index < inOrderExpected) {
                src = inOrderBuf ?: inOrderPrefix ?: return -1
                from = if (index == 0) 0 else prefixEnds[index - 1]
                end = prefixEnds[index]
            } else {
                src = oooChunks?.get(index) ?: return -1
                from = 0
                end = src.size
            }
            val extra = if (index == 0) inlineHeader else null
            val len = end - from + (extra?.size ?: 0)
            if (offset + len > dest.size) return -1
            var pos = offset
            if (extra != null) for (b in extra) {
                dest[pos] = (dest[pos].toInt() xor b.toInt()).toByte()
                pos++
            }
            for (i in from until end) {
                dest[pos] = (dest[pos].toInt() xor src[i].toInt()).toByte()
                pos++
            }
            return len
        }

        fun addChunk(chunkIdx: Int, src: ByteArray, srcOffset: Int, srcLen: Int, nowMicros: Long): Boolean {
            if (completedFrame != null) return false
            if (!outOfOrderMode) {
                if (chunkIdx < inOrderExpected) return false
                if (chunkIdx == inOrderExpected) {
                    var buf = inOrderBuf
                    if (buf == null) {
                        val estTotal = maxOf(srcLen * chunkCount, srcLen)
                        buf = ByteArray(estTotal)
                        inOrderBuf = buf
                    } else if (inOrderWritePos + srcLen > buf.size) {
                        val nextCap = maxOf(buf.size * 2, inOrderWritePos + srcLen)
                        buf = buf.copyOf(nextCap)
                        inOrderBuf = buf
                    }
                    System.arraycopy(src, srcOffset, buf, inOrderWritePos, srcLen)
                    inOrderWritePos += srcLen
                    prefixEnds[chunkIdx] = inOrderWritePos
                    inOrderExpected++
                    receivedCount++
                    if (chunkIdx > highestReceivedChunkIdx) highestReceivedChunkIdx = chunkIdx
                    lastArrivalMicros = nowMicros
                    return true
                }
                // Transition to out-of-order mode while preserving any contiguous prefix
                outOfOrderMode = true
                if (inOrderExpected > 0) {
                    inOrderPrefix = if (inOrderWritePos > 0) inOrderBuf!!.copyOf(inOrderWritePos) else ByteArray(0)
                    inOrderPrefixCount = inOrderExpected
                }
                inOrderBuf = null
                oooChunks = arrayOfNulls(chunkCount)
            }

            if (chunkIdx < inOrderPrefixCount) return false
            val chunks = oooChunks!!
            if (chunks[chunkIdx] != null) return false
            val copy = ByteArray(srcLen)
            System.arraycopy(src, srcOffset, copy, 0, srcLen)
            chunks[chunkIdx] = copy
            oooTotalBytes += srcLen
            receivedCount++
            if (chunkIdx > highestReceivedChunkIdx) highestReceivedChunkIdx = chunkIdx
            lastArrivalMicros = nowMicros
            return true
        }

        fun buildFrameBytes(): ByteArray {
            if (!outOfOrderMode) {
                val buf = inOrderBuf ?: return ByteArray(0)
                return if (inOrderWritePos == buf.size) buf else buf.copyOf(inOrderWritePos)
            }
            val prefix = inOrderPrefix
            val prefixLen = prefix?.size ?: 0
            val out = ByteArray(prefixLen + oooTotalBytes)
            var pos = 0
            if (prefix != null && prefixLen > 0) {
                System.arraycopy(prefix, 0, out, 0, prefixLen)
                pos = prefixLen
            }
            val chunks = oooChunks!!
            for (i in inOrderPrefixCount until chunkCount) {
                val c = chunks[i]
                if (c != null) {
                    System.arraycopy(c, 0, out, pos, c.size)
                    pos += c.size
                }
            }
            return out
        }

        fun finalizeFrame(): YoseiWire.DecodedVideoFrame {
            val f = YoseiWire.DecodedVideoFrame(
                keyframe = isKeyframe,
                still = (flags and 0x04) != 0,
                ptsMicros = ptsMicros,
                sendMicros = sendMicros,
                hvccData = buildFrameBytes(),
                paramSets = inlineParamSets
            )
            completedFrame = f
            parity = null
            inlineHeader = null
            inOrderBuf = null
            inOrderPrefix = null
            oooChunks = null
            return f
        }

        /**
         * Collects missing chunk indices. When [includeTail] is false, only interior holes
         * strictly below [highestReceivedChunkIdx] are reported so chunks still being paced
         * by Mac's VideoDatagramSender are NEVER prematurely NACKed. When [includeTail] is true,
         * tail chunks beyond [highestReceivedChunkIdx] are capped to [maxTailCount] so a brief
         * Wi-Fi jitter pause on a 250-chunk Retina still/keyframe never blasts a 200-chunk NACK bomb.
         */
        fun collectMissingIndices(
            includeTail: Boolean = true,
            maxTailCount: Int = Int.MAX_VALUE,
            observedEnd: Int = chunkCount
        ): List<Int> {
            val tailEnd = if (includeTail) {
                if (maxTailCount == Int.MAX_VALUE) {
                    chunkCount
                } else {
                    val base = (highestReceivedChunkIdx + 1).coerceAtLeast(0)
                    (base.toLong() + maxTailCount.toLong()).coerceAtMost(chunkCount.toLong()).toInt()
                }
            } else {
                minOf(highestReceivedChunkIdx + 1, chunkCount, observedEnd)
            }
            if (!outOfOrderMode) {
                if (inOrderExpected >= tailEnd) return emptyList()
                val end = minOf(tailEnd, inOrderExpected + YoseiUdpTransport.MAX_NACK_CHUNKS)
                val missing = ArrayList<Int>(end - inOrderExpected)
                for (i in inOrderExpected until end) missing.add(i)
                return missing
            }
            if (inOrderPrefixCount >= tailEnd) return emptyList()
            val missing = ArrayList<Int>((tailEnd - receivedCount).coerceIn(1, YoseiUdpTransport.MAX_NACK_CHUNKS))
            val chunks = oooChunks!!
            for (i in inOrderPrefixCount until tailEnd) {
                if (chunks[i] == null) {
                    missing.add(i)
                    if (missing.size == YoseiUdpTransport.MAX_NACK_CHUNKS) break
                }
            }
            return missing
        }

        fun remainingTailChunks(): Int = (chunkCount - 1 - highestReceivedChunkIdx).coerceAtLeast(0)
    }

    private val slotIds = IntArray(maxInFlightAssemblies)
    private val slotUsed = BooleanArray(maxInFlightAssemblies)
    private val slotAssemblies = arrayOfNulls<FrameAssembly>(maxInFlightAssemblies)
    private var activeCount = 0
    private var hasDeliveredFrame = false
    private var highestDeliveredFrameId = 0
    private var newestSendMicros = 0L
    private var awaitingKeyframe = false
    private var gapStartMicros = 0L
    private var lastKeyframeSignalMicros = 0L
    private var gapRoad = RecoveryRoad.LEGACY
    @Volatile private var fingerMotionUs = Long.MIN_VALUE
    private var flowingRepairs = 0
    private var fastGaps = 0
    private var headProbeId = -1
    private var headProbes = 0
    private var headReturns = 0
    private var earlyKeyTails = 0

    fun noteFingerMotion(nowUs: Long) {
        fingerMotionUs = nowUs
    }

    // Only the first accepted request for a confirmed main-lane UDP gap.
    // A retry stays generic if the Mac no longer considers that lane live.
    @Synchronized
    fun lossTagFor(signalUs: Long): Boolean? {
        if (!awaitingKeyframe || signalQueued || signalUs != lastKeyframeSignalMicros) return null
        return gapRoad != RecoveryRoad.LEGACY && gapRoad == road() && recoveryRequests == 0
    }

    private var keyframeRetryMicros = KEYFRAME_RETRY_MICROS
    @Volatile private var swipeUntilUs = Long.MIN_VALUE
    private var transitionStartUs = Long.MIN_VALUE
    private var lastHeldSignalUs = Long.MIN_VALUE
    private var transitionHolds = 0
    private var transitionBatches = 0
    private var transitionKeys = 0
    private var gapProfileHz: Int? = null
    private var signalQueued = false
    private var recoveryRequests = 0
    private var firstPieceWait: FirstPieceWait? = null
    private var measuredRttMs = 0
    private var advancedRetries = 0
    private var lateReferences = 0
    private var lateUntilUs = 0L
    private var lateLastId = -1
    private var recoveryStartMicros: Long? = null
    private var longestRecoveryMicros = 0L
    private var longestRecoveryFirstPieceMicros = 0L
    private var longestRecoveryRequests = 0
    private var earlyKeyBatches = 0
    @Volatile var nextReorderCheckMicros = Long.MAX_VALUE
        private set
    // Queued NACKs keep the old window across resets so a late send cannot arm a new session.
    class RepairWindow(val hz: Int) {
        // Only remember an SPS that came with a complete main-lane IDR.
        var deliveredSps: ByteArray? = null
        @Volatile var lastRepairMicros: Long? = null
            private set
        var lastGapMicros: Long? = null

        fun noteSent(nowMicros: Long) {
            lastRepairMicros = nowMicros
        }
    }

    @Volatile var repairWindow: RepairWindow? = null
        private set

    @Synchronized
    fun setRecoveryHz(hz: Int?) {
        require(hz == null || hz == 60 || hz == 120)
        if (hz == repairWindow?.hz) return
        clearParity()
        invalidateFirstPieceWait()
        repairWindow = hz?.let { RepairWindow(it) }
        endVideoTransition()
        gapProfileHz = null
        swipeUntilUs = Long.MIN_VALUE
        nextReorderCheckMicros = Long.MAX_VALUE
        for (asm in slotAssemblies) {
            if (asm != null && !asm.isCompleted) scheduleReorderCheck(asm)
        }
    }

    @Synchronized
    fun clearLastRepair() {
        repairWindow?.let { repairWindow = RepairWindow(it.hz) }
    }

    @Synchronized
    fun resetRecoveryEvidence() {
        clearParity()
        invalidateFirstPieceWait()
        clearLastRepair()
        endVideoTransition()
        gapProfileHz = null
        swipeUntilUs = Long.MIN_VALUE
    }

    @Synchronized
    fun recoveryEvidence(): Long? {
        val w = repairWindow ?: return null
        if (awaitingKeyframe) return null
        val nack = w.lastRepairMicros ?: return w.lastGapMicros
        return maxOf(nack, w.lastGapMicros ?: nack)
    }

    // The receiver checks the deadline against its existing monotonic clock.
    // No reporting job and no gesture-dependent messages on the control stream.
    @Synchronized
    fun noteSwipe(phase: String, nowUs: Long) {
        if (repairWindow == null) return
        when (phase) {
            "begin", "change" -> swipeUntilUs = nowUs + 2_000_000L
            "end" -> if (swiping(nowUs)) swipeUntilUs = nowUs + 2_000_000L
            "cancel" -> if (swiping(nowUs)) swipeUntilUs = nowUs + 500_000L
        }
    }

    fun swiping(nowUs: Long) = nowUs < swipeUntilUs

    @Synchronized
    fun beginVideoTransition(nowUs: Long) {
        if (repairWindow == null || inTransition(nowUs)) return
        invalidateFirstPieceWait()
        transitionStartUs = nowUs
        lastHeldSignalUs = Long.MIN_VALUE
    }

    @Synchronized
    fun endVideoTransition() {
        transitionStartUs = Long.MIN_VALUE
        lastHeldSignalUs = Long.MIN_VALUE
    }

    private fun inTransition(nowUs: Long) = transitionStartUs != Long.MIN_VALUE &&
        nowUs - transitionStartUs in 0L until TRANSITION_MICROS

    private fun List<ByteArray>.hevcSps(): ByteArray? = firstOrNull {
        it.size in 3..4096 && (it[0].toInt() and 0x7e) == 0x42
    }

    private fun largeTransitionKey(asm: FrameAssembly, nowUs: Long): Boolean {
        if (!asm.isKeyframe || asm.isCalmLane || asm.chunkCount <= LARGE_FRAME_CHUNK_THRESHOLD ||
            swiping(nowUs)
        ) return false
        if (asm.firstArrivalMicros >= transitionStartUs && inTransition(nowUs)) return true
        // The decoder reports a spontaneous resize only after the first IDR is
        // complete. An inline SPS change protects that picture alone, even if
        // chunk zero arrived out of order. Never feed partial sets to the codec.
        return asm.formatChangeWindow != null && asm.formatChangeWindow === repairWindow &&
            nowUs - asm.firstArrivalMicros in 0L until TRANSITION_KEY_LIFETIME_MICROS
    }

    private fun progressingTransitionKey(asm: FrameAssembly, nowUs: Long) =
        largeTransitionKey(asm, nowUs) && !asm.exhausted && asm.receivedCount >= 2 &&
            nowUs - asm.lastArrivalMicros < MAX_KEYFRAME_STALL_MICROS &&
            nowUs - asm.firstArrivalMicros < TRANSITION_KEY_LIFETIME_MICROS

    // Only a queued request in this transition may get extra time. The initial
    // request, a deferred attempt and a stalled picture retain their usual deadlines.
    private fun retryKeyframeDue(nowUs: Long): Boolean {
        val elapsed = nowUs - lastKeyframeSignalMicros
        if (elapsed < retryDelay(nowUs) || hasActiveInFlightKeyframe(nowUs)) return false
        if (!signalQueued || swiping(nowUs)) return true
        val key = findNewestInFlightKeyframeId()?.let { findSlotAssembly(it) }
        val hold = if (key == null) {
            if (!inTransition(nowUs) || lastKeyframeSignalMicros < transitionStartUs) return true
            // Repeated IDRs are large. Back off only when no piece of one
            // has appeared, and keep a finite retry if the request was lost.
            elapsed < when (recoveryRequests) {
                1 -> 550_000L
                2 -> 850_000L
                else -> 1_100_000L
            }
        } else progressingTransitionKey(key, nowUs)
        if (hold && lastHeldSignalUs != lastKeyframeSignalMicros) {
            lastHeldSignalUs = lastKeyframeSignalMicros
            transitionHolds++
        }
        return !hold
    }

    private fun retryDelay(nowUs: Long): Long {
        if (!signalQueued) return keyframeRetryMicros
        if (gapRoad == RecoveryRoad.TAILSCALE && road() == gapRoad) {
            val wait = firstPieceWait
            // Mac 3500 coalesces early requests. Only advance the first
            // ordinary retry on evidence of fresh motion and no IDR pieces.
            if (recoveryRequests == 1 && wait != null && wait.canAdvance(nowUs) &&
                gapProfileHz != null && gapProfileHz == repairWindow?.hz &&
                !inTransition(nowUs) && findNewestInFlightKeyframeId() == null
            ) return 0L
            return wait?.nextDelayUs(lastKeyframeSignalMicros) ?: FirstPieceWait.INTERVAL_US
        }
        if (recoveryRequests > 2) return KEYFRAME_RETRY_MICROS
        // Leave time for several round trips plus encoder work. On long paths
        // retain the ordinary 350 / 700 ms spacing, even during a swipe.
        val first = if (swiping(nowUs)) {
            (4 * retryMicros).coerceIn(YoseiUdpTransport.KEYFRAME_COOLDOWN_MICROS, FIRST_KEYFRAME_RETRY_MICROS)
        } else FIRST_KEYFRAME_RETRY_MICROS
        return if (recoveryRequests == 1) first else minOf(first * 2, KEYFRAME_RETRY_MICROS)
    }

    private fun noteKeyframeRequest(nowMicros: Long) {
        clearLastRepair()
        if (recoveryStartMicros == null) {
            recoveryStartMicros = nowMicros
            gapRoad = if (hasDeliveredFrame) road() else RecoveryRoad.LEGACY
            gapProfileHz = if (hasDeliveredFrame) repairWindow?.hz else null
        }
        lastKeyframeSignalMicros = nowMicros
        signalQueued = false
        keyframeRetryMicros = KEYFRAME_RETRY_MICROS
    }

    /** Only queued requests count towards backoff. Active keyframes still suppress all re-asks. */
    @JvmOverloads
    @Synchronized
    fun onKeyframeAttempt(signalMicros: Long, deferredMicros: Long, write: KeyframeWrite? = null) {
        if (!awaitingKeyframe || lastKeyframeSignalMicros != signalMicros || signalQueued) return
        if (deferredMicros > 0L) {
            val wait = firstPieceWait
            if (recoveryRequests == 1 && gapRoad == road() && wait?.canAdvance(signalMicros) == true) {
                // The optional attempt lost the shared gate or a full FIFO.
                // Keep the original queued request and its original deadline.
                wait.invalidate()
                signalQueued = true
                lastKeyframeSignalMicros = wait.firstSignalUs
                return
            }
            keyframeRetryMicros = deferredMicros.coerceIn(TICK_INTERVAL, KEYFRAME_RETRY_MICROS)
        } else {
            signalQueued = true
            if (gapRoad == RecoveryRoad.TAILSCALE && gapRoad == road()) {
                val wait = firstPieceWait
                if (recoveryRequests == 0 && write != null && write.signalUs == signalMicros) {
                    firstPieceWait = FirstPieceWait(recoveryStartMicros ?: signalMicros,
                        newestSendMicros, write, measuredRttMs).also {
                        if (inTransition(signalMicros) || findNewestInFlightKeyframeId() != null) it.invalidate()
                    }
                } else if (recoveryRequests == 1 && wait != null && wait.canAdvance(signalMicros)) {
                    wait.markAdvanced()
                    advancedRetries++
                }
            }
            recoveryRequests++
        }
    }

    private fun finishRecovery(
        nowMicros: Long, frame: YoseiWire.DecodedVideoFrame? = null, assembly: FrameAssembly? = null,
        completedId: Int = assembly?.frameId ?: -1
    ) {
        // A stream reset can abandon a gap without delivering a complete IDR.
        if (frame != null) recoveryStartMicros?.let { start ->
            // Only a complete main-lane IDR after a queued gap request. A
            // profile change, transport reset or encoder reset cancels this.
            val window = repairWindow
            if (window != null && gapProfileHz == window.hz && recoveryRequests > 0) {
                window.lastGapMicros = nowMicros
            }
            val first = ((assembly?.firstArrivalMicros ?: nowMicros) - start).coerceAtLeast(0L)
            if (gapRoad != RecoveryRoad.LEGACY) {
                frame.udpRecoveredUs = nowMicros
                val wait = firstPieceWait
                if (wait != null) traceRecovery?.invoke("UDP first piece sample=$nowMicros " +
                    wait.summary(completedId, frame.sendMicros))
                traceRecovery?.invoke("UDP recovered road=$gapRoad queued=$recoveryRequests " +
                    "firstMs=${first / 1000L} assembleMs=${(nowMicros - start - first) / 1000L} " +
                    "totalMs=${(nowMicros - start) / 1000L} sample=$nowMicros " +
                    "keyChunks=${assembly?.chunkCount ?: 1} keyNacks=${assembly?.nackCount ?: 0}")
            }
            if (nowMicros - start > longestRecoveryMicros) {
                longestRecoveryMicros = nowMicros - start
                longestRecoveryFirstPieceMicros = first
                longestRecoveryRequests = recoveryRequests
            }
        }
        gapProfileHz = null
        recoveryStartMicros = null
        signalQueued = false
        recoveryRequests = 0
        firstPieceWait = null
        lateUntilUs = 0L
        lateLastId = -1
        awaitingKeyframe = false
        gapRoad = RecoveryRoad.LEGACY
        lastKeyframeSignalMicros = 0L
        keyframeRetryMicros = KEYFRAME_RETRY_MICROS
    }

    private var retryMicros = MIN_NACK_RETRY_MICROS
    // Allow parity to overtake data for one picture without allocating a
    // reassembly slot, advancing the sequence or starting a repair timer.
    private var earlyParity: VideoParity? = null
    private var parityReceived = 0
    private var parityRestored = 0

    private fun clearParity() {
        earlyParity = null
        for (asm in slotAssemblies) asm?.parity = null
    }

    private var reorderedFrames = 0
    private var repairRequests = 0
    private var requestedChunks = 0
    private var retries = 0
    private var deferred = 0
    private var limited = 0
    private val repairBudget = VideoRepairBudget()

    // At 120 fps, a 90 ms round trip can put eleven dependent frames ahead of the repair.
    private fun reorderFrames(): Int =
        (2 + (retryMicros + 8_332L) / 8_333L).toInt().coerceIn(8, 16)
            .coerceAtMost(maxInFlightAssemblies - 1)

    // Control RTT is a hint. Never delay the first request on a slow link.
    @Synchronized
    fun updateRoundTripTime(rttMs: Int) {
        measuredRttMs = rttMs
        retryMicros = (rttMs.toLong() * 1000L + RETRY_MARGIN_US)
            .coerceIn(MIN_NACK_RETRY_MICROS, MAX_NACK_RETRY_MICROS)
    }

    @Synchronized
    fun takeRepairReport(): String {
        val report = "UDP repair: reorderedWithoutNack=$reorderedFrames requests=$repairRequests " +
            "chunks=$requestedChunks retries=$retries retryMs=${retryMicros / 1000L} " +
            "limited=$limited deferred=$deferred " +
            "maxKeyframeWaitMs=${longestRecoveryMicros / 1000L} " +
            "firstPieceMs=${longestRecoveryFirstPieceMicros / 1000L} " +
            "keyframeQueued=$longestRecoveryRequests earlyKeyBatches=$earlyKeyBatches " +
            "transitionHolds=$transitionHolds transitionBatches=$transitionBatches transitionKeys=$transitionKeys " +
            "flowingRepairs=$flowingRepairs fastGaps=$fastGaps " +
            "headProbes=$headProbes headReturns=$headReturns earlyKeyTails=$earlyKeyTails " +
            "advancedRetries=$advancedRetries lateReferences=$lateReferences " +
            "parityReceived=$parityReceived parityRestored=$parityRestored"
        clearCounters()
        return report
    }

    private fun clearCounters() {
        transitionHolds = 0
        flowingRepairs = 0
        fastGaps = 0
        headProbes = 0
        advancedRetries = 0
        lateReferences = 0
        headReturns = 0
        earlyKeyTails = 0
        transitionBatches = 0
        transitionKeys = 0
        longestRecoveryMicros = 0L
        longestRecoveryFirstPieceMicros = 0L
        longestRecoveryRequests = 0
        earlyKeyBatches = 0
        reorderedFrames = 0
        parityReceived = 0
        parityRestored = 0
        repairRequests = 0
        requestedChunks = 0
        retries = 0
        deferred = 0
        limited = 0
    }

    @Synchronized
    fun reset() {
        clearSlots()
        repairBudget.reset()
        fingerMotionUs = Long.MIN_VALUE
        retryMicros = MIN_NACK_RETRY_MICROS
        measuredRttMs = 0
        clearCounters()
        hasDeliveredFrame = false
        highestDeliveredFrameId = 0
        newestSendMicros = 0L
        recoveryStartMicros = null
        finishRecovery(0L)
        gapStartMicros = 0L
    }

    @Synchronized
    fun activeAssemblyCount(): Int = activeCount

    @Synchronized
    fun isAwaitingKeyframe(): Boolean = awaitingKeyframe

    fun onChunk(plain: ByteArray, nowMicros: Long): Result = onChunk(plain, plain.size, nowMicros)

    @Synchronized
    fun onChunk(
        plain: ByteArray, length: Int, nowMicros: Long, feedback: VideoReceiveFeedback? = null
    ): Result {
        if (length !in 27..plain.size || plain[0] != YoseiUdpTransport.MAGIC_V) return Result.Ignored
        return when (plain[1]) {
            YoseiUdpTransport.SUB_VIDEO_CHUNK -> dataChunk(plain, length, nowMicros, feedback, false)
            YoseiUdpTransport.SUB_VIDEO_PARITY -> parityChunk(plain, length, nowMicros, feedback)
            else -> Result.Ignored
        }
    }

    private fun parityChunk(
        plain: ByteArray, length: Int, nowMicros: Long, feedback: VideoReceiveFeedback?
    ): Result {
        if (!hasDeliveredFrame || road() == RecoveryRoad.LEGACY || !VideoParity.validLength(length)) {
            return Result.Ignored
        }
        parityReceived++
        val id = YoseiWire.getBigEndianInt(plain, 2)
        if (id < 0 || id <= highestDeliveredFrameId || isStale(YoseiWire.getBigEndianLong(plain, 21))) {
            return Result.Ignored
        }
        val asm = findSlotAssembly(id)
        if (asm?.isCompleted == true) return Result.Ignored
        val saved = if (asm != null) asm.parity else earlyParity?.takeIf { it.id == id }
        val parity = saved ?: VideoParity.parse(plain, length) ?: return Result.Ignored
        if (asm != null) {
            if (!asm.matches(parity)) return Result.Ignored
            asm.parity = parity
        } else if (parity.count > 1) {
            earlyParity = parity
        }
        val data = parity.receive(plain, length, asm) ?: return Result.Ignored
        return dataChunk(data, data.size, nowMicros, feedback, true)
    }

    private fun dataChunk(
        plain: ByteArray, length: Int, nowMicros: Long, feedback: VideoReceiveFeedback?, restored: Boolean
    ): Result {
        val frameId = YoseiWire.getBigEndianInt(plain, 2)
        val chunkIdx = ((plain[6].toInt() and 0xff) shl 8) or (plain[7].toInt() and 0xff)
        val chunkCount = ((plain[8].toInt() and 0xff) shl 8) or (plain[9].toInt() and 0xff)
        val flags = plain[10].toInt() and 0xff
        val ptsMicros = YoseiWire.getBigEndianLong(plain, 11)
        val sendMicros = YoseiWire.getBigEndianLong(plain, 19)

        if (chunkCount <= 0 || chunkIdx >= chunkCount || chunkCount > 4096) return Result.Ignored
        // Ignore calm-lane partial band chunks (flags bit 4 = 0x10) so they never corrupt the single HEVC decoder.
        if ((flags and 0x10) != 0) return Result.Ignored
        val isKey = (flags and 0x01) != 0
        val isCalmLane = (frameId and Int.MIN_VALUE) != 0

        // udpStaleDrop: compare stamps from the same Mac, never wall clocks
        // across devices. Do this before a late IDR can look like an encoder
        // restart. Old senders can omit the stamp or reuse it for several frames.
        if (isStale(sendMicros)) return Result.Ignored
        if (!isCalmLane && hasDeliveredFrame) {
            val delta = frameId - highestDeliveredFrameId
            if (delta <= 0) {
                // Allow recovery when Mac restarts its encoder and resets frameId to a low sequence on a keyframe
                val encoderResetDetected = isKey && (highestDeliveredFrameId - frameId) > 8 && frameId in 0..32
                if (encoderResetDetected) {
                    clearSlots()
                    hasDeliveredFrame = false
                    highestDeliveredFrameId = 0
                    finishRecovery(nowMicros)
                    gapStartMicros = 0L
                } else {
                    return Result.Ignored
                }
            }
        }

        // Reused IDs must not mix chunks from two different pictures. A newer
        // keyframe can replace an interrupted picture after encoder restart.
        val existingIndex = findSlotIndex(frameId)
        if (existingIndex >= 0) {
            val existing = slotAssemblies[existingIndex]!!
            if (existing.ptsMicros != ptsMicros || existing.chunkCount != chunkCount || existing.isKeyframe != isKey) {
                if (!isKey || sendMicros <= existing.sendMicros) return Result.Ignored
                removeSlot(existingIndex)
            } else if (existing.isCompleted) {
                return Result.Ignored
            } else if (isStale(existing.sendMicros)) {
                removeSlot(existingIndex)
                return Result.Ignored
            }
        }

        // Parse optional inline HEVC param sets on chunk 0 directly from the input slice
        var payloadStart = 27
        var payloadLen = length - 27
        var extractedParamSets: List<ByteArray> = emptyList()
        if (chunkIdx == 0 && (flags and 0x02) != 0 && payloadLen >= 2) {
            val psLen = ((plain[payloadStart].toInt() and 0xff) shl 8) or (plain[payloadStart + 1].toInt() and 0xff)
            if (psLen > 0 && 2 + psLen <= payloadLen) {
                extractedParamSets = YoseiWire.decodeVideoParamSetsSlice(
                    payload = plain,
                    offset = payloadStart + 2,
                    length = psLen,
                    expectTag = false
                )
                payloadStart += 2 + psLen
                payloadLen = length - payloadStart
            }
        }

        if (restored && (payloadLen == 0 || (flags and 2 != 0 && extractedParamSets.isEmpty()))) {
            return Result.Ignored
        }

        if (!isCalmLane && awaitingKeyframe) {
            if (gapRoad != road()) invalidateFirstPieceWait()
            if (isKey) firstPieceWait?.keyPiece(frameId, chunkIdx, nowMicros)
        }
        val late = !isCalmLane && awaitingKeyframe && lateUntilUs != 0L &&
            acceptLatePiece(frameId, flags, sendMicros, nowMicros)

        // While awaiting a recovery keyframe, drop stale non-keyframes immediately so MediaCodec
        // never receives inter-frames referencing a lost predecessor. If a recovery keyframe K is
        // already in-flight, buffer a bounded window of followers so they drain
        // smoothly right after K completes, and NEVER spam fresh keyframe requests while K is still
        // actively arriving/repairing (which would create a 300KB keyframe congestion storm!).
        if (!isCalmLane && awaitingKeyframe && !isKey && !late) {
            val inFlightKeyId = findNewestInFlightKeyframeId()
            val followsInFlightKey = inFlightKeyId != null &&
                (frameId - inFlightKeyId) in 1..reorderFrames()
            if (!followsInFlightKey) {
                if (chunkIdx == 0 && (flags and 0x04) == 0) {
                    firstPieceWait?.motion(frameId, sendMicros, nowMicros)
                }
                val reAsk = retryKeyframeDue(nowMicros)
                if (reAsk) noteKeyframeRequest(nowMicros)
                return Result.Incomplete(
                    frameId = frameId,
                    inlineParamSets = extractedParamSets,
                    needKeyframe = reAsk
                )
            }
        }

        // Fast path: single-chunk frame that can be delivered immediately (no gap blocking it)
        // Preserve the initial reference if its successor arrives before the last repair.
        val canDeliverNow = isCalmLane || isKey || late || (!awaitingKeyframe && when {
            hasDeliveredFrame -> frameId == highestDeliveredFrameId + 1
            else -> activeCount == 0 || findNewestInFlightKeyframeId() == null
        })
        if (chunkCount == 1 && canDeliverNow) {
            if (restored) parityRestored++
            feedback?.frame(frameId, nowMicros, nowMicros, sendMicros, payloadLen)
            val hvcc = ByteArray(payloadLen)
            System.arraycopy(plain, payloadStart, hvcc, 0, payloadLen)
            val frame = YoseiWire.DecodedVideoFrame(
                keyframe = isKey,
                still = (flags and 0x04) != 0,
                ptsMicros = ptsMicros,
                sendMicros = sendMicros,
                hvccData = hvcc,
                paramSets = extractedParamSets
            )
            if (!isCalmLane) newestSendMicros = maxOf(newestSendMicros, sendMicros)
            if (isCalmLane) {
                return Result.Complete(
                    frameId = frameId,
                    chunkCount = 1,
                    firstArrivalMicros = nowMicros,
                    inlineParamSets = extractedParamSets,
                    frame = frame
                )
            }
            if (isKey) {
                repairWindow?.deliveredSps = extractedParamSets.hevcSps()
                pruneStrictlyOlderThan(frameId)
                finishRecovery(nowMicros, frame, completedId = frameId)
            }
            deliveredMain(frameId, nowMicros)
            val drained = drainConsecutiveReadyFrames()
            refreshGapClock(nowMicros)
            return Result.Complete(
                frameId = frameId,
                chunkCount = 1,
                firstArrivalMicros = nowMicros,
                inlineParamSets = extractedParamSets,
                frame = frame,
                additionalFrames = drained
            )
        }

        // Lookup or allocate slot in bounded primitive table
        val slotIdx = findOrAllocateSlot(frameId, chunkCount, flags, ptsMicros, sendMicros, nowMicros)
        val assembly = slotAssemblies[slotIdx]!!
        if (!assembly.addChunk(chunkIdx, plain, payloadStart, payloadLen, nowMicros)) {
            return Result.Ignored
        }
        assembly.recordHeader(plain, chunkIdx, payloadStart, payloadLen, sendMicros)
        if (restored) {
            parityRestored++
            assembly.restored = true
        }
        assembly.noteProgress(chunkIdx)
        if (isKey && !isCalmLane && awaitingKeyframe && gapRoad != RecoveryRoad.LEGACY) {
            assembly.trackHoles(nowMicros)
        }
        if (extractedParamSets.isNotEmpty()) {
            assembly.inlineParamSets = extractedParamSets
            val window = repairWindow
            val previous = window?.deliveredSps
            if (isKey && !isCalmLane && previous != null && chunkCount > LARGE_FRAME_CHUNK_THRESHOLD) {
                val sps = extractedParamSets.hevcSps()
                if (sps != null && !previous.contentEquals(sps)) assembly.formatChangeWindow = window
            }
        }

        if (!restored && assembly.receivedCount < assembly.chunkCount) {
            val early = earlyParity
            if (early != null && early.id == frameId) {
                earlyParity = null
                if (assembly.matches(early)) assembly.parity = early
            }
            val parity = assembly.parity
            if (parity != null) {
                if (!assembly.matches(parity) || road() == RecoveryRoad.LEGACY) {
                    assembly.parity = null
                } else {
                    // One data packet can unlock only its own stripe. Re-enter
                    // once before generating any NACK, never count a new datagram.
                    val data = parity.afterData(chunkIdx, assembly)
                    if (data != null) {
                        val result = dataChunk(data, data.size, nowMicros, feedback, true)
                        // A malformed rebuilt first part must not swallow the
                        // valid arrival or skip the original repair schedule.
                        if (result !== Result.Ignored) return result
                    }
                }
            }
        }

        if (assembly.receivedCount == assembly.chunkCount) {
            // A complete frame may remain behind a missing predecessor. Reporting
            // here avoids charging that wait to the network or counting it twice.
            feedback?.frame(frameId, assembly.firstArrivalMicros, nowMicros, assembly.sendMicros,
                assembly.inOrderWritePos + assembly.oooTotalBytes)
            if (assembly.outOfOrderMode && assembly.nackCount == 0 && !assembly.restored) reorderedFrames++
            val frameParamSets = assembly.inlineParamSets
            if (isCalmLane) {
                val frame = assembly.finalizeFrame()
                removeSlot(slotIdx)
                return Result.Complete(
                    frameId = frameId,
                    chunkCount = assembly.chunkCount,
                    firstArrivalMicros = assembly.firstArrivalMicros,
                    inlineParamSets = frameParamSets,
                    frame = frame
                )
            }

            if (canDeliverNow) {
                val frame = assembly.finalizeFrame()
                removeSlot(slotIdx)
                newestSendMicros = maxOf(newestSendMicros, frame.sendMicros)
                if (isKey) {
                    repairWindow?.deliveredSps = frameParamSets.hevcSps()
                    pruneStrictlyOlderThan(frameId)
                    if (largeTransitionKey(assembly, nowMicros)) transitionKeys++
                    finishRecovery(nowMicros, frame, assembly)
                } else if (late) {
                    lateReferences++
                    val elapsed = nowMicros - (recoveryStartMicros ?: nowMicros)
                    traceRecovery?.invoke("UDP late reference waitMs=${elapsed / 1_000} " +
                        "followers=${lateLastId - frameId} queued=$recoveryRequests")
                    finishRecovery(nowMicros)
                }
                deliveredMain(frameId, nowMicros)
                val drained = drainConsecutiveReadyFrames()
                refreshGapClock(nowMicros)
                return Result.Complete(
                    frameId = frameId,
                    chunkCount = assembly.chunkCount,
                    firstArrivalMicros = assembly.firstArrivalMicros,
                    inlineParamSets = frameParamSets,
                    frame = frame,
                    additionalFrames = drained
                )
            }

            // Ahead-of-order P-frame completed while predecessor (highestDeliveredFrameId + 1) is still missing:
            // Buffer it so NACK repair can complete the predecessor cleanly, or escalate to keyframe recovery on timeout.
            assembly.finalizeFrame()
            if (!awaitingKeyframe && hasDeliveredFrame) {
                if (gapStartMicros == 0L) gapStartMicros = nowMicros
                if (shouldEscalateToKeyframe(frameId, nowMicros)) {
                    return enterKeyframeRecovery(frameId, extractedParamSets, nowMicros)
                }
            }
            return Result.Incomplete(
                frameId = frameId,
                inlineParamSets = extractedParamSets,
                extraNacks = collectRepairs(nowMicros, frameId)
            )
        }

        scheduleReorderCheck(assembly)

        if (!isCalmLane && !awaitingKeyframe && hasDeliveredFrame && frameId > highestDeliveredFrameId + 1) {
            if (gapStartMicros == 0L) gapStartMicros = nowMicros
            if (!isKey && shouldEscalateToKeyframe(frameId, nowMicros)) {
                return enterKeyframeRecovery(frameId, extractedParamSets, nowMicros)
            }
        }

        return Result.Incomplete(
            frameId = frameId,
            inlineParamSets = extractedParamSets,
            extraNacks = if (isCalmLane || isKey) emptyList() else collectRepairs(nowMicros, frameId)
        )
    }

    private fun deliveredMain(frameId: Int, nowMicros: Long) {
        if ((earlyParity?.id ?: Int.MAX_VALUE) <= frameId) earlyParity = null
        if (headProbeId == frameId) {
            // Includes packets that might have arrived by reordering. The
            // wire does not tell us which copy won.
            headReturns++
            traceRecovery?.invoke("UDP head returned gapMs=${(nowMicros - gapStartMicros) / 1000L}")
        }
        headProbeId = -1
        hasDeliveredFrame = true
        highestDeliveredFrameId = frameId
    }

    // 3500 +69c29c / +69c5f4 increments the main ID by one. +699f78 looks
    // up that ID in the sender's cache, +69a650 checks each requested index.
    // A complete next picture proves a gap. Only index zero is known to
    // exist before we see the missing header. Do this once per gap, within
    // the existing NACK budget and without starting a fresh gap timer.
    private fun probeMissingHead(nowUs: Long): NackRequest? {
        if (!hasDeliveredFrame || awaitingKeyframe || gapStartMicros == 0L || headProbeId >= 0 ||
            highestDeliveredFrameId !in 0..(Int.MAX_VALUE - 2) || newestSendMicros <= 0 ||
            inTransition(nowUs)
        ) return null
        val path = road()
        if (path == RecoveryRoad.LEGACY) return null
        val id = highestDeliveredFrameId + 1
        val next = findSlotAssembly(id + 1) ?: return null
        if (!next.isCompleted || next.sendMicros <= newestSendMicros) return null
        // A 16 ms wait plus an 80 ms round trip misses the 90 ms IDR deadline.
        // On long tailnet paths use the existing 8 ms reorder grace only for
        // this single index. No change to partial frames or the IDR timeout.
        val longPath = path == RecoveryRoad.TAILSCALE &&
            retryMicros - RETRY_MARGIN_US + SUCCESSOR_GRACE_US >= MAX_MISSING_FRAME_WAIT_MICROS
        val due = next.firstArrivalMicros + if (longPath) REORDER_GRACE_MICROS else SUCCESSOR_GRACE_US
        if (nowUs < due) {
            nextReorderCheckMicros = minOf(nextReorderCheckMicros, due)
            return null
        }
        if (nowUs - gapStartMicros >= effectiveGapWaitMicros(null, nowUs) - REORDER_GRACE_MICROS) return null
        if (repairBudget.grant(nowUs, 1, blocking = true, key = false, noProgress = false) == 0) return null
        headProbeId = id
        headProbes++
        repairRequests++
        requestedChunks++
        return NackRequest(id, listOf(0))
    }

    // 3500 +69a5b0 checks the send time of the *immediate* successor.
    // For a keyframe tail, the sender can filter young requests for 60 ms
    // unless that successor has already been leaving for at least 15 ms.
    // Use only local receive times, never compare the two devices' clocks.
    private fun confirmedKeyTail(asm: FrameAssembly, nowUs: Long): Boolean {
        if (!asm.isKeyframe || asm.isCalmLane || asm.nackCount != 0 || asm.sendMicros <= 0 ||
            asm.frameId == Int.MAX_VALUE || road() == RecoveryRoad.LEGACY
        ) return false
        val next = findSlotAssembly(asm.frameId + 1) ?: return false
        if (next.sendMicros <= asm.sendMicros) return false
        val due = maxOf(next.firstArrivalMicros, asm.lastArrivalMicros) + SUCCESSOR_GRACE_US
        if (nowUs >= due) return true
        nextReorderCheckMicros = minOf(nextReorderCheckMicros, due)
        return false
    }

    private fun repairGraceMicros(asm: FrameAssembly, tail: Int, newerFrame: Boolean): Long {
        val base = when {
            tail == 0 -> REORDER_GRACE_MICROS
            newerFrame -> PROACTIVE_NACK_GRACE_MICROS
            else -> NACK_STALL_MICROS
        }
        // At 120 Hz the next video frame can arrive only ~8 ms later, before a reordered packet.
        return if (repairWindow?.hz == 120 && asm.nackCount == 0 && !asm.isKeyframe && !asm.isCalmLane &&
            asm.chunkCount - asm.receivedCount in 1..4
        ) maxOf(base, HIGH_REFRESH_GRACE_MICROS) else base
    }

    private fun scheduleReorderCheck(asm: FrameAssembly) {
        if (asm.nackCount == 0 && asm.interiorEnd > 0 && asm.remainingTailChunks() > 0) {
            nextReorderCheckMicros = minOf(nextReorderCheckMicros, asm.interiorDue)
        }
        if (asm.nackCount == 0 && asm.remainingTailChunks() == 0) {
            val grace = repairGraceMicros(asm, tail = 0, newerFrame = false)
            nextReorderCheckMicros = minOf(nextReorderCheckMicros, asm.lastArrivalMicros + grace)
        }
    }

    // Both the periodic timer and subsequent frames must honor the same reorder and retry windows.
    private fun requestRepair(
        asm: FrameAssembly, nowMicros: Long, newerFrame: Boolean, blocking: Boolean
    ): NackRequest? {
        if (asm.exhausted) return null
        if (nowMicros < asm.deferUntilMicros) return null
        val recoveringKey = blocking && asm.isKeyframe && !asm.isCalmLane && awaitingKeyframe &&
            gapRoad != RecoveryRoad.LEGACY && gapRoad == road()
        val sinceRequest = nowMicros - asm.lastNackMicros
        val earlyBatch = asm.nackCount > 0 && sinceRequest < retryMicros
        if (earlyBatch) {
            val canAdvance = blocking && asm.keyBatchComplete &&
                (recoveringKey || (swiping(nowMicros) && awaitingKeyframe) || progressingTransitionKey(asm, nowMicros))
            if (!canAdvance || sinceRequest < MIN_NACK_RETRY_MICROS) return null
        }
        val stall = nowMicros - asm.lastArrivalMicros
        val tail = asm.remainingTailChunks()
        val earlyTail = blocking && tail > LARGE_TAIL_THRESHOLD && stall < LARGE_TAIL_NACK_STALL_MICROS &&
            confirmedKeyTail(asm, nowMicros)
        val grace = repairGraceMicros(asm, tail, newerFrame)
        val flowing = !earlyTail && recoveringKey && tail > 0 && stall < grace && nowMicros >= asm.interiorDue
        if (stall < grace && !flowing && !earlyTail) {
            scheduleReorderCheck(asm)
            return null
        }
        val missing = asm.collectMissingIndices(
            includeTail = earlyTail || !flowing && (tail <= LARGE_TAIL_THRESHOLD || stall >= LARGE_TAIL_NACK_STALL_MICROS),
            maxTailCount = MAX_TAIL_NACK_WINDOW,
            observedEnd = if (flowing) asm.interiorEnd else asm.chunkCount
        )
        if (flowing) {
            // Re-arm once for the next observed range, even if the first
            // range filled by reordering. Never NACK an unsent tail here.
            asm.interiorEnd = 0
            asm.trackHoles(nowMicros)
        }
        if (missing.isEmpty()) {
            if (flowing) scheduleReorderCheck(asm)
            return null
        }
        val count = repairBudget.grant(
            nowMicros, missing.size, blocking, asm.isKeyframe && !asm.isCalmLane,
            noProgress = asm.unanswered > 0
        )
        if (count == 0) {
            // An unsent request must not consume one of the frame's attempts.
            asm.deferUntilMicros = nowMicros + TICK_INTERVAL
            deferred++
            return null
        }
        if (count < missing.size) limited++
        if (largeTransitionKey(asm, nowMicros)) transitionBatches++
        if (flowing) flowingRepairs++
        if (earlyBatch) earlyKeyBatches++
        if (asm.unanswered > 0) retries++
        val batch = if (count == missing.size) missing else missing.take(count)
        if (earlyTail && batch.last() > asm.highestReceivedChunkIdx) earlyKeyTails++
        if (blocking && asm.nackCount == 0 && !asm.isKeyframe) {
            // Snapshot one bounded RTT. Later pongs and repeated NACKs cannot renew this window.
            asm.firstBlockingRepairUntilMicros = nowMicros + retryMicros
        }
        asm.noteRequest(nowMicros, batch)
        repairRequests++
        requestedChunks += count
        return NackRequest(asm.frameId, batch)
    }

    /** Recover missing pieces even if there is no subsequent motion or audio. */
    @Synchronized
    fun onTick(nowMicros: Long): TickResult {
        nextReorderCheckMicros = Long.MAX_VALUE
        if (activeCount == 0 && !awaitingKeyframe && gapStartMicros == 0L) {
            return TickResult(emptyList(), false)
        }

        for (i in slotAssemblies.indices) {
            val asm = slotAssemblies[i] ?: continue
            // Never request a packet which onChunk would discard as obsolete.
            if (!asm.isCompleted && isStale(asm.sendMicros)) removeSlot(i)
        }
        if (!awaitingKeyframe) {
            val pred = if (hasDeliveredFrame) findSlotAssembly(highestDeliveredFrameId + 1)
                else findNewestInFlightKeyframeId()?.let { findSlotAssembly(it) }
            val wait = effectiveGapWaitMicros(pred, nowMicros)
            val gapExpired = hasDeliveredFrame && gapStartMicros != 0L && nowMicros - gapStartMicros >= wait
            // On an idle screen let the final repair come back before requesting another IDR.
            val repairsExhausted = pred != null && !pred.isCompleted && pred.exhausted &&
                nowMicros - pred.firstArrivalMicros >= wait && nowMicros - pred.lastNackMicros >= retryMicros
            if ((gapExpired || repairsExhausted) &&
                !(hasDeliveredFrame && hasActiveInFlightKeyframe(nowMicros))
            ) {
                if (pred == null && nowMicros - gapStartMicros < MAX_MISSING_FRAME_WAIT_MICROS) fastGaps++
                startGap(nowMicros)
                return TickResult(emptyList(), true)
            }
        }
        if (lateUntilUs != 0L && nowMicros > lateUntilUs) clearNonKeyframeSlots()
        val nacks = collectRepairs(nowMicros)
        val reAsk = awaitingKeyframe && retryKeyframeDue(nowMicros)
        if (reAsk) noteKeyframeRequest(nowMicros)
        return TickResult(nacks, reAsk)
    }

    private fun findOrAllocateSlot(
        frameId: Int,
        chunkCount: Int,
        flags: Int,
        ptsMicros: Long,
        sendMicros: Long,
        nowMicros: Long
    ): Int {
        var freeIdx = -1
        var oldestIdx = -1
        var oldestMicros = Long.MAX_VALUE
        var oldestNonKeyIdx = -1
        var oldestNonKeyMicros = Long.MAX_VALUE
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i]) {
                if (slotIds[i] == frameId) return i
                val asm = slotAssemblies[i]!!
                val ts = asm.firstArrivalMicros
                if (ts < oldestMicros) {
                    oldestMicros = ts
                    oldestIdx = i
                }
                if (!asm.isKeyframe && ts < oldestNonKeyMicros) {
                    oldestNonKeyMicros = ts
                    oldestNonKeyIdx = i
                }
            } else if (freeIdx < 0) {
                freeIdx = i
            }
        }
        val targetIdx = if (freeIdx >= 0) {
            activeCount++
            freeIdx
        } else if (oldestNonKeyIdx >= 0) {
            // Never evict an incomplete recovery keyframe in favor of a P-frame when slots fill up.
            oldestNonKeyIdx
        } else {
            oldestIdx
        }
        slotUsed[targetIdx] = true
        slotIds[targetIdx] = frameId
        slotAssemblies[targetIdx] = FrameAssembly(frameId, chunkCount, flags, ptsMicros, sendMicros, nowMicros)
        return targetIdx
    }

    private fun removeSlot(idx: Int) {
        if (slotUsed[idx]) {
            slotUsed[idx] = false
            slotAssemblies[idx] = null
            activeCount--
        }
    }

    /** Share pacing between the receive path and idle timer. Service the decoding dependency first. */
    private fun collectRepairs(nowMicros: Long, newerFrameId: Int? = null): List<NackRequest> {
        if (activeCount == 0 || (newerFrameId != null && activeCount <= 1 && gapStartMicros == 0L)) return emptyList()
        val key = findNewestInFlightKeyframeId()
        val blockingId = key ?: if (hasDeliveredFrame) highestDeliveredFrameId + 1 else null
        val blockingAssembly = blockingId?.let { findSlotAssembly(it) }
        // A host-initiated resolution switch can deliver a new IDR without a gap
        // request. Reserve the existing repair budget for it while it is advancing.
        val keyOnly = awaitingKeyframe ||
            (key != null && blockingAssembly != null && progressingTransitionKey(blockingAssembly, nowMicros))
        var nacks: ArrayList<NackRequest>? = null
        if (blockingAssembly == null && key == null) {
            probeMissingHead(nowMicros)?.let { nacks = arrayListOf(it) }
        }
        fun collect(asm: FrameAssembly, blocking: Boolean) {
            if (asm.isCompleted || isStale(asm.sendMicros)) return
            if (newerFrameId != null && (asm.isCalmLane || asm.frameId >= newerFrameId)) return
            if (keyOnly && asm.frameId != key) return
            if (key != null && asm.frameId < key) return
            val repair = requestRepair(asm, nowMicros, newerFrameId != null, blocking) ?: return
            if (nacks == null) nacks = ArrayList(2)
            nacks.add(repair)
        }
        if (blockingAssembly != null) collect(blockingAssembly, true)
        for (asm in slotAssemblies) {
            if (asm != null && asm.frameId != blockingId) collect(asm, false)
        }
        return nacks ?: emptyList()
    }

    private fun isStale(sendMicros: Long) = sendMicros > 0L && sendMicros < newestSendMicros

    private fun drainConsecutiveReadyFrames(): List<ReadyFrame> {
        if (activeCount == 0) return emptyList()
        var out: ArrayList<ReadyFrame>? = null
        while (activeCount > 0) {
            val nextId = highestDeliveredFrameId + 1
            val foundIdx = findSlotIndex(nextId)
            if (foundIdx < 0) break
            val asm = slotAssemblies[foundIdx] ?: break
            val ready = asm.completedFrame ?: break
            removeSlot(foundIdx)
            if (isStale(ready.sendMicros)) {
                // A buffered frame from before a reset cannot bridge a gap.
                clearNonKeyframeSlots()
                awaitingKeyframe = true
                break
            }
            newestSendMicros = maxOf(newestSendMicros, ready.sendMicros)
            highestDeliveredFrameId = nextId
            if (out == null) out = ArrayList(2)
            out.add(ReadyFrame(nextId, asm.chunkCount, asm.inlineParamSets, ready))
        }
        return out ?: emptyList()
    }

    private fun refreshGapClock(nowMicros: Long) {
        if (!hasDeliveredFrame || activeCount == 0) {
            gapStartMicros = 0L
            return
        }
        var hasAheadFrame = false
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i] && slotIds[i] >= 0 && slotIds[i] - highestDeliveredFrameId > 1) {
                hasAheadFrame = true
                break
            }
        }
        gapStartMicros = if (hasAheadFrame) nowMicros else 0L
    }

    private fun findNewestInFlightKeyframeId(): Int? {
        var newest: Int? = null
        for (i in 0 until maxInFlightAssemblies) {
            if (!slotUsed[i]) continue
            val asm = slotAssemblies[i] ?: continue
            if (asm.isKeyframe && !asm.isCalmLane && !isStale(asm.sendMicros)) {
                if (newest == null || (asm.frameId - newest) > 0) {
                    newest = asm.frameId
                }
            }
        }
        return newest
    }

    private fun hasActiveInFlightKeyframe(nowMicros: Long): Boolean {
        for (i in 0 until maxInFlightAssemblies) {
            if (!slotUsed[i]) continue
            val asm = slotAssemblies[i] ?: continue
            if (!asm.isKeyframe || asm.isCompleted || asm.isCalmLane || isStale(asm.sendMicros)) continue
            // A host-initiated format change can already be progressing
            // without a local request. Do not replace it with a duplicate.
            if (!awaitingKeyframe && progressingTransitionKey(asm, nowMicros)) return true
            if ((nowMicros - asm.lastArrivalMicros) < MAX_KEYFRAME_STALL_MICROS &&
                (nowMicros - asm.firstArrivalMicros) < MAX_KEYFRAME_LIFETIME_MICROS
            ) {
                return true
            }
        }
        return false
    }

    private fun findSlotIndex(frameId: Int): Int {
        if (activeCount == 0) return -1
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i] && slotIds[i] == frameId) return i
        }
        return -1
    }

    private fun findSlotAssembly(frameId: Int): FrameAssembly? =
        slotAssemblies.getOrNull(findSlotIndex(frameId))

    private fun isLargeActivelyPacing(asm: FrameAssembly?, nowMicros: Long): Boolean {
        if (asm == null || asm.isCompleted) return false
        return asm.chunkCount > LARGE_FRAME_CHUNK_THRESHOLD &&
            (nowMicros - asm.lastArrivalMicros) < ACTIVE_PACING_WINDOW_MICROS
    }

    private fun effectiveGapWaitMicros(pred: FrameAssembly?, nowMicros: Long): Long {
        return when {
            pred == null || (!pred.isKeyframe && pred.frameId == headProbeId) -> {
                // A partial reply to an index-zero probe cannot extend the
                // original missing-picture deadline. Keep 3500's IDR path
                // separate if the returned picture is itself a keyframe.
                val motion = fingerMotionUs
                if (motion != Long.MIN_VALUE && nowMicros - motion in 0L..300_000L &&
                    gapStartMicros != 0L && nowMicros - gapStartMicros >= 45_000L &&
                    activeCount >= 3 && road() != RecoveryRoad.LEGACY &&
                    (2..4).all { findSlotAssembly(highestDeliveredFrameId + it)?.isCompleted == true }
                ) maxOf(45_000L, retryMicros) else MAX_MISSING_FRAME_WAIT_MICROS
            }
            isLargeActivelyPacing(pred, nowMicros) -> MAX_LARGE_FRAME_WAIT_MICROS
            else -> MAX_GAP_WAIT_MICROS
        }
    }

    // A delayed first tail NACK can be due just as the frame-count limit is reached.
    // Only relax that limit for one repairable reference with a continuous run of followers.
    private fun waitingForFirstRepair(pred: FrameAssembly?, newestFrameId: Int, nowMicros: Long): Boolean {
        if (pred == null || pred.isKeyframe || pred.isCompleted ||
            pred.chunkCount - pred.receivedCount !in 1..MAX_TAIL_NACK_WINDOW ||
            activeCount >= maxInFlightAssemblies || newestFrameId - highestDeliveredFrameId > activeCount
        ) return false
        if (pred.nackCount == 0) {
            // onChunk checks for escalation before collectRepairs. Let this packet trigger
            // the first large-tail request if the idle tick didn't run at exactly 60 ms.
            val stall = nowMicros - pred.lastArrivalMicros
            if (pred.remainingTailChunks() <= LARGE_TAIL_THRESHOLD || nowMicros < pred.deferUntilMicros ||
                stall < LARGE_TAIL_NACK_STALL_MICROS || stall >= LARGE_TAIL_NACK_STALL_MICROS + TICK_INTERVAL
            ) return false
        } else if (nowMicros >= pred.firstBlockingRepairUntilMicros) return false

        var ready = 0
        for (asm in slotAssemblies) {
            if (asm != null && asm.frameId > pred.frameId && asm.frameId < newestFrameId && asm.isCompleted) {
                ready++
            }
        }
        return ready == newestFrameId - pred.frameId - 1
    }

    private fun shouldEscalateToKeyframe(newestFrameId: Int, nowMicros: Long): Boolean {
        // After resuming, an independent K200 can already be arriving while 101..199
        // are absent. Keep its followers and avoid requesting a second IDR then.
        if (hasActiveInFlightKeyframe(nowMicros)) return false
        val gapFrames = newestFrameId - highestDeliveredFrameId
        val pred = findSlotAssembly(highestDeliveredFrameId + 1)
        val elapsed = nowMicros - gapStartMicros
        if (isLargeActivelyPacing(pred, nowMicros) && elapsed < MAX_LARGE_FRAME_WAIT_MICROS) {
            return false
        }
        if (elapsed >= effectiveGapWaitMicros(pred, nowMicros)) {
            if (pred == null && elapsed < MAX_MISSING_FRAME_WAIT_MICROS) fastGaps++
            return true
        }
        return gapFrames > reorderFrames() && !waitingForFirstRepair(pred, newestFrameId, nowMicros)
    }

    private fun invalidateFirstPieceWait() {
        firstPieceWait?.invalidate()
        if (lateUntilUs != 0L) clearNonKeyframeSlots()
    }

    private fun startGap(nowUs: Long) {
        // Do not postpone the first IDR. For one already requested repair,
        // allow a late reply to finish the old reference chain in parallel.
        val until = lateRepairDeadline(nowUs)
        if (until == 0L) clearNonKeyframeSlots() else {
            lateUntilUs = until
            lateLastId = highestDeliveredFrameId + activeCount
        }
        awaitingKeyframe = true
        gapStartMicros = 0L
        noteKeyframeRequest(nowUs)
    }

    private fun lateRepairDeadline(nowUs: Long): Long {
        if (!hasDeliveredFrame || repairWindow == null || inTransition(nowUs) ||
            activeCount !in 2..MAX_RESUME_FRAMES || highestDeliveredFrameId > Int.MAX_VALUE - activeCount ||
            newestSendMicros <= 0L || road() != RecoveryRoad.TAILSCALE
        ) return 0L
        val pred = findSlotAssembly(highestDeliveredFrameId + 1) ?: return 0L
        if (pred.isCompleted || pred.nackCount == 0 || pred.frameId == headProbeId ||
            pred.chunkCount - pred.receivedCount !in 1..4 || pred.lastNackMicros > nowUs
        ) return 0L
        // Bound both burst size and lifetime. Only an intact chain of small
        // motion pictures may resume; no parameter changes or assumed IDs.
        var stamp = newestSendMicros
        for (step in 1..activeCount) {
            val frame = findSlotAssembly(highestDeliveredFrameId + step) ?: return 0L
            if (frame.isKeyframe || frame.flags and 0x06 != 0 || frame.inlineParamSets.isNotEmpty() ||
                frame.chunkCount > LARGE_FRAME_CHUNK_THRESHOLD || frame.sendMicros <= stamp ||
                step > 1 && !frame.isCompleted
            ) return 0L
            stamp = frame.sendMicros
        }
        val remains = retryMicros + TICK_INTERVAL - (nowUs - pred.lastNackMicros)
        if (remains <= 0L) return 0L
        return nowUs + minOf(LATE_REPAIR_US, remains)
    }

    private fun acceptLatePiece(id: Int, flags: Int, stamp: Long, nowUs: Long): Boolean {
        val expected = highestDeliveredFrameId + 1
        val pred = findSlotAssembly(expected)
        if (nowUs > lateUntilUs || id != expected || pred == null || flags != pred.flags ||
            stamp != pred.sendMicros || lateLastId - highestDeliveredFrameId != activeCount ||
            gapProfileHz == null || gapProfileHz != repairWindow?.hz || inTransition(nowUs) ||
            road() != RecoveryRoad.TAILSCALE
        ) {
            clearNonKeyframeSlots()
            return false
        }
        // onChunk already checked ID, PTS and chunk count. Only a complete
        // predecessor can take the ordinary drainConsecutiveReadyFrames path.
        return true
    }

    private fun enterKeyframeRecovery(
        frameId: Int,
        extractedParamSets: List<ByteArray>,
        nowMicros: Long
    ): Result.Incomplete {
        startGap(nowMicros)
        return Result.Incomplete(
            frameId = frameId,
            inlineParamSets = extractedParamSets,
            needKeyframe = true
        )
    }

    private fun pruneStrictlyOlderThan(completedFrameId: Int) {
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i] && slotIds[i] in 0 until completedFrameId) {
                removeSlot(i)
            }
        }
    }

    private fun clearNonKeyframeSlots() {
        earlyParity = null
        lateUntilUs = 0L
        lateLastId = -1
        headProbeId = -1
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i] && slotAssemblies[i]?.isKeyframe != true) {
                removeSlot(i)
            }
        }
    }

    private fun clearSlots() {
        headProbeId = -1
        resetRecoveryEvidence()
        nextReorderCheckMicros = Long.MAX_VALUE
        for (i in 0 until maxInFlightAssemblies) {
            slotUsed[i] = false
            slotAssemblies[i] = null
        }
        activeCount = 0
    }

    companion object {
        private const val MAX_NACKS_PER_FRAME = 3
        private const val MAX_NACKS_PER_KEYFRAME = 6
        private const val LARGE_TAIL_THRESHOLD = 16
        private const val LARGE_FRAME_CHUNK_THRESHOLD = 32
        private const val MAX_TAIL_NACK_WINDOW = 24
        private const val PROACTIVE_NACK_GRACE_MICROS = 12_000L // 12ms reorder grace before first NACK
        private const val REORDER_GRACE_MICROS = 8_000L
        private const val HIGH_REFRESH_GRACE_MICROS = 16_000L
        private const val SUCCESSOR_GRACE_US = 16_000L
        private const val RETRY_MARGIN_US = 10_000L
        private const val MIN_NACK_RETRY_MICROS = 30_000L
        private const val MAX_NACK_RETRY_MICROS = 90_000L
        private const val NACK_STALL_MICROS = 20_000L           // 20ms idle stall triggers interior / small-tail NACK
        private const val LARGE_TAIL_NACK_STALL_MICROS = 60_000L // 60ms idle stall before NACKing large paced tail
        private const val ACTIVE_PACING_WINDOW_MICROS = 45_000L // Large frame receiving chunks within 45ms is actively pacing
        private const val TICK_INTERVAL = 15_000L
        private const val MAX_GAP_WAIT_MICROS = 150_000L        // 150ms max wait when missing frame is being NACKed
        private const val MAX_LARGE_FRAME_WAIT_MICROS = 350_000L // 350ms max wait when large Retina keyframe/still is actively pacing
        private const val MAX_MISSING_FRAME_WAIT_MICROS = 90_000L // 90ms max wait if entire frame vanished
        private const val MAX_KEYFRAME_STALL_MICROS = 200_000L  // Consider in-flight recovery keyframe stalled after 200ms silence
        private const val MAX_KEYFRAME_LIFETIME_MICROS = 600_000L // Hard cap before giving up on an in-flight recovery keyframe
        private const val TRANSITION_MICROS = 12_000_000L
        private const val TRANSITION_KEY_LIFETIME_MICROS = 1_200_000L
        private const val LATE_REPAIR_US = 60_000L
        private const val MAX_RESUME_FRAMES = 4
        private const val FIRST_KEYFRAME_RETRY_MICROS = 350_000L
        private const val KEYFRAME_RETRY_MICROS = 700_000L      // sustained retry interval
    }
}
