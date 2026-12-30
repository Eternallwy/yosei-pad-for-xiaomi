package app.yosei.pad.protocol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.yosei.pad.media.VideoStats
import app.yosei.pad.protocol.WallpaperProtocol.Metadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

internal enum class ResizeBackdrop { NONE, IMAGE, COLORS, LIVE }

internal data class WallpaperPresentation<T : Any>(
    val meta: Metadata? = null,
    val bitmap: T? = null,
    val hold: Boolean = false,
    val fade: Boolean = false,
    val localResize: Boolean = false,
    val backdrop: ResizeBackdrop = ResizeBackdrop.NONE,
    val poster: T? = null,
    val liveBridge: Boolean = false,
    val relaxMs: Int? = null,
    // Distinguish successive holds even when both use the same cached poster.
    val imageFrames: ImageResizeFrames? = null
)

/** One authenticated desktop. Control and canvas callbacks already hold the session lock. */
internal class SessionWallpaper<T : Any>(
    private val lock: Any,
    private val scope: CoroutineScope,
    cacheRoot: () -> File,
    private var enabled: Boolean,
    private val trace: (String) -> Unit,
    private val send: (Long, JSONObject) -> Boolean,
    private val decode: (ByteArray) -> T?,
    private val retryMs: Long = 600,
    private val revisitMs: Long = 6_000,
    importRoot: () -> File? = { null },
    watchUploads: Boolean = false,
    private val resizeClock: () -> Long = System::nanoTime
) {
    private val store = WallpaperStore(cacheRoot)
    private val imports = WallpaperImports(importRoot, if (watchUploads) ::importArrived else null)
    private var mac035 = false
    private val singleProbe get() = mac035
    private val presentation = MutableStateFlow(WallpaperPresentation<T>())
    val view = presentation.asStateFlow()
    private var generation = -1L
    private var mac = ""
    private var desktop = false
    private var locked = false
    private var width = 0
    private var height = 0
    private val active get() = desktop && enabled && generation >= 0 && !locked
    private val memory = LinkedHashMap<String, T>(4, 1f, true)
    private val candidates = linkedMapOf<String, Metadata>()
    private val pending = linkedMapOf<String, Transfer>()
    private var watchdog: Job? = null
    private var previousVideo: VideoStats? = null
    private var resize: MacResizeProgress? = null
    private var scale = 0
    private var lastMetaNs = 0L
    private var receivedFrames = 0
    private var unknownFrames = 0

    init {
        val initial = enabled
        cleanup.launch { imports.prepare(initial) }
        if (watchUploads) scope.coroutineContext[Job]?.invokeOnCompletion {
            cleanup.launch { imports.stopWatching() }
        }
    }

    // FileObserver is just a wake-up. Only a matching hash already advertised
    // by the current, unlocked desktop can be consumed on the serial IO lane.
    internal fun importArrived(hash: String) {
        scope.launch(io) {
            synchronized(lock) {
                if (!isActive || !active || hash !in candidates) return@synchronized
                val transfer = pending[hash]
                if (transfer == null) {
                    if (memory.containsKey(hash)) cleanup.launch { imports.discard(hash) }
                    return@synchronized
                }
                if (!transfer.decoding && transfer.worker?.isActive != true) lookup(hash, transfer)
            }
        }
    }

    // A unique instance per lookup also gates late workers after reset or eviction.
    private class Transfer {
        var worker: Job? = null
        var deadline: Job? = null
        var decoding = false
        var attempts = 0
        var requested = false
        var lastAttemptNs = 0L
        var waitingForRevisit = false
        fun pause() {
            deadline?.cancel()
            deadline = null
            waitingForRevisit = false
        }
        fun cancel() {
            worker?.cancel()
            pause()
        }
    }

    fun start(gen: Long, key: String) {
        generation = gen
        mac = key
        mac035 = false
        receivedFrames = 0
        unknownFrames = 0
    }

    // In Mac 3497 the receiver counts wantWallpaper but doesn't forward its
    // session context. Keep one standard probe in case the host was patched.
    // Never substitute another command or loosen the session checks.
    fun hostInfo(gen: Long, version: String, build: String) = synchronized(lock) {
        if (gen != generation || gen < 0) return@synchronized
        mac035 = version == "0.9.35" && (build == "3497" || build.isBlank())
        if (singleProbe) {
            pending.values.filter { it.requested }.forEach { it.pause() }
            trace("wallpaper: host 0.9.35 single probe, USB cache enabled=$enabled")
        }
    }

    fun configureHello(hello: JSONObject, isDesktop: Boolean) = synchronized(lock) {
        desktop = isDesktop
        width = hello.optInt("w")
        height = hello.optInt("h")
        scale = hello.optInt("scale")
        if (!isDesktop) invalidate()
        if (isDesktop && enabled && generation >= 0) {
            val knows = hello.getString("knows")
            val separator = if (knows == YoseiWire.FULL_CAPABILITIES) ", " else " "
            hello.put("knows", knows + separator + WallpaperProtocol.CAPABILITY)
        }
    }

    fun setLocked(gen: Long, value: Boolean) = synchronized(lock) {
        if (gen != generation || locked == value) return@synchronized
        locked = value
        if (locked) invalidate()
    }

    fun setEnabled(value: Boolean) = synchronized(lock) {
        if (enabled == value) return@synchronized
        enabled = value
        if (!value) invalidate()
        cleanup.launch {
            if (!value) store.clear()
            imports.prepare(value)
        }
        Unit
    }

    fun clear(key: String? = null) = synchronized(lock) {
        if (key == null || mac == key) invalidate()
        // Serialize deletion with all disk writes even when the Activity is finishing.
        val reopen = enabled
        cleanup.launch {
            store.clear(key)
            // Unclaimed files have no owner yet. Never retain them across an
            // explicit clear, preview opt-out or removal of a paired host.
            imports.prepare(false)
            if (reopen) imports.prepare(true)
        }
        Unit
    }

    fun reset() {
        invalidate()
        generation = -1L
        mac = ""
        desktop = false
        locked = false
    }

    private fun invalidate() {
        hideSpace()
        pending.values.forEach { it.cancel() }
        pending.clear()
        memory.clear()
    }

    // Mac sends clear for a Space without a usable still. In-flight responses
    // from another Space of this same Mac are still valuable when switching back.
    private fun hideSpace(keepLive: Boolean = false) {
        pending.values.forEach { it.pause() }
        candidates.clear()
        if (keepLive && presentation.value.liveBridge && resize != null) {
            // Drop *every* Space-specific value, but keep the original video
            // bridge and its deadline. A clear does not complete the resize.
            presentation.value = WallpaperPresentation(
                hold = true, localResize = true, backdrop = ResizeBackdrop.LIVE,
                liveBridge = true, relaxMs = presentation.value.relaxMs
            )
            return
        }
        watchdog?.cancel()
        previousVideo = null
        resize = null
        presentation.value = WallpaperPresentation()
    }

    fun control(json: JSONObject): WallpaperProtocol.Event? {
        if (!active) return null
        val event = WallpaperProtocol.decodeControl(json)
        when (event) {
            is Metadata -> announce(event)
            WallpaperProtocol.Clear -> {
                if (presentation.value.meta != null) trace("wallpaper: clear pending=${pending.size} frames=$receivedFrames")
                hideSpace(keepLive = true)
            }
            WallpaperProtocol.Hold -> hold(local = false)
            WallpaperProtocol.Fade -> end(true)
            WallpaperProtocol.End -> end(false)
            null -> trace("wallpaper: ignored invalid metadata or phase")
        }
        return event
    }

    private fun announce(meta: Metadata) {
        val now = System.nanoTime()
        val old = presentation.value.meta
        // The host advertises its preferred still first, then alternate shapes.
        // Do not let the last thumbnail win or cancel other lookups in the batch.
        if (old != null && old.space != meta.space) hideSpace()
        if (now - lastMetaNs > 350_000_000L) candidates.clear()
        lastMetaNs = now
        if (candidates.size < 5 || meta.hash in candidates) candidates[meta.hash] = meta
        select(advertised = meta.hash)
        if (meta.hash in candidates && meta.hash != view.value.meta?.hash) load(meta.hash, true)
    }

    private fun select(advertised: String? = null) {
        val best = candidates.values.minByOrNull {
            abs(it.width.toLong() - width) + abs(it.height.toLong() - height)
        } ?: return
        val old = presentation.value
        val hit = memory[best.hash] ?: old.bitmap?.takeIf { old.meta?.hash == best.hash }
        if (old.meta != best) {
            trace("wallpaper: select ${best.width}x${best.height} candidates=${candidates.size} " +
                "colors=${best.top != null && best.bottom != null} hashLength=${best.hash.length}")
            if (hit != null) trace("wallpaper: memory hit")
        }
        presentation.value = old.copy(meta = best, bitmap = hit)
        // A canvas change is also a fresh demand: the host need not send the
        // same metadata again when the best size has not changed.
        if (hit == null) load(best.hash, advertised == null || advertised == best.hash)
    }

    private fun load(hash: String, refresh: Boolean) {
        if (memory.containsKey(hash)) return
        val old = pending[hash]
        if (old != null) {
            if (old.worker?.isActive == true || old.decoding || old.waitingForRevisit) return
            if (singleProbe && old.requested) {
                if (refresh) lookup(hash, old)
                return
            }
            val ageMs = (System.nanoTime() - old.lastAttemptNs) / 1_000_000L
            // A fresh announcement can arrive after the Mac has populated its
            // shelf. Never lose it to a previous Space's exhausted retry budget.
            if (refresh && (old.attempts >= MAX_ATTEMPTS || ageMs >= revisitMs)) {
                old.pause()
                val wait = (revisitMs - ageMs).coerceAtLeast(0L)
                trace("wallpaper: refresh retryInMs=$wait")
                retry(hash, old, wait, restart = true)
            } else if (old.attempts < MAX_ATTEMPTS && old.deadline?.isActive != true &&
                hash == view.value.meta?.hash
            ) {
                retry(hash, old, (retryMs - ageMs).coerceAtLeast(0L))
            }
            return
        }
        if (pending.size >= 8) {
            val victim = pending.keys.firstOrNull { it !in candidates } ?: return
            pending.remove(victim)?.cancel()
        }
        val transfer = Transfer()
        pending[hash] = transfer
        lookup(hash, transfer)
    }

    private fun lookup(hash: String, transfer: Transfer) {
        val key = mac
        val readPrivateCache = !transfer.requested
        transfer.worker = scope.launch(io) {
            val local = if (readPrivateCache) store.read(key, hash)?.let(::decodeSafely) else null
            val jpeg = if (local == null && isActive) imports.matching(hash) else null
            val cached = local ?: jpeg?.let(::decodeSafely)
            if (jpeg != null && cached == null) imports.discard(hash)
            synchronized(lock) {
                if (!isActive || !active || key != mac || pending[hash] !== transfer ||
                    transfer.decoding
                ) return@launch
                transfer.worker = null
                if (jpeg != null && hash !in candidates) {
                    if (!transfer.requested) pending.remove(hash)
                    return@launch
                }
                if (cached != null) {
                    trace(if (local != null) "wallpaper: disk hit" else "wallpaper: USB JPEG verified and decoded")
                    publish(hash, cached)
                } else if (hash in candidates) {
                    if (!transfer.requested) request(hash, transfer)
                } else if (!transfer.requested) {
                    pending.remove(hash)
                }
            }
            // Save only after validating the live session above. A subsequent
            // clear runs after this save on the same serial IO dispatcher.
            if (cached != null && jpeg != null) {
                val saved = store.save(key, hash, jpeg)
                if (saved) imports.discard(hash)
                trace("wallpaper: USB disk saved=$saved")
            } else if (local != null) {
                imports.discard(hash)
            }
        }
    }

    private fun request(hash: String, transfer: Transfer) {
        val queued = send(generation, WallpaperProtocol.request(hash))
        transfer.requested = transfer.requested || queued
        transfer.lastAttemptNs = System.nanoTime()
        transfer.attempts++
        trace("wallpaper: request attempt=${transfer.attempts} queued=$queued frames=$receivedFrames")
        if (!singleProbe || !queued) retry(hash, transfer, retryMs * transfer.attempts)
    }

    private fun retry(hash: String, transfer: Transfer, waitMs: Long, restart: Boolean = false) {
        transfer.waitingForRevisit = restart
        transfer.deadline = scope.launch {
            delay(waitMs.coerceAtLeast(1L))
            synchronized(lock) {
                if (!isActive || pending[hash] !== transfer) return@synchronized
                transfer.waitingForRevisit = false
                if (!active || hash !in candidates) return@synchronized
                if (!restart && presentation.value.meta?.hash != hash) return@synchronized
                // Protect the first new video frame during a resize. The hold
                // watchdog also releases this delay if a Mac fade never arrives.
                if (presentation.value.hold) {
                    retry(hash, transfer, retryMs, restart)
                    return@synchronized
                }
                if (restart) transfer.attempts = 0
                if (transfer.attempts < MAX_ATTEMPTS) request(hash, transfer)
                else trace("wallpaper: no valid image after $MAX_ATTEMPTS attempts frames=$receivedFrames unknown=$unknownFrames")
            }
        }
    }

    /** No lock, decoding or allocation on the hot video/audio path. */
    fun dispatchBinary(gen: Long, frame: ByteArray): Boolean {
        if (frame.isEmpty() || frame[0] != WallpaperProtocol.TAG) return false
        synchronized(lock) {
            if (gen != generation) return true
            receivedFrames++
            trace("wallpaper: TCP tag=0x09 bytes=${frame.size} frames=$receivedFrames active=$active")
            if (!active) return true
        }
        receiveFrame(gen, frame)
        return true
    }

    fun unknownBinary(gen: Long, tag: Byte, bytes: Int) = synchronized(lock) {
        if (gen == generation && active && pending.isNotEmpty() && ++unknownFrames <= 4) {
            trace("wallpaper: unknown TCP tag=${tag.toInt() and 0xff} bytes=$bytes")
        }
    }

    private fun receiveFrame(gen: Long, frame: ByteArray) {
        val image = WallpaperProtocol.decodeFrame(frame) { trace("wallpaper: frame rejected reason=$it") } ?: return
        val hash = image.metadata.hash
        synchronized(lock) {
            if (!active || gen != generation) return
            val transfer = pending[hash]
            // A response can beat the asynchronous disk read on reannouncement.
            // Accept only an advertised candidate or a late, requested reply.
            if (transfer == null || (!transfer.requested && hash !in candidates)) {
                trace("wallpaper: ignored unmatched frame bytes=${image.size}")
                return
            }
            if (transfer.decoding) {
                trace("wallpaper: duplicate while decoding")
                return
            }
            transfer.decoding = true
            transfer.pause()
            val interruptedLookup = transfer.attempts == 0
            transfer.worker?.cancel()
            val key = mac
            trace("wallpaper: received bytes=${image.size} current=${presentation.value.meta?.hash == hash}")
            transfer.worker = scope.launch(io) {
                val jpeg = image.bytes
                val decoded = decodeSafely(jpeg)
                // A malformed early frame must not suppress an existing disk
                // hit or overwrite that entry with undecodable data.
                val bitmap = decoded ?: if (interruptedLookup && isActive) {
                    store.read(key, hash)?.let(::decodeSafely)
                } else null
                synchronized(lock) {
                    if (!isActive || pending[hash] !== transfer) return@launch
                    transfer.worker = null
                    transfer.decoding = false
                    if (bitmap == null) {
                        trace("wallpaper: rejected image")
                        if (presentation.value.meta?.hash == hash && transfer.attempts < MAX_ATTEMPTS &&
                            (!singleProbe || !transfer.requested)
                        ) {
                            request(hash, transfer)
                        }
                        return@launch
                    }
                    if (decoded == null) trace("wallpaper: disk hit after invalid early frame")
                    else trace("wallpaper: decoded current=${presentation.value.meta?.hash == hash}")
                    publish(hash, bitmap)
                }
                if (decoded != null) trace("wallpaper: disk saved=${store.save(key, hash, jpeg)}")
            }
        }
    }

    private fun decodeSafely(jpeg: ByteArray): T? = try {
        decode(jpeg)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.io.IOException) {
        null
    }

    private fun publish(hash: String, bitmap: T) {
        pending.remove(hash)?.pause()
        memory[hash] = bitmap
        if (memory.size > 3) {
            val other = memory.keys.firstOrNull { it != presentation.value.meta?.hash }
            if (other != null) memory.remove(other)
        }
        if (hash == presentation.value.meta?.hash) {
            presentation.value = presentation.value.copy(bitmap = bitmap)
        }
    }

    // A Mac may do its own fade without sending a hold. Only bridge a real
    // logical canvas change. With no still or colors keep the live surface,
    // never a screenshot or a poster from the Space that was just cleared.
    fun canvas(width: Int, height: Int, video: VideoStats?, scale: Int = this.scale) {
        if (width == this.width && height == this.height) return
        this.width = width
        this.height = height
        this.scale = scale
        if (!active) return
        select()
        val current = presentation.value
        if (video == null || current.hold && !current.localResize) return
        previousVideo = video
        hold(local = true)
    }

    fun refreshRateChanged() {
        val progress = resize ?: return
        progress.supersede()
        val current = presentation.value
        if (current.imageFrames != null) presentation.value = current.copy(imageFrames = ImageResizeFrames())
        trace("wallpaper: resize refresh elapsedMs=${progress.elapsedMs()}")
    }

    // An already displayed picture stops being evidence when its TextureView goes away.
    fun surfaceDetached() = synchronized(lock) {
        val current = presentation.value
        val prior = current.imageFrames ?: return@synchronized
        val empty = ImageResizeFrames()
        empty.reportNs = prior.reportNs
        presentation.value = current.copy(imageFrames = empty)
    }

    // Called by MacDesktopFeatures under the authenticated generation lock.
    fun resizeReport(json: JSONObject) {
        val progress = resize ?: return
        val current = presentation.value
        // On 3497 these controls share the ordered channel. A prior resize
        // can finish after the user requests the same target again.
        val frames = current.imageFrames
        if (frames != null && !progress.atSize && json.opt("t") == "timing") return
        if (!progress.accept(json)) return
        val now = resizeClock()
        val elapsed = progress.elapsedMs(now)
        if (frames != null && progress.cleanMs == null) {
            // New display or superseded target. A successful clean report
            // keeps the same window, including callbacks already in flight.
            presentation.value = current.copy(imageFrames = ImageResizeFrames())
        }
        if (!progress.atSize && progress.cleanMs == null) {
            trace("wallpaper: resize superseded elapsedMs=$elapsed")
            return
        }
        trace("wallpaper: resize ${json.optString("t")} elapsedMs=$elapsed cleanMs=${progress.cleanMs}")
        if (frames != null && progress.cleanMs != null) {
            frames.reportNs = now
            // Only a same-size frame already verified on the live texture can
            // be pending here. A newer unverified update clears that evidence.
            if (frames.latestSurfacePtsNs != 0L) {
                val input = frames.inputNs(frames.latestSurfacePtsNs)
                val old = previousVideo
                when {
                    input == ImageResizeFrames.MISSING -> progress.outsidePhase++
                    old != null && progress.eligible(input, now) -> finishSurface(progress, old, "surface-first", input)
                    else -> frames.tooEarly++
                }
            }
            return
        }
        if (current.liveBridge && current.relaxMs == null) {
            presentation.value = current.copy(relaxMs = progress.remainingMs().toInt())
        }
    }

    fun rendered(
        visible: VideoStats?,
        snapshot: WallpaperPresentation<T> = presentation.value,
        timestampNs: Long = 0
    ) = synchronized(lock) {
        val old = previousVideo ?: return@synchronized
        if (snapshot !== presentation.value || !snapshot.localResize) return@synchronized
        val frames = snapshot.imageFrames
        frames?.latestSurfacePtsNs = 0L
        if (visible == null || visible.width <= 0 || visible.height <= 0) {
            resize?.let { it.unmatchedFrames++ }
            return@synchronized
        }
        val input = frames?.inputNs(timestampNs) ?: ImageResizeFrames.MISSING
        if (frames != null && input == ImageResizeFrames.MISSING) {
            resize?.let { it.outsidePhase++ }
            return@synchronized
        }
        val (width, height) = visible
        val changed = width != old.width || height != old.height
        val progress = resize
        if (progress == null) {
            if (changed) end(true)
            return@synchronized
        }
        progress.matchedFrames++
        // A stream can adapt to half resolution before the Mac even changes
        // displays. Same-sized output also occurs under the wire size cap.
        if (progress.cleanMs == null) {
            if (!progress.atSize) return@synchronized
            if (!changed) {
                frames?.latestSurfacePtsNs = timestampNs
                return@synchronized
            }
        } else if (frames != null && !progress.eligible(input, frames.reportNs)) {
            frames.tooEarly++
            return@synchronized
        }
        val reason = when {
            frames != null && progress.cleanMs != null && input < frames.reportNs -> "input-first"
            changed -> "changed-frame"
            else -> "clean-frame"
        }
        finishSurface(progress, visible, reason, input)
    }

    private fun finishSurface(progress: MacResizeProgress, visible: VideoStats, reason: String, inputNs: Long) {
        val elapsed = progress.elapsedMs(resizeClock())
        val inputMs = if (inputNs == ImageResizeFrames.MISSING) null else progress.elapsedMs(inputNs)
        trace("wallpaper: resize surface=${visible.width}x${visible.height} elapsedMs=$elapsed " +
            "display=${progress.atSize} cleanMs=${progress.cleanMs} backdrop=${presentation.value.backdrop} " +
            "release=$reason inputMs=$inputMs")
        end(true)
    }

    // Never substitute an unannounced still, a previous Space, or a different
    // aspect ratio. The exact size keeps its own lookup and identity.
    private fun alternate(meta: Metadata?): T? {
        if (meta == null || meta.space.isNullOrBlank()) return null
        val ratio = meta.width.toDouble() / meta.height
        val near = candidates.values.filter {
            it.hash != meta.hash && it.space == meta.space && memory.containsKey(it.hash) &&
                (it.width != meta.width || it.height != meta.height) &&
                abs(it.width.toDouble() / it.height - ratio) < ratio * 0.02
        }.minByOrNull { abs(it.width.toLong() - meta.width) + abs(it.height.toLong() - meta.height) }
        return near?.let { memory[it.hash] }
    }

    private fun hold(local: Boolean) {
        watchdog?.cancel()
        if (!local) previousVideo = null
        val current = presentation.value
        val poster = current.bitmap ?: alternate(current.meta)
        val backdrop = when {
            poster != null -> ResizeBackdrop.IMAGE
            current.meta?.top != null && current.meta.bottom != null -> ResizeBackdrop.COLORS
            else -> ResizeBackdrop.LIVE
        }
        val progress = if (local && mac035 && scale in 1..3) MacResizeProgress(width, height, scale, resizeClock()) else null
        val bridge = progress != null && poster == null
        val trackImage = progress != null && poster != null
        resize = progress
        // Choose once. If IO finishes during the transition, use that JPEG
        // next time instead of swapping the backdrop halfway through a fade.
        presentation.value = current.copy(
            hold = true, fade = false, localResize = local, backdrop = backdrop, poster = poster,
            liveBridge = bridge, relaxMs = null, imageFrames = if (trackImage) ImageResizeFrames() else null
        )
        trace("wallpaper: hold local=$local ready=${poster != null} backdrop=$backdrop " +
            "alternate=${poster != null && current.bitmap == null} bridge=$bridge trackImage=$trackImage")
        watchdog = scope.launch {
            delay(when {
                !local -> 1_250L
                backdrop == ResizeBackdrop.LIVE -> 650L
                else -> 850L
            })
            // Keep Test13's exit time if the viewer receives no matching
            // progress. Extend observation only while the tint is already fading.
            if (bridge) {
                val remaining = synchronized(lock) {
                    if (!isActive || progress !== resize) return@launch
                    if (presentation.value.relaxMs != null) progress.remainingMs() else 0L
                }
                if (remaining > 0) delay(remaining)
            }
            synchronized(lock) {
                if (isActive) {
                    trace("wallpaper: hold expired bridge=$bridge display=${resize?.atSize} cleanMs=${resize?.cleanMs}")
                    end(true)
                }
            }
        }
    }

    private fun end(fade: Boolean) {
        watchdog?.cancel()
        previousVideo = null
        resize?.let {
            trace("wallpaper: resize finished elapsedMs=${it.elapsedMs(resizeClock())} matched=${it.matchedFrames} " +
                "unmatched=${it.unmatchedFrames} outsidePhase=${it.outsidePhase} " +
                "phaseInputs=${presentation.value.imageFrames?.arrivals} tooEarly=${presentation.value.imageFrames?.tooEarly}")
        }
        resize = null
        trace("wallpaper: end fade=$fade")
        presentation.value = presentation.value.copy(hold = false, fade = fade, localResize = false, imageFrames = null)
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        val io = Dispatchers.IO.limitedParallelism(1)
        val cleanup = CoroutineScope(io)
    }
}

// Display point sizes in the metadata need not equal the encoded JPEG pixels.
internal fun decodeWallpaperBitmap(bytes: ByteArray): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val w = options.outWidth
    val h = options.outHeight
    if (options.outMimeType != "image/jpeg" || w !in 1..16384 || h !in 1..16384) return null
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (w.toLong() * h > 2_500_000L * options.inSampleSize * options.inSampleSize) {
        options.inSampleSize *= 2
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
