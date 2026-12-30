package app.yosei.pad.protocol

import app.yosei.pad.media.HevcSurfaceFrames
import app.yosei.pad.media.VideoStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.ConcurrentLinkedQueue

class MacResizeProgressTest {
    @Test fun onlyValidAndRecentInputTimestampsMatchInOneImagePhase() {
        val inputs = ImageResizeFrames()
        inputs.record(-1)
        inputs.record(0)
        inputs.record(Long.MAX_VALUE)
        assertEquals(ImageResizeFrames.MISSING, inputs.inputNs(0))
        assertEquals(0, inputs.arrivals)
        inputs.record(22, 145L)
        assertEquals(ImageResizeFrames.MISSING, inputs.inputNs(22))
        assertEquals(145L, inputs.inputNs(22_000))
        assertEquals(ImageResizeFrames.MISSING, ImageResizeFrames().inputNs(22_000))
        repeat(app.yosei.pad.media.HevcInputQueue.CAPACITY) { inputs.record(23L + it, 146L + it) }
        assertEquals(ImageResizeFrames.MISSING, inputs.inputNs(22_000))
        assertEquals(146L, inputs.inputNs(23_000))
        inputs.record(24, 180L)
        assertEquals(ImageResizeFrames.MISSING, inputs.inputNs(24_000))
    }

    @Test fun cleanDurationRejectsEarlyInputButDoesNotDelayPostReportInput() {
        val start = 9_876_543_210L
        val p = MacResizeProgress(1280, 800, 2, start)
        val cutoff = start + 519_000_000
        val report = start + 620_000_000
        assertTrue(p.accept(display()))
        assertFalse(p.eligible(cutoff, report))
        assertTrue(p.accept(still))
        assertFalse(p.eligible(ImageResizeFrames.MISSING, report))
        assertFalse(p.eligible(cutoff - 1, report))
        assertTrue(p.eligible(cutoff, report))
        assertTrue(p.eligible(report + 1, report))
        assertTrue(p.eligible(cutoff - 1, cutoff - 2))
        p.supersede()
        assertFalse(p.eligible(cutoff, report))
    }

    @get:Rule val cache = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val lock = Any()
    private val log = ConcurrentLinkedQueue<String>()
    private val features = MacDesktopFeatures(lock, scope, { cache.root }, true, { log.add(it) }) { _, _ ->
        error("A resize must not send another command")
    }
    private val wallpaper get() = features.wallpaper
    private val view get() = wallpaper.view.value
    private val old = VideoStats(2244, 1402)
    private val target = VideoStats(2242, 1400)

    private fun connect(gen: Long = 1, version: String = "0.9.35", build: String = "3497") {
        features.start(gen, "test")
        wallpaper.configureHello(DisplayConfig(1706, 1066, 2.0, 120).hello("Tablet", "Xiaomi"), true)
        wallpaper.hostInfo(gen, version, build)
    }

    @After fun stop() {
        features.reset()
        scope.cancel()
    }

    private fun resize(w: Int = 1280, h: Int = 800) = synchronized(lock) {
        wallpaper.canvas(w, h, old, 2)
    }

    private fun display(w: Int = 1280, h: Int = 800, scale: Int = 2) =
        JSONObject("""{"t":"display","w":$w,"h":$h,"scale":$scale}""")

    private fun timing(msg: String) = JSONObject().put("t", "timing").put("msg", msg)

    // Redacted 0.9.35 (3497) reports. No new message types, phase names or IDs.
    private val prefix = "resize to 2560x1600 px: mode changed +291, capture at size +465, first picture +417, "
    private val still = timing(prefix + "clean +519 still (11 pictures held)")
    private val replaced = timing("resize to 2560x1600 px: mode changed +288, capture at size +417, " +
        "first picture +402, wallpaper fade +418…+2510, clean +2538 superseded (100 pictures held)")
    private val faded = timing("resize to 2560x1600 px: mode changed +309, capture at size +431, " +
        "first picture +375, wallpaper fade +375…+2259, clean +2359 after the wallpaper's fade (164 pictures held)")

    @Test fun logicalPointsCapturePixelsAndOutputPixelsAreIndependent() {
        connect()
        resize()
        assertTrue(view.liveBridge)
        val before = view
        features.receive(0, display())
        features.receive(1, display(2560, 1600))
        features.receive(1, display(scale = 1))
        features.receive(1, display().put("w", "1280"))
        features.receive(1, timing("resize to 3412x2132 px: mode changed +286, capture at size +458, " +
            "first picture +423, clean +531 still (7 pictures held)"))
        wallpaper.rendered(VideoStats(1122, 702))
        assertSame(before, view)
        features.receive(1, display())
        val begun = view
        assertNotNull(begun.relaxMs)
        features.receive(1, display().put("mb", 30))
        assertSame(begun, view)
        val frames = HevcSurfaceFrames()
        frames.outputFormat(old.width, old.height)
        frames.submitted(80)
        frames.outputFormat(target.width, target.height)
        wallpaper.rendered(frames.lookup(80_000))
        wallpaper.rendered(frames.lookup(81_000))
        assertTrue(view.hold)
        frames.submitted(81)
        wallpaper.rendered(frames.lookup(81_000))
        assertFalse(view.hold)
        assertTrue(view.fade)
        assertTrue(log.any { "surface=2242x1400" in it })
    }

    @Test fun cleanIsOnlyAHintAndDoesNotRequireAnEncodedSizeChange() {
        connect(build = "")
        resize(1088, 680)
        features.receive(1, display(1088, 680))
        wallpaper.rendered(old)
        assertTrue(view.hold)
        features.receive(1, timing("resize to 2176x1360 px: mode changed +297, capture at size +426, " +
            "first picture +410, clean +513 still (1 pictures held)"))
        wallpaper.rendered(null)
        assertTrue(view.hold)
        wallpaper.rendered(old)
        assertFalse(view.hold)
        assertTrue(log.any { "cleanMs=513" in it })
    }

    @Test fun sameTargetRefreshDoesNotRecycleEvidenceOrRestartTheTint() {
        connect()
        synchronized(lock) { wallpaper.refreshRateChanged() }
        assertFalse(view.hold)
        resize()
        features.receive(1, display())
        val first = view
        synchronized(lock) { wallpaper.refreshRateChanged() }
        wallpaper.rendered(target)
        assertTrue(view.hold)
        features.receive(1, display())
        features.receive(1, replaced)
        wallpaper.rendered(target)
        assertSame(first, view)
        features.receive(1, display())
        features.receive(1, faded)
        assertSame(first, view)
        wallpaper.rendered(target)
        assertFalse(view.hold)
        assertTrue(log.any { "cleanMs=2359" in it })
        assertTrue(log.none { "cleanMs=2538" in it })
    }

    @Test fun noPictureReturnAndUnrelatedTimingsCannotUnlockSameSizedPictures() {
        val progress = MacResizeProgress(1280, 800, 2)
        assertFalse(progress.accept(timing(prefix + "wallpaper after its fade, +2582 since the request")))
        assertFalse(progress.accept(timing(prefix + "no picture at the size, clean +3001 at the deadline (0 pictures held)")))
        assertFalse(progress.accept(timing(prefix + "clean +999999999999 still (1 pictures held)")))
        assertNull(progress.cleanMs)
        assertTrue(progress.accept(still))
        assertEquals(519, progress.cleanMs)
        assertFalse(progress.accept(faded))
    }

    @Test fun bothObservedFormatDelaysFitButTheVisualLimitNeverExtends() {
        val progress = MacResizeProgress(1280, 800, 2, startNs = 0)
        assertEquals(2333L, progress.remainingMs(667_000_000))
        progress.supersede()
        assertEquals(254L, progress.remainingMs(2_746_000_000))
        assertTrue(progress.accept(timing(prefix + "wallpaper fade +426…+2996, clean +3002 at the deadline (170 pictures held)")))
        assertEquals(0L, progress.remainingMs(3_002_000_000))
    }

    @Test fun normalResizesReplaceOldReportsAndHostPhasesRemainAuthoritative() {
        connect()
        resize()
        val original = view
        resize(1088, 680)
        features.receive(1, still)
        features.receive(1, display())
        wallpaper.rendered(target)
        assertNull(view.relaxMs)
        features.receive(1, display(1088, 680))
        wallpaper.rendered(target, original)
        assertTrue(view.hold)
        features.receive(1, JSONObject("""{"t":"wallpaper","kind":"hold"}"""))
        assertFalse(view.liveBridge)
        assertTrue(view.hold)
        features.receive(1, display(1088, 680))
        wallpaper.rendered(target)
        assertTrue(view.hold)
        features.receive(1, JSONObject("""{"t":"wallpaper","kind":"fade"}"""))
        assertFalse(view.hold)
    }

    @Test fun priorVersionsAndUnknownBuildsKeepPreviousBehavior() {
        connect(version = "0.9.32", build = "")
        resize()
        assertFalse(view.liveBridge)
        wallpaper.rendered(target)
        assertFalse(view.hold)
        connect(2, build = "3498")
        resize()
        features.receive(1, display())
        assertFalse(view.liveBridge)
        assertNull(view.relaxMs)
    }

    @Test fun noReportOrFrameCannotKeepTheTransitionOpen() {
        connect()
        resize()
        wallpaper.rendered(null)
        runBlocking { withTimeout(1_500) { wallpaper.view.first { !it.hold } } }
        assertTrue(view.fade)
        assertTrue(log.any { "hold expired bridge=true" in it })
        assertTrue(log.any { "matched=0 unmatched=1" in it })
    }

    @Test fun matchingDisplayExtendsOnlyObservationAndCannotHoldPastCleanGate() {
        connect()
        val start = System.nanoTime()
        resize()
        features.receive(1, display())
        assertNotNull(view.relaxMs)
        runBlocking { withTimeout(5_000) { wallpaper.view.first { !it.hold } } }
        assertTrue((System.nanoTime() - start) / 1_000_000L >= 2746L)
        assertTrue(log.any { "hold expired bridge=true display=true" in it })
        assertTrue(view.fade)
    }
}
