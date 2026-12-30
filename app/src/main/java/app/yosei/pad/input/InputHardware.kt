package app.yosei.pad.input

import android.content.Context
import android.content.res.Configuration
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent

internal data class InputHardware(
    val keyboard: Boolean = false,
    val controllers: Set<Int> = emptySet()
) {
    val gamepad: Boolean get() = controllers.isNotEmpty()
}

/** Only keyboards that currently accept text count. Volume keys, a virtual IME and a gamepad
 * exposing a few key codes must not suppress the soft keyboard. */
internal data class InputSource(
    val id: Int, val sources: Int, val virtual: Boolean, val external: Boolean,
    val alphabetic: Boolean, val hasGameKeys: Boolean
) {
    fun supports(type: Int): Boolean = sources and type == type
}

internal fun attachedInputs(devices: List<InputSource>, builtInKeyboard: Boolean): InputHardware {
    val real = devices.filterNot { it.virtual }
    val keys = real.any {
        it.alphabetic && it.supports(InputDevice.SOURCE_KEYBOARD) && (it.external || builtInKeyboard)
    }
    val pads = real.filter {
        it.hasGameKeys && (it.supports(InputDevice.SOURCE_GAMEPAD) || it.supports(InputDevice.SOURCE_JOYSTICK))
    }.mapTo(mutableSetOf()) { it.id }
    return InputHardware(keys, pads)
}

/** Owned by the activity. No polling in input, video or recomposition paths. */
internal class InputHardwareMonitor(
    private val context: Context,
    private val report: (InputHardware) -> Unit
) : InputManager.InputDeviceListener {
    private val manager = context.getSystemService(InputManager::class.java)
    private var listening = false

    fun start() {
        if (manager == null || listening) return
        manager.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
        listening = true
        refresh()
    }

    fun close() {
        if (listening) manager?.unregisterInputDeviceListener(this)
        listening = false
    }

    override fun onInputDeviceAdded(deviceId: Int) = refresh()
    override fun onInputDeviceChanged(deviceId: Int) = refresh()
    override fun onInputDeviceRemoved(deviceId: Int) = refresh()

    fun refresh() {
        if (!listening || manager == null) return
        val config = context.resources.configuration
        val usable = config.keyboard == Configuration.KEYBOARD_QWERTY &&
            config.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
        val sources = manager.inputDeviceIds.toList().mapNotNull { id ->
            val device = manager.getInputDevice(id) ?: return@mapNotNull null
            val hasPad = !device.isVirtual && (device.supportsSource(InputDevice.SOURCE_GAMEPAD) ||
                device.supportsSource(InputDevice.SOURCE_JOYSTICK))
            val gameKeys = hasPad && device.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y).any { it }
            InputSource(id, device.sources, device.isVirtual, device.isExternal,
                device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC, gameKeys)
        }
        report(attachedInputs(sources, usable))
    }
}

/** The user may still explicitly open a soft keyboard while a cover is attached.
 * Dismissing an automatic keyboard holds it closed until Mac text focus changes. */
internal enum class KeyboardPanel {
    HIDDEN, AUTO, MANUAL, DISMISSED;
    val visible: Boolean get() = this == AUTO || this == MANUAL

    fun dismiss(focused: Boolean): KeyboardPanel = if (focused) DISMISSED else HIDDEN
    fun toggle(focused: Boolean): KeyboardPanel = if (visible) dismiss(focused) else MANUAL

    fun update(
        focused: Boolean, auto: Boolean, keyboard: Boolean, overlay: Boolean, composing: Boolean
    ): KeyboardPanel = when {
        overlay -> HIDDEN
        this == MANUAL -> MANUAL
        this == AUTO && composing -> AUTO
        !focused || !auto -> HIDDEN
        this == DISMISSED -> DISMISSED
        keyboard -> HIDDEN
        else -> AUTO
    }
}
