package com.bekti.bektty.ui.terminal

import android.content.Context
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import com.bekti.bektty.R
import com.bekti.bektty.terminal.Direction

/**
 * App shortcuts on the terminal screen. They follow Chrome where its keys don't take ones the shell
 * needs: Ctrl+Tab, Ctrl+Page Up and Down, Ctrl+1 to 9, and zoom. The rest use Ctrl+Shift, as in other
 * terminals, so that Ctrl+T, Ctrl+W, and Ctrl+F still reach the shell.
 */
sealed interface Shortcut {
    data object NewTab : Shortcut

    /** Closes the focused pane, and its tab when it is the last one. */
    data object Close : Shortcut

    data object NextTab : Shortcut

    data object PreviousTab : Shortcut

    /** The tab at [index], from 0, as Ctrl+1 to Ctrl+8 in Chrome. */
    data class GoToTab(val index: Int) : Shortcut

    /** The last tab, as Ctrl+9 in Chrome. */
    data object LastTab : Shortcut

    /** Moves the tab left, as Ctrl+Shift+Page Up in Chrome. */
    data object MoveTabLeft : Shortcut

    data object MoveTabRight : Shortcut

    /** Hides the top bar and the system bars, as F11 in other terminals. */
    data object FullScreen : Shortcut

    data object SplitRight : Shortcut

    data object SplitDown : Shortcut

    /** Zooms the focused pane, or ends the zoom, as Prefix Z does in tmux. */
    data object Zoom : Shortcut

    /** Swaps the focused pane with the next pane or the previous one, as Prefix } and { do in tmux. */
    data class SwapPane(val next: Boolean) : Shortcut

    data class FocusPane(val direction: Direction) : Shortcut

    data object Copy : Shortcut

    data object Paste : Shortcut

    data object Find : Shortcut

    data object Larger : Shortcut

    data object Smaller : Shortcut

    data object DefaultSize : Shortcut

    data object Hosts : Shortcut

    companion object {
        /** The shortcut that [event] presses, if any. */
        fun of(event: KeyEvent): Shortcut? =
            of(event.keyCode, event.isCtrlPressed, event.isShiftPressed, event.isAltPressed || event.isMetaPressed)

        /** The shortcut that [key] presses with these modifiers, if any. */
        internal fun of(key: Int, ctrl: Boolean, shift: Boolean, altOrMeta: Boolean = false): Shortcut? {
            if (key == KeyEvent.KEYCODE_F11 && !ctrl && !shift && !altOrMeta) return FullScreen
            if (!ctrl || altOrMeta) return null
            BY_KEY.firstOrNull { it.key == key && it.shift == shift }?.let { return it.shortcut }
            if (!shift && key == KeyEvent.KEYCODE_9) return LastTab
            if (!shift && key in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_8) return GoToTab(key - KeyEvent.KEYCODE_1)
            return null
        }

        /** The shortcuts for the system's keyboard shortcut list, which opens with Meta+/. */
        fun group(context: Context): KeyboardShortcutGroup {
            val ctrl = KeyEvent.META_CTRL_ON
            val ctrlShift = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON
            val items = BY_KEY.map { entry ->
                KeyboardShortcutInfo(
                    context.getString(entry.label),
                    entry.key,
                    if (entry.shift) ctrlShift else ctrl
                )
            }.toMutableList()
            for (number in 1..TABS_BY_NUMBER) {
                items += KeyboardShortcutInfo(
                    context.getString(R.string.shortcut_tab, number),
                    KeyEvent.KEYCODE_1 + number - 1,
                    ctrl
                )
            }
            items += KeyboardShortcutInfo(context.getString(R.string.shortcut_last_tab), KeyEvent.KEYCODE_9, ctrl)
            items += KeyboardShortcutInfo(context.getString(R.string.full_screen), KeyEvent.KEYCODE_F11, 0)
            items += KeyboardShortcutInfo(
                context.getString(R.string.shortcut_new_line),
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.META_SHIFT_ON
            )
            return KeyboardShortcutGroup(context.getString(R.string.shortcuts), items)
        }

        /** The keys that press [shortcut], such as "Ctrl+Shift+T", or null when no keys do. */
        fun keys(shortcut: Shortcut): String? {
            if (shortcut is GoToTab) return "Ctrl+${shortcut.index + 1}"
            if (shortcut == LastTab) return "Ctrl+9"
            if (shortcut == FullScreen) return "F11"
            val entry = BY_KEY.firstOrNull { it.shortcut == shortcut } ?: return null
            return (if (entry.shift) "Ctrl+Shift+" else "Ctrl+") + keyName(entry.key)
        }

        private fun keyName(key: Int): String = when (key) {
            KeyEvent.KEYCODE_TAB -> "Tab"
            KeyEvent.KEYCODE_PAGE_UP -> "Page Up"
            KeyEvent.KEYCODE_PAGE_DOWN -> "Page Down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "Left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
            KeyEvent.KEYCODE_DPAD_UP -> "Up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
            KeyEvent.KEYCODE_EQUALS -> "="
            KeyEvent.KEYCODE_MINUS -> "-"
            KeyEvent.KEYCODE_LEFT_BRACKET -> "["
            KeyEvent.KEYCODE_RIGHT_BRACKET -> "]"
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> ('A' + (key - KeyEvent.KEYCODE_A)).toString()
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> (key - KeyEvent.KEYCODE_0).toString()
            else -> KeyEvent.keyCodeToString(key).removePrefix("KEYCODE_")
        }

        private const val TABS_BY_NUMBER = 8

        private class Entry(val key: Int, val shift: Boolean, val shortcut: Shortcut, val label: Int)

        private val BY_KEY = listOf(
            Entry(KeyEvent.KEYCODE_T, true, NewTab, R.string.new_tab),
            Entry(KeyEvent.KEYCODE_W, true, Close, R.string.shortcut_close),
            Entry(KeyEvent.KEYCODE_TAB, false, NextTab, R.string.shortcut_next_tab),
            Entry(KeyEvent.KEYCODE_TAB, true, PreviousTab, R.string.shortcut_previous_tab),
            Entry(KeyEvent.KEYCODE_PAGE_DOWN, false, NextTab, R.string.shortcut_next_tab),
            Entry(KeyEvent.KEYCODE_PAGE_UP, false, PreviousTab, R.string.shortcut_previous_tab),
            Entry(KeyEvent.KEYCODE_PAGE_UP, true, MoveTabLeft, R.string.move_tab_left),
            Entry(KeyEvent.KEYCODE_PAGE_DOWN, true, MoveTabRight, R.string.move_tab_right),
            Entry(KeyEvent.KEYCODE_D, true, SplitDown, R.string.split_down),
            Entry(KeyEvent.KEYCODE_E, true, SplitRight, R.string.split_right),
            Entry(KeyEvent.KEYCODE_Z, true, Zoom, R.string.zoom_pane),
            Entry(KeyEvent.KEYCODE_LEFT_BRACKET, true, SwapPane(next = false), R.string.swap_pane_previous),
            Entry(KeyEvent.KEYCODE_RIGHT_BRACKET, true, SwapPane(next = true), R.string.swap_pane_next),
            Entry(KeyEvent.KEYCODE_DPAD_LEFT, true, FocusPane(Direction.Left), R.string.shortcut_pane_left),
            Entry(KeyEvent.KEYCODE_DPAD_RIGHT, true, FocusPane(Direction.Right), R.string.shortcut_pane_right),
            Entry(KeyEvent.KEYCODE_DPAD_UP, true, FocusPane(Direction.Up), R.string.shortcut_pane_up),
            Entry(KeyEvent.KEYCODE_DPAD_DOWN, true, FocusPane(Direction.Down), R.string.shortcut_pane_down),
            Entry(KeyEvent.KEYCODE_C, true, Copy, R.string.shortcut_copy),
            Entry(KeyEvent.KEYCODE_V, true, Paste, R.string.paste),
            Entry(KeyEvent.KEYCODE_F, true, Find, R.string.find),
            Entry(KeyEvent.KEYCODE_EQUALS, false, Larger, R.string.shortcut_larger),
            Entry(KeyEvent.KEYCODE_MINUS, false, Smaller, R.string.shortcut_smaller),
            Entry(KeyEvent.KEYCODE_0, false, DefaultSize, R.string.shortcut_default_size),
            Entry(KeyEvent.KEYCODE_H, true, Hosts, R.string.shortcut_hosts)
        )
    }
}
