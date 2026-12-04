package com.bekti.bektty.tmux

/**
 * A pane's terminal state as tmux reports it in [FORMAT], and the escape sequences that put an emulator
 * into that state. The fields follow iTerm2's tmux integration, named so their order doesn't matter.
 */
internal class PaneState(private val fields: Map<String, String>) {
    val alternate: Boolean get() = flag("alternate_on")
    val historySize: Int get() = number("history_size") ?: 0
    val cursorX: Int get() = number("cursor_x") ?: 0
    val cursorY: Int get() = number("cursor_y") ?: 0

    /** Where the cursor was when the alternate screen began, which leaving it restores. */
    val alternateSavedCursor: Pair<Int, Int>? get() {
        val x = number("alternate_saved_x") ?: return null
        val y = number("alternate_saved_y") ?: return null
        return x to y
    }

    /** The sequences that restore the modes, tab stops, scroll region, and cursor of a pane with [rows] rows. */
    fun restore(rows: Int): String = buildString {
        fields["pane_tabs"]?.let { tabs ->
            append(CLEAR_TABS)
            tabs.split(',').mapNotNull(String::toIntOrNull).forEach { append(moveTo(it, 0)).append(SET_TAB) }
        }
        val upper = number("scroll_region_upper") ?: 0
        val lower = number("scroll_region_lower") ?: (rows - 1)
        if (upper != 0 || lower != rows - 1) append("\u001b[${upper + 1};${lower + 1}r")
        if (flag("insert_flag")) append("\u001b[4h")
        if (fields["wrap_flag"] == "0") append("\u001b[?7l")
        if (fields["cursor_flag"] == "0") append("\u001b[?25l")
        MODES.forEach { (name, sequence) -> if (flag(name)) append(sequence) }
        append(moveTo(cursorX, cursorY))
    }

    private fun flag(name: String) = fields[name] == "1"

    // tmux reports an unset position as the largest unsigned number.
    private fun number(name: String) = fields[name]?.toLongOrNull()?.takeIf { it < Int.MAX_VALUE }?.toInt()

    companion object {
        private val NAMES = listOf(
            "alternate_on", "history_size", "cursor_x", "cursor_y", "alternate_saved_x", "alternate_saved_y",
            "scroll_region_upper", "scroll_region_lower", "pane_tabs", "cursor_flag", "insert_flag", "wrap_flag",
            "keypad_cursor_flag", "keypad_flag", "mouse_standard_flag", "mouse_button_flag", "mouse_any_flag",
            "mouse_utf8_flag", "mouse_sgr_flag"
        )

        /** The tmux format that reports the state, as name=value fields separated by tabs. */
        val FORMAT = NAMES.joinToString("\t") { "$it=#{$it}" }

        fun parse(line: String?) = PaneState(
            line.orEmpty().split('\t').mapNotNull { field ->
                field.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
            }.toMap()
        )

        fun moveTo(x: Int, y: Int) = "\u001b[${y + 1};${x + 1}H"

        private const val CLEAR_TABS = "\u001b[3g"
        private const val SET_TAB = "\u001bH"

        // Pastes go through tmux, which knows itself whether the program wants bracketed paste.
        private val MODES = listOf(
            "keypad_cursor_flag" to "\u001b[?1h",
            "keypad_flag" to "\u001b=",
            "mouse_standard_flag" to "\u001b[?1000h",
            "mouse_button_flag" to "\u001b[?1002h",
            "mouse_any_flag" to "\u001b[?1003h",
            "mouse_utf8_flag" to "\u001b[?1005h",
            "mouse_sgr_flag" to "\u001b[?1006h"
        )
    }
}
