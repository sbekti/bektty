package com.bekti.bektty.terminal

import android.view.KeyEvent

/**
 * Ghostty's code for the Android key [keyCode], for keys that don't type a character, such as
 * arrows and function keys. Null for the others, which type their character instead.
 */
internal fun ghosttyKey(keyCode: Int): Int? = NAMED_KEYS[keyCode]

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
