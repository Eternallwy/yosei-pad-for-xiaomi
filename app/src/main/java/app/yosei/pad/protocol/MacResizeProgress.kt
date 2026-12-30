package app.yosei.pad.protocol

import app.yosei.pad.media.HevcInputQueue
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLongArray

/**
 * The matching display starts a new window. Keep it across timing: Mac 3497
 * queues work on the capture queue before it sends the CleanReport. Neither
 * channel orders video relative to the control reader or to SurfaceTexture.
 * Only the serialized video dispatcher writes slots. The reader never
 * blocks that thread and cannot pair an overwritten slot with its old PTS.
 */
internal class ImageResizeFrames {
    private val entries = AtomicLongArray(2 * HevcInputQueue.CAPACITY)
    @Volatile var arrivals = 0
        private set

    // Read and written only under the session lock. Never retain pixels.
    var latestSurfacePtsNs = 0L
    var reportNs = MISSING
    var tooEarly = 0

    fun record(ptsUs: Long, nowNs: Long = System.nanoTime()) {
        if (ptsUs <= 0L || ptsUs > Long.MAX_VALUE / 1_000L) return
        val index = (arrivals % HevcInputQueue.CAPACITY) * 2
        entries.set(index, 0L)
        entries.set(index + 1, nowNs)
        entries.set(index, ptsUs * 1_000L)
        arrivals++
    }

    fun inputNs(timestampNs: Long): Long {
        if (timestampNs <= 0L) return MISSING
        var found = MISSING
        for (i in 0 until entries.length() step 2) {
            if (entries.get(i) != timestampNs) continue
            val time = entries.get(i + 1)
            if (found != MISSING || entries.get(i) != timestampNs) return MISSING
            found = time
        }
        return found
    }

    companion object {
        const val MISSING = Long.MIN_VALUE
    }
}

/**
 * Passive hints from Yosei Mac 0.9.35 (3497). A display update is in points,
 * CleanReport uses capture pixels, and the HEVC stream can use a third size.
 * Neither control is a presentation acknowledgement or carries a canvas ID.
 */
internal class MacResizeProgress(
    private val width: Int,
    private val height: Int,
    private val scale: Int,
    private val startNs: Long = System.nanoTime()
) {
    var atSize = false
        private set
    var cleanMs: Int? = null
        private set
    var matchedFrames = 0
    var unmatchedFrames = 0
    var outsidePhase = 0

    fun elapsedMs(nowNs: Long = System.nanoTime()) = (nowNs - startNs) / 1_000_000L

    // clean +N is a duration on the Mac, not a timestamp. An input received
    // before N ms of this hold is too early to reuse across the report.
    // Retain the post-report path even if the local hold started late.
    fun eligible(inputNs: Long, reportNs: Long): Boolean {
        val clean = cleanMs ?: return false
        if (!atSize || inputNs == ImageResizeFrames.MISSING || reportNs == ImageResizeFrames.MISSING ||
            inputNs < startNs
        ) return false
        return inputNs >= reportNs || elapsedMs(inputNs) >= clean
    }

    fun remainingMs(nowNs: Long = System.nanoTime()) = (LIMIT_MS - elapsedMs(nowNs)).coerceAtLeast(0L)

    // Replacing a resize (including just its Hz) can produce the same target
    // dimensions twice. Invalidate reports, never restart the visual timer.
    fun supersede() {
        atSize = false
        cleanMs = null
    }

    fun accept(json: JSONObject): Boolean {
        when (json.opt("t")) {
            "display" -> {
                // Menu bar height changes cause repeats. Do not restart the animation.
                if (atSize || json.opt("w") != width || json.opt("h") != height ||
                    json.opt("scale") != scale
                ) return false
                atSize = true
            }
            "timing" -> {
                val msg = json.opt("msg") as? String ?: return false
                if (!msg.startsWith("resize to ${width * scale}x${height * scale} px: ")) return false
                if (SUPERSEDED.containsMatchIn(msg)) {
                    supersede()
                    return true
                }
                if (cleanMs != null || ", first picture +" !in msg || "no picture at the size" in msg) return false
                // Only the observed terminal CleanReport forms. In particular,
                // "superseded" and the separate wallpaper return report don't qualify.
                val result = CLEAN.find(msg) ?: return false
                cleanMs = result.groupValues[1].toIntOrNull() ?: return false
            }
            else -> return false
        }
        return true
    }

    companion object {
        // CleanGate's own limit. This bounds a non-blocking tint, never video delivery.
        const val LIMIT_MS = 3_000L
        private val SUPERSEDED = Regex(""", clean \+[0-9]+ superseded(?: \(wallpaper left out\))? \([0-9]+ pictures held\)$""")
        private val CLEAN = Regex(
            """, clean \+([0-9]+) (?:still|after the wallpaper's fade|at the deadline|bare, at once \(wallpaper left out\)) \([0-9]+ pictures held\)$"""
        )
    }
}
