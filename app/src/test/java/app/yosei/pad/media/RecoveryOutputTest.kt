package app.yosei.pad.media

import org.junit.Assert.*
import org.junit.Test

class RecoveryOutputTest {
    @Test fun onlyOutputFromSameCodecAndPresentationTimeClosesRecovery() {
        var now = 150_000L
        val output = RecoveryOutput { now }
        val codec = Any()
        output.submit(codec, 2300L, 120_000L)
        now += 5600L
        assertNull(output.take(Any(), 2300L))
        assertNull(output.take(codec, 2290L))
        assertEquals("UDP decoded sample=120000 toCodecUs=30000 codecUs=5600 afterAssemblyUs=35600",
            output.take(codec, 2300L))
        assertNull(output.take(codec, 2300L))
        output.submit(codec, 2301L, 150_000L)
        output.clear()
        assertNull(output.take(codec, 2301L))
        output.submit(codec, 2302L, 150_000L)
        output.submit(codec, 2303L, null)
        assertNull(output.take(codec, 2302L))
        assertNull(output.take(codec, 2303L))
    }
}
