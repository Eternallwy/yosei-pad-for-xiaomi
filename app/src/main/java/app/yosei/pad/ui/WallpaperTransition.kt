package app.yosei.pad.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import app.yosei.pad.protocol.MacDesktopFeatures
import app.yosei.pad.protocol.ResizeBackdrop

@Composable
internal fun WallpaperTransition(features: MacDesktopFeatures) {
    val frame by features.wallpaper.view.collectAsState()
    val meta = frame.meta
    val duration = when {
        frame.fade -> if (frame.backdrop == ResizeBackdrop.IMAGE) 160 else 120
        frame.localResize && frame.backdrop != ResizeBackdrop.IMAGE -> 100
        else -> 0
    }
    val opacity by animateFloatAsState(
        if (frame.hold) 1f else 0f,
        animationSpec = tween(duration),
        label = "Mac resize"
    )
    if (opacity <= 0f) return
    val modifier = Modifier.fillMaxSize()
    val bitmap = frame.poster
    if (frame.liveBridge) {
        // The live TextureView stays in place. Reuse the original 10% wash,
        // even when only colors are available. As soon as the Mac reports the
        // resize, ease back to live video while it waits for a clean picture.
        // The separate opacity above can still finish the fade on any frame.
        val remaining = frame.relaxMs
        val strength by animateFloatAsState(
            if (remaining == null) 1f else 0f,
            animationSpec = tween(remaining ?: 0),
            label = "Mac resize tint"
        )
        val brush = remember(frame.backdrop, meta?.top, meta?.bottom) {
            if (frame.backdrop == ResizeBackdrop.COLORS && meta?.top != null && meta.bottom != null) {
                Brush.verticalGradient(listOf(Color(meta.top), Color(meta.bottom)))
            } else null
        }
        Box(modifier.drawBehind {
            val alpha = 0.10f * opacity * strength
            if (brush == null) drawRect(Color.Black, alpha = alpha)
            else drawRect(brush, alpha = alpha)
        })
    } else if (frame.backdrop == ResizeBackdrop.IMAGE && bitmap != null) {
        Image(
            bitmap = remember(bitmap) { bitmap.asImageBitmap() },
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.alpha(opacity)
        )
    } else if (frame.backdrop == ResizeBackdrop.COLORS && meta?.top != null && meta.bottom != null) {
        val brush = remember(meta.top, meta.bottom) {
            Brush.verticalGradient(listOf(Color(meta.top), Color(meta.bottom)))
        }
        Box(modifier.alpha(opacity).background(brush))
    } else if (frame.backdrop == ResizeBackdrop.LIVE) {
        // TextureView already retains its last buffer. Blend over it in place
        // without reading back pixels, blocking touch or changing the viewport.
        Box(modifier.background(Color.Black.copy(alpha = 0.10f * opacity)))
    }
}
