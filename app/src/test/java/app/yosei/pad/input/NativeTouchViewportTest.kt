package app.yosei.pad.input

import app.yosei.pad.protocol.NativeContacts
import app.yosei.pad.ui.PadUiLogic
import org.junit.Assert.*
import org.junit.Test

class NativeTouchViewportTest {
    @Test fun leoHalfAndFullFramesPreserveQuantizedPositionsInEitherOrder() {
        val small = PadUiLogic.fitDesktop(2560, 1600, 1122, 700)
        val large = PadUiLogic.fitDesktop(2560, 1600, 2242, 1400)
        assertEquals(2560 to 1597, small)
        assertEquals(2560 to 1599, large)
        for ((a, b) in listOf(small to large, large to small)) {
            val anchor = NativeTouchViewport(a.first, a.second)
            fun pack(size: Pair<Int, Int>, lift: Int = -1): String? {
                val (w, h) = size
                assertTrue(anchor.accepts(w, h))
                return NativeContacts.snapshot(3, lift, anchor.width, anchor.height, { 19 - it },
                    { anchor.x(100f + it * 980, w) }, { anchor.y(h * 0.5f + (it - 1) * 797, h) })
            }
            for (lift in -1..2) assertEquals(pack(a, lift), pack(b, lift))
        }
    }

    @Test fun toleranceIsMeasuredFromDownAndNeverAccumulates() {
        val a = NativeTouchViewport(1597, 2560)
        assertTrue(a.accepts(1599, 2560))
        assertEquals(401f, a.x(402f, 1599), 0f)
        assertFalse(a.accepts(1600, 2560))
        assertFalse(a.accepts(1599, 2558))
        assertFalse(a.accepts(2560, 1597))
        assertFalse(a.accepts(0, 0))
        assertFalse(NativeTouchViewport(1000, 1001).accepts(1002, 1001))
    }
}
