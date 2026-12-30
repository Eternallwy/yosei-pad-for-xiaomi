package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PictureQualityTest {
    private val manual = PictureProfile(PictureMode.MANUAL)
    private val auto = QualityMode.AUTOMATIC

    @Test fun exactMacFieldsForAllPresetsAndNoDisplayCommands() {
        assertEquals(listOf(1, 2, 4, 8, 15, 25, 40, 60), PictureProfile.BITRATES)
        assertEquals(listOf(120, 60, 30, 15), PictureProfile.RATES)
        var total = 0
        for (b in PictureProfile.BITRATES) for (hz in PictureProfile.RATES)
            for (raster in RasterPolicy.entries) for (color in PictureColor.entries) {
                val p = manual.copy(mbps = b, fps = hz, raster = raster, color = color)
                val wire = YoseiWire.encodeControl(p.tune())
                assertEquals(YoseiWire.TAG_CONTROL, wire.first())
                val decoded = JSONObject(String(wire, 1, wire.size - 1, Charsets.UTF_8))
                assertEquals(setOf("t", "kbps", "fps", "kind", "msg"), decoded.keys().asSequence().toSet())
                assertEquals("tune", decoded.getString("t"))
                assertEquals(b * 1000, decoded.getInt("kbps"))
                assertEquals(hz.toDouble(), decoded.getDouble("fps"), 0.0)
                assertEquals(listOf("full", "moving", "half")[raster.ordinal], decoded.getString("kind"))
                assertEquals(listOf("standard", "10bit")[color.ordinal], decoded.getString("msg"))
                assertEquals(p, PictureProfile.parse(JSONObject(p.json().toString())))
                total++
            }
        assertEquals(192, total)
    }

    @Test fun oneManualTuneAfterHostPreferenceAndFirstPictureInEveryOrder() {
        for (signals in listOf("hpv", "hvp", "vph", "vhp", "phv", "pvh")) {
            val sent = mutableListOf<JSONObject>()
            val trial = SessionBitrateTrial { sent.add(it) }
            for (c in signals) {
                assertFalse(sent.any { it.optString("t") == "tune" })
                when (c) {
                    'h' -> trial.onHostInfo("0.9.36", "3500")
                    'p' -> trial.setPicture(manual)
                    'v' -> trial.onVideoReady(120)
                }
            }
            trial.onHostInfo("0.9.36", "3500")
            trial.onLowData(false)
            trial.onCanvas(60)
            trial.onCanvas(120)
            trial.setPicture(manual)
            repeat(20) { trial.retryPicture() }
            assertEquals(signals, listOf("data", "tune"), sent.map { it.getString("t") })
            assertEquals(60_000, sent.last().getInt("kbps"))
            assertEquals(120, sent.last().getInt("fps"))
            assertEquals("full", sent.last().getString("kind"))
            assertEquals("standard", sent.last().getString("msg"))
        }
    }

    @Test fun activeChangesResemblePhoneSequenceWithoutChangingTheCanvas() {
        val sent = mutableListOf<JSONObject>()
        val trial = SessionBitrateTrial { sent.add(it) }
        trial.onHostInfo("0.9.36", "3500")
        trial.setPicture(PictureProfile())
        trial.onVideoReady(120)
        val initial = manual.copy(mbps = 2, fps = 30, raster = RasterPolicy.MOVING)
        for (profile in listOf(initial, initial.copy(mbps = 60), manual.copy(raster = RasterPolicy.MOVING), manual)) {
            trial.setPicture(profile)
            trial.onCanvas(120)
        }
        trial.setPicture(manual.copy(mode = PictureMode.AUTO))
        trial.setPicture(PictureProfile())
        assertEquals(listOf("data", "tune", "tune", "tune", "tune", "tune"), sent.map { it.getString("t") })
        assertEquals(listOf(2000, 60000, 60000, 60000), sent.subList(1, 5).map { it.getInt("kbps") })
        assertEquals(listOf(30, 30, 120, 120), sent.subList(1, 5).map { it.getInt("fps") })
        assertEquals(1, sent.last().length())
    }

    @Test fun revokeBeforeLowAndUnpauseWithoutDiscardingLimits() {
        val sent = mutableListOf<JSONObject>()
        val trial = SessionBitrateTrial { sent.add(it) }
        trial.onHostInfo("0.9.36", "3500")
        trial.onVideoReady(120)
        trial.setPicture(manual)
        trial.setPicture(manual.copy(mode = PictureMode.LOW))
        trial.onLowData(true)
        trial.setPicture(manual)
        assertEquals(listOf("data", "tune", "tune", "data", "data", "tune"), sent.map { it.getString("t") })
        assertEquals(1, sent[2].length())
        assertEquals("low", sent[3].getString("kind"))
        assertEquals(auto.wireValue, sent[4].getString("kind"))
        assertEquals(60_000, sent.last().getInt("kbps"))
    }

    @Test fun rejectedTuneAndRevokeRetriedWithoutDuplicateOrLowOvertakingClear() {
        var acceptTune = false
        val sent = mutableListOf<JSONObject>()
        val trial = SessionBitrateTrial { (it.getString("t") != "tune" || acceptTune) && sent.add(it) }
        trial.onHostInfo("0.9.36")
        trial.onVideoReady(120)
        trial.setPicture(manual)
        assertEquals(1, sent.size)
        acceptTune = true
        repeat(5) { trial.retryPicture() }
        assertEquals(2, sent.size)
        acceptTune = false
        trial.setPicture(manual.copy(mode = PictureMode.LOW))
        assertEquals(2, sent.size)
        acceptTune = true
        repeat(5) { trial.retryPicture() }
        assertEquals(listOf("data", "tune", "tune", "data"), sent.map { it.getString("t") })
    }

    @Test fun unverifiedBuildsNeverGetManualFieldsAndOldTrialsKeepTheirOwnLimits() {
        for (v in listOf("", "0.9.29", "0.9.32", "0.9.35", "0.9.36", "0.9.37")) {
            val sent = mutableListOf<JSONObject>()
            val trial = SessionBitrateTrial { sent.add(it) }
            trial.onHostInfo(v, "9999")
            trial.setPicture(manual)
            trial.onVideoReady(120)
            assertFalse(sent.any { it.optInt("kbps") == 60000 })
            if (v == "0.9.32" || v == "0.9.35") assertEquals(16000, sent.last().getInt("kbps"))
            else assertEquals("data", sent.single().getString("t"))
        }
    }

    @Test fun independentPairingsAndRoutesSurviveSavePauseResetAndForget() {
        val p = manual.copy(mbps = 40, fps = 60, raster = RasterPolicy.MOVING)
        val vpn = PictureRoute.VPN_WIFI
        val lan = PictureRoute.LAN
        val original = PictureBook().put("A", vpn, p).put("A", lan, manual).put("B", vpn, manual)
        val paused = original.put("A", vpn, p.copy(mode = PictureMode.AUTO))
        val restored = PictureBook.parse(JSONObject(paused.json().toString()))
        assertEquals(paused, restored)
        assertEquals(p, restored.read("A", vpn, auto).copy(mode = PictureMode.MANUAL))
        assertEquals(manual, restored.read("A", lan, auto))
        assertEquals(PictureProfile(), restored.read("B", lan, auto))
        assertEquals(manual, restored.reset("A", auto).read("B", vpn, auto))
        assertEquals(restored.without("A"), restored.reset("A", auto))
        assertEquals(restored, restored.put(" ", vpn, p))
        assertEquals(PictureMode.LOW, PictureBook().read("A", vpn, QualityMode.LOW_DATA).mode)
        val reset = original.reset("A", QualityMode.LOW_DATA)
        for (route in PictureRoute.entries)
            assertEquals(PictureProfile(), reset.read("A", route, QualityMode.LOW_DATA))
    }

    @Test fun malformedOneRouteDoesNotEraseOthers() {
        val doc = PictureBook().put("A", PictureRoute.LAN, manual).json()
        val host = doc.getJSONObject("A")
        for ((name, bad) in listOf("mbps" to 120, "fps" to 0, "mbps" to 2.2, "fps" to "120",
                "mode" to "xx", "raster" to "weird")) {
            host.put("VPN_WIFI", manual.json().put(name, bad))
            assertEquals(mapOf(PictureRoute.LAN to manual), PictureBook.parse(doc).hosts["A"])
        }
        assertEquals(PictureBook(), PictureBook.parse(null))
    }

    @Test fun routesKeepIndependentVpnAndBuiltInRelayDistinct() {
        fun route(usb: Boolean = false, ts: Boolean = false, relay: Boolean = false,
                  tail: Boolean = false, vpn: Boolean = false, cell: Boolean = false,
                  wifi: Boolean = true, local: Boolean = false) =
            PictureRoute.resolve(usb, ts, relay, tail, vpn, cell, wifi, local)
        assertEquals(PictureRoute.USB, route(usb = true, vpn = true))
        assertEquals(PictureRoute.TAIL_RELAY, route(usb = true, ts = true, relay = true))
        assertEquals(PictureRoute.TAIL_CELL, route(ts = true, cell = true))
        assertEquals(PictureRoute.TAIL_WIFI, route(ts = true, vpn = true))
        assertEquals(PictureRoute.VPN_WIFI, route(tail = true, local = true))
        assertEquals(PictureRoute.VPN_CELL, route(vpn = true, cell = true))
        assertEquals(PictureRoute.LAN, route(local = true))
        assertEquals(PictureRoute.IP_WIFI, route())
        assertEquals(PictureRoute.IP_CELL, route(cell = true))
        assertEquals(PictureRoute.OTHER, route(wifi = false))
    }

    @Test fun colorRequiresBothLocalPathAndDecoder() {
        val deep = manual.copy(color = PictureColor.MAIN10)
        for (route in PictureRoute.entries) {
            assertEquals(manual, deep.effective(route, false))
            assertEquals(if (route.localColor) deep else manual, deep.effective(route, true))
        }
        assertEquals(PictureDisplay(1280, 800, 2), PictureDisplay.parse(JSONObject()
            .put("w", 1280).put("h", 800).put("scale", 2)))
        assertNull(PictureDisplay.parse(JSONObject().put("width", 2560).put("height", 1600)))
    }

    @Test fun onlyAdvertiseRealCapabilitiesOnHelloWithoutLosingTouchOrParity() {
        val base = YoseiWire.FULL_CAPABILITIES + ", udpStaleDrop frameParity"
        val hello = JSONObject().put("t", "hello").put("knows", base).put("udp", 1)
        ViewerPictureSupport().advertise(hello)
        assertEquals(base, hello.getString("knows"))
        repeat(2) { ViewerPictureSupport(true, true).advertise(hello) }
        assertEquals("$base stillsApart calmLane main10", hello.getString("knows"))
        val tcp = JSONObject().put("t", "hello").put("knows", YoseiWire.FULL_CAPABILITIES).put("udp", 0)
        ViewerPictureSupport(true, false).advertise(tcp)
        assertEquals(YoseiWire.FULL_CAPABILITIES, tcp.getString("knows"))
        val other = JSONObject().put("t", "canvas")
        ViewerPictureSupport(true, true).advertise(other)
        assertEquals(1, other.length())
    }
}
