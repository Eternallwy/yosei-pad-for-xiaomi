package app.yosei.pad.protocol

import app.yosei.pad.ui.PadUiLogic
import app.yosei.pad.ui.ScalePreset
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class MacDisplayModeTest {
    private fun desktop(
        preset: ScalePreset, hz: Int = 120,
        panelW: Int = 2560, panelH: Int = 1600
    ): DisplayConfig {
        val (w, h) = PadUiLogic.computeLogicalDisplaySize(panelW, panelH, preset.scale, hz)
        return DisplayConfig(w, h, MacDisplayMode.RETINA_SCALE.toDouble(), hz)
    }

    // Independently evaluate the Mac 3497 decision on the actual hello/canvas JSON.
    private fun hostHz(json: JSONObject): Int {
        val multiplier = minOf(json.getInt("scale"), 2)
        val pixels = json.getLong("w") * json.getLong("h") * multiplier * multiplier
        return minOf(json.getInt("hz"), if (pixels < 6_500_001) 120 else 60)
    }

    private fun checkMode(json: JSONObject, type: String, w: Int, h: Int, hz: Int) {
        assertEquals(type, json.getString("t"))
        assertEquals(w, json.getInt("w"))
        assertEquals(h, json.getInt("h"))
        assertEquals(2, json.getInt("scale"))
        assertEquals(hz, json.getInt("hz"))
        assertEquals(hz.toDouble(), json.getDouble("fps"), 0.0)
        assertEquals(hz, hostHz(json))
    }

    @Test fun inclusiveBoundaryAndOriginalRegression() {
        assertEquals(6_500_000L, MacDisplayMode.pixels(1250, 1300, 2))
        assertTrue(MacDisplayMode.supportsHighRefresh(1250, 1300))
        assertFalse(MacDisplayMode.supportsHighRefresh(1252, 1300))
        assertEquals(1250 to 1300, MacDisplayMode.fitRetina(1250, 1300, 2500, 2600, 120))
        assertEquals(7_274_384L, MacDisplayMode.pixels(1706, 1066, 2))
        assertEquals(7_274_384L, MacDisplayMode.pixels(1706, 1066, 3))
        assertTrue(MacDisplayMode.supportsHighRefresh(1706, 1066, 1))
        assertEquals(60, hostHz(DisplayConfig(1706, 1066, 2.0, 120).canvas()))
        assertEquals(120, hostHz(DisplayConfig(1280, 800, 2.0, 120).canvas()))
    }

    @Test fun onBothPadsAllThreePresetsKeep120AndAvoidDuplicateCanvas() {
        for ((pxW, pxH) in listOf(2560 to 1600, 2880 to 1800)) {
            val normal = desktop(ScalePreset.DEFAULT, 120, pxW, pxH)
            val large = desktop(ScalePreset.MORE_SPACE, 120, pxW, pxH)
            val text = desktop(ScalePreset.LARGER_TEXT, 120, pxW, pxH)
            val plan = SessionDisplayPlan(normal)
            checkMode(plan.initial.hello("Pad", "Model"), "hello", pxW / 2, pxH / 2, 120)
            assertFalse(plan.awaitingRestore)
            assertNull(plan.nextCanvas(normal, settled = true))
            for (request in listOf(large, normal, text, large, normal)) {
                assertFalse(plan.wouldChangeSizeAndRate(request))
                val canvas = requireNotNull(plan.nextCanvas(request)).canvas()
                checkMode(canvas, "canvas", request.widthPoints, request.heightPoints, 120)
                assertNull(plan.nextCanvas(request))
            }
            checkMode(large.canvas(), "canvas", 1600, 1000, 120)
            val expected = if (pxW == 2560) 1088 to 680 else 1226 to 766
            assertEquals(expected, text.widthPoints to text.heightPoints)
        }
    }

    @Test fun largePresetAppliesFromHelloThroughRotationAndReconnect() {
        val landscape = desktop(ScalePreset.MORE_SPACE)
        val portrait = desktop(ScalePreset.MORE_SPACE, 120, 1600, 2560)
        for (beside in listOf(false, true)) {
            val plan = SessionDisplayPlan(landscape.copy(beside = beside))
            val hello = plan.initial.hello("Pad", "Model")
            checkMode(hello, "hello", 1600, 1000, 120)
            assertEquals(beside, hello.getBoolean("beside"))
            checkMode(requireNotNull(plan.nextCanvas(portrait.copy(beside = beside))).canvas(), "canvas", 1000, 1600, 120)
            assertNull(plan.nextCanvas(portrait.copy(beside = beside)))
            checkMode(SessionDisplayPlan(portrait).initial.hello("Pad", "Model"), "hello", 1000, 1600, 120)
        }
    }

    @Test fun fullSize60KeepsOriginalResolutionAndAvoidsIneffectiveBootstrap() {
        for ((pxW, pxH) in listOf(2560 to 1600, 2880 to 1800)) {
            val large = desktop(ScalePreset.MORE_SPACE, 60, pxW, pxH)
            val normal = desktop(ScalePreset.DEFAULT, 60, pxW, pxH)
            val expected = if (pxW == 2560) 1706 to 1066 else 1920 to 1200
            val plan = SessionDisplayPlan(large)
            checkMode(plan.initial.hello("Pad", "Model"), "hello", expected.first, expected.second, 60)
            assertFalse(plan.awaitingRestore)
            assertNull(plan.nextCanvas(large, settled = true))
            assertFalse(plan.wouldChangeSizeAndRate(normal))
            checkMode(requireNotNull(plan.nextCanvas(normal)).canvas(), "canvas", pxW / 2, pxH / 2, 60)
            checkMode(requireNotNull(plan.nextCanvas(large)).canvas(), "canvas", expected.first, expected.second, 60)
        }
    }

    @Test fun explicitRateAndStartupResizeGuardDoesNotAdvanceSentState() {
        val big60 = desktop(ScalePreset.MORE_SPACE, 60)
        val big120 = desktop(ScalePreset.MORE_SPACE, 120)
        val small60 = desktop(ScalePreset.DEFAULT, 60)
        val small120 = desktop(ScalePreset.DEFAULT, 120)
        val plan = SessionDisplayPlan(small60)
        assertTrue(plan.awaitingRestore)
        assertTrue(plan.wouldChangeSizeAndRate(big60))
        assertEquals(small60, plan.nextCanvas(small60, settled = true))
        assertFalse(plan.wouldChangeSizeAndRate(big60))
        assertEquals(big60, plan.nextCanvas(big60))
        assertTrue(plan.wouldChangeSizeAndRate(big120))
        assertNull(plan.nextCanvas(big60))
        assertEquals(small60, plan.nextCanvas(small60))
        assertFalse(plan.wouldChangeSizeAndRate(small120))
        assertEquals(small120, plan.nextCanvas(small120))
        assertEquals(big120, plan.nextCanvas(big120))
        assertTrue(plan.wouldChangeSizeAndRate(big60))
    }

    @Test fun windowSizesRemainEvenAndProportionalWithoutEnlargingEitherAxis() {
        for (w in 640..4480 step 101) for (h in 480..3200 step 73) {
            for (preset in ScalePreset.entries) {
                val original = desktop(preset, 60, w, h)
                val mode = desktop(preset, 120, w, h)
                val x = mode.widthPoints
                val y = mode.heightPoints
                assertTrue(x in 2..original.widthPoints && y in 2..original.heightPoints)
                assertEquals(0, (x or y) and 1)
                assertTrue(4L * x * y <= 6_500_000L)
                if (4L * original.widthPoints * original.heightPoints <= 6_500_000L) {
                    assertEquals(original.copy(hz = 120), mode)
                } else {
                    // Rounding to the even grid moves each scaled edge by less than 2 points.
                    val cross = abs(x * original.heightPoints - y * original.widthPoints)
                    assertTrue(cross <= 2 * maxOf(original.widthPoints, original.heightPoints))
                }
            }
        }
    }
}
