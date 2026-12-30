package app.yosei.pad.protocol

import app.yosei.pad.media.VideoStats
import org.json.JSONObject

/** One instance per authenticated desktop, serialized by the session lock. */
internal class SessionBitrateTrial(
    private val setRecoveryHz: (Int?) -> Unit = {},
    private val nowMicros: () -> Long = { System.nanoTime() / 1000L },
    private var udpEnabled: Boolean = true,
    private val beginTransition: (Long, Int, String) -> Unit = { _, _, _ -> },
    private val enqueue: (JSONObject) -> Boolean
) {
    private var hostVersion = ""
    private var quality: QualityMode? = null
    private var readyHz: Int? = null
    private var tuning: Tuning? = null
    private var lowData = false
    private var recoveryHz: Int? = null
    private var recovery: HighRefreshRecovery? = null
    private var reduced: VideoStats? = null

    private var manualHost = false
    private var preferred: PictureProfile? = null
    private var applied: PictureProfile? = null

    fun onHostInfo(version: String, build: String = "") {
        manualHost = supportsNativeViewer(version, build)
        hostVersion = version
        reconcile()
    }

    fun onVideoReady(hz: Int) {
        readyHz = hz
        reconcile()
    }

    fun onCanvas(hz: Int, udp: Boolean = udpEnabled) {
        udpEnabled = udp
        if (readyHz != null) onVideoReady(hz)
    }

    // A route change or user edit is independent of refresh rate and canvas.
    // Preserve Test29's trials for older Macs. Their supported wire values differ.
    fun setPicture(profile: PictureProfile) {
        preferred = profile
        if (manualHost) {
            reconcile()
        } else if (quality != profile.dataMode) {
            sendQuality(profile.dataMode)
        } else reconcile()
    }

    fun setQuality(mode: QualityMode) {
        preferred = null
        if (manualHost && applied != null) {
            if (!enqueue(clearTune())) return
            applied = null
        }
        sendQuality(mode)
    }

    private fun sendQuality(mode: QualityMode) {
        // Mac prioritizes explicit tuning over Low Data. Clear it before changing mode.
        if (mode == QualityMode.LOW_DATA && tuning != null) {
            if (enqueue(clearTune())) tuning = null
        }
        lowData = mode == QualityMode.LOW_DATA
        quality = if (enqueue(YoseiWire.buildVideoQualityControl(mode))) mode else null
        reconcile()
    }

    fun onLowData(active: Boolean) {
        lowData = active
        reconcile()
    }

    /** Retry a rejected enqueue on the ordinary session tick, never on a timer loop. */
    fun retryPicture() {
        if (manualHost && preferred != null) reconcile()
    }

    private fun reconcile() {
        val hz = readyHz
        if (manualHost) {
            updateRepairMode(null)
            val value = preferred ?: return
            val manual = value.mode == PictureMode.MANUAL
            // The Mac prioritizes tune over data. Revoke first, even if entering Low Data.
            if (!manual && applied != null) {
                if (!enqueue(clearTune())) return
                applied = null
            }
            if (quality != value.dataMode) {
                if (!enqueue(YoseiWire.buildVideoQualityControl(value.dataMode))) return
                quality = value.dataMode
                lowData = quality == QualityMode.LOW_DATA
            }
            // Wait for the real first picture and SessionDisplayPlan's rate restoration.
            // Never resubmit the same limits on a ping, a rotation or a data echo.
            if (manual && value != applied && hz != null && hz in 1..120 && enqueue(value.tune())) {
                applied = value
            }
            return
        }
        if (lowData || hostVersion !in TUNING_HOSTS || quality != QualityMode.AUTOMATIC ||
            hz == null || hz !in 1..120
        ) {
            updateRepairMode(null)
            return
        }
        // Leave the actual rate to canvas. Keep the same tuning ceiling across
        // Hz changes to avoid restarting the host's bitrate ramp.
        val adaptive = udpEnabled && (hz == 60 || hz == 120)
        val desired = when {
            !adaptive -> Tuning(120_000, hz) // Keep the existing TCP-only behavior.
            tuning == RECOVERY -> RECOVERY
            else -> BASE
        }
        if (tuning != desired && enqueue(desired.control())) tuning = desired
        updateRepairMode(hz.takeIf { adaptive && tuning == desired })
    }

    private fun updateRepairMode(hz: Int?) {
        if (hz == recoveryHz) return
        val switching = recoveryHz != null
        recoveryHz = hz
        reduced = null
        setRecoveryHz(hz)
        recovery = null
        if (hz != null) {
            val now = nowMicros()
            if (tuning == BASE) recovery = HighRefreshRecovery(now)
            beginTransition(now, hz, if (switching) "canvas" else "start")
        }
    }

    fun sample(
        lastRepairUs: Long?,
        rttMs: Int,
        canvas: DisplayConfig,
        video: VideoStats?,
        lastInputUs: Long? = null,
        swiping: Boolean = false,
        enqueueIfIdle: (JSONObject) -> Boolean
    ): Boolean {
        val hz = recoveryHz ?: return false
        val now = nowMicros()
        val stats = video?.takeIf {
            canvas.hz == hz && canvas.udpEnabled && canvas.sessionMode == SessionMode.DESKTOP &&
                canvas.qualityMode == QualityMode.AUTOMATIC && it.width > 0 && it.height > 0
        }
        // Also protect the frames following a spontaneous host upsize. The full
        // VPN raster can be smaller than the canvas. Do not tune on this edge.
        val old = reduced
        reduced = stats?.takeIf { it.isReducedFor(canvas) }
        if (old != null && stats != null && reduced == null &&
            stats.width >= old.width * 1.4 && stats.height >= old.height * 1.4
        ) beginTransition(now, hz, "upsize")

        val probe = recovery ?: return false
        if (!probe.stalled(now, lastRepairUs, rttMs, canvas, stats, lastInputUs) || swiping) return false
        // One distinct tune per automatic session. No clear, extra canvas, or
        // timer that would push the host back to a high target after a loss.
        if (!enqueueIfIdle(RECOVERY.control())) return false
        tuning = RECOVERY
        recovery = null
        reduced = null
        beginTransition(now, hz, "recovery")
        return true
    }

    private data class Tuning(val kbps: Int, val fps: Int) {
        fun control() = clearTune()
            .put("kbps", kbps)
            .put("fps", fps.toDouble())
            .put("kind", "moving")
            .put("msg", "standard")
    }

    private companion object {
        // Gate the trial on the Mac app version, independently of the wire version.
        // Older, unlisted and unknown hosts keep their ordinary quality control.
        val TUNING_HOSTS = setOf("0.9.32", "0.9.35")

        // 16 Mbps leaves ~10.24 Mbps after two 20% reductions.
        val BASE = Tuning(16_000, 120)
        val RECOVERY = Tuning(20_000, 120)
        fun clearTune() = JSONObject().put("t", "tune")
    }
}
