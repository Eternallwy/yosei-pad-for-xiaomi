package app.yosei.pad.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import app.yosei.pad.protocol.YoseiWire
import app.yosei.pad.protocol.ViewerPictureSupport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

data class VideoStats(
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val bitrateMbps: Float = 0f,
    val framesDecoded: Long = 0L
)

/**
 * Low-latency HEVC (H.265) hardware/software MediaCodec decoder rendering directly to a Surface.
 * Converts Yosei's HVCC 4-byte length-prefixed NAL units + VPS/SPS/PPS parameter sets to Annex-B.
 *
 * Lifecycle invariant:
 * - Worker thread (`outputThread`) is always stopped and joined BEFORE `MediaCodec.stop()/release()`.
 * - Local `MediaCodec` instances created during configure are always released on error.
 * - `awaitingKeyframe` transitions to false ONLY after a keyframe is successfully queued.
 *
 * Performance: Zero-allocation HVCC->Annex-B writing directly into MediaCodec native ByteBuffers.
 */
class HevcVideoDecoder(
    private val onKeyframeNeeded: (() -> Unit)? = null
) {
    internal val stills = StillRenderer()
    internal var renderFilter: ((Long) -> Boolean)? = null
    internal var onDecoderUnavailable: (() -> Unit)? = null
    private val _stats = MutableStateFlow(VideoStats())
    val stats: StateFlow<VideoStats> = _stats.asStateFlow()

    private val lock = Any()
    private val inputThreadLock = Any()
    private val inputQueue = HevcInputQueue()
    private var inputThread: Thread? = null
    @Volatile private var inputRunning = false

    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var surfaceFrames: HevcSurfaceFrames? = null

    /** Width and height for this exact SurfaceTexture timestamp, when available. */
    internal fun surfaceStats(timestampNs: Long): VideoStats? = surfaceFrames?.lookup(timestampNs)

    private var cachedParamSetsAnnexB: ByteArray? = null
    private var lastQueuedCsdAnnexB: ByteArray? = null
    private var pendingKeyframe: YoseiWire.DecodedVideoFrame? = null
    private var configured = false
    private var awaitingKeyframe = true
    @Volatile private var codecFaulted = false
    private var consecutiveInputTimeouts = 0
    private var inputWaitRecoveries = 0

    private var fpsWindowStartMs = System.currentTimeMillis()
    private var fpsFrames = 0
    private var fpsBytes = 0L
    private val totalFrames = AtomicLong(0L)
    private val recoveryOutput = RecoveryOutput()

    fun attachSurface(newSurface: Surface?) {
        var askKeyframe = false
        synchronized(lock) {
            if (surface == newSurface) return
            inputQueue.clear()
            releaseCodecLocked()
            surface = newSurface
            if (newSurface != null && cachedParamSetsAnnexB != null) {
                if (totalFrames.get() > 0L) {
                    // Returning from app switch / surface recreation: never replay a stale keyframe!
                    // Keep awaitingKeyframe = true and immediately request a fresh IDR from Mac.
                    pendingKeyframe = null
                    askKeyframe = true
                }
                configureCodecLocked(newSurface, cachedParamSetsAnnexB!!)
            }
        }
        if (askKeyframe) {
            Log.i(TAG, "Surface reattached on live stream -> requesting fresh keyframe")
            onKeyframeNeeded?.invoke()
        }
    }

    fun onParamSets(paramSets: List<ByteArray>) {
        if (paramSets.isEmpty()) return
        val annexB = encodeParamSetsAnnexB(paramSets)

        synchronized(lock) {
            cachedParamSetsAnnexB = annexB
            val s = surface
            // Do NOT destroy/recreate an already-running adaptive HEVC MediaCodec when Mac
            // switches resolution (e.g. 2520x1680 <-> 1260x840 during scrolling). We configure
            // KEY_MAX_WIDTH/KEY_MAX_HEIGHT=3840 and prepend the updated VPS/SPS/PPS in-band
            // right before the IDR keyframe so hardware adaptive playback switches seamlessly.
            if (s != null && (!configured || codecFaulted)) {
                releaseCodecLocked()
                configureCodecLocked(s, annexB)
            }
        }
    }

    /**
     * Non-blocking entry point from UDP/TCP transport threads: hands decoded frames to a
     * dedicated decode worker thread so MediaCodec configure/dequeue latency NEVER stalls
     * UDP socket reception and causes burst packet loss.
     */
    fun onVideoFrame(frame: YoseiWire.DecodedVideoFrame) {
        ensureInputWorkerStarted()
        when (inputQueue.offer(frame)) {
            HevcInputQueue.Admission.OVERFLOW -> {
                Log.w(TAG, "HEVC input queue saturated (${HevcInputQueue.CAPACITY} frames) -> waiting for fresh keyframe")
                onKeyframeNeeded?.invoke()
            }
            HevcInputQueue.Admission.RETRY -> onKeyframeNeeded?.invoke()
            HevcInputQueue.Admission.ACCEPTED, HevcInputQueue.Admission.WAITING -> Unit
        }
    }

    private fun ensureInputWorkerStarted() {
        if (inputRunning) return
        synchronized(inputThreadLock) {
            if (inputRunning) return
            inputRunning = true
            val thread = Thread({
                while (inputRunning) {
                    val frame = try {
                        inputQueue.take()
                    } catch (_: InterruptedException) {
                        if (!inputRunning) break
                        continue
                    }
                    if (!inputRunning || frame === POISON_FRAME) break
                    processVideoFrame(frame)
                    // Finish only the unbroken prefix. Further P frames are already
                    // blocked at admission until a replacement keyframe arrives.
                    if (inputQueue.gapReached) synchronized(lock) { awaitingKeyframe = true }
                }
            }, "YoseiHevcInput")
            thread.isDaemon = true
            thread.start()
            inputThread = thread
        }
    }

    private fun stopInputWorker() {
        val t: Thread?
        synchronized(inputThreadLock) {
            inputRunning = false
            t = inputThread
            inputThread = null
            inputQueue.clear(if (t?.isAlive == true) POISON_FRAME else null)
        }
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(300L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // A worker already processing a frame can exit without consuming the
        // wake-up. Never let that sentinel terminate the next session's worker.
        synchronized(inputThreadLock) {
            if (inputThread == null && t?.isAlive != true) inputQueue.clear()
        }
    }

    private fun processVideoFrame(frame: YoseiWire.DecodedVideoFrame) {
        var requestKeyframe = false
        val frameCsdAnnexB = if (frame.paramSets.isNotEmpty()) encodeParamSetsAnnexB(frame.paramSets) else null
        synchronized(lock) {
            if (frameCsdAnnexB != null) {
                cachedParamSetsAnnexB = frameCsdAnnexB
            }
            if (frame.keyframe && !configured && totalFrames.get() == 0L) {
                pendingKeyframe = frame
            }
            val s = surface
            if (s != null && (codecFaulted || !configured)) {
                val csd = frameCsdAnnexB ?: cachedParamSetsAnnexB
                if (csd != null) {
                    if (codecFaulted) {
                        Log.w(TAG, "HEVC MediaCodec faulted -> recreating decoder cleanly")
                    }
                    releaseCodecLocked()
                    configureCodecLocked(s, csd)
                    // configureCodecLocked already attempted to enqueue pendingKeyframe (this keyframe)
                    if (frame.keyframe && !awaitingKeyframe) {
                        return
                    }
                }
            }
            val c = codec ?: return
            if (!configured) return
            if (awaitingKeyframe && !frame.keyframe) return
            val effectiveCsd = if (frame.keyframe) (frameCsdAnnexB ?: cachedParamSetsAnnexB) else null
            var queued = enqueueFrameLocked(c, frame, effectiveCsd, allowRetry = true)
            if (!queued && codecFaulted && s != null) {
                val csd = effectiveCsd ?: cachedParamSetsAnnexB
                if (csd != null) {
                    Log.w(TAG, "HEVC enqueue hit dead MediaCodec -> recreating decoder")
                    releaseCodecLocked()
                    configureCodecLocked(s, csd)
                    val fresh = codec
                    if (fresh != null && configured && frame.keyframe) {
                        queued = if (!awaitingKeyframe) true else enqueueFrameLocked(fresh, frame, csd)
                    }
                }
            }
            if (queued) {
                if (frame.keyframe) awaitingKeyframe = false
            } else {
                // Frame dropped (busy codec / oversized / error): wait for next clean keyframe to avoid corruption
                awaitingKeyframe = true
                requestKeyframe = inputQueue.inputFailed()
            }
        }
        if (requestKeyframe) {
            onKeyframeNeeded?.invoke()
        }
    }

    private fun enqueueFrameLocked(
        c: MediaCodec,
        frame: YoseiWire.DecodedVideoFrame,
        csd: ByteArray? = if (frame.keyframe) cachedParamSetsAnnexB else null,
        allowRetry: Boolean = false
    ): Boolean {
        val hvcc = frame.hvccData
        val annexBLen = computeAnnexBLength(hvcc)
        if (annexBLen <= 0) return false

        val totalLen = (csd?.size ?: 0) + annexBLen

        return try {
            var retried = false
            val inIdx = acquireHevcInput(
                retryAllowed = {
                    retried = allowRetry && inputRunning && !codecFaulted && !inputQueue.freshKeyframeQueued
                    retried
                },
                dequeue = { c.dequeueInputBuffer(it) }
            )
            if (inIdx < 0) {
                if (inputQueue.freshKeyframeQueued) return false
                consecutiveInputTimeouts++
                Log.w(TAG, "Video input buffer timeout #$consecutiveInputTimeouts (key=${frame.keyframe}, ${totalLen}B)")
                if (consecutiveInputTimeouts >= MAX_CONSECUTIVE_INPUT_TIMEOUTS) {
                    Log.w(TAG, "HEVC decoder stalled ($consecutiveInputTimeouts consecutive timeouts) -> marking faulted")
                    codecFaulted = true
                }
                return false
            }
            if (retried) {
                inputWaitRecoveries++
                if (inputWaitRecoveries % 60 == 1) Log.d(TAG, "HEVC input recovered on second wait count=$inputWaitRecoveries")
            }
            consecutiveInputTimeouts = 0
            val buf = c.getInputBuffer(inIdx) ?: return false
            buf.clear()
            if (buf.capacity() < totalLen) {
                Log.w(TAG, "Input buffer (${buf.capacity()}) smaller than frame ($totalLen)")
                c.queueInputBuffer(inIdx, 0, 0, frame.ptsMicros, 0)
                return false
            }
            if (csd != null) {
                if (lastQueuedCsdAnnexB != null && !lastQueuedCsdAnnexB!!.contentEquals(csd)) {
                    Log.i(TAG, "HEVC in-band param sets switched (${lastQueuedCsdAnnexB!!.size}B -> ${csd.size}B) on keyframe")
                }
                lastQueuedCsdAnnexB = csd
                buf.put(csd)
            }
            val written = writeHvccToAnnexBBuffer(hvcc, buf)
            val totalWritten = (csd?.size ?: 0) + written
            val flags = if (frame.keyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            if (frame.keyframe) recoveryOutput.submit(c, frame.ptsMicros, frame.udpRecoveredUs)
            c.queueInputBuffer(inIdx, 0, totalWritten, frame.ptsMicros, flags)
            recordFrameBytes(totalWritten)
            true
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Video decode enqueue error (illegal state -> will recreate codec): ${e.message}")
            codecFaulted = true
            false
        } catch (e: Exception) {
            Log.w(TAG, "Video decode enqueue error: ${e.message}")
            false
        }
    }

    fun release() {
        stills.detach()
        stopInputWorker()
        synchronized(lock) {
            releaseCodecLocked()
            surface = null
            cachedParamSetsAnnexB = null
            lastQueuedCsdAnnexB = null
            pendingKeyframe = null
            totalFrames.set(0L)
            inputWaitRecoveries = 0
        }
    }

    private data class SelectedDecoder(
        val name: String?,
        val supportsLowLatency: Boolean
    )

    private fun selectPreferredHevcDecoder(): SelectedDecoder {
        return try {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var bestLowLatencyHw: String? = null
            var bestHw: String? = null
            for (info in list.codecInfos) {
                if (info.isEncoder) continue
                val supportsHevc = info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
                if (!supportsHevc) continue
                val name = info.name
                if (name.endsWith(".secure", ignoreCase = true)) continue
                val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !name.startsWith("OMX.google.", ignoreCase = true) && !name.startsWith("c2.android.", ignoreCase = true)
                }
                if (!isHw) continue
                val caps = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                } catch (_: Exception) {
                    null
                }
                val hasLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
                if (hasLowLatency && bestLowLatencyHw == null) {
                    bestLowLatencyHw = name
                }
                if (bestHw == null) {
                    bestHw = name
                }
            }
            when {
                bestLowLatencyHw != null -> SelectedDecoder(bestLowLatencyHw, supportsLowLatency = true)
                bestHw != null -> SelectedDecoder(bestHw, supportsLowLatency = false)
                else -> SelectedDecoder(null, supportsLowLatency = false)
            }
        } catch (_: Exception) {
            SelectedDecoder(null, supportsLowLatency = false)
        }
    }

    // Queried on IO, never by a Compose row. Do not advertise 4:4:4 on the
    // strength of Main10 (a different HEVC profile and chroma subsampling).
    internal val pictureSupport: ViewerPictureSupport by lazy {
        runCatching {
            val name = selectPreferredHevcDecoder().name ?: return@runCatching ViewerPictureSupport()
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.first { it.name == name }
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            ViewerPictureSupport(
                separate = caps.maxSupportedInstances >= 2,
                main10 = caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            )
        }.getOrDefault(ViewerPictureSupport())
    }

    private fun createDecoderInstance(preferredName: String?): MediaCodec {
        if (preferredName != null) {
            try {
                return MediaCodec.createByCodecName(preferredName)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to create preferred HEVC decoder '$preferredName': ${e.message}")
            }
        }
        return MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
    }

    private fun configureCodecLocked(targetSurface: Surface, csdAnnexB: ByteArray) {
        var createdCodec: MediaCodec? = null
        try {
            val selected = selectPreferredHevcDecoder()
            fun buildFormat(includeLowLatency: Boolean, includeAdaptive: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 2560, 1600).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csdAnnexB))
                    if (includeAdaptive) {
                        // Support both landscape (3840x2160) and portrait (2160x3840) 2x Retina virtual displays
                        setInteger(MediaFormat.KEY_MAX_WIDTH, 3840)
                        setInteger(MediaFormat.KEY_MAX_HEIGHT, 3840)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BUFFER_BYTES)
                    }
                    if (includeLowLatency) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        setInteger(MediaFormat.KEY_PRIORITY, if (renderFilter == null) 0 else 1)
                    }
                }

            var c = createDecoderInstance(selected.name)
            createdCodec = c
            try {
                c.configure(buildFormat(includeLowLatency = selected.supportsLowLatency, includeAdaptive = true), targetSurface, null, 0)
            } catch (firstErr: Exception) {
                Log.w(TAG, "HEVC primary configure failed (${selected.name ?: "default"}, lowLatency=${selected.supportsLowLatency}): ${firstErr.message}")
                try { c.release() } catch (_: Exception) {}
                createdCodec = null
                c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                createdCodec = c
                try {
                    // Fallback 1: KEEP adaptive playback bounds & max input size; drop only low-latency/priority hints
                    c.configure(buildFormat(includeLowLatency = false, includeAdaptive = true), targetSurface, null, 0)
                } catch (secondErr: Exception) {
                    Log.w(TAG, "HEVC adaptive fallback configure failed: ${secondErr.message}")
                    try { c.release() } catch (_: Exception) {}
                    createdCodec = null
                    c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                    createdCodec = c
                    // Fallback 2: Minimal format for emulator/software HEVC decoders
                    c.configure(buildFormat(includeLowLatency = false, includeAdaptive = false), targetSurface, null, 0)
                }
            }
            c.start()

            // Feed CSD explicitly as config buffer for decoders that ignore csd-0 in MediaFormat
            val cfgIdx = c.dequeueInputBuffer(10_000L)
            if (cfgIdx >= 0) {
                val cfgBuf = c.getInputBuffer(cfgIdx)
                if (cfgBuf != null && cfgBuf.capacity() >= csdAnnexB.size) {
                    cfgBuf.clear()
                    cfgBuf.put(csdAnnexB)
                    c.queueInputBuffer(cfgIdx, 0, csdAnnexB.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                } else {
                    c.queueInputBuffer(cfgIdx, 0, 0, 0L, 0)
                }
            }

            codec = c
            createdCodec = null
            configured = true
            codecFaulted = false
            consecutiveInputTimeouts = 0
            awaitingKeyframe = true
            running = true
            startOutputDrainLoop(c)
            Log.i(TAG, "HEVC MediaCodec configured (decoder=${c.name}, lowLatency=${selected.supportsLowLatency}, csd=${csdAnnexB.size}B)")
            if (totalFrames.get() == 0L) {
                val kf = pendingKeyframe
                pendingKeyframe = null
                if (kf != null) {
                    val kfCsd = if (kf.paramSets.isNotEmpty()) encodeParamSetsAnnexB(kf.paramSets) else csdAnnexB
                    if (enqueueFrameLocked(c, kf, kfCsd)) {
                        awaitingKeyframe = false
                    }
                }
            } else {
                pendingKeyframe = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to configure HEVC MediaCodec", e)
            try { createdCodec?.stop() } catch (_: Exception) {}
            try { createdCodec?.release() } catch (_: Exception) {}
            releaseCodecLocked()
            onDecoderUnavailable?.invoke()
        }
    }

    private fun startOutputDrainLoop(c: MediaCodec) {
        val frames = HevcSurfaceFrames()
        surfaceFrames = frames
        val thread = Thread({
            val info = MediaCodec.BufferInfo()
            // Look-ahead must not overwrite the first picture's timestamp or flags.
            val nextInfo = MediaCodec.BufferInfo()
            val nonPicture = MediaCodec.BUFFER_FLAG_CODEC_CONFIG or MediaCodec.BUFFER_FLAG_END_OF_STREAM
            var catchUps = 0
            while (running) {
                try {
                    val outIdx = c.dequeueOutputBuffer(info, 15_000L)
                    val status = if (outIdx >= 0) {
                        // Both pictures have already been decoded. Skipping one display
                        // submission here never removes an HEVC reference from the stream.
                        val next = releaseHevcOutput(
                            index = outIdx,
                            backlogged = running && inputQueue.backlogged,
                            poll = { c.dequeueOutputBuffer(nextInfo, 0L) },
                            isPicture = { nextInfo.flags and nonPicture == 0 },
                            release = { index, render ->
                                val shown = if (index == outIdx) info else nextInfo
                                val timing = if (shown.flags and nonPicture == 0) {
                                    recoveryOutput.take(c, shown.presentationTimeUs)
                                } else null
                                // Auxiliary intermediate passes update only the codec reference chain.
                                val picture = shown.size > 0 && shown.flags and nonPicture == 0
                                val filter = renderFilter
                                val display = render && (filter == null || picture && filter(shown.presentationTimeUs))
                                c.releaseOutputBuffer(index, display)
                                if (timing != null) Log.i(TAG, "Test30 $timing render=$render")
                                if (display) {
                                    if (picture) {
                                        frames.submitted(shown.presentationTimeUs)
                                    }
                                } else if (!render && index == outIdx) {
                                    catchUps++
                                    if (catchUps % 60 == 1) Log.d(TAG, "HEVC display catch-up count=$catchUps")
                                }
                            }
                        )
                        if (totalFrames.incrementAndGet() == 1L) {
                            Log.i(TAG, "HEVC first frame rendered to surface!")
                        }
                        next
                    } else outIdx
                    // The non-blocking poll can also consume a resolution change.
                    if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val (w, h) = extractDisplayDimensions(c.outputFormat)
                        frames.outputFormat(w, h)
                        if (w > 0 && h > 0) {
                            Log.i(TAG, "HEVC output format: ${w}x${h}")
                            _stats.update { it.copy(width = w, height = h) }
                        }
                    }
                } catch (e: IllegalStateException) {
                    if (running) {
                        Log.w(TAG, "HEVC drain hit illegal state (will recreate codec): ${e.message}")
                        codecFaulted = true
                    }
                    break
                } catch (e: Exception) {
                    if (running) {
                        Log.w(TAG, "HEVC drain error: ${e.message}")
                        codecFaulted = true
                    }
                    break
                }
            }
        }, "YoseiHevcDrain")
        thread.isDaemon = true
        thread.start()
        outputThread = thread
    }

    private fun releaseCodecLocked() {
        running = false
        recoveryOutput.clear()
        surfaceFrames = null
        configured = false
        codecFaulted = false
        awaitingKeyframe = true
        val t = outputThread
        outputThread = null
        // Join worker thread BEFORE stopping/releasing MediaCodec so native buffers are never accessed concurrently
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(300L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val c = codec
        codec = null
        try {
            c?.stop()
        } catch (_: Exception) {
        }
        try {
            c?.release()
        } catch (_: Exception) {
        }
    }

    private fun recordFrameBytes(bytes: Int) {
        fpsFrames++
        fpsBytes += bytes
        val now = System.currentTimeMillis()
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            val fps = ((fpsFrames * 1000L) / elapsed).toInt()
            val mbps = (fpsBytes * 8f) / (elapsed * 1000f)
            val decoded = totalFrames.get()
            _stats.update {
                it.copy(
                    fps = fps,
                    bitrateMbps = mbps,
                    framesDecoded = decoded
                )
            }
            fpsFrames = 0
            fpsBytes = 0L
            fpsWindowStartMs = now
        }
    }

    companion object {
        private const val TAG = "HevcVideoDecoder"
        private const val MAX_INPUT_BUFFER_BYTES = 2 * 1024 * 1024
        private const val MAX_CONSECUTIVE_INPUT_TIMEOUTS = 5
        private val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
        private val EMPTY_BYTES = ByteArray(0)
        private val POISON_FRAME = YoseiWire.DecodedVideoFrame(
            keyframe = false,
            still = false,
            ptsMicros = 0L,
            sendMicros = 0L,
            hvccData = EMPTY_BYTES
        )

        internal fun encodeParamSetsAnnexB(paramSets: List<ByteArray>): ByteArray {
            var totalSize = 0
            for (nal in paramSets) totalSize += 4 + nal.size
            val annexB = ByteArray(totalSize)
            var pos = 0
            for (nal in paramSets) {
                annexB[pos] = 0
                annexB[pos + 1] = 0
                annexB[pos + 2] = 0
                annexB[pos + 3] = 1
                System.arraycopy(nal, 0, annexB, pos + 4, nal.size)
                pos += 4 + nal.size
            }
            return annexB
        }

        internal fun extractDisplayDimensions(fmt: MediaFormat): Pair<Int, Int> {
            val cropW = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
            } else 0
            val cropH = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
            } else 0
            val w = if (cropW > 0) cropW else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
            val h = if (cropH > 0) cropH else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
            return w to h
        }

        private fun isAlreadyAnnexB(data: ByteArray): Boolean =
            data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() &&
                ((data[2] == 0.toByte() && data[3] == 1.toByte()) || data[2] == 1.toByte())

        /**
         * Validates strict 4-byte big-endian HVCC NAL length framing across the entire buffer.
         * CRITICAL: Must be checked BEFORE [isAlreadyAnnexB] because any HVCC NAL whose length is
         * 256..511 bytes (0x00000100..0x000001FF) starts with bytes `00 00 01 XX`, which otherwise
         * false-positives as a 3-byte Annex-B start code and feeds raw HVCC bytes into MediaCodec,
         * corrupting the HEVC DPB (black screen / garbled output)!
         */
        internal fun computeStrictHvccLength(data: ByteArray): Int {
            val n = data.size
            if (n < 5) return 0
            var offset = 0
            while (offset + 4 <= n) {
                val nalLen = ((data[offset].toInt() and 0xff) shl 24) or
                    ((data[offset + 1].toInt() and 0xff) shl 16) or
                    ((data[offset + 2].toInt() and 0xff) shl 8) or
                    (data[offset + 3].toInt() and 0xff)
                if (nalLen <= 0 || offset + 4 + nalLen > n) return 0
                offset += 4 + nalLen
            }
            return if (offset == n) offset else 0
        }

        /**
         * Computes the exact Annex-B byte length of an HVCC frame in a single zero-allocation scan.
         */
        internal fun computeAnnexBLength(data: ByteArray): Int {
            val strict = computeStrictHvccLength(data)
            if (strict > 0) return strict
            return if (isAlreadyAnnexB(data)) data.size else 0
        }

        /**
         * Zero-allocation HVCC -> Annex-B write directly into a MediaCodec input [ByteBuffer].
         * Returns the exact number of Annex-B bytes written.
         */
        internal fun writeHvccToAnnexBBuffer(data: ByteArray, dst: ByteBuffer): Int {
            val strict = computeStrictHvccLength(data)
            if (strict > 0) {
                var offset = 0
                while (offset + 4 <= strict) {
                    val nalLen = ((data[offset].toInt() and 0xff) shl 24) or
                        ((data[offset + 1].toInt() and 0xff) shl 16) or
                        ((data[offset + 2].toInt() and 0xff) shl 8) or
                        (data[offset + 3].toInt() and 0xff)
                    if (nalLen <= 0 || offset + 4 + nalLen > strict) break
                    dst.put(START_CODE)
                    dst.put(data, offset + 4, nalLen)
                    offset += 4 + nalLen
                }
                return offset
            }
            if (isAlreadyAnnexB(data)) {
                dst.put(data)
                return data.size
            }
            return 0
        }

        /**
         * Converts HVCC (4-byte big-endian length-prefixed NALs) to Annex-B (00 00 00 01).
         * Checks strict HVCC framing FIRST so 256..511 byte NALs (`00 00 01 XX`) are never
         * misclassified as 3-byte Annex-B start codes.
         */
        fun hvccToAnnexB(data: ByteArray): ByteArray {
            val validLen = computeStrictHvccLength(data)
            if (validLen > 0) {
                val out = ByteArray(validLen)
                System.arraycopy(data, 0, out, 0, validLen)
                var offset = 0
                while (offset + 4 <= validLen) {
                    val nalLen = ((out[offset].toInt() and 0xff) shl 24) or
                        ((out[offset + 1].toInt() and 0xff) shl 16) or
                        ((out[offset + 2].toInt() and 0xff) shl 8) or
                        (out[offset + 3].toInt() and 0xff)
                    out[offset] = 0
                    out[offset + 1] = 0
                    out[offset + 2] = 0
                    out[offset + 3] = 1
                    offset += 4 + nalLen
                }
                return out
            }
            if (isAlreadyAnnexB(data)) return data
            return EMPTY_BYTES
        }
    }
}
