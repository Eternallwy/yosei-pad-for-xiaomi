package app.yosei.pad.protocol

import kotlin.math.sqrt

/** Virtual display modes, not the adaptive HEVC wire dimensions or the video fps ceiling. */
internal object MacDisplayMode {
    const val RETINA_SCALE = 2

    // Yosei 0.9.35 (3497), 0x39df38..0x39dfd0. Both new and existing
    // virtual displays are limited to 60 Hz above this inclusive pixel budget.
    // Confirmed on Mac 0.9.36 (3500) at +39e058, +39e0f0..+39e110.
    private const val HIGH_REFRESH_PIXELS = 6_500_000L
    private const val MAX_POINTS = HIGH_REFRESH_PIXELS / (RETINA_SCALE * RETINA_SCALE)

    fun pixels(w: Int, h: Int, scale: Int): Long {
        val multiplier = scale.coerceIn(1, RETINA_SCALE)
        return w.toLong() * h * multiplier * multiplier
    }

    fun supportsHighRefresh(w: Int, h: Int, scale: Int = RETINA_SCALE): Boolean =
        pixels(w, h, scale) <= HIGH_REFRESH_PIXELS

    /** Input is the Pad's bounded, even point size. Preserve 2x HiDPI and both axes. */
    fun fitRetina(w: Int, h: Int, panelWidth: Int, panelHeight: Int, hz: Int): Pair<Int, Int> {
        if (hz <= 60 || supportsHighRefresh(w, h)) return w to h
        // Use the original panel ratio before rounding (1706:1066 is not exactly
        // 16:10). An even, exact 16:10 mode is an integer multiple of 16x10.
        val landscape = panelWidth >= panelHeight
        val longEdge = maxOf(panelWidth, panelHeight)
        val shortEdge = minOf(panelWidth, panelHeight)
        if (shortEdge > 0 && longEdge.toLong() * 10 == shortEdge.toLong() * 16) {
            val units = sqrt(MAX_POINTS.toDouble() / (16 * 10)).toInt()
            val wide = 16 * units
            val narrow = 10 * units
            if (landscape && wide <= w && narrow <= h) return wide to narrow
            if (!landscape && narrow <= w && wide <= h) return narrow to wide
        }
        // Split windows and other ratios: scale uniformly, rounding both axes
        // down to the same even grid used by the Mac's virtual mode list.
        val factor = sqrt(MAX_POINTS.toDouble() / (w.toLong() * h))
        return ((w * factor).toInt() and -2) to ((h * factor).toInt() and -2)
    }
}
