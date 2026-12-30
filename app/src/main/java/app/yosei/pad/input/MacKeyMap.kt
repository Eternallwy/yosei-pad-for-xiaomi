package app.yosei.pad.input

import android.view.KeyEvent

/**
 * Maps Android KeyEvent keycodes and meta-state flags to Yosei Mac host's wire key codes
 * (USB HID Keyboard/Keypad Usage Page 0x07, matching iOS UIKeyboardHIDUsage) and 5-bit
 * modifier bitmask used by Mac Yosei's InputInjector.
 */
object MacKeyMap {
    // Yosei wire modifier bitmask (translated by Mac InputInjector to CGEventFlags):
    // bit 0 -> maskShift (0x20000), bit 1 -> maskControl (0x40000),
    // bit 2 -> maskAlternate (0x80000), bit 3 -> maskCommand (0x100000),
    // bit 4 -> maskAlphaShift / CapsLock (0x10000)
    const val MOD_SHIFT: Long = 1L shl 0       // 0x01
    const val MOD_CONTROL: Long = 1L shl 1     // 0x02
    const val MOD_OPTION: Long = 1L shl 2      // 0x04
    const val MOD_COMMAND: Long = 1L shl 3     // 0x08
    const val MOD_CAPS_LOCK: Long = 1L shl 4   // 0x10

    // USB HID Keyboard Usage IDs (Usage Page 0x07) matching Mac Yosei's InputInjector table
    const val KVK_A = 0x04
    const val KVK_B = 0x05
    const val KVK_C = 0x06
    const val KVK_D = 0x07
    const val KVK_E = 0x08
    const val KVK_F = 0x09
    const val KVK_G = 0x0A
    const val KVK_H = 0x0B
    const val KVK_I = 0x0C
    const val KVK_J = 0x0D
    const val KVK_K = 0x0E
    const val KVK_L = 0x0F
    const val KVK_M = 0x10
    const val KVK_N = 0x11
    const val KVK_O = 0x12
    const val KVK_P = 0x13
    const val KVK_Q = 0x14
    const val KVK_R = 0x15
    const val KVK_S = 0x16
    const val KVK_T = 0x17
    const val KVK_U = 0x18
    const val KVK_V = 0x19
    const val KVK_W = 0x1A
    const val KVK_X = 0x1B
    const val KVK_Y = 0x1C
    const val KVK_Z = 0x1D

    const val KVK_1 = 0x1E
    const val KVK_2 = 0x1F
    const val KVK_3 = 0x20
    const val KVK_4 = 0x21
    const val KVK_5 = 0x22
    const val KVK_6 = 0x23
    const val KVK_7 = 0x24
    const val KVK_8 = 0x25
    const val KVK_9 = 0x26
    const val KVK_0 = 0x27

    const val KVK_RETURN = 0x28
    const val KVK_ESCAPE = 0x29
    const val KVK_DELETE = 0x2A          // Backspace
    const val KVK_TAB = 0x2B
    const val KVK_SPACE = 0x2C
    const val KVK_MINUS = 0x2D
    const val KVK_EQUALS = 0x2E
    const val KVK_LEFT_BRACKET = 0x2F
    const val KVK_RIGHT_BRACKET = 0x30
    const val KVK_BACKSLASH = 0x31
    const val KVK_SEMICOLON = 0x33
    const val KVK_APOSTROPHE = 0x34
    const val KVK_GRAVE = 0x35
    const val KVK_COMMA = 0x36
    const val KVK_PERIOD = 0x37
    const val KVK_SLASH = 0x38
    const val KVK_CAPS_LOCK = 0x39

    const val KVK_F1 = 0x3A
    const val KVK_F2 = 0x3B
    const val KVK_F3 = 0x3C
    const val KVK_F4 = 0x3D
    const val KVK_F5 = 0x3E
    const val KVK_F6 = 0x3F
    const val KVK_F7 = 0x40
    const val KVK_F8 = 0x41
    const val KVK_F9 = 0x42
    const val KVK_F10 = 0x43
    const val KVK_F11 = 0x44
    const val KVK_F12 = 0x45

    const val KVK_INSERT = 0x49
    const val KVK_HOME = 0x4A
    const val KVK_PAGE_UP = 0x4B
    const val KVK_FORWARD_DELETE = 0x4C
    const val KVK_END = 0x4D
    const val KVK_PAGE_DOWN = 0x4E
    const val KVK_RIGHT_ARROW = 0x4F
    const val KVK_LEFT_ARROW = 0x50
    const val KVK_DOWN_ARROW = 0x51
    const val KVK_UP_ARROW = 0x52

    const val KVK_NUM_LOCK = 0x53
    const val KVK_NUMPAD_DIVIDE = 0x54
    const val KVK_NUMPAD_MULTIPLY = 0x55
    const val KVK_NUMPAD_SUBTRACT = 0x56
    const val KVK_NUMPAD_ADD = 0x57
    const val KVK_NUMPAD_ENTER = 0x58
    const val KVK_NUMPAD_1 = 0x59
    const val KVK_NUMPAD_2 = 0x5A
    const val KVK_NUMPAD_3 = 0x5B
    const val KVK_NUMPAD_4 = 0x5C
    const val KVK_NUMPAD_5 = 0x5D
    const val KVK_NUMPAD_6 = 0x5E
    const val KVK_NUMPAD_7 = 0x5F
    const val KVK_NUMPAD_8 = 0x60
    const val KVK_NUMPAD_9 = 0x61
    const val KVK_NUMPAD_0 = 0x62
    const val KVK_NUMPAD_DOT = 0x63
    const val KVK_NUMPAD_EQUALS = 0x67

    const val KVK_LEFT_CONTROL = 0xE0
    const val KVK_LEFT_SHIFT = 0xE1
    const val KVK_LEFT_OPTION = 0xE2
    const val KVK_LEFT_COMMAND = 0xE3
    const val KVK_RIGHT_CONTROL = 0xE4
    const val KVK_RIGHT_SHIFT = 0xE5
    const val KVK_RIGHT_OPTION = 0xE6
    const val KVK_RIGHT_COMMAND = 0xE7

    fun androidMetaToMacMods(metaState: Int, stickyMods: Long = 0L): Long {
        var mods = stickyMods
        if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mods = mods or MOD_SHIFT
        if ((metaState and KeyEvent.META_CTRL_ON) != 0) mods = mods or MOD_CONTROL
        if ((metaState and KeyEvent.META_ALT_ON) != 0) mods = mods or MOD_OPTION
        if ((metaState and KeyEvent.META_META_ON) != 0) mods = mods or MOD_COMMAND
        if ((metaState and KeyEvent.META_CAPS_LOCK_ON) != 0) mods = mods or MOD_CAPS_LOCK
        return mods
    }

    fun charToHidUsage(ch: Char): Int? = when (ch.uppercaseChar()) {
        in 'A'..'Z' -> KVK_A + (ch.uppercaseChar().code - 'A'.code)
        in '1'..'9' -> KVK_1 + (ch.code - '1'.code)
        '0' -> KVK_0
        '-' -> KVK_MINUS
        '=' -> KVK_EQUALS
        '[' -> KVK_LEFT_BRACKET
        ']' -> KVK_RIGHT_BRACKET
        '\\' -> KVK_BACKSLASH
        ';' -> KVK_SEMICOLON
        '\'' -> KVK_APOSTROPHE
        '`' -> KVK_GRAVE
        ',' -> KVK_COMMA
        '.' -> KVK_PERIOD
        '/' -> KVK_SLASH
        ' ' -> KVK_SPACE
        '\t' -> KVK_TAB
        '\n', '\r' -> KVK_RETURN
        else -> null
    }

    fun hidUsageDisplayName(usage: Int): String = when (usage) {
        in KVK_A..KVK_Z -> ('A'.code + (usage - KVK_A)).toChar().toString()
        in KVK_1..KVK_9 -> ('1'.code + (usage - KVK_1)).toChar().toString()
        KVK_0 -> "0"
        KVK_MINUS -> "-"
        KVK_EQUALS -> "="
        KVK_LEFT_BRACKET -> "["
        KVK_RIGHT_BRACKET -> "]"
        KVK_BACKSLASH -> "\\"
        KVK_SEMICOLON -> ";"
        KVK_APOSTROPHE -> "'"
        KVK_GRAVE -> "`"
        KVK_COMMA -> ","
        KVK_PERIOD -> "."
        KVK_SLASH -> "/"
        KVK_SPACE -> "Space"
        KVK_RETURN, KVK_NUMPAD_ENTER -> "⏎"
        KVK_TAB -> "⇥"
        KVK_ESCAPE -> "⎋"
        KVK_DELETE -> "⌫"
        KVK_FORWARD_DELETE -> "⌦"
        KVK_HOME -> "↖"
        KVK_END -> "↘"
        KVK_PAGE_UP -> "⇞"
        KVK_PAGE_DOWN -> "⇟"
        KVK_LEFT_ARROW -> "←"
        KVK_RIGHT_ARROW -> "→"
        KVK_UP_ARROW -> "↑"
        KVK_DOWN_ARROW -> "↓"
        in KVK_F1..KVK_F12 -> "F${usage - KVK_F1 + 1}"
        else -> "K$usage"
    }

    fun androidKeyCodeToMacVk(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_A -> KVK_A
        KeyEvent.KEYCODE_B -> KVK_B
        KeyEvent.KEYCODE_C -> KVK_C
        KeyEvent.KEYCODE_D -> KVK_D
        KeyEvent.KEYCODE_E -> KVK_E
        KeyEvent.KEYCODE_F -> KVK_F
        KeyEvent.KEYCODE_G -> KVK_G
        KeyEvent.KEYCODE_H -> KVK_H
        KeyEvent.KEYCODE_I -> KVK_I
        KeyEvent.KEYCODE_J -> KVK_J
        KeyEvent.KEYCODE_K -> KVK_K
        KeyEvent.KEYCODE_L -> KVK_L
        KeyEvent.KEYCODE_M -> KVK_M
        KeyEvent.KEYCODE_N -> KVK_N
        KeyEvent.KEYCODE_O -> KVK_O
        KeyEvent.KEYCODE_P -> KVK_P
        KeyEvent.KEYCODE_Q -> KVK_Q
        KeyEvent.KEYCODE_R -> KVK_R
        KeyEvent.KEYCODE_S -> KVK_S
        KeyEvent.KEYCODE_T -> KVK_T
        KeyEvent.KEYCODE_U -> KVK_U
        KeyEvent.KEYCODE_V -> KVK_V
        KeyEvent.KEYCODE_W -> KVK_W
        KeyEvent.KEYCODE_X -> KVK_X
        KeyEvent.KEYCODE_Y -> KVK_Y
        KeyEvent.KEYCODE_Z -> KVK_Z
        KeyEvent.KEYCODE_1 -> KVK_1
        KeyEvent.KEYCODE_2 -> KVK_2
        KeyEvent.KEYCODE_3 -> KVK_3
        KeyEvent.KEYCODE_4 -> KVK_4
        KeyEvent.KEYCODE_5 -> KVK_5
        KeyEvent.KEYCODE_6 -> KVK_6
        KeyEvent.KEYCODE_7 -> KVK_7
        KeyEvent.KEYCODE_8 -> KVK_8
        KeyEvent.KEYCODE_9 -> KVK_9
        KeyEvent.KEYCODE_0 -> KVK_0
        KeyEvent.KEYCODE_ENTER -> KVK_RETURN
        KeyEvent.KEYCODE_ESCAPE -> KVK_ESCAPE
        KeyEvent.KEYCODE_DEL -> KVK_DELETE
        KeyEvent.KEYCODE_TAB -> KVK_TAB
        KeyEvent.KEYCODE_SPACE -> KVK_SPACE
        KeyEvent.KEYCODE_MINUS -> KVK_MINUS
        KeyEvent.KEYCODE_EQUALS -> KVK_EQUALS
        KeyEvent.KEYCODE_LEFT_BRACKET -> KVK_LEFT_BRACKET
        KeyEvent.KEYCODE_RIGHT_BRACKET -> KVK_RIGHT_BRACKET
        KeyEvent.KEYCODE_BACKSLASH -> KVK_BACKSLASH
        KeyEvent.KEYCODE_SEMICOLON -> KVK_SEMICOLON
        KeyEvent.KEYCODE_APOSTROPHE -> KVK_APOSTROPHE
        KeyEvent.KEYCODE_GRAVE -> KVK_GRAVE
        KeyEvent.KEYCODE_COMMA -> KVK_COMMA
        KeyEvent.KEYCODE_PERIOD -> KVK_PERIOD
        KeyEvent.KEYCODE_SLASH -> KVK_SLASH
        KeyEvent.KEYCODE_CAPS_LOCK -> KVK_CAPS_LOCK
        KeyEvent.KEYCODE_F1 -> KVK_F1
        KeyEvent.KEYCODE_F2 -> KVK_F2
        KeyEvent.KEYCODE_F3 -> KVK_F3
        KeyEvent.KEYCODE_F4 -> KVK_F4
        KeyEvent.KEYCODE_F5 -> KVK_F5
        KeyEvent.KEYCODE_F6 -> KVK_F6
        KeyEvent.KEYCODE_F7 -> KVK_F7
        KeyEvent.KEYCODE_F8 -> KVK_F8
        KeyEvent.KEYCODE_F9 -> KVK_F9
        KeyEvent.KEYCODE_F10 -> KVK_F10
        KeyEvent.KEYCODE_F11 -> KVK_F11
        KeyEvent.KEYCODE_F12 -> KVK_F12
        KeyEvent.KEYCODE_INSERT -> KVK_INSERT
        KeyEvent.KEYCODE_MOVE_HOME -> KVK_HOME
        KeyEvent.KEYCODE_PAGE_UP -> KVK_PAGE_UP
        KeyEvent.KEYCODE_FORWARD_DEL -> KVK_FORWARD_DELETE
        KeyEvent.KEYCODE_MOVE_END -> KVK_END
        KeyEvent.KEYCODE_PAGE_DOWN -> KVK_PAGE_DOWN
        KeyEvent.KEYCODE_DPAD_RIGHT -> KVK_RIGHT_ARROW
        KeyEvent.KEYCODE_DPAD_LEFT -> KVK_LEFT_ARROW
        KeyEvent.KEYCODE_DPAD_DOWN -> KVK_DOWN_ARROW
        KeyEvent.KEYCODE_DPAD_UP -> KVK_UP_ARROW
        KeyEvent.KEYCODE_NUM_LOCK -> KVK_NUM_LOCK
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> KVK_NUMPAD_DIVIDE
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> KVK_NUMPAD_MULTIPLY
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> KVK_NUMPAD_SUBTRACT
        KeyEvent.KEYCODE_NUMPAD_ADD -> KVK_NUMPAD_ADD
        KeyEvent.KEYCODE_NUMPAD_ENTER -> KVK_NUMPAD_ENTER
        KeyEvent.KEYCODE_NUMPAD_1 -> KVK_NUMPAD_1
        KeyEvent.KEYCODE_NUMPAD_2 -> KVK_NUMPAD_2
        KeyEvent.KEYCODE_NUMPAD_3 -> KVK_NUMPAD_3
        KeyEvent.KEYCODE_NUMPAD_4 -> KVK_NUMPAD_4
        KeyEvent.KEYCODE_NUMPAD_5 -> KVK_NUMPAD_5
        KeyEvent.KEYCODE_NUMPAD_6 -> KVK_NUMPAD_6
        KeyEvent.KEYCODE_NUMPAD_7 -> KVK_NUMPAD_7
        KeyEvent.KEYCODE_NUMPAD_8 -> KVK_NUMPAD_8
        KeyEvent.KEYCODE_NUMPAD_9 -> KVK_NUMPAD_9
        KeyEvent.KEYCODE_NUMPAD_0 -> KVK_NUMPAD_0
        KeyEvent.KEYCODE_NUMPAD_DOT -> KVK_NUMPAD_DOT
        KeyEvent.KEYCODE_NUMPAD_EQUALS -> KVK_NUMPAD_EQUALS
        KeyEvent.KEYCODE_CTRL_LEFT -> KVK_LEFT_CONTROL
        KeyEvent.KEYCODE_SHIFT_LEFT -> KVK_LEFT_SHIFT
        KeyEvent.KEYCODE_ALT_LEFT -> KVK_LEFT_OPTION
        KeyEvent.KEYCODE_META_LEFT -> KVK_LEFT_COMMAND
        KeyEvent.KEYCODE_CTRL_RIGHT -> KVK_RIGHT_CONTROL
        KeyEvent.KEYCODE_SHIFT_RIGHT -> KVK_RIGHT_SHIFT
        KeyEvent.KEYCODE_ALT_RIGHT -> KVK_RIGHT_OPTION
        KeyEvent.KEYCODE_META_RIGHT -> KVK_RIGHT_COMMAND
        else -> null
    }

    /**
     * Migrates legacy Carbon kVK_* virtual keycodes (saved in older CustomKeyStore v1 entries)
     * to USB HID Usage IDs.
     */
    internal fun legacyCarbonVkToHidUsage(carbonVk: Int): Int? = when (carbonVk) {
        0x00 -> KVK_A; 0x01 -> KVK_S; 0x02 -> KVK_D; 0x03 -> KVK_F; 0x04 -> KVK_H; 0x05 -> KVK_G
        0x06 -> KVK_Z; 0x07 -> KVK_X; 0x08 -> KVK_C; 0x09 -> KVK_V; 0x0B -> KVK_B; 0x0C -> KVK_Q
        0x0D -> KVK_W; 0x0E -> KVK_E; 0x0F -> KVK_R; 0x10 -> KVK_Y; 0x11 -> KVK_T
        0x12 -> KVK_1; 0x13 -> KVK_2; 0x14 -> KVK_3; 0x15 -> KVK_4; 0x16 -> KVK_6; 0x17 -> KVK_5
        0x18 -> KVK_EQUALS; 0x19 -> KVK_9; 0x1A -> KVK_7; 0x1B -> KVK_MINUS; 0x1C -> KVK_8; 0x1D -> KVK_0
        0x1E -> KVK_RIGHT_BRACKET; 0x1F -> KVK_O; 0x20 -> KVK_U; 0x21 -> KVK_LEFT_BRACKET
        0x22 -> KVK_I; 0x23 -> KVK_P; 0x24 -> KVK_RETURN; 0x25 -> KVK_L; 0x26 -> KVK_J
        0x27 -> KVK_APOSTROPHE; 0x28 -> KVK_K; 0x29 -> KVK_SEMICOLON; 0x2A -> KVK_BACKSLASH
        0x2B -> KVK_COMMA; 0x2C -> KVK_SLASH; 0x2D -> KVK_N; 0x2E -> KVK_M; 0x2F -> KVK_PERIOD
        0x30 -> KVK_TAB; 0x31 -> KVK_SPACE; 0x32 -> KVK_GRAVE; 0x33 -> KVK_DELETE; 0x35 -> KVK_ESCAPE
        0x75 -> KVK_FORWARD_DELETE; 0x7B -> KVK_LEFT_ARROW; 0x7C -> KVK_RIGHT_ARROW
        0x7D -> KVK_DOWN_ARROW; 0x7E -> KVK_UP_ARROW
        else -> null
    }

    /**
     * Migrates legacy CGEventFlags modifier bitmasks (0x20000..0x100000) to Yosei's 5-bit wire mask.
     */
    internal fun legacyCgModsToWireMods(mods: Long): Long {
        if ((mods and 0x1FL) != 0L && (mods and 0xFFFF0000L) == 0L) return mods
        var out = mods and 0x1FL
        if ((mods and 0x00020000L) != 0L) out = out or MOD_SHIFT
        if ((mods and 0x00040000L) != 0L) out = out or MOD_CONTROL
        if ((mods and 0x00080000L) != 0L) out = out or MOD_OPTION
        if ((mods and 0x00100000L) != 0L) out = out or MOD_COMMAND
        if ((mods and 0x00010000L) != 0L) out = out or MOD_CAPS_LOCK
        return out
    }
}
