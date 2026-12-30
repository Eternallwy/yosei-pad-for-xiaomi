package app.yosei.pad.input

import kotlin.math.abs

/**
 * Anchor one gesture to the centered video rectangle at DOWN. On the Pad 5 Pro
 * the same 1280x800 desktop fits to 2560x1597 or 2560x1599 as HEVC switches
 * between 1122x700 and 2242x1400. Only the fitted axis may shift by two pixels.
 * A canvas/session change separately revokes the gesture in YoseiSession.
 */
internal class NativeTouchViewport(val width: Int, val height: Int) {
    fun accepts(w: Int, h: Int): Boolean =
        w > 0 && h > 0 && w.compareTo(h) == width.compareTo(height) &&
            ((width == w && abs(height - h) <= 2) || (height == h && abs(width - w) <= 2))

    // TextureView coordinates are local. Undo the centered origin's displacement
    // before quantizing against the original size, including the final UP.
    fun x(local: Float, w: Int) = local + (width - w) * 0.5f
    fun y(local: Float, h: Int) = local + (height - h) * 0.5f
}
