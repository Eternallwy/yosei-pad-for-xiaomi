package app.yosei.pad.input

import android.view.InputDevice
import org.junit.Assert.*
import org.junit.Test

class InputHardwareTest {
    private val keyboard = InputSource(5, InputDevice.SOURCE_KEYBOARD, virtual = false,
        external = true, alphabetic = true, hasGameKeys = false)
    private val pad = InputSource(8, InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_KEYBOARD,
        virtual = false, external = true, alphabetic = false, hasGameKeys = true)

    @Test fun skipSoftKeyboardMediaButtonsAndHiddenInternalKeyboard() {
        val devices = listOf(keyboard.copy(virtual = true), keyboard.copy(alphabetic = false),
            keyboard.copy(external = false), keyboard.copy(sources = InputDevice.SOURCE_TOUCHPAD))
        assertFalse(attachedInputs(devices, false).keyboard)
        assertTrue(attachedInputs(devices, true).keyboard)
        assertTrue(attachedInputs(listOf(keyboard), false).keyboard)
        assertFalse(attachedInputs(emptyList(), true).keyboard)
    }

    @Test fun realGamepadNeedsGameKeysAndDoesNotSuppressSoftKeyboard() {
        assertFalse(attachedInputs(listOf(pad), true).keyboard)
        assertFalse(attachedInputs(listOf(pad.copy(virtual = true)), true).gamepad)
        assertFalse(attachedInputs(listOf(pad.copy(hasGameKeys = false)), false).gamepad)
        assertFalse(attachedInputs(listOf(pad.copy(sources = InputDevice.SOURCE_DPAD)), false).gamepad)
        val both = attachedInputs(listOf(keyboard, pad, pad.copy(id = 9, sources = InputDevice.SOURCE_JOYSTICK)), false)
        assertEquals(setOf(8, 9), both.controllers)
        assertTrue(both.keyboard)
        assertFalse(attachedInputs(listOf(keyboard), false).gamepad)
    }

    @Test fun attachDefersAutoDismissUntilCompositionEndsAndDetachRestoresAuto() {
        val open = KeyboardPanel.HIDDEN.update(true, true, false, false, false)
        assertEquals(KeyboardPanel.AUTO, open)
        assertTrue(open.update(true, true, true, false, true).visible)
        val closed = open.update(true, true, true, false, false)
        assertFalse(closed.visible)
        assertTrue(closed.update(true, true, false, false, false).visible)
        assertFalse(closed.update(true, false, false, false, false).visible)
        assertFalse(closed.update(false, true, false, false, false).visible)
    }

    @Test fun manualOpenStaysOpenAndManualDismissLastsUntilNewFocus() {
        val manual = KeyboardPanel.HIDDEN.toggle(true)
        assertEquals(KeyboardPanel.MANUAL, manual)
        assertTrue(manual.update(true, true, true, false, false).visible)
        assertFalse(manual.update(true, true, true, true, false).visible)
        val dismissed = manual.toggle(true)
        assertFalse(dismissed.update(true, true, false, false, false).visible)
        val hidden = dismissed.update(false, true, true, false, false)
        assertTrue(hidden.update(true, true, false, false, false).visible)
    }
}
