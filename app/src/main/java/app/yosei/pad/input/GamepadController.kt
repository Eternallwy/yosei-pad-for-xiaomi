package app.yosei.pad.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs

data class GamepadSnapshot(
    val buttons: Int = 0,
    val leftX: Float = 0f,
    val leftY: Float = 0f,
    val rightX: Float = 0f,
    val rightY: Float = 0f,
    val leftTrigger: Float = 0f,
    val rightTrigger: Float = 0f
)

/**
 * Captures Bluetooth/USB Android game controller (Xbox / DualSense / Switch) inputs
 * and maps them to Yosei's PadState for Mac gaming via Yosei Controller driver.
 */
class GamepadController(
    private val onStateChanged: (GamepadSnapshot) -> Unit
) {
    private var state = GamepadSnapshot()

    /** Clear held hardware inputs even if Android never delivered ACTION_UP on detach. */
    internal fun reset() {
        state = GamepadSnapshot()
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        val src = event.source
        val isGamepad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!isGamepad) return false

        val bit = when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> 1 shl 0
            KeyEvent.KEYCODE_BUTTON_B -> 1 shl 1
            KeyEvent.KEYCODE_BUTTON_X -> 1 shl 2
            KeyEvent.KEYCODE_BUTTON_Y -> 1 shl 3
            KeyEvent.KEYCODE_BUTTON_L1 -> 1 shl 4
            KeyEvent.KEYCODE_BUTTON_R1 -> 1 shl 5
            KeyEvent.KEYCODE_BUTTON_SELECT -> 1 shl 6
            KeyEvent.KEYCODE_BUTTON_START -> 1 shl 7
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 1 shl 8
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 1 shl 9
            KeyEvent.KEYCODE_DPAD_UP -> 1 shl 10
            KeyEvent.KEYCODE_DPAD_DOWN -> 1 shl 11
            KeyEvent.KEYCODE_DPAD_LEFT -> 1 shl 12
            KeyEvent.KEYCODE_DPAD_RIGHT -> 1 shl 13
            KeyEvent.KEYCODE_BUTTON_MODE -> 1 shl 14
            else -> return false
        }

        val newButtons = when (event.action) {
            KeyEvent.ACTION_DOWN -> state.buttons or bit
            KeyEvent.ACTION_UP -> state.buttons and bit.inv()
            else -> return false
        }
        if (newButtons != state.buttons) {
            state = state.copy(buttons = newButtons)
            onStateChanged(state)
        }
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK) return false
        if (event.action != MotionEvent.ACTION_MOVE) return false

        val lx = deadzone(event.getAxisValue(MotionEvent.AXIS_X))
        val ly = deadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        val rx = deadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        val ry = deadzone(event.getAxisValue(MotionEvent.AXIS_RZ))
        val lt = event.getAxisValue(MotionEvent.AXIS_LTRIGGER).coerceIn(0f, 1f)
        val rt = event.getAxisValue(MotionEvent.AXIS_RTRIGGER).coerceIn(0f, 1f)

        var btns = state.buttons and ((1 shl 10) or (1 shl 11) or (1 shl 12) or (1 shl 13)).inv()
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        if (hatY < -0.5f) btns = btns or (1 shl 10)
        if (hatY > 0.5f) btns = btns or (1 shl 11)
        if (hatX < -0.5f) btns = btns or (1 shl 12)
        if (hatX > 0.5f) btns = btns or (1 shl 13)

        val next = GamepadSnapshot(btns, lx, ly, rx, ry, lt, rt)
        if (next != state) {
            state = next
            onStateChanged(next)
        }
        return true
    }

    private fun deadzone(v: Float): Float = if (abs(v) < 0.08f) 0f else v.coerceIn(-1f, 1f)
}
