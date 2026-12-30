package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MacPowerStatusTest {
    private val open = JSONObject(
        """{"t":"lid","kind":"open","device":"Mac","awake":{"on":true,"helper":"enabled",
            "battery":true,"percent":68,"when":"session","holding":true,"starts":15,"mins":30}}"""
    )

    @Test
    fun hostsWithoutLidReportsStaySilentAndWakeIsUnrelated() {
        val unknown = MacPowerStatus()
        assertEquals("", unknown.summary(true))
        assertNull(unknown.warning(false))
        val current = unknown.withControl(open)
        for (type in listOf("wake", "mac", "stats", "")) {
            val unrelated = JSONObject().put("t", type).put("kind", "closed")
            assertSame(unknown, unknown.withControl(unrelated))
            assertSame(current, current.withControl(unrelated))
        }
        assertSame(current, current.withControl(JSONObject("""{"t":"lid","kind":"unknown"}""")))
    }

    @Test
    fun readsBatteryAndActiveHoldWithoutInferringPhysicalLidOrRemainingTime() {
        val status = MacPowerStatus().withControl(open)
        assertEquals(false, status.lidClosed)
        assertEquals(true, status.onBattery)
        assertEquals(68, status.batteryPercent)
        assertEquals("session", status.sleepMode)
        assertEquals(30, status.minutes)
        assertEquals(15, status.starts)
        assertEquals(true, status.awakeEnabled)
        assertEquals(true, status.holding)
        assertEquals("enabled", status.helper)
        assertEquals("电池供电 68% · 正在保持唤醒", status.summary(true))
        assertEquals("On battery 68% · Staying awake", status.summary(false))
        assertNull(status.warning(true))
    }

    @Test
    fun olderBareLidReportsClearPreviousBatteryAndWarnings() {
        val closed = MacPowerStatus().withControl(open).withControl(
            JSONObject("""{"t":"lid","kind":"closed","lidReportedAt":1789000000.5}""")
        )
        assertEquals(MacPowerStatus(lidClosed = true), closed)
        assertNotNull(closed.warning(true))
        val cleared = closed.withControl(JSONObject("""{"t":"lid","kind":"open"}"""))
        assertNull(cleared.warning(false))
        assertEquals("", cleared.summary(false))
    }

    @Test
    fun powerSourceIsIndependentOfPercentAndHoldIsIndependentOfPreference() {
        val status = MacPowerStatus().withControl(JSONObject(
            """{"t":"lid","kind":"open","awake":{"on":true,"battery":false,"percent":100,
                "holding":false,"when":"always","ended":"hot"}}"""
        ))
        assertEquals(false, status.holding)
        assertEquals("hot", status.ended)
        assertTrue(status.summary(true).contains("已接电源 100%"))
        assertTrue(status.warning(true)!!.contains("过热"))
        assertNull(status.withControl(open).warning(true))
    }

    @Test
    fun malformedTelemetryCannotLookLikeZeroChargeOrActiveHold() {
        val awake = JSONObject().put("on", true).put("holding", "true")
            .put("battery", 0).put("starts", 15).put("when", "unknown")
        val message = JSONObject().put("t", "lid").put("kind", "open").put("awake", awake)
        for (value in listOf(-1, 101, 21.5, "0", JSONObject.NULL)) {
            awake.put("percent", value)
            val status = MacPowerStatus().withControl(message)
            assertNull(status.onBattery)
            assertNull(status.batteryPercent)
            assertNull(status.holding)
            assertFalse(status.summary(false).contains("%"))
            assertNull(status.warning(true))
        }
        awake.put("percent", 0).put("helper", "approval")
        assertEquals(0, MacPowerStatus().withControl(message).batteryPercent)
        assertNotNull(MacPowerStatus().withControl(message).warning(false))
        awake.put("on", "true")
        assertEquals(MacPowerStatus(lidClosed = false), MacPowerStatus().withControl(message))
    }
}
