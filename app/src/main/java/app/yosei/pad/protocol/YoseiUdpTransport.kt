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
import java.util.concurrent.LinkedBlockingQueue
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
    private val onAudioPacket: (YoseiWire.DecodedAudioPacket) -> Unit,
    private val onKeyframeNeeded: (() -> Unit)? = null
) {
    private val _udpActive = MutableStateFlow(false)
    val udpActive: StateFlow<Boolean> = _udpActive.asStateFlow()

    private val _datagramsReceived = MutableStateFlow(0L)
    val datagramsReceived: StateFlow<Long> = _datagramsReceived.asStateFlow()

    private val stateLock = Any()
    private val micLock = Any()
    private val padLock = Any()
    private val transportGen = AtomicLong(0L)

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

    @Volatile private var activeOutboundQueue: LinkedBlockingQueue<ByteArray>? = null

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

    private val reassembler = VideoFrameReassembler()

    fun hasDeliveredVideoFrame(): Boolean = udpVideoFramesAssembled > 0L

    fun resetVideoReassembler() {
        reassembler.reset()
    }

    fun updateRoundTripTime(rttMs: Int) = reassembler.updateRoundTripTime(rttMs)

    fun start(
        host: String,
        udpPort: Int,
        datagramSecret: ByteArray,
        sessionToken: Int,
        downlinkProof: Boolean = false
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
                    val localQueue = LinkedBlockingQueue<ByteArray>(OUTBOUND_QUEUE_CAPACITY)
                    activeOutboundQueue = localQueue

                    sendJob = startSendLoop(sock, addr, udpPort, c, localQueue, myGen)
                    recvJob = startReceiveLoop(sock, c, myGen)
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
        val queueToWake: LinkedBlockingQueue<ByteArray>?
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
            hostAddress = null
            cipher = null
            udpVideoFramesAssembled = 0L
            _udpActive.value = false
            reassembler.reset()
        }
        if (queueToWake != null) {
            queueToWake.clear()
            queueToWake.offer(POISON_PILL)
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
        return enqueueEncrypted(payload)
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
        outboundQueue: LinkedBlockingQueue<ByteArray>,
        gen: Long
    ): Job = scope.launch(Dispatchers.IO) {
        var sealBuf = ByteArray(4096)
        val outPkt = DatagramPacket(sealBuf, 0, addr, port)
        try {
            while (isActive && !sock.isClosed && transportGen.get() == gen) {
                val plain = outboundQueue.take()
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
                } catch (e: Exception) {
                    if (sock.isClosed || transportGen.get() != gen) break
                    Log.w(TAG, "UDP send error: ${e.message}")
                }
            }
        } catch (_: InterruptedException) {
            // Normal shutdown on stop()
        }
    }

    private fun startKeepaliveLoop(gen: Long): Job = scope.launch(Dispatchers.IO) {
        while (isActive && transportGen.get() == gen) {
            if (useDownlinkProof) {
                sendDownlinkProofAck(lastHostStampNs, lastKeyframePtsMicros)
            } else {
                sendViewerHello()
            }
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

    private fun sendNack(frameId: Int, missing: List<Int>) {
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
        enqueueEncrypted(out)
    }

    /**
     * Non-blocking enqueue onto the dedicated Dispatchers.IO sender queue.
     * Safe to invoke from the Android Main Thread (never triggers NetworkOnMainThreadException).
     */
    private fun enqueueEncrypted(plain: ByteArray): Boolean {
        if (plain.isEmpty()) return false
        val sock = socket ?: return false
        val q = activeOutboundQueue ?: return false
        if (sock.isClosed || hostAddress == null || cipher == null) return false
        if (q.remainingCapacity() == 0) {
            q.poll()
        }
        return q.offer(plain)
    }

    private fun startReceiveLoop(sock: DatagramSocket, c: DatagramCipher, gen: Long): Job = scope.launch(Dispatchers.IO) {
        val wireBuf = ByteArray(4096)
        val plainBuf = ByteArray(4096)
        val pkt = DatagramPacket(wireBuf, wireBuf.size)
        var recvCount = _datagramsReceived.value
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
                handleDatagram(plainBuf, plainLen, nowMicros)
                // Audio datagrams arrive every ~10ms, preventing SocketTimeoutException; run periodic tick here too.
                if (nowMicros - lastTickMicros >= TICK_INTERVAL_MICROS ||
                    nowMicros >= reassembler.nextReorderCheckMicros
                ) {
                    lastTickMicros = nowMicros
                    handleReassemblerTick(nowMicros)
                }
                if (nowMicros - lastReportMicros >= 10_000_000L) {
                    lastReportMicros = nowMicros
                    Log.i(TAG, reassembler.takeRepairReport())
                }
            } catch (_: java.net.SocketTimeoutException) {
                if (!isActive || sock.isClosed || transportGen.get() != gen) break
                val nowMicros = System.nanoTime() / 1000L
                lastTickMicros = nowMicros
                handleReassemblerTick(nowMicros)
            } catch (_: Exception) {
                if (sock.isClosed || transportGen.get() != gen) break
            }
        }
    }

    private fun handleDatagram(plain: ByteArray, length: Int, nowMicros: Long) {
        when (plain[1]) {
            SUB_VIDEO_CHUNK -> handleVideoChunk(plain, length, nowMicros)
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

    private fun triggerKeyframeRecovery() {
        val nowNs = System.nanoTime()
        if (nowNs - lastKeyframeAskNs < 250_000_000L) return
        lastKeyframeAskNs = nowNs
        Log.i(TAG, "UDP video frame gap/loss detected -> requesting fresh keyframe")
        onKeyframeNeeded?.invoke()
    }

    private fun handleReassemblerTick(nowMicros: Long) {
        val tick = reassembler.onTick(nowMicros)
        for (req in tick.nacks) {
            sendNack(req.frameId, req.missing)
        }
        if (tick.needKeyframe) {
            triggerKeyframeRecovery()
        }
    }

    private fun handleVideoChunk(plain: ByteArray, length: Int, nowMicros: Long) {
        when (val result = reassembler.onChunk(plain, length, nowMicros)) {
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
                    triggerKeyframeRecovery()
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
        internal const val MAX_NACK_CHUNKS = 64
        private val POISON_PILL = ByteArray(0)
        const val DEFAULT_UDP_PORT = 7703
        const val MAGIC_V: Byte = 0x56 // 'V'
        const val SUB_VIDEO_CHUNK: Byte = 0x01
        const val SUB_NACK: Byte = 0x02
        const val SUB_HELLO: Byte = 0x03
        const val SUB_AUDIO: Byte = 0x04
        const val SUB_PAD: Byte = 0x05
        const val SUB_ACK: Byte = 0x06
        const val SUB_HOST_HELLO: Byte = 0x07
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
    private val maxInFlightAssemblies: Int = 24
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
    ) {
        var lastArrivalMicros: Long = firstArrivalMicros
        var receivedCount = 0
        var highestReceivedChunkIdx = -1
        var nackCount = 0
        var lastNackMicros = 0L
        var inlineParamSets: List<ByteArray> = emptyList()
        var completedFrame: YoseiWire.DecodedVideoFrame? = null

        val isKeyframe: Boolean get() = (flags and 0x01) != 0
        val isCompleted: Boolean get() = completedFrame != null
        val isCalmLane: Boolean get() = frameId < 0
        val maxNacks: Int get() = if (isKeyframe) MAX_NACKS_PER_KEYFRAME else MAX_NACKS_PER_FRAME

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
            maxTailCount: Int = Int.MAX_VALUE
        ): List<Int> {
            val tailEnd = if (includeTail) {
                if (maxTailCount == Int.MAX_VALUE) {
                    chunkCount
                } else {
                    val base = (highestReceivedChunkIdx + 1).coerceAtLeast(0)
                    (base.toLong() + maxTailCount.toLong()).coerceAtMost(chunkCount.toLong()).toInt()
                }
            } else {
                (highestReceivedChunkIdx + 1).coerceAtMost(chunkCount)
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
    @Volatile var nextReorderCheckMicros = Long.MAX_VALUE
        private set
    private var retryMicros = MIN_NACK_RETRY_MICROS
    private var reorderedFrames = 0
    private var repairRequests = 0
    private var requestedChunks = 0
    private var retries = 0

    // Control RTT is a hint for retries only. Never delay the first request on a slow link.
    @Synchronized
    fun updateRoundTripTime(rttMs: Int) {
        retryMicros = ((rttMs.toLong() + 10L) * 1000L)
            .coerceIn(MIN_NACK_RETRY_MICROS, MAX_NACK_RETRY_MICROS)
    }

    @Synchronized
    fun takeRepairReport(): String {
        val report = "UDP repair: reorderedWithoutNack=$reorderedFrames requests=$repairRequests " +
            "chunks=$requestedChunks retries=$retries retryMs=${retryMicros / 1000L}"
        clearCounters()
        return report
    }

    private fun clearCounters() {
        reorderedFrames = 0
        repairRequests = 0
        requestedChunks = 0
        retries = 0
    }

    @Synchronized
    fun reset() {
        clearSlots()
        retryMicros = MIN_NACK_RETRY_MICROS
        clearCounters()
        hasDeliveredFrame = false
        highestDeliveredFrameId = 0
        newestSendMicros = 0L
        awaitingKeyframe = false
        gapStartMicros = 0L
        lastKeyframeSignalMicros = 0L
    }

    @Synchronized
    fun activeAssemblyCount(): Int = activeCount

    @Synchronized
    fun isAwaitingKeyframe(): Boolean = awaitingKeyframe

    fun onChunk(plain: ByteArray, nowMicros: Long): Result = onChunk(plain, plain.size, nowMicros)

    @Synchronized
    fun onChunk(plain: ByteArray, length: Int, nowMicros: Long): Result {
        if (length < 27) return Result.Ignored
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
                    awaitingKeyframe = false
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

        // While awaiting a recovery keyframe, drop stale non-keyframes immediately so MediaCodec
        // never receives inter-frames referencing a lost predecessor. If a recovery keyframe K is
        // already in-flight (e.g. awaiting NACK repair of a chunk), buffer K+1..K+4 so they drain
        // smoothly right after K completes, and NEVER spam fresh keyframe requests while K is still
        // actively arriving/repairing (which would create a 300KB keyframe congestion storm!).
        if (!isCalmLane && awaitingKeyframe && !isKey) {
            val inFlightKeyId = findNewestInFlightKeyframeId()
            val followsInFlightKey = inFlightKeyId != null &&
                (frameId - inFlightKeyId) in 1..MAX_RECOVERY_FOLLOW_FRAMES
            if (!followsInFlightKey) {
                val activeKey = hasActiveInFlightKeyframe(nowMicros)
                val reAsk = !activeKey && (nowMicros - lastKeyframeSignalMicros >= KEYFRAME_RETRY_MICROS)
                if (reAsk) lastKeyframeSignalMicros = nowMicros
                return Result.Incomplete(
                    frameId = frameId,
                    inlineParamSets = extractedParamSets,
                    needKeyframe = reAsk
                )
            }
        }

        // Fast path: single-chunk frame that can be delivered immediately (no gap blocking it)
        // Preserve the initial reference if its successor arrives before the last repair.
        val canDeliverNow = isCalmLane || isKey || (!awaitingKeyframe && when {
            hasDeliveredFrame -> frameId == highestDeliveredFrameId + 1
            else -> activeCount == 0 || findNewestInFlightKeyframeId() == null
        })
        if (chunkCount == 1 && canDeliverNow) {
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
                pruneStrictlyOlderThan(frameId)
                awaitingKeyframe = false
                gapStartMicros = 0L
            }
            hasDeliveredFrame = true
            highestDeliveredFrameId = frameId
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
        if (extractedParamSets.isNotEmpty()) {
            assembly.inlineParamSets = extractedParamSets
        }

        // A new independent picture supersedes earlier missing references on completion.
        val extraNacks = if (isCalmLane || isKey) emptyList() else collectProactiveNacks(frameId, nowMicros)

        if (assembly.receivedCount == assembly.chunkCount) {
            if (assembly.outOfOrderMode && assembly.nackCount == 0) reorderedFrames++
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
                    pruneStrictlyOlderThan(frameId)
                    awaitingKeyframe = false
                    gapStartMicros = 0L
                }
                hasDeliveredFrame = true
                highestDeliveredFrameId = frameId
                val drained = drainConsecutiveReadyFrames()
                refreshGapClock(nowMicros)
                return Result.Complete(
                    frameId = frameId,
                    chunkCount = assembly.chunkCount,
                    firstArrivalMicros = assembly.firstArrivalMicros,
                    inlineParamSets = frameParamSets,
                    frame = frame,
                    additionalFrames = drained,
                    extraNacks = extraNacks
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
                extraNacks = extraNacks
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
            extraNacks = extraNacks
        )
    }

    private fun scheduleReorderCheck(asm: FrameAssembly) {
        if (asm.nackCount == 0 && asm.remainingTailChunks() == 0) {
            nextReorderCheckMicros = minOf(nextReorderCheckMicros, asm.lastArrivalMicros + REORDER_GRACE_MICROS)
        }
    }

    // Both the periodic timer and subsequent frames must honor the same reorder and retry windows.
    private fun requestRepair(asm: FrameAssembly, nowMicros: Long, newerFrame: Boolean): NackRequest? {
        if (asm.nackCount >= asm.maxNacks) return null
        if (asm.nackCount > 0 && nowMicros - asm.lastNackMicros < retryMicros) return null
        val stall = nowMicros - asm.lastArrivalMicros
        val tail = asm.remainingTailChunks()
        val grace = when {
            tail == 0 -> REORDER_GRACE_MICROS
            newerFrame -> PROACTIVE_NACK_GRACE_MICROS
            else -> NACK_STALL_MICROS
        }
        if (stall < grace) {
            scheduleReorderCheck(asm)
            return null
        }
        val missing = asm.collectMissingIndices(
            includeTail = tail <= LARGE_TAIL_THRESHOLD || stall >= LARGE_TAIL_NACK_STALL_MICROS,
            maxTailCount = MAX_TAIL_NACK_WINDOW
        )
        if (missing.isEmpty()) return null
        if (asm.nackCount > 0) retries++
        asm.nackCount++
        asm.lastNackMicros = nowMicros
        repairRequests++
        requestedChunks += missing.size
        return NackRequest(asm.frameId, missing)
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
            val repairsExhausted = pred != null && !pred.isCompleted && pred.nackCount >= pred.maxNacks &&
                nowMicros - pred.firstArrivalMicros >= wait && nowMicros - pred.lastNackMicros >= retryMicros
            if (gapExpired || repairsExhausted) {
                clearNonKeyframeSlots()
                awaitingKeyframe = true
                gapStartMicros = 0L
                lastKeyframeSignalMicros = nowMicros
                return TickResult(emptyList(), true)
            }
        }
        val nacks = ArrayList<NackRequest>(2)
        for (asm in slotAssemblies) {
            if (asm == null || asm.isCompleted) continue
            if (awaitingKeyframe && (!asm.isKeyframe || asm.isCalmLane)) continue
            requestRepair(asm, nowMicros, newerFrame = false)?.let { nacks.add(it) }
        }
        val reAsk = awaitingKeyframe && !hasActiveInFlightKeyframe(nowMicros) &&
            nowMicros - lastKeyframeSignalMicros >= KEYFRAME_RETRY_MICROS
        if (reAsk) lastKeyframeSignalMicros = nowMicros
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

    private fun collectProactiveNacks(newerFrameId: Int, nowMicros: Long): List<NackRequest> {
        if (activeCount <= 1) return emptyList()
        var nacks: ArrayList<NackRequest>? = null
        for (asm in slotAssemblies) {
            if (asm == null || asm.isCompleted || asm.isCalmLane || asm.frameId >= newerFrameId) continue
            if (isStale(asm.sendMicros) || (awaitingKeyframe && !asm.isKeyframe)) continue
            val repair = requestRepair(asm, nowMicros, newerFrame = true) ?: continue
            if (nacks == null) nacks = ArrayList(2)
            nacks.add(repair)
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
            pred == null -> MAX_MISSING_FRAME_WAIT_MICROS
            isLargeActivelyPacing(pred, nowMicros) -> MAX_LARGE_FRAME_WAIT_MICROS
            else -> MAX_GAP_WAIT_MICROS
        }
    }

    private fun shouldEscalateToKeyframe(newestFrameId: Int, nowMicros: Long): Boolean {
        val gapFrames = newestFrameId - highestDeliveredFrameId
        val pred = findSlotAssembly(highestDeliveredFrameId + 1)
        val elapsed = nowMicros - gapStartMicros
        if (isLargeActivelyPacing(pred, nowMicros) && elapsed < MAX_LARGE_FRAME_WAIT_MICROS) {
            return false
        }
        if (gapFrames > MAX_REORDER_GAP_FRAMES) return true
        return elapsed >= effectiveGapWaitMicros(pred, nowMicros)
    }

    private fun enterKeyframeRecovery(
        frameId: Int,
        extractedParamSets: List<ByteArray>,
        nowMicros: Long
    ): Result.Incomplete {
        clearNonKeyframeSlots()
        awaitingKeyframe = true
        gapStartMicros = 0L
        lastKeyframeSignalMicros = nowMicros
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
        for (i in 0 until maxInFlightAssemblies) {
            if (slotUsed[i] && slotAssemblies[i]?.isKeyframe != true) {
                removeSlot(i)
            }
        }
    }

    private fun clearSlots() {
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
        private const val MIN_NACK_RETRY_MICROS = 30_000L
        private const val MAX_NACK_RETRY_MICROS = 90_000L
        private const val NACK_STALL_MICROS = 20_000L           // 20ms idle stall triggers interior / small-tail NACK
        private const val LARGE_TAIL_NACK_STALL_MICROS = 60_000L // 60ms idle stall before NACKing large paced tail
        private const val ACTIVE_PACING_WINDOW_MICROS = 45_000L // Large frame receiving chunks within 45ms is actively pacing
        private const val MAX_REORDER_GAP_FRAMES = 8            // Hold at most 8 ahead-of-order frames
        private const val MAX_RECOVERY_FOLLOW_FRAMES = 4        // Buffer up to 4 follow-up P-frames behind an in-flight recovery keyframe
        private const val MAX_GAP_WAIT_MICROS = 150_000L        // 150ms max wait when missing frame is being NACKed
        private const val MAX_LARGE_FRAME_WAIT_MICROS = 350_000L // 350ms max wait when large Retina keyframe/still is actively pacing
        private const val MAX_MISSING_FRAME_WAIT_MICROS = 90_000L // 90ms max wait if entire frame vanished
        private const val MAX_KEYFRAME_STALL_MICROS = 200_000L  // Consider in-flight recovery keyframe stalled after 200ms silence
        private const val MAX_KEYFRAME_LIFETIME_MICROS = 600_000L // Hard cap before giving up on an in-flight recovery keyframe
        private const val KEYFRAME_RETRY_MICROS = 700_000L      // Re-ask keyframe at most every 700ms to prevent congestion storms
    }
}
