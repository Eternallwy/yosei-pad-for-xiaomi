package app.yosei.pad.protocol

import app.yosei.pad.media.HevcSurfaceFrames
import app.yosei.pad.media.VideoStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/** Exercise the actual TCP payload, request tracking, cache files and presentation together. */
class SessionWallpaperTest {
    @get:Rule val cache = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val lock = Any()
    private val sent = LinkedBlockingQueue<Pair<Long, String>>()
    private val traces = LinkedBlockingQueue<String>()
    private lateinit var wallpaper: SessionWallpaper<BufferedImage>

    private var testNowNs: Long? = null

    private fun setup(retryMs: Long = 5_000, revisitMs: Long = 6_000) {
        wallpaper = SessionWallpaper(
            lock, scope, { cache.root }, true, { traces.add(it) },
            { gen, json ->
                check(json.getString("t") == "wantWallpaper")
                sent.offer(gen to json.getString("msg"))
            },
            { ImageIO.read(ByteArrayInputStream(it)) },
            retryMs, revisitMs, resizeClock = { testNowNs ?: System.nanoTime() }
        )
        connect(1, "first")
    }

    private fun connect(gen: Long, key: String) = synchronized(lock) {
        wallpaper.reset()
        wallpaper.start(gen, key)
        wallpaper.configureHello(DisplayConfig(1280, 800, 2.0, 120).hello("Tablet", "Xiaomi"), true)
    }

    @After fun close() {
        if (::wallpaper.isInitialized) synchronized(lock) { wallpaper.reset() }
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
    }

    private fun meta(hash: String, w: Int = 1280, h: Int = 800, space: String = "桌面一") =
        JSONObject().put("hash", hash).put("space", space).put("w", w).put("h", h)

    private fun announce(data: JSONObject) = synchronized(lock) {
        wallpaper.control(JSONObject().put("t", "wallpaperMeta").put("msg", data.toString()))
    }

    private fun hide() = synchronized(lock) {
        wallpaper.control(JSONObject().put("t", "wallpaperMeta").put("kind", "clear"))
    }

    // Mac reports logical points in the metadata, not the downsampled JPEG dimensions.
    private fun frame(data: JSONObject, width: Int = 64): ByteArray {
        val header = data.toString().toByteArray(Charsets.UTF_8)
        val bytes = ByteArrayOutputStream().use {
            check(ImageIO.write(BufferedImage(width, 40, BufferedImage.TYPE_INT_RGB), "jpeg", it))
            it.toByteArray()
        }
        return ByteBuffer.allocate(3 + header.size + bytes.size)
            .put(0x09.toByte()).putShort(header.size.toShort()).put(header).put(bytes).array()
    }

    private fun request() = requireNotNull(sent.poll(3, TimeUnit.SECONDS)) { "Missing wallpaper request" }

    private fun rendered(hash: String): BufferedImage = runBlocking {
        withTimeout(3_000) {
            requireNotNull(wallpaper.view.first { it.meta?.hash == hash && it.bitmap != null }.bitmap)
        }
    }

    private fun waitForCache(count: Int) = runBlocking {
        withTimeout(3_000) {
            while (cache.root.walk().count { it.extension == "jpg" } < count) delay(10)
        }
    }

    @Test fun multipleSizesAreFetchedOnceAndSupplementalRepliesNeverReplaceCurrentShape() {
        setup()
        val preferred = meta("preferred")
        val alternate = meta("large", 1706, 1066)
        val small = meta("small", 1088, 680)
        synchronized(lock) {
            listOf(preferred, alternate, alternate, small).forEach(::announce)
        }
        assertEquals(setOf(1L to "preferred", 1L to "large", 1L to "small"), List(3) { request() }.toSet())
        wallpaper.dispatchBinary(1, frame(preferred))
        assertEquals(64, rendered("preferred").width)
        wallpaper.dispatchBinary(1, frame(small, 48))
        wallpaper.dispatchBinary(1, frame(alternate, 96))
        waitForCache(3)
        assertEquals("preferred", wallpaper.view.value.meta?.hash)
        assertEquals(64, wallpaper.view.value.bitmap?.width)
        synchronized(lock) { wallpaper.canvas(1706, 1066, VideoStats(width = 2560, height = 1600)) }
        assertEquals(96, rendered("large").width)
        assertTrue(wallpaper.view.value.localResize)
        assertEquals(ResizeBackdrop.IMAGE, wallpaper.view.value.backdrop)
        wallpaper.rendered(VideoStats(2560, 1600))
        assertTrue(wallpaper.view.value.hold)
        wallpaper.rendered(VideoStats(3412, 2132))
        assertFalse(wallpaper.view.value.hold)
        assertTrue(sent.isEmpty())
    }

    @Test fun clearHidesButDoesNotDiscardInflightImageAndReconnectReadsDisk() {
        setup()
        val visible = meta("shared")
        announce(visible)
        assertEquals(1L to "shared", request())
        hide()
        wallpaper.dispatchBinary(1, frame(meta("shared", space = "原始桌面")))
        waitForCache(1)
        assertNull(wallpaper.view.value.meta)
        assertNull(wallpaper.view.value.bitmap)
        announce(visible)
        assertEquals(64, rendered("shared").width)
        assertFalse(wallpaper.view.value.hold)
        connect(2, "first")
        announce(visible)
        assertEquals(64, rendered("shared").width)
        assertTrue(sent.isEmpty())
        connect(3, "other")
        announce(visible)
        assertEquals(3L to "shared", request())
    }

    @Test fun obsoleteSessionAndMalformedFrameCannotClaimAValidOutstandingRequest() {
        setup()
        val data = meta("same")
        announce(data)
        assertEquals(1L to "same", request())
        connect(2, "other")
        announce(data)
        assertEquals(2L to "same", request())
        wallpaper.dispatchBinary(1, frame(data, 48))
        wallpaper.dispatchBinary(2, byteArrayOf(9, 0, 10, 1))
        wallpaper.dispatchBinary(2, frame(data, 96))
        assertEquals(96, rendered("same").width)
    }

    @Test fun clearStopsRetriesWhileTheCurrentImageGetsOnlyTwoRetries() {
        setup(retryMs = 70)
        announce(meta("gone"))
        assertEquals(1L to "gone", request())
        hide()
        announce(meta("current", space = "桌面二"))
        repeat(3) { assertEquals(1L to "current", request()) }
        assertNull(sent.poll(350, TimeUnit.MILLISECONDS))
    }

    @Test fun aLockedMacAndDisabledPreviewsPreventPresentationAndRequests() {
        setup()
        val data = meta("hidden")
        announce(data)
        request()
        wallpaper.setLocked(1, true)
        wallpaper.dispatchBinary(1, frame(data))
        announce(meta("locked"))
        assertNull(sent.poll(150, TimeUnit.MILLISECONDS))
        assertNull(wallpaper.view.value.bitmap)
        assertFalse(wallpaper.view.value.hold)
        wallpaper.setEnabled(false)
        wallpaper.setLocked(1, false)
        announce(meta("disabled"))
        assertNull(sent.poll(150, TimeUnit.MILLISECONDS))
        assertNull(wallpaper.view.value.bitmap)
    }

    @Test fun anUnsolicitedImageAndCorruptJpegNeverPoisonTheCache() {
        setup()
        val data = meta("wanted")
        announce(data)
        request()
        wallpaper.dispatchBinary(1, frame(meta("other")))
        val broken = frame(data)
        val count = ByteBuffer.wrap(broken, 1, 2).short.toInt()
        broken.fill(0, 3 + count)
        wallpaper.dispatchBinary(1, broken)
        assertEquals(1L to "wanted", request())
        assertNull(wallpaper.view.value.bitmap)
        assertFalse(cache.root.walk().any { it.extension == "jpg" })
        wallpaper.dispatchBinary(1, frame(data))
        assertEquals(64, rendered("wanted").width)
        waitForCache(1)
    }

    @Test fun clearingPreviewsDropsUnfinishedRequestsAndRemovesDiskEntries() {
        setup()
        val a = meta("a")
        announce(a)
        request()
        wallpaper.dispatchBinary(1, frame(a))
        waitForCache(1)
        val b = meta("b", space = "桌面二")
        announce(b)
        request()
        wallpaper.clear()
        wallpaper.dispatchBinary(1, frame(b))
        announce(a)
        assertEquals(1L to "a", request())
        assertNull(wallpaper.view.value.bitmap)
        assertFalse(cache.root.walk().any { it.extension == "jpg" })
    }

    @Test fun onlyARealCanvasResizeUsesTheStillAndNewVideoReleasesIt() {
        setup()
        val data = meta("current")
        announce(data)
        request()
        wallpaper.dispatchBinary(1, frame(data))
        rendered("current")
        val video = VideoStats(width = 2560, height = 1600, fps = 60)
        synchronized(lock) {
            wallpaper.control(JSONObject().put("t", "spacesTransition"))
            wallpaper.canvas(1280, 800, video)
            wallpaper.canvas(1280, 800, video.copy(fps = 120))
        }
        assertFalse(wallpaper.view.value.hold)
        synchronized(lock) { wallpaper.canvas(1706, 1066, video) }
        assertTrue(wallpaper.view.value.localResize)
        assertTrue(wallpaper.view.value.hold)
        wallpaper.rendered(VideoStats(3412, 2132))
        assertFalse(wallpaper.view.value.hold)
        assertFalse(wallpaper.view.value.localResize)
    }

    private val full = VideoStats(2242, 1400)
    private val defaultDisplay = JSONObject("""{"t":"display","w":1280,"h":800,"scale":2,"mb":30}""")
    private val moreDisplay = JSONObject("""{"t":"display","w":1600,"h":1000,"scale":2,"mb":30}""")
    private val defaultReport = JSONObject().put("t", "timing").put("msg",
        "resize to 2560x1600 px: mode changed +305, capture at size +435, first picture +384, clean +490 still (7 pictures held)")
    private val moreReport = JSONObject().put("t", "timing").put("msg",
        "resize to 3200x2000 px: mode changed +304, capture at size +410, first picture +355, clean +465 still (3 pictures held)")

    private fun cachedPoster(): BufferedImage {
        setup()
        wallpaper.hostInfo(1, "0.9.35", "3497")
        val data = meta("poster")
        announce(data)
        request()
        assertTrue(wallpaper.dispatchBinary(1, frame(data)))
        return rendered("poster")
    }

    private fun report(json: JSONObject) = synchronized(lock) { wallpaper.resizeReport(json) }

    @Test fun cachedImageFadesOnANewSurfaceEvenWhenTheReturnStreamKeepsItsSize() {
        val poster = cachedPoster()
        val frames = HevcSurfaceFrames()
        frames.outputFormat(full.width, full.height)
        fun update(pts: Long) {
            val snapshot = wallpaper.view.value
            wallpaper.rendered(frames.lookup(pts * 1000), snapshot, pts * 1000)
        }
        synchronized(lock) { wallpaper.canvas(1600, 1000, VideoStats(1122, 700)) }
        val outward = wallpaper.view.value
        assertSame(poster, outward.poster)
        assertNotNull(outward.imageFrames)
        assertFalse(outward.liveBridge)
        outward.imageFrames!!.record(1)
        frames.submitted(1)
        update(1) // adaptive output alone is insufficient
        assertTrue(wallpaper.view.value.hold)
        report(moreDisplay)
        report(moreReport)
        wallpaper.view.value.imageFrames!!.record(2)
        frames.submitted(2)
        update(2)
        assertFalse(wallpaper.view.value.hold)
        assertTrue(traces.any { "release=changed-frame" in it })

        synchronized(lock) { wallpaper.canvas(1280, 800, full) }
        report(moreDisplay)
        report(moreReport)
        report(defaultReport) // prior request, before target display
        report(defaultDisplay)
        val beforeClean = wallpaper.view.value
        beforeClean.imageFrames!!.record(3)
        frames.submitted(3)
        update(3)
        assertTrue(wallpaper.view.value.hold)
        beforeClean.imageFrames.record(4)
        report(defaultReport)
        val clean = wallpaper.view.value
        assertSame(poster, clean.poster)
        assertFalse(clean.liveBridge)
        assertNull(clean.relaxMs)
        report(defaultDisplay.put("mb", 0))
        assertSame(clean, wallpaper.view.value)
        assertSame(beforeClean, clean)
        frames.submitted(4) // queued before clean, decoded afterwards
        update(4)
        clean.imageFrames!!.record(5)
        update(5) // PTS not yet submitted
        assertTrue(wallpaper.view.value.hold)
        frames.submitted(5)
        update(5)
        assertFalse(wallpaper.view.value.hold)
        assertNull(wallpaper.view.value.imageFrames)
        assertTrue(wallpaper.view.value.fade)
        assertTrue(traces.any { "surface=2242x1400" in it && "cleanMs=490" in it && "release=clean-frame" in it })
        assertTrue(traces.any { "unmatched=1 outsidePhase=0 phaseInputs=3 tooEarly=2" in it })
        assertTrue(traces.none { "hold expired" in it })
        assertTrue(sent.isEmpty())
    }

    // The two control times and the text below are from the 3497 return to
    // default. The frame arrival / submission times are synthetic permutations.
    private val returnReport = JSONObject().put("t", "timing").put("msg",
        "resize to 2560x1600 px: mode changed +276, capture at size +438, first picture +347, clean +667 still (12 pictures held)")
    private fun at(ms: Long): Long = (8_000_000_000L + ms * 1_000_000L).also { testNowNs = it }

    private fun returnToDefault(): ImageResizeFrames {
        cachedPoster()
        synchronized(lock) {
            wallpaper.canvas(1600, 1000, full)
            at(0)
            wallpaper.canvas(1280, 800, full)
        }
        at(505)
        report(defaultDisplay)
        return requireNotNull(wallpaper.view.value.imageFrames)
    }

    @Test fun aVerifiedSameSizeTextureCanPrecedeTimingWithNoFurtherFrames() {
        val inputs = returnToDefault()
        val surfaces = HevcSurfaceFrames()
        surfaces.outputFormat(full.width, full.height)
        inputs.record(42, at(710))
        surfaces.submitted(42)
        at(745)
        wallpaper.rendered(surfaces.lookup(42_000), timestampNs = 42_000)
        report(moreReport)
        report(defaultDisplay.put("mb", 0))
        assertTrue(wallpaper.view.value.hold)
        at(761)
        report(returnReport)
        assertFalse(wallpaper.view.value.hold)
        assertTrue(wallpaper.view.value.fade)
        assertTrue(traces.any { "elapsedMs=761" in it && "release=surface-first inputMs=710" in it })
        report(returnReport)
        assertEquals(1, traces.count { "end fade=true" in it })
    }

    @Test fun queuedAfterMacCleanButRenderedAfterTimingKeepsItsInputEvidence() {
        val inputs = returnToDefault()
        inputs.record(41, at(600))
        inputs.record(42, at(723))
        val snapshot = wallpaper.view.value
        at(761)
        report(returnReport)
        assertSame(snapshot, wallpaper.view.value)
        at(770)
        wallpaper.rendered(full, snapshot, 41_000)
        assertTrue(wallpaper.view.value.hold)
        val surfaces = HevcSurfaceFrames()
        surfaces.outputFormat(full.width, full.height)
        surfaces.submitted(42)
        at(793)
        wallpaper.rendered(surfaces.lookup(42_000), snapshot, 42_000)
        assertTrue(traces.any { "elapsedMs=793" in it && "release=input-first inputMs=723" in it })
        assertFalse(wallpaper.view.value.hold)
    }

    @Test fun unknownLaterTextureInvalidatesTheCandidateAndInputAloneIsNotEnough() {
        val inputs = returnToDefault()
        inputs.record(41, at(717))
        at(738)
        wallpaper.rendered(full, timestampNs = 41_000)
        wallpaper.rendered(null, timestampNs = 42_000)
        inputs.record(43, at(750))
        at(761)
        report(returnReport)
        assertTrue(wallpaper.view.value.hold)
        wallpaper.rendered(full, timestampNs = 44_000)
        assertTrue(wallpaper.view.value.hold)
        inputs.record(45, at(782))
        at(824)
        wallpaper.rendered(full, timestampNs = 45_000)
        assertFalse(wallpaper.view.value.hold)
        assertTrue(traces.any { "elapsedMs=824" in it && "release=clean-frame inputMs=782" in it })
    }

    @Test fun aReplacedSurfaceMustShowItsOwnPictureEvenIfTheReportIsAlreadyIn() {
        val inputs = returnToDefault()
        inputs.record(42, at(700))
        wallpaper.rendered(full, timestampNs = 42_000)
        wallpaper.surfaceDetached()
        at(761)
        report(returnReport)
        assertTrue(wallpaper.view.value.hold)
        val old = wallpaper.view.value
        old.imageFrames!!.record(43, at(767))
        wallpaper.surfaceDetached()
        wallpaper.rendered(full, old, 43_000)
        wallpaper.rendered(full, timestampNs = 43_000)
        assertTrue(wallpaper.view.value.hold)
        wallpaper.view.value.imageFrames!!.record(44, at(794))
        at(820)
        wallpaper.rendered(full, timestampNs = 44_000)
        assertFalse(wallpaper.view.value.hold)
    }

    @Test fun refreshCannotRecycleAPresentedFrameOrAnInFlightCallback() {
        val inputs = returnToDefault()
        val old = wallpaper.view.value
        inputs.record(42, at(700))
        wallpaper.rendered(full, old, 42_000)
        synchronized(lock) { wallpaper.refreshRateChanged() }
        at(761)
        report(returnReport)
        report(defaultDisplay)
        report(returnReport)
        wallpaper.rendered(full, old, 42_000)
        wallpaper.rendered(full, timestampNs = 42_000)
        assertTrue(wallpaper.view.value.hold)
        hide()
        assertNull(wallpaper.view.value.imageFrames)
    }

    @Test fun changedFormatCanStillRevealThePictureBeforeTimingButNotBeforeDisplay() {
        cachedPoster()
        synchronized(lock) { wallpaper.canvas(1600, 1000, VideoStats(1122, 700)) }
        wallpaper.view.value.imageFrames!!.record(7)
        wallpaper.rendered(full, timestampNs = 7_000)
        assertTrue(wallpaper.view.value.hold)
        report(moreDisplay)
        wallpaper.rendered(full, timestampNs = 7_000)
        assertTrue(wallpaper.view.value.hold)
        wallpaper.view.value.imageFrames!!.record(8)
        wallpaper.rendered(full, timestampNs = 8_000)
        assertFalse(wallpaper.view.value.hold)
        report(moreReport)
        assertTrue(traces.any { "cleanMs=null" in it && "release=changed-frame" in it })
    }

    @Test fun repeatingAPosterCannotReusePriorReportsOrSurviveClearAndHostHold() {
        cachedPoster()
        synchronized(lock) { wallpaper.canvas(1600, 1000, full) }
        report(moreDisplay)
        report(moreReport)
        val previous = wallpaper.view.value
        synchronized(lock) { wallpaper.canvas(1280, 800, full) }
        report(defaultDisplay)
        report(defaultReport)
        previous.imageFrames!!.record(6)
        wallpaper.rendered(full, previous, 6_000)
        assertTrue(wallpaper.view.value.hold)
        synchronized(lock) { wallpaper.refreshRateChanged() }
        wallpaper.view.value.imageFrames!!.record(7)
        wallpaper.rendered(full, timestampNs = 7_000)
        assertTrue(wallpaper.view.value.hold)
        report(defaultDisplay)
        report(defaultReport)
        report(JSONObject().put("t", "timing").put("msg",
            "resize to 2560x1600 px: mode changed +288, capture at size +417, " +
                "first picture +402, wallpaper fade +418…+2510, clean +2538 superseded (100 pictures held)"))
        wallpaper.view.value.imageFrames!!.record(8)
        wallpaper.rendered(full, timestampNs = 8_000)
        assertTrue(wallpaper.view.value.hold)
        hide()
        assertEquals(WallpaperPresentation<BufferedImage>(), wallpaper.view.value)
        announce(meta("poster"))
        synchronized(lock) {
            wallpaper.canvas(1600, 1000, full)
            wallpaper.control(JSONObject("""{"t":"wallpaper","kind":"hold"}"""))
        }
        report(moreDisplay)
        report(moreReport)
        wallpaper.rendered(full)
        assertTrue(wallpaper.view.value.hold)
        assertFalse(wallpaper.view.value.localResize)
        assertNull(wallpaper.view.value.imageFrames)
        wallpaper.setLocked(1, true)
        assertEquals(WallpaperPresentation<BufferedImage>(), wallpaper.view.value)
    }

    @Test fun matchingReportsWithoutVideoDoNotExtendAnOpaquePosterToThreeSeconds() {
        cachedPoster()
        synchronized(lock) { wallpaper.canvas(1600, 1000, full) }
        report(moreDisplay)
        report(moreReport)
        wallpaper.rendered(null)
        assertTrue(wallpaper.view.value.hold)
        assertNull(wallpaper.view.value.relaxMs)
        runBlocking { withTimeout(1_700) { wallpaper.view.first { !it.hold } } }
        assertTrue(traces.any { "hold expired bridge=false display=true cleanMs=465" in it })
        assertTrue(wallpaper.view.value.fade)
    }

    @Test fun newAnnouncementInsideCooldownRestartsOneBoundedRound() {
        setup(retryMs = 35, revisitMs = 300)
        val data = meta("same-still")
        announce(data)
        repeat(3) { assertEquals(1L to "same-still", request()) }
        hide()
        repeat(5) { announce(data) }
        assertNull(sent.poll(100, TimeUnit.MILLISECONDS))
        repeat(3) { assertEquals(1L to "same-still", request()) }
        assertNull(sent.poll(380, TimeUnit.MILLISECONDS))
        assertEquals(1, traces.count { "refresh" in it })
        assertTrue(wallpaper.dispatchBinary(1, frame(data)))
        assertEquals(64, rendered("same-still").width)
    }

    @Test fun longAbsenceRestoresAllAttemptsAndClearCancelsDeferredRequest() {
        setup(retryMs = 50, revisitMs = 230)
        val data = meta("back")
        announce(data)
        assertEquals(1L to "back", request())
        hide()
        assertNull(sent.poll(290, TimeUnit.MILLISECONDS))
        announce(data)
        repeat(3) { assertEquals(1L to "back", request()) }
        announce(data)
        hide()
        assertNull(sent.poll(300, TimeUnit.MILLISECONDS))
        assertNull(wallpaper.view.value.meta)
    }

    @Test fun actualResizeCanRecoverAnExhaustedLookupWithoutAnotherAnnouncement() {
        setup(retryMs = 40, revisitMs = 220)
        val data = meta("still")
        announce(data)
        repeat(3) { assertEquals(1L to "still", request()) }
        val video = VideoStats(width = 2560, height = 1600)
        synchronized(lock) { wallpaper.canvas(1280, 800, video) }
        assertNull(sent.poll(270, TimeUnit.MILLISECONDS))
        synchronized(lock) { wallpaper.canvas(1706, 1066, video) }
        assertEquals(1L to "still", request())
        assertTrue(wallpaper.dispatchBinary(1, frame(data)))
        assertEquals(64, rendered("still").width)
    }

    @Test fun earlyAnnouncedReplyWinsRaceWithDiskLookupAndOnlyTheRightTagIsConsumed() {
        setup()
        val data = meta("keep-private")
        val early = frame(data, 77)
        synchronized(lock) {
            announce(data)
            assertFalse(wallpaper.dispatchBinary(1, byteArrayOf()))
            for (tag in listOf(1, 2, 3, 5, 8, 10, 16, 48, 49)) {
                assertFalse(wallpaper.dispatchBinary(1, early.clone().apply { this[0] = tag.toByte() }))
            }
            repeat(10) { wallpaper.unknownBinary(1, 127, 111) }
            assertTrue(wallpaper.dispatchBinary(1, early))
            assertTrue(wallpaper.dispatchBinary(1, early))
        }
        assertEquals(77, rendered("keep-private").width)
        waitForCache(1)
        assertTrue(sent.isEmpty())
        assertEquals(4, traces.count { "unknown TCP" in it })
        assertEquals(2, traces.count { "TCP tag=0x09" in it })
        assertFalse(traces.any { "keep-private" in it || "桌面一" in it })
    }

    @Test fun onlyCurrentSpaceColorsBridgeResizeWhileWaitingForTheJpeg() {
        setup()
        val video = VideoStats(width = 2560, height = 1600)
        val data = meta("current")
            .put("top", org.json.JSONArray("[0.4,0.7,0.1]"))
            .put("bottom", org.json.JSONArray("[0.9,0.2,0.5]"))
        announce(data)
        request()
        synchronized(lock) { wallpaper.canvas(1706, 1066, video) }
        assertNull(wallpaper.view.value.bitmap)
        assertTrue(wallpaper.view.value.localResize)
        assertEquals(ResizeBackdrop.COLORS, wallpaper.view.value.backdrop)
        wallpaper.rendered(VideoStats(3412, 2132))
        assertFalse(wallpaper.view.value.hold)
        hide()
        synchronized(lock) { wallpaper.canvas(1280, 800, video) }
        assertTrue(wallpaper.view.value.hold)
        assertEquals(ResizeBackdrop.LIVE, wallpaper.view.value.backdrop)
        assertNull(wallpaper.view.value.meta)
        assertNull(wallpaper.view.value.bitmap)
        wallpaper.rendered(VideoStats(2242, 1400))
        assertFalse(wallpaper.view.value.hold)
        assertTrue(wallpaper.view.value.fade)
    }

    @Test fun missingWallpaperNeverCoversVideoOrWaitsForMacDeadline() {
        setup()
        val video = VideoStats(width = 2242, height = 1400)
        synchronized(lock) { wallpaper.canvas(1706, 1066, video) }
        assertEquals(ResizeBackdrop.LIVE, wallpaper.view.value.backdrop)
        assertTrue(wallpaper.view.value.localResize)
        wallpaper.rendered(VideoStats(2242, 1400))
        assertTrue(wallpaper.view.value.hold)
        runBlocking { withTimeout(1_500) { wallpaper.view.first { !it.hold } } }
        assertTrue(wallpaper.view.value.fade)
        assertNull(wallpaper.view.value.bitmap)
        assertTrue(sent.isEmpty())
        wallpaper.setLocked(1, true)
        synchronized(lock) { wallpaper.canvas(1280, 800, video) }
        assertEquals(ResizeBackdrop.NONE, wallpaper.view.value.backdrop)
        assertFalse(wallpaper.view.value.hold)
    }

    @Test fun clearRemovesColorsImmediatelyWithoutRestartingTheBridgeAndLockCancelsIt() {
        setup()
        wallpaper.hostInfo(1, "0.9.35", "3497")
        announce(meta("color-only")
            .put("top", org.json.JSONArray("[0.4,0.7,0.1]"))
            .put("bottom", org.json.JSONArray("[0.9,0.2,0.5]")))
        request()
        synchronized(lock) {
            wallpaper.canvas(1706, 1066, VideoStats(2242, 1400))
            wallpaper.resizeReport(JSONObject("""{"t":"display","w":1706,"h":1066,"scale":2}"""))
        }
        val colors = wallpaper.view.value
        assertTrue(colors.liveBridge)
        assertNotNull(colors.relaxMs)
        assertEquals(ResizeBackdrop.COLORS, colors.backdrop)
        hide()
        val live = wallpaper.view.value
        assertEquals(ResizeBackdrop.LIVE, live.backdrop)
        assertTrue(live.hold)
        assertNull(live.meta)
        assertNull(live.bitmap)
        assertNull(live.poster)
        assertEquals(colors.relaxMs, live.relaxMs)
        wallpaper.setLocked(1, true)
        wallpaper.rendered(VideoStats(2244, 1402), live)
        assertEquals(WallpaperPresentation<BufferedImage>(), wallpaper.view.value)
        assertTrue(sent.isEmpty())
    }

    @Test fun aLateNativeReplyDoesNotFlashOverTheLiveTransition() {
        setup(retryMs = 45)
        val data = meta("late")
        wallpaper.hostInfo(1, "0.9.35", "3497")
        announce(data)
        request()
        val video = VideoStats(width = 2242, height = 1400)
        synchronized(lock) { wallpaper.canvas(1706, 1066, video) }
        assertTrue(wallpaper.dispatchBinary(1, frame(data)))
        assertEquals(64, rendered("late").width)
        assertEquals(ResizeBackdrop.LIVE, wallpaper.view.value.backdrop)
        synchronized(lock) {
            wallpaper.resizeReport(JSONObject("""{"t":"display","w":1706,"h":1066,"scale":2}"""))
        }
        wallpaper.rendered(VideoStats(2244, 1402))
        assertFalse(wallpaper.view.value.hold)
        synchronized(lock) { wallpaper.canvas(1280, 800, video) }
        assertEquals(ResizeBackdrop.IMAGE, wallpaper.view.value.backdrop)
        assertFalse(wallpaper.view.value.liveBridge)
        assertTrue(sent.isEmpty())
    }

    @Test fun aSecondShapeMayUseOnlyAnAdvertisedSameSpaceImageWithMatchingAspect() {
        setup()
        val small = meta("small")
        val large = meta("large", 1706, 1066)
        val video = VideoStats(width = 2242, height = 1400)
        announce(small)
        request()
        wallpaper.dispatchBinary(1, frame(small))
        val bitmap = rendered("small")
        synchronized(lock) {
            announce(small)
            announce(large)
            wallpaper.canvas(1706, 1066, video)
        }
        assertEquals("large", wallpaper.view.value.meta?.hash)
        assertNull(wallpaper.view.value.bitmap)
        assertSame(bitmap, wallpaper.view.value.poster)
        assertEquals(1L to "large", request())
        hide()
        assertNull(wallpaper.view.value.poster)
        synchronized(lock) {
            announce(small)
            announce(meta("square", 1024, 1024))
            wallpaper.canvas(1024, 1024, video)
        }
        assertEquals(ResizeBackdrop.LIVE, wallpaper.view.value.backdrop)
        assertNull(wallpaper.view.value.poster)
        synchronized(lock) {
            announce(meta("other", 1706, 1066, "桌面二"))
            wallpaper.canvas(1706, 1066, video)
        }
        assertNull(wallpaper.view.value.poster)
        assertEquals(ResizeBackdrop.LIVE, wallpaper.view.value.backdrop)
    }

    @Test fun anotherHostBuildKeepsStandardRetriesAndIgnoresOldHostInfo() {
        setup(retryMs = 40)
        wallpaper.hostInfo(1, "0.9.35", "3497")
        connect(2, "another")
        wallpaper.hostInfo(1, "0.9.35", "3497")
        wallpaper.hostInfo(2, "0.9.35", "3498")
        announce(meta("example"))
        repeat(3) { assertEquals(2L to "example", request()) }
    }

    @Test fun corruptEarlyFrameCannotReplaceGoodDiskImage() {
        setup()
        val data = meta("safe")
        val original = frame(data, 86)
        val jpeg = requireNotNull(WallpaperProtocol.decodeFrame(original)).bytes
        val store = WallpaperStore { cache.root }
        assertTrue(store.save("first", "safe", jpeg))
        val invalid = original.copyOf().apply { fill(0, size - jpeg.size) }
        synchronized(lock) {
            announce(data)
            assertTrue(wallpaper.dispatchBinary(1, invalid))
        }
        assertEquals(86, rendered("safe").width)
        assertTrue(sent.isEmpty())
        assertArrayEquals(jpeg, store.read("first", "safe"))
    }
}
