package app.yosei.pad.ui

import app.yosei.pad.protocol.*
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class DesktopSizeTest {
    private val normal = PictureDisplay(1280, 800, 2)
    private val roomy = PictureDisplay(1440, 900, 2)

    @Test fun fivePreviewsAndElevenRowsUseTheSamePadGeometry() {
        val grid = DesktopGrid.forWindow(2560, 1600, 120)
        assertEquals(listOf(1088 to 680, 1136 to 710, 1184 to 740, 1232 to 770, 1280 to 800,
            1360 to 850, 1440 to 900, 1520 to 950, 1600 to 1000, 1664 to 1040, 1706 to 1066),
            grid.all.map { it.points.width to it.points.height })
        assertEquals(listOf(0, 2, 4, 6, 8), grid.quick.map { grid.all.indexOf(it) })
        assertEquals(grid.all.take(9), grid.available)
        assertEquals(grid.all[8], grid.resolve(DesktopStep.MAXIMUM))
        val lower = DesktopGrid.forWindow(2560, 1600, 60)
        assertEquals(grid.all, lower.available)
        assertEquals(grid.quick, lower.quick)
        assertEquals(DesktopStep.MAXIMUM, lower.resolve(DesktopStep.MAXIMUM).step)
    }

    @Test fun orientationSplitWindowsAndHighRefreshBounds() {
        val windows = listOf(2560 to 1600, 2880 to 1800, 1920 to 1080, 1600 to 1600, 1080 to 1920,
            1280 to 720, 1024 to 600, 1000 to 1600, 834 to 1194, 853 to 734, 3840 to 2160,
            1233 to 876, 720 to 960, 0 to 0, 2 to 2000)
        for ((w, h) in windows) for (hz in listOf(60, 120)) {
            val grid = DesktopGrid.forWindow(w, h, hz)
            val rotated = DesktopGrid.forWindow(h, w, hz)
            assertTrue(grid.available.isNotEmpty())
            assertTrue(grid.quick.isNotEmpty())
            assertEquals(grid.all.size, grid.all.distinctBy { it.points }.size)
            assertEquals(grid.available.map { it.step }, rotated.available.map { it.step })
            assertEquals(grid.available.map { it.points.width to it.points.height },
                rotated.available.map { it.points.height to it.points.width })
            for ((i, option) in grid.available.withIndex()) {
                val (x, y, scale) = option.points
                assertEquals(0, (x or y) and 1)
                assertEquals(2, scale)
                assertTrue(maxOf(x,y) in 640..2560 && minOf(x,y) in 480..1600)
                if (hz > 60) assertTrue(x.toLong() * y * 4 <= 6_500_000)
                if (grid.available.size > 1) assertTrue("$w x $h -> $option", abs(x.toDouble() * h / (w.toDouble() * y) - 1) < .00251)
                assertEquals(grid.available.getOrNull(i - 1), grid.adjacent(option.points, true))
                assertEquals(grid.available.getOrNull(i + 1), grid.adjacent(option.points, false))
            }
        }
    }

    @Test fun roundingAgainstThePixelLimitCannotDisplaceDefaultOrReverseAStep() {
        for ((w, h) in listOf(3248 to 2779, 2779 to 3248, 1981 to 1982, 2779 to 2779, 4800 to 1132)) {
            for (rate in listOf(60, 120)) {
                val grid = DesktopGrid.forWindow(w, h, rate)
                assertEquals(DesktopStep.DEFAULT, grid.resolve(DesktopStep.DEFAULT).step)
                assertTrue(grid.quick.any { it.step == DesktopStep.DEFAULT })
                for ((a, b) in grid.available.zipWithNext()) {
                    assertTrue(a.points.width <= b.points.width)
                    assertTrue(a.points.height <= b.points.height)
                    assertEquals(b, grid.adjacent(a.points, false))
                    assertEquals(a, grid.adjacent(b.points, true))
                }
            }
        }
    }

    @Test fun stepperUsesActualMacSizeNotTheLastSavedRow() {
        val grid = DesktopGrid.forWindow(2560, 1600, 120)
        assertEquals(DesktopStep.MEDIUM_FINE, grid.adjacent(normal, true)?.step)
        assertEquals(DesktopStep.ROOM_FINE, grid.adjacent(normal, false)?.step)
        assertEquals(DesktopStep.SPACE_FINE, grid.adjacent(roomy, false)?.step)
        assertNull(grid.adjacent(PictureDisplay(1600, 1000, 2), false))
        assertNull(grid.adjacent(PictureDisplay(800, 1280, 2), false))
        assertNull(grid.adjacent(normal.copy(scale = 1), true))
    }

    @Test fun test30PreferencesKeepTheirEffectiveSize() {
        for (hz in listOf(60, 120)) for (preset in ScalePreset.entries) {
            val old = JSONObject().put("scale", preset.name).put("hz", hz)
            val migrated = PadUiLogic.deserializePreferences(old)
            val point = DesktopGrid.forWindow(2560, 1600, hz).resolve(migrated.desktopSizes.general).points
            assertEquals(PadUiLogic.computeLogicalDisplaySize(2560, 1600, preset.scale, hz), point.width to point.height)
            assertEquals(migrated, PadUiLogic.deserializePreferences(PadUiLogic.serializePreferences(migrated)))
        }
    }

    @Test fun preferencesAreIsolatedAndShowingAllDoesNotChangeTheSelection() {
        val one = DesktopSizes().choose("key-A", DesktopStep.DEFAULT).choose(null, DesktopStep.ROOM)
        assertEquals(DesktopStep.DEFAULT, one.read("key-A"))
        assertEquals(DesktopStep.ROOM, one.read("key-B"))
        val two = one.choose("key-B", DesktopStep.EXTRA).copy(showAll = true)
        val saved = two.json()
        saved.getJSONObject("hosts").put("bad", "UNKNOWN").put("", "SPACE").put("wrong", 9)
        assertEquals(two, DesktopSizes.parse(saved, DesktopStep.LARGE))
        assertEquals(two.copy(showAll = false).read("key-B"), two.read("key-B"))
        assertEquals(one, two.choose("key-B", null).copy(showAll = false))
        assertEquals(DesktopStep.ROOM, one.choose("key-A", null).read("key-A"))
        assertFalse(DesktopEdit(null, DesktopStep.SPACE).affects("key-A", one))
        assertTrue(DesktopEdit(null, DesktopStep.SPACE).affects("key-B", one))
        assertFalse(DesktopEdit("key-B", DesktopStep.SPACE).affects("key-A", one))
        assertTrue(DesktopEdit("key-A", null).affects("key-A", one))
    }

    @Test fun helloUsesTheAuthenticatedKeyEvenIfTheIpHasChanged() {
        val base = DisplayConfig(1280,800,2.0,60)
        val map = mapOf("A" to roomy, "B" to PictureDisplay(1706,1066,2))
        val plan = SessionDisplayPlan(base.forPairing("A", map))
        assertEquals(base.copy(widthPoints = 1440, heightPoints = 900, hz = 120), plan.initial)
        val hello = plan.initial.hello("Pad", "Test")
        assertEquals(1440, hello.getInt("w"))
        assertEquals(900, hello.getInt("h"))
        assertEquals(120, hello.getInt("hz"))
        assertEquals(60, SessionDisplayPlan(base.forPairing("B", map)).initial.hz)
        assertEquals(base, base.forPairing("other", map))
        assertEquals(base, base.forPairing("", map))
        assertEquals(base.copy(hz = 120), base.copy(hz = 120).forPairing("B", map))
        for (mode in listOf(SessionMode.KEYS_ONLY, SessionMode.CONTROLLER_ONLY)) {
            val keys = base.copy(sessionMode = mode)
            assertEquals(keys, keys.forPairing("A", map))
        }
    }

    @Test fun failedQueueAndUnconfirmedAttemptRemainRetryableWithoutAutomaticWrites() {
        val base = DisplayConfig(1280,800,2.0,120)
        val next = base.copy(widthPoints = 1440, heightPoints = 900)
        val plan = SessionDisplayPlan(base)
        var writes = 0
        assertFalse(plan.submit(next, false) { false })
        assertTrue(plan.submit(next, false) { writes++; true })
        assertFalse(plan.submit(next, false) { writes++; true })
        plan.rebase(normal)
        assertEquals(1, writes)
        assertTrue(plan.submit(next, false) { writes++; it.canvas().getInt("hz") == 120 })
        assertEquals(2, writes)
    }

    @Test fun rotationDuringStartupKeepsRateChangesAndResizesSeparate() {
        val base = DisplayConfig(1280, 800, 2.0, 60)
        val plan = SessionDisplayPlan(base)
        val rotated = base.copy(widthPoints = 800, heightPoints = 1280)
        val sent = mutableListOf<DisplayConfig>()
        assertTrue(plan.awaitingRestore)
        assertFalse(plan.submit(rotated, true) { sent.add(it) })
        assertTrue(sent.isEmpty())
        assertTrue(plan.awaitingRestore)
        assertFalse(plan.submit(base, true) { false })
        assertTrue(plan.awaitingRestore)
        assertTrue(plan.submit(base, true) { sent.add(it) })
        assertFalse(plan.awaitingRestore)
        assertTrue(plan.submit(rotated, false) { sent.add(it) })
        assertFalse(plan.submit(base.copy(hz = 120), false) { sent.add(it) })
        assertEquals(listOf(base, rotated), sent)
    }

    @Test fun touchHelpFollowsTheActualGrantAndSelectedMode() {
        assertEquals(TouchHelp.DIRECT, TouchHelp.from(TouchMode.DIRECT, false, true))
        assertEquals(TouchHelp.FALLBACK, TouchHelp.from(TouchMode.DIRECT, true, false))
        assertEquals(TouchHelp.NATIVE, TouchHelp.from(TouchMode.DIRECT, true, true))
        assertEquals(TouchHelp.TRACKPAD, TouchHelp.from(TouchMode.TRACKPAD, true, true))
        assertTrue(TouchHelp.NATIVE.pinch(true, PinchTarget.VIEWPORT).contains("原生直接触摸由 Mac 处理"))
        assertFalse(TouchHelp.TRACKPAD.pinch(true, PinchTarget.MAC_APP).contains("原生直接触摸"))
    }

    @Test fun staleReportScaleMismatchAndDisconnectCannotCommit() = runBlocking {
        val change = PendingDesktop(2, "A", DesktopEdit("A", DesktopStep.ROOM), roomy)
        val original = MacDesktopState(2, "A", normal)
        val state = MutableStateFlow(original)
        val wait = async(start = CoroutineStart.UNDISPATCHED) { change.waitForDisplay(state) }
        assertFalse(change.confirmed(original.copy(display = roomy.copy(scale = 1))))
        assertFalse(change.confirmed(MacDesktopState(3, "A", roomy)))
        assertFalse(change.confirmed(MacDesktopState(2, "B", roomy)))
        assertFalse(change.confirmed(original.copy(display = PictureDisplay(900,1440,2))))
        state.value = original.copy(display = roomy)
        assertTrue(wait.await())
        assertTrue(change.waitForDisplay(state))
        state.value = original
        assertFalse(change.waitForDisplay(state, 10))
        val dropped = async(start = CoroutineStart.UNDISPATCHED) { change.waitForDisplay(state) }
        state.value = MacDesktopState()
        assertFalse(dropped.await())
    }
}
