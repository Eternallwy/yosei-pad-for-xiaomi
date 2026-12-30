package app.yosei.pad.ui

import androidx.compose.runtime.compositionLocalOf
import app.yosei.pad.protocol.MacDesktopState
import app.yosei.pad.protocol.PictureDisplay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Null key edits the general setting. A null step removes just this Mac's override. */
internal data class DesktopEdit(val key: String?, val step: DesktopStep?) {
    fun apply(sizes: DesktopSizes) = sizes.choose(key, step)
    fun affects(mac: String, sizes: DesktopSizes): Boolean =
        mac.isNotBlank() && (mac == key || (key == null && mac !in sizes.hosts))
}

/** No resize transaction ID exists on the wire. Only allow one local request until
 * an authenticated display report from this connection matches both axes and scale.
 * The timing control, HEVC dimensions and wallpaper timeouts cannot confirm a mode. */
internal data class PendingDesktop(
    val generation: Long,
    val mac: String,
    val edit: DesktopEdit,
    val target: PictureDisplay
) {
    fun sameSession(state: MacDesktopState) =
        generation >= 0 && state.generation == generation && state.pictureKey == mac && mac.isNotBlank()

    fun confirmed(state: MacDesktopState) = sameSession(state) && state.display == target

    suspend fun waitForDisplay(states: StateFlow<MacDesktopState>, timeoutMs: Long = 6_000L): Boolean =
        withTimeoutOrNull(timeoutMs) {
            confirmed(states.first { !sameSession(it) || confirmed(it) })
        } == true
}

internal data class DesktopControls(
    val grid: DesktopGrid,
    val activeKey: String,
    val actual: PictureDisplay?,
    val waiting: PendingDesktop?,
    val ready: Boolean,
    val native: StateFlow<app.yosei.pad.protocol.NativeCursorMode>? = null,
    val choose: (DesktopEdit) -> Unit
) {
    fun enabled(key: String?, sizes: DesktopSizes) =
        waiting == null && (ready || !DesktopEdit(key, null).affects(activeKey, sizes))
}

internal val LocalDesktops = compositionLocalOf<DesktopControls?> { null }
