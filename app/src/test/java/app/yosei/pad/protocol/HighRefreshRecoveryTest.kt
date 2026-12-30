package app.yosei.pad.protocol

import app.yosei.pad.media.VideoStats
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class HighRefreshRecoveryTest(private val macVersion: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "Mac {0}")
        fun hosts() = listOf("0.9.32", "0.9.35")
    }

    private val canvas = DisplayConfig(1440, 900, 2.0, 120)
    private val half = VideoStats(1122, 700, 42, 1.92f)
    private val full = half.copy(width = 2242, height = 1400)
    private var nowUs = 0L
    private val controls = mutableListOf<JSONObject>()
    private val profile = mutableListOf<Int?>()
    private val transitions = mutableListOf<String>()

    private fun trial(version: String = macVersion, hz: Int = 120): SessionBitrateTrial {
        val trial = SessionBitrateTrial(
            setRecoveryHz = { profile.add(it) },
            nowMicros = { nowUs },
            beginTransition = { time, rate, why -> transitions.add("$time $rate $why") }
        ) { controls.add(it) }
        trial.onHostInfo(version)
        trial.setQuality(QualityMode.AUTOMATIC)
        trial.onVideoReady(hz)
        return trial
    }

    private fun sample(
        trial: SessionBitrateTrial,
        second: Int,
        repair: Int? = 2,
        rtt: Int = 68,
        config: DisplayConfig = canvas,
        video: VideoStats? = half.copy(framesDecoded = 42L * second),
        accepts: Boolean = true,
        input: Int? = null,
        swiping: Boolean = false
    ): Boolean {
        nowUs = second * 1_000_000L
        return trial.sample(repair?.times(1_000_000L), rtt, config, video, input?.times(1_000_000L), swiping) { tune ->
            accepts && controls.add(tune)
        }
    }

    @Test fun eitherRateCanRecoverOnceAfterTheSwipeWithoutReconfiguringTheCanvas() {
        for (hz in listOf(60, 120)) {
            nowUs = 0L
            controls.clear()
            val session = trial(hz = hz)
            val cfg = canvas.copy(hz = hz)
            for (s in 2..12 step 2) {
                assertFalse(sample(session, s, config = cfg, swiping = true))
            }
            assertEquals(listOf("data", "tune"), controls.map { it.getString("t") })
            assertTrue(sample(session, 14, config = cfg))
            assertEquals(16_000, controls[1].getInt("kbps"))
            assertEquals(20_000, controls[2].getInt("kbps"))
            assertEquals(120, controls.last().getInt("fps"))
            assertEquals(hz, profile.last())
            assertEquals("14000000 $hz recovery", transitions.last())
            for (s in 16..46 step 2) {
                session.onCanvas(hz)
                assertFalse(sample(session, s, repair = 16, config = cfg))
            }
            assertEquals(3, controls.size)
        }
    }

    @Test fun severeCollapseRequiresAnInteractionNearTheRepairAndFreshPictures() {
        for (hz in listOf(60, 120)) for (which in 0..7) {
            nowUs = 0L
            val session = trial(hz = hz)
            val fired = mutableListOf<Int>()
            for (s in 12..30 step 2) {
                val input = when (which) { 1 -> null; 2 -> 2; 3 -> if (s < 20) null else s; 7 -> 12; else -> s }
                val video = half.copy(
                    fps = if (which == 4) 2 else 6,
                    bitrateMbps = if (which == 5) 0f else if (s <= 14) 0.29f else 0.028f,
                    framesDecoded = if (which == 6) 27L else 6L * s
                )
                if (sample(session, s, repair = 12, config = canvas.copy(hz = hz),
                        video = video, input = input, swiping = s <= 14)
                ) fired.add(s)
            }
            assertEquals("case $which at $hz Hz", if (which == 0) listOf(20) else emptyList<Int>(), fired)
        }
    }

    @Test fun switchingToSixtyDiscardsPreviousLossAndDoesNotPromoteBackTo120() {
        val trial = trial()
        for (s in 2..8 step 2) assertFalse(sample(trial, s))
        trial.onCanvas(60)
        val cfg = canvas.copy(hz = 60)
        for (s in 10..20 step 2) assertFalse(sample(trial, s, config = cfg))
        for (s in 22..28 step 2) assertFalse(sample(trial, s, repair = 22, config = cfg))
        assertTrue(sample(trial, 30, repair = 22, config = cfg))
        assertEquals(60, profile.last())
        assertEquals("30000000 60 recovery", transitions.last())
        assertEquals(listOf(16_000, 20_000), controls.drop(1).map { it.getInt("kbps") })
    }

    @Test fun failureToQueueARequiredTuneDisarmsThePreviousProfile() {
        var accepting = true
        val session = SessionBitrateTrial({ profile.add(it) }, { nowUs }) {
            accepting || !it.has("kbps")
        }
        session.onHostInfo(macVersion)
        session.setQuality(QualityMode.AUTOMATIC)
        session.onVideoReady(120)
        accepting = false
        session.onCanvas(60, udp = false)
        assertEquals(listOf(120, null), profile)
        for (s in 2..20 step 2) assertFalse(sample(session, s))
        accepting = true
        session.onCanvas(60, udp = true)
        assertEquals(listOf(120, null, 60), profile)
    }

    @Test fun earlyRepairAndStalledHalfSizeRestartOnlyOnceWithoutChangingTheCanvas() {
        val session = trial()
        // 120 Hz selected at t=0, repairs at t=2, then ~2 Mbps and half size.
        for (s in 2..10 step 2) assertFalse(sample(session, s))
        assertTrue(sample(session, 12))
        assertEquals(listOf("data", "tune", "tune"), controls.map { it.getString("t") })
        assertEquals(20_000, controls[2].getInt("kbps"))
        assertEquals(120.0, controls[2].getDouble("fps"), 0.0)
        assertEquals("moving", controls[2].getString("kind"))
        assertEquals("standard", controls[2].getString("msg"))
        session.onCanvas(120)
        session.onVideoReady(120)
        session.onHostInfo(macVersion)
        session.onLowData(true)
        session.onLowData(false)
        for (s in 12..46 step 2) assertFalse(sample(session, s, repair = 12))
        assertEquals(3, controls.size)
    }

    @Test fun normalRampBackToFullSizeBeforeSixSecondsDoesNotRestart() {
        val session = trial()
        for (s in 2..36 step 2) {
            val stats = if (s < 6) half else full
            assertFalse(sample(session, s, video = stats.copy(framesDecoded = s * 45L)))
        }
        assertEquals(2, controls.size)
    }

    @Test fun requiresFreshRepairActivityAndAVisibleMovingReducedStream() {
        for (which in 0..12) {
            nowUs = 0L
            val session = trial()
            for (s in 2..48 step 2) {
                val active = half.copy(framesDecoded = 35L * s)
                val triggered = when (which) {
                    0 -> sample(session, s, repair = null)
                    1 -> sample(session, s, repair = -1)
                    2 -> sample(session, s, repair = s - 1)
                    3 -> sample(session, s, rtt = 180)
                    4 -> sample(session, s, video = null) // TCP or background
                    5 -> sample(session, s, video = half) // stale decoder
                    6 -> sample(session, s, video = active.copy(fps = 2))
                    7 -> sample(session, s, video = active.copy(bitrateMbps = 0.03f))
                    8 -> sample(session, s, video = active.copy(bitrateMbps = 9f))
                    9 -> sample(session, s, video = active.copy(width = 0))
                    10 -> sample(session, s, config = canvas.copy(udpEnabled = false))
                    11 -> sample(session, s, config = canvas.copy(qualityMode = QualityMode.LOW_DATA))
                    else -> sample(session, s, config = canvas.copy(hz = 60))
                }
                assertFalse("case $which at $s", triggered)
            }
        }
    }

    @Test fun aFreshLossRestartsTheQuietPeriodAndBusyWriterDefersTheOnlyTune() {
        val session = trial()
        for (s in 2..8 step 2) assertFalse(sample(session, s))
        for (s in 10..16 step 2) assertFalse(sample(session, s, repair = 10))
        assertFalse(sample(session, 18, repair = 10, accepts = false))
        assertEquals(2, controls.size)
        assertTrue(sample(session, 20, repair = 10))
        assertEquals(3, controls.size)
    }

    @Test fun skipStaleEvidenceAfterPauseOrRapidRateGrowth() {
        val session = trial()
        for (s in 2..8 step 2) assertFalse(sample(session, s))
        assertFalse(sample(session, 10, video = half.copy(framesDecoded = 420, bitrateMbps = 4f)))
        assertFalse(sample(session, 12))
        assertFalse(sample(session, 18))
        for (s in 44..54 step 2) assertFalse(sample(session, s))
    }

    @Test fun profileTracksOnlySuccessfulKnownAutomaticModes() {
        for (version in listOf("0.9.29", "0.9.33", "0.9.34", "0.9.36", "0.9.350", "")) {
            val old = trial(version)
            for (s in 2..16 step 2) assertFalse(sample(old, s))
        }
        val rejected = SessionBitrateTrial({ profile.add(it) }) { !it.has("kbps") }
        rejected.onHostInfo(macVersion)
        rejected.setQuality(QualityMode.AUTOMATIC)
        rejected.onVideoReady(120)
        val session = trial(hz = 60)
        assertEquals(listOf(60), profile)
        session.onCanvas(120)
        session.onCanvas(120)
        session.setQuality(QualityMode.LOW_DATA)
        session.setQuality(QualityMode.AUTOMATIC)
        session.onCanvas(60)
        assertEquals(listOf(60, 120, null, 120, 60), profile)
        for (s in 18..28 step 2) assertFalse(sample(session, s, repair = 18))
    }

    @Test fun aHostLowDataOverrideDefers120HzUntilReleased() {
        val session = trial(hz = 60)
        session.onLowData(true)
        session.onCanvas(120)
        session.onHostInfo(macVersion)
        assertEquals(listOf(60, null), profile)
        assertEquals(2, controls.size)
        session.onLowData(false)
        session.onLowData(false)
        assertEquals(listOf(60, null, 120), profile)
        assertEquals(listOf(120), controls.drop(1).map { it.getInt("fps") })
    }

    @Test fun test7IdleDesktopCannotTriggerAnotherFullSizeReset() {
        val cfg = canvas.copy(hz = 60)
        val session = trial(hz = 60)
        for (s in 42..80 step 2) {
            val quiet = VideoStats(1440, 900, 9, 0.158f, s * 9L)
            assertFalse(sample(session, s, repair = 40, rtt = 11, config = cfg, video = quiet, input = 20))
        }
        assertEquals(2, controls.size)
        assertEquals(listOf("0 60 start"), transitions)
    }

    @Test fun hostUpsizeWithNoLossStartsProtectionOnceWithoutRetuning() {
        val session = trial()
        for (s in 14..24 step 2) {
            val stats = if (s < 18) half else full
            assertFalse(sample(session, s, repair = null, video = stats.copy(framesDecoded = s * 35L)))
        }
        session.onCanvas(60)
        session.onCanvas(60)
        session.onHostInfo(macVersion)
        assertEquals(listOf("0 120 start", "18000000 120 upsize", "24000000 60 canvas"), transitions)
        assertEquals(2, controls.size)
    }

    @Test fun hiddenOrMismatchedVideoBreaksTheUpsizeObservation() {
        val session = trial()
        assertFalse(sample(session, 14))
        assertFalse(sample(session, 16, video = null))
        assertFalse(sample(session, 18, video = full))
        assertFalse(sample(session, 20))
        assertFalse(sample(session, 22, video = full, config = canvas.copy(hz = 60)))
        assertFalse(sample(session, 24, video = full))
        assertEquals(listOf("0 120 start"), transitions)
    }

    @Test fun changingHzAfterARecoveryDoesNotClearOrReapplyTheBitrateCap() {
        val session = trial()
        for (s in 2..10 step 2) assertFalse(sample(session, s))
        assertTrue(sample(session, 12))
        session.onCanvas(60)
        for (s in 14..50 step 2) assertFalse(sample(session, s, repair = 14, config = canvas.copy(hz = 60)))
        session.onCanvas(120)
        assertEquals(listOf(120, 60, 120), profile)
        assertEquals(listOf(16_000, 20_000), controls.drop(1).map { it.getInt("kbps") })
        assertEquals(1, transitions.count { it.endsWith("recovery") })
    }

    @Test fun switchingRefreshRateRequiresANewRepairInTheNewWindow() {
        val session = trial()
        for (s in 2..8 step 2) assertFalse(sample(session, s))
        session.onCanvas(60)
        session.onCanvas(120)
        for (s in 10..20 step 2) assertFalse(sample(session, s))
        for (s in 22..28 step 2) assertFalse(sample(session, s, repair = 22))
        assertTrue(sample(session, 30, repair = 22))
    }
}
