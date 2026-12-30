package app.yosei.pad.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics

/** Navigation belongs to the local sheet. Never animate, scale or re-create the video surface. */
internal val LocalMenuActive = staticCompositionLocalOf { true }

internal fun Modifier.menuInput(enabled: Boolean): Modifier =
    if (enabled) this else clearAndSetSemantics {}.pointerInput(Unit) {
        awaitEachGesture {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }

/** Keep the departing page drawn during the pop, but remove its controls and effects immediately. */
@Composable
internal fun <T> MenuPages(page: T, depth: (T) -> Int, content: @Composable (T) -> Unit) {
    val active = LocalMenuActive.current
    AnimatedContent(
        targetState = page,
        modifier = Modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            val forward = depth(targetState) > depth(initialState)
            val pop = depth(targetState) < depth(initialState)
            val slide = tween<androidx.compose.ui.unit.IntOffset>(260, easing = FastOutSlowInEasing)
            if (forward || pop) {
                val enter = slideInHorizontally(slide) { if (forward) it else -it / 4 } +
                    fadeIn(tween(if (forward) 150 else 190))
                val exit = slideOutHorizontally(slide) { if (forward) -it / 4 else it } +
                    fadeOut(tween(if (forward) 170 else 200))
                (enter togetherWith exit).apply { targetContentZIndex = if (forward) 1f else -1f }
            } else {
                fadeIn(tween(150)) togetherWith fadeOut(tween(120))
            }
        },
        label = "Local menu navigation"
    ) { item ->
        val current = active && page == item
        CompositionLocalProvider(LocalMenuActive provides current) {
            Box(Modifier.fillMaxSize().menuInput(current)) { content(item) }
        }
    }
}
