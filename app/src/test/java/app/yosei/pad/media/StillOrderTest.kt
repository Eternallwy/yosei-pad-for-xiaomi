package app.yosei.pad.media

import app.yosei.pad.protocol.StillPicture
import app.yosei.pad.protocol.YoseiWire
import org.junit.Assert.*
import org.junit.Test

class StillOrderTest {
    private val order = StillOrder()
    private fun p(pts: Long, sent: Long = pts + 7, bands: Boolean = false, key: Boolean = true,
                  final: Boolean = true, hasSets: Boolean = key): StillPicture {
        val data = byteArrayOf(0, 0, 0, 3, 38, 1, 2)
        val params = if (hasSets) listOf(byteArrayOf(64, 1)) else emptyList()
        return StillPicture(YoseiWire.DecodedVideoFrame(key, true, pts, sent, data, params), bands, final)
    }

    @Test fun neverReplaceAnUnstartedMotionScreen() {
        assertTrue(order.admit(p(100)))
        assertFalse(order.release(100))
        assertFalse(order.show(100))
    }

    @Test fun onlyFinalFrameOfAnUnbrokenChainMayCoverTheLiveSurface() {
        order.motion(100, 102)
        assertFalse(order.admit(p(101, bands = true, key = false)))
        assertTrue(order.admit(p(102, bands = true, final = false)))
        assertFalse(order.release(102))
        assertTrue(order.admit(p(103, bands = true, key = false, final = false)))
        assertFalse(order.release(103))
        assertTrue(order.admit(p(104, bands = true, key = false)))
        assertFalse(order.release(110))
        assertTrue(order.release(104))
        assertFalse(order.show(103))
        assertTrue(order.show(104))
        assertFalse(order.show(104))
        assertFalse(order.release(104))
    }

    @Test fun brokenReferencesSurfaceResetOrDifferentEncoderNeedANewKey() {
        order.motion(50, 54)
        assertTrue(order.admit(p(51, bands = true, final = false)))
        order.invalidate()
        assertFalse(order.admit(p(52, bands = true, key = false)))
        assertFalse(order.admit(p(53, bands = true, hasSets = false)))
        assertFalse(order.admit(p(54, key = false)))
        assertFalse(order.admit(p(54, final = false)))
        assertTrue(order.admit(p(55)))
        assertFalse(order.admit(p(56, bands = true, key = false)))
        assertTrue(order.release(55))
        order.invalidate()
        assertFalse(order.show(55))
        assertTrue(order.admit(p(57, bands = true)))
    }

    @Test fun newMotionInvalidatesLateNetworkDecoderAndUiOutputs() {
        order.motion(120, 125)
        assertTrue(order.admit(p(117, 135)))
        assertFalse(order.release(117))
        assertTrue(order.admit(p(122, 122)))
        assertFalse(order.release(122))
        assertTrue(order.admit(p(123)))
        order.motion(125, 130)
        assertFalse(order.release(123))
        assertTrue(order.admit(p(130)))
        assertTrue(order.release(130))
        order.motion(135, 143)
        assertFalse(order.show(130))
        assertTrue(order.admit(p(140)))
        assertTrue(order.release(140))
        order.motion(140, 148)
        assertFalse(order.show(140))
    }

    @Test fun resumesOnlyOnANewerPaintedMotionTexture() {
        order.motion(200, 207)
        assertTrue(order.admit(p(210)))
        assertTrue(order.release(210))
        assertTrue(order.show(210))
        assertFalse(order.coveredByMotion(200_000))
        order.motion(215, 222)
        assertFalse(order.coveredByMotion(209_000))
        assertFalse(order.coveredByMotion(210_000))
        assertTrue(order.coveredByMotion(215_000))
        assertTrue(order.coveredByMotion(0))
        assertFalse(order.admit(p(208)))
    }

    @Test fun outOfOrderUiCallbacksCannotOverrideNewerPicture() {
        order.motion(100L, 103L)
        for (pts in 110L..111L) {
            assertTrue(order.admit(p(pts)))
            assertTrue(order.release(pts))
        }
        assertFalse(order.show(110))
        assertTrue(order.show(111))
        assertFalse(order.admit(p(111)))
        assertFalse(order.admit(p(Long.MAX_VALUE, 200L)))
        assertFalse(order.admit(p(0L)))
    }

    @Test fun delayedDecoderDoesNotBuildAnUnboundedPresentationQueue() {
        order.motion(2, 3)
        repeat(500) { assertTrue(order.admit(p(1000L + it))) }
        assertFalse(order.release(1000L))
        assertTrue(order.release(1499L))
        assertTrue(order.show(1499L))
    }
}
