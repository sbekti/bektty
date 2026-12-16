package com.bekti.bektty.terminal

import android.view.KeyEvent

/**
 * Ghostty's code for the Android key [keyCode], for keys that don't type a character, such as
 * arrows and function keys. Null for the others, which type their character instead.
 */
internal fun namedKey(keyCode: Int): Int? = NAMED_KEYS[keyCode]

/**
 * Ghostty's code for the Android key [keyCode], for any key on the keyboard, as the Kitty keyboard
 * protocol reports keys by where they are rather than what they type. Null for keys it doesn't know.
 */
internal fun physicalKey(keyCode: Int): Int? = NAMED_KEYS[keyCode] ?: OTHER_KEYS[keyCode]

// Android key codes and Ghostty's codes (GhosttyKey in ghostty/vt/key/event.h) for the same keys.
private val NAMED_KEYS: Map<Int, Int> = buildMap {
    put(KeyEvent.KEYCODE_DEL, 53)
    put(KeyEvent.KEYCODE_ENTER, 58)
    put(KeyEvent.KEYCODE_DPAD_CENTER, 58)
    put(KeyEvent.KEYCODE_TAB, 64)
    put(KeyEvent.KEYCODE_FORWARD_DEL, 68)
    put(KeyEvent.KEYCODE_MOVE_END, 69)
    put(KeyEvent.KEYCODE_MOVE_HOME, 71)
    put(KeyEvent.KEYCODE_INSERT, 72)
    put(KeyEvent.KEYCODE_PAGE_DOWN, 73)
    put(KeyEvent.KEYCODE_PAGE_UP, 74)
    put(KeyEvent.KEYCODE_DPAD_DOWN, 75)
    put(KeyEvent.KEYCODE_DPAD_LEFT, 76)
    put(KeyEvent.KEYCODE_DPAD_RIGHT, 77)
    put(KeyEvent.KEYCODE_DPAD_UP, 78)
    put(KeyEvent.KEYCODE_NUMPAD_ENTER, 97)
    put(KeyEvent.KEYCODE_ESCAPE, 120)
    // Some keyboards send Back for Escape.
    put(KeyEvent.KEYCODE_BACK, 120)
    for (n in 0 until 12) put(KeyEvent.KEYCODE_F1 + n, 121 + n)
}

private val OTHER_KEYS: Map<Int, Int> = buildMap {
    put(KeyEvent.KEYCODE_GRAVE, 1)
    put(KeyEvent.KEYCODE_BACKSLASH, 2)
    put(KeyEvent.KEYCODE_LEFT_BRACKET, 3)
    put(KeyEvent.KEYCODE_RIGHT_BRACKET, 4)
    put(KeyEvent.KEYCODE_COMMA, 5)
    for (n in 0 until 10) put(KeyEvent.KEYCODE_0 + n, 6 + n)
    put(KeyEvent.KEYCODE_EQUALS, 16)
    for (n in 0 until 26) put(KeyEvent.KEYCODE_A + n, 20 + n)
    put(KeyEvent.KEYCODE_MINUS, 46)
    put(KeyEvent.KEYCODE_PERIOD, 47)
    put(KeyEvent.KEYCODE_APOSTROPHE, 48)
    put(KeyEvent.KEYCODE_SEMICOLON, 49)
    put(KeyEvent.KEYCODE_SLASH, 50)
    put(KeyEvent.KEYCODE_ALT_LEFT, 51)
    put(KeyEvent.KEYCODE_ALT_RIGHT, 52)
    put(KeyEvent.KEYCODE_CAPS_LOCK, 54)
    put(KeyEvent.KEYCODE_MENU, 55)
    put(KeyEvent.KEYCODE_CTRL_LEFT, 56)
    put(KeyEvent.KEYCODE_CTRL_RIGHT, 57)
    put(KeyEvent.KEYCODE_META_LEFT, 59)
    put(KeyEvent.KEYCODE_META_RIGHT, 60)
    put(KeyEvent.KEYCODE_SHIFT_LEFT, 61)
    put(KeyEvent.KEYCODE_SHIFT_RIGHT, 62)
    put(KeyEvent.KEYCODE_SPACE, 63)
    put(KeyEvent.KEYCODE_NUM_LOCK, 79)
    for (n in 0 until 10) put(KeyEvent.KEYCODE_NUMPAD_0 + n, 80 + n)
    put(KeyEvent.KEYCODE_NUMPAD_ADD, 90)
    put(KeyEvent.KEYCODE_NUMPAD_COMMA, 94)
    put(KeyEvent.KEYCODE_NUMPAD_DOT, 95)
    put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 96)
    put(KeyEvent.KEYCODE_NUMPAD_EQUALS, 98)
    put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 104)
    put(KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN, 105)
    put(KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN, 106)
    put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 107)
    put(KeyEvent.KEYCODE_SYSRQ, 148)
    put(KeyEvent.KEYCODE_SCROLL_LOCK, 149)
    put(KeyEvent.KEYCODE_BREAK, 150)
}
