package app.yosei.pad.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.NativeCursorMode

/** Show the host grant only when it belongs to this desktop. Never synthesize a second gesture. */
internal enum class TouchHelp {
    TRACKPAD, DIRECT, NATIVE, FALLBACK;

    fun hint(zh: Boolean): String = when (this) {
        TRACKPAD -> if (zh) "单指滑动移动指针，轻点在指针处点按。双指滑动滚动。"
            else "Slide one finger to move the pointer, tap to click, or scroll with two fingers."
        NATIVE -> if (zh) "Mac 已接管直接触摸。单指轻扫滚动，按住片刻再移动可拖移。"
            else "Native Mac touch is active. Swipe to scroll, or hold briefly and move to drag."
        DIRECT -> if (zh) "在目标上轻点。Mac 启用原生触摸后，单指轻扫滚动，按住片刻再移动可拖移。"
            else "Tap items directly. With native Mac touch, swipe to scroll or hold briefly and move to drag."
        FALLBACK -> if (zh) "平板正在模拟指针。轻点目标，单指移动拖移，双指滑动滚动。"
            else "Using simulated input. Tap directly, drag with one finger or scroll with two."
    }

    fun pinch(zh: Boolean, target: PinchTarget): String {
        val action = if (target == PinchTarget.VIEWPORT) {
            if (zh) "双指捏合仅放大平板画面，Mac 桌面大小不变。" else "Pinch to zoom the view without resizing the Mac desktop."
        } else {
            if (zh) "双指捏合在支持缩放的 Mac App 中操作。" else "Pinch to zoom in compatible Mac apps."
        }
        val local = when (this) {
            NATIVE, DIRECT -> if (zh) "原生直接触摸由 Mac 处理。以下选择用于平板处理的手势。" else
                "The Mac handles native direct touch. This choice applies to gestures handled by the tablet."
            else -> ""
        }
        val keyboard = if (zh) "键盘触控板始终缩放 Mac App。" else "The keyboard trackpad always zooms the Mac app."
        return listOf(local, action, keyboard).filter { it.isNotBlank() }.joinToString(if (zh) "" else " ")
    }

    companion object {
        fun from(mode: TouchMode, live: Boolean, granted: Boolean) = when {
            mode != TouchMode.DIRECT -> TRACKPAD
            !live -> DIRECT
            granted -> NATIVE
            else -> FALLBACK
        }
    }
}

@Composable
internal fun touchHelp(mode: TouchMode): TouchHelp {
    val controls = LocalDesktops.current
    val cursor = controls?.native?.collectAsState()?.value ?: NativeCursorMode.INACTIVE
    return TouchHelp.from(mode, !controls?.activeKey.isNullOrEmpty(), cursor != NativeCursorMode.INACTIVE)
}
