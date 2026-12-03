package com.bekti.bektty.terminal

import android.view.KeyEvent
import com.termux.terminal.KeyHandler

/**
 * Keys and text to send one after another, written as Moshi and tmux write them: steps separated
 * by commas, such as `C-b, c` or `text:/compact, Enter`.
 *
 * A step is one of these:
 * - A key, optionally after modifiers: `C-` (Ctrl), `M-` (Alt), `S-` (Shift). Keys are single
 *   characters or names such as `Esc`, `Tab`, `Enter`, `Space`, `Up`, `PgUp`, or `F5`.
 * - `text:` and text to type as it is. Write `\,` for a comma in it.
 */
class KeySequence private constructor(val steps: List<Step>) {
    sealed interface Step {
        /** A named key, sent the way the program in the pane expects it. */
        data class Key(val keyCode: Int, val modifiers: Int) : Step

        /** A character typed with modifiers. */
        data class Char(val codePoint: Int, val modifiers: Int) : Step

        data class Text(val text: String) : Step
    }

    /** Thrown for a sequence that doesn't parse: nothing in it, `text:` with nothing after, or an unknown [key]. */
    class Invalid(val reason: Reason, val key: String = "") : IllegalArgumentException("$reason $key") {
        enum class Reason { Empty, EmptyText, UnknownKey }
    }

    companion object {
        /** Parses [sequence]. Throws [Invalid] when a step isn't a key or text. */
        fun parse(sequence: String): KeySequence {
            val steps = split(sequence).map(::step)
            if (steps.isEmpty()) throw Invalid(Invalid.Reason.Empty)
            return KeySequence(steps)
        }

        fun parseOrNull(sequence: String): KeySequence? = try {
            parse(sequence)
        } catch (_: Invalid) {
            null
        }

        // Commas separate steps, except after a backslash.
        private fun split(sequence: String): List<String> {
            val parts = mutableListOf<String>()
            val part = StringBuilder()
            var i = 0
            while (i < sequence.length) {
                val c = sequence[i]
                when {
                    c == '\\' && i + 1 < sequence.length && sequence[i + 1] == ',' -> {
                        part.append(',')
                        i++
                    }

                    c == ',' -> {
                        parts += part.toString()
                        part.clear()
                    }

                    else -> part.append(c)
                }
                i++
            }
            parts += part.toString()
            return parts.map {
                if (it.trimStart().startsWith(TEXT)) it.trimStart() else it.trim()
            }.filter { it.isNotEmpty() }
        }

        private fun step(token: String): Step {
            if (token.startsWith(TEXT)) {
                val text = token.removePrefix(TEXT)
                if (text.isEmpty()) throw Invalid(Invalid.Reason.EmptyText)
                return Step.Text(text)
            }
            var rest = token
            var modifiers = 0
            while (true) {
                val prefix = PREFIXES.entries.firstOrNull { (name, _) ->
                    rest.length > name.length && rest.startsWith(name, ignoreCase = true)
                } ?: break
                modifiers = modifiers or prefix.value
                rest = rest.substring(prefix.key.length)
            }
            NAMED[rest.lowercase()]?.let { return Step.Key(it, modifiers) }
            if (rest.codePointCount(0, rest.length) == 1) {
                var codePoint = rest.codePointAt(0)
                if (modifiers and KeyHandler.KEYMOD_SHIFT != 0) {
                    codePoint = Character.toUpperCase(codePoint)
                    modifiers = modifiers and KeyHandler.KEYMOD_SHIFT.inv()
                }
                return Step.Char(codePoint, modifiers)
            }
            throw Invalid(Invalid.Reason.UnknownKey, token)
        }

        private const val TEXT = "text:"

        private val PREFIXES = linkedMapOf(
            "C-" to KeyHandler.KEYMOD_CTRL,
            "Ctrl+" to KeyHandler.KEYMOD_CTRL,
            "M-" to KeyHandler.KEYMOD_ALT,
            "Alt+" to KeyHandler.KEYMOD_ALT,
            "Opt+" to KeyHandler.KEYMOD_ALT,
            "S-" to KeyHandler.KEYMOD_SHIFT,
            "Shift+" to KeyHandler.KEYMOD_SHIFT
        )

        private val NAMED: Map<String, Int> = buildMap {
            put("esc", KeyEvent.KEYCODE_ESCAPE)
            put("escape", KeyEvent.KEYCODE_ESCAPE)
            put("tab", KeyEvent.KEYCODE_TAB)
            put("enter", KeyEvent.KEYCODE_ENTER)
            put("return", KeyEvent.KEYCODE_ENTER)
            put("space", KeyEvent.KEYCODE_SPACE)
            put("backspace", KeyEvent.KEYCODE_DEL)
            put("bs", KeyEvent.KEYCODE_DEL)
            put("delete", KeyEvent.KEYCODE_FORWARD_DEL)
            put("del", KeyEvent.KEYCODE_FORWARD_DEL)
            put("insert", KeyEvent.KEYCODE_INSERT)
            put("up", KeyEvent.KEYCODE_DPAD_UP)
            put("down", KeyEvent.KEYCODE_DPAD_DOWN)
            put("left", KeyEvent.KEYCODE_DPAD_LEFT)
            put("right", KeyEvent.KEYCODE_DPAD_RIGHT)
            put("home", KeyEvent.KEYCODE_MOVE_HOME)
            put("end", KeyEvent.KEYCODE_MOVE_END)
            put("pgup", KeyEvent.KEYCODE_PAGE_UP)
            put("pageup", KeyEvent.KEYCODE_PAGE_UP)
            put("pgdn", KeyEvent.KEYCODE_PAGE_DOWN)
            put("pagedown", KeyEvent.KEYCODE_PAGE_DOWN)
            for (n in 1..12) put("f$n", KeyEvent.KEYCODE_F1 + n - 1)
        }
    }
}
