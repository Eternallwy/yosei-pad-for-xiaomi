package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class SessionBitrateTrialTest(private val macVersion: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "Mac {0}")
        fun hosts() = listOf("0.9.32", "0.9.35")
    }

    private val sent = mutableListOf<JSONObject>()
    private fun trial() = SessionBitrateTrial {
        val frame = YoseiWire.encodeControl(it)
        assertEquals(YoseiWire.TAG_CONTROL, frame.first())
        sent.add(JSONObject(String(frame, 1, frame.size - 1, Charsets.UTF_8)))
    }

    @Test fun waitsForAllThreeSignalsRegardlessOfOrder() {
        for (order in listOf("hqd", "hdq", "qhd", "qdh", "dhq", "dqh")) {
            sent.clear()
            val session = trial()
            for (signal in order) {
                assertTrue(sent.none { it.getString("t") == "tune" })
                when (signal) {
                    'h' -> session.onHostInfo(macVersion)
                    'q' -> session.setQuality(QualityMode.AUTOMATIC)
                    'd' -> session.onVideoReady(60)
                }
            }
            assertEquals(listOf("data", "tune"), sent.map { it.getString("t") })
            val tune = sent.last()
            assertEquals(16_000, tune.getInt("kbps"))
            assertEquals(120.0, tune.getDouble("fps"), 0.0)
            assertEquals("moving", tune.getString("kind"))
            assertEquals("standard", tune.getString("msg"))
            assertEquals(5, tune.length())
        }
    }

    @Test fun oldUnknownAndFutureHostsOnlyReceiveTheNormalDataMessage() {
        for (version in listOf("", "0.9.29", "0.9.33", "0.9.34", "0.9.36", "0.9.320", "0.9.350", "0.9.35-dev")) {
            sent.clear()
            val session = trial()
            session.onHostInfo(version)
            session.setQuality(QualityMode.AUTOMATIC)
            session.onVideoReady(120)
            assertEquals("data", sent.single().getString("t"))
        }
    }

    @Test fun noTemporaryRateOrRepeatedTuningDuringResize() {
        val session = trial()
        session.setQuality(QualityMode.AUTOMATIC)
        session.onHostInfo(macVersion)
        session.onCanvas(120)
        session.onCanvas(60)
        assertEquals(1, sent.size)
        session.onVideoReady(60)
        session.onHostInfo(macVersion)
        session.onVideoReady(60)
        session.onCanvas(60)
        session.onCanvas(120)
        session.onCanvas(60)
        assertEquals(listOf(120), sent.drop(1).map { it.getInt("fps") })
    }

    @Test fun selectedRateTravelsInCanvasWithOneStableCeiling() {
        val session = trial()
        session.onHostInfo(macVersion)
        session.setQuality(QualityMode.AUTOMATIC)
        session.onVideoReady(60)
        val plan = SessionDisplayPlan(DisplayConfig(1440, 900, 2.0, 60))
        for (hz in listOf(60, 120, 60, 120, 60)) {
            val cfg = plan.nextCanvas(plan.initial.copy(hz = hz), settled = true)!!
            val canvas = cfg.canvas()
            assertEquals(hz, canvas.getInt("hz"))
            assertEquals(hz.toDouble(), canvas.getDouble("fps"), 0.0)
            session.onCanvas(hz)
            session.onHostInfo(macVersion)
            assertEquals(2, sent.size)
            assertEquals(hz, minOf(sent.last().getInt("fps"), canvas.getInt("fps")))
        }
    }

    @Test fun tcpOnlyCanvasRetainsThePreviousTuningAndDoesNotArmUdpRecovery() {
        val session = SessionBitrateTrial(udpEnabled = false, setRecoveryHz = { fail() }) { sent.add(it) }
        session.onHostInfo(macVersion)
        session.setQuality(QualityMode.AUTOMATIC)
        session.onVideoReady(60)
        session.onCanvas(120)
        assertEquals(listOf(60, 120), sent.drop(1).map { it.getInt("fps") })
        assertTrue(sent.drop(1).all { it.getInt("kbps") == 120_000 })
    }

    @Test fun lowDataClearsOverrideBeforeDataAndAutomaticCanResume() {
        val session = trial()
        session.onHostInfo(macVersion)
        session.onVideoReady(60)
        session.setQuality(QualityMode.LOW_DATA)
        session.setQuality(QualityMode.AUTOMATIC)
        session.setQuality(QualityMode.LOW_DATA)
        session.setQuality(QualityMode.AUTOMATIC)
        assertEquals(listOf("data", "data", "tune", "tune", "data", "data", "tune"),
            sent.map { it.getString("t") })
        assertEquals(1, sent[3].length())
        assertEquals("low", sent[4].getString("kind"))
        assertEquals(16_000, sent.last().getInt("kbps"))
    }

    @Test fun reconnectRequiresFreshVersionQualityAndVideo() {
        repeat(2) {
            val session = trial()
            session.onVideoReady(60)
            session.setQuality(QualityMode.AUTOMATIC)
            assertEquals("data", sent.last().getString("t"))
            session.onHostInfo(macVersion)
        }
        assertEquals(2, sent.count { it.has("kbps") })
    }

    @Test fun failedEnqueueIsNotTreatedAsDelivered() {
        var attempts = 0
        val session = SessionBitrateTrial { !it.has("kbps") || ++attempts > 1 }
        session.onHostInfo(macVersion)
        session.setQuality(QualityMode.AUTOMATIC)
        session.onVideoReady(60)
        session.onVideoReady(60)
        session.onVideoReady(60)
        assertEquals(2, attempts)
    }

    @Test fun negotiatedRateDrivesUdpRepairAndSwipeStateWithoutRepeatedTuning() {
        val frames = VideoFrameReassembler()
        val transitions = mutableListOf<String>()
        val session = SessionBitrateTrial(
            setRecoveryHz = frames::setRecoveryHz,
            nowMicros = { 1_000_000L },
            beginTransition = { now, hz, reason ->
                assertEquals(hz, frames.repairWindow?.hz)
                frames.beginVideoTransition(now)
                transitions.add("$reason/$hz")
            }
        ) { sent.add(it) }
        session.onVideoReady(120)
        session.setQuality(QualityMode.AUTOMATIC)
        assertNull(frames.repairWindow)
        session.onHostInfo(macVersion)
        frames.noteSwipe("begin", 1_000_100L)
        session.onHostInfo(macVersion)
        assertTrue(frames.swiping(1_000_200L))
        session.onCanvas(60)
        assertFalse(frames.swiping(1_000_300L))
        frames.noteSwipe("begin", 1_000_400L)
        assertTrue(frames.swiping(1_000_500L))
        session.onLowData(true)
        assertNull(frames.repairWindow)
        assertFalse(frames.swiping(1_000_600L))
        assertEquals(listOf("start/120", "canvas/60"), transitions)
        assertEquals(16_000, sent.single { it.has("kbps") }.getInt("kbps"))
    }
}
