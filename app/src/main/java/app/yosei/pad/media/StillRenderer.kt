package app.yosei.pad.media

import android.graphics.SurfaceTexture
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import app.yosei.pad.protocol.StillPicture
import app.yosei.pad.protocol.YoseiWire
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class StillStatus(val received: Int = 0, val displayed: Int = 0, val unavailable: Boolean = false)

/**
 * Owns one optional auxiliary HEVC decoder. Its surface shares the exact bounds and
 * transform of the original live TextureView. The live view owns all input.
 */
internal class StillRenderer {
    @Volatile private var target: Target? = null
    private val counts = MutableStateFlow(StillStatus())
    val status = counts.asStateFlow()

    fun motion(frame: YoseiWire.DecodedVideoFrame) {
        target?.order?.motion(frame.ptsMicros, frame.sendMicros)
    }

    fun receive(picture: StillPicture) {
        target?.offer(picture)
    }

    fun paintedMotion(timestamp: Long) {
        val t = target ?: return
        if (t.layer.translationZ > 0f && t.order.coveredByMotion(timestamp)) t.hide()
    }

    // Called by the UI on surface destruction or session shutdown, not by a receiver.
    fun detach() {
        val old = target ?: return
        target = null
        old.close()
        counts.value = StillStatus()
    }

    fun wrap(video: TextureView): FrameLayout = FrameLayout(video.context).apply {
        addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val overlay = object : TextureView(video.context) {
            override fun dispatchTouchEvent(event: MotionEvent) = false
            override fun dispatchGenericMotionEvent(ev: MotionEvent) = false
            override fun dispatchHoverEvent(event: MotionEvent) = false
        }
        overlay.isOpaque = false
        overlay.translationZ = -1f
        overlay.isClickable = false
        overlay.isFocusable = false
        overlay.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        overlay.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                detach()
                target = Target(overlay, Surface(st))
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                overlay.translationZ = -1f
                target?.takeIf { it.layer === overlay }?.order?.invalidate()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                if (target?.layer === overlay) detach()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                // A queued codec buffer is not yet a painted picture. Keep the live
                // surface in front until this TextureView latches the admitted PTS.
                target?.takeIf { it.layer === overlay }?.painted(st.timestamp)
            }
        }
        addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private inner class Target(val layer: TextureView, val surface: Surface) {
        val order = StillOrder()
        private val decoder = HevcVideoDecoder(onKeyframeNeeded = order::invalidate)
        private var closed = false
        @Volatile private var unavailable = false
        private var received = 0
        private var shown = 0
        private var visibleStamp = 0L
        init {
            decoder.renderFilter = order::release
            decoder.onDecoderUnavailable = {
                unavailable = true
                layer.post {
                    if (target === this) {
                        hide()
                        order.invalidate()
                        counts.value = counts.value.copy(unavailable = true)
                        Log.w("YoseiPicture", "Test30 auxiliary codec unavailable; keeping live video")
                    }
                }
            }
            // No codec is allocated until the first complete, independent picture.
            decoder.attachSurface(surface)
        }

        @Synchronized fun offer(picture: StillPicture) {
            if (closed || unavailable || !order.admit(picture)) return
            if (picture.final) {
                received++
                counts.value = StillStatus(received, shown)
            }
            decoder.onVideoFrame(picture.frame)
        }

        @Synchronized fun painted(timestamp: Long) {
            if (closed || unavailable || timestamp == visibleStamp) return
            if (timestamp <= 0 || !order.show(timestamp / 1000L)) {
                hide()
                return
            }
            visibleStamp = timestamp
            layer.translationZ = 1f
            shown++
            counts.value = StillStatus(received, shown)
            if (shown == 1 || shown % 20 == 0) Log.i("YoseiPicture", "Test30 still latched count=$shown")
        }

        fun hide() {
            layer.translationZ = -1f
            visibleStamp = 0
        }

        fun close() {
            synchronized(this) { closed = true }
            hide()
            order.invalidate()
            decoder.release()
            surface.release()
        }
    }
}
