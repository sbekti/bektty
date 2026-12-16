package com.bekti.bektty.terminal

import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputContentInfo
import kotlinx.coroutines.delay

/**
 * Turns keyboard input into what the [focused] pane receives: keys from a hardware keyboard, text
 * from a touch keyboard, and keys from the extra keys row. The sticky [modifiers] apply to the next one.
 */
class TerminalInput(private val focused: () -> TerminalPane?) {
    /** Ctrl and Alt from the extra keys row. */
    var modifiers = StickyModifiers()

    /**
     * Called when the touch keyboard inserts an image, such as one from its clipboard.
     * Call done once the image is read, to give back the permission to read it.
     */
    var onImage: ((Uri, done: () -> Unit) -> Unit)? = null

    private var connection: Connection? = null
    private var deadKey = 0

    // Keys whose press went to a program with the Kitty keyboard protocol on, and its pane, which then hears
    // them let go.
    private val pressed = mutableMapOf<Int, TerminalPane>()

    /** Character-based input: no suggestions or composing, so each key reaches the terminal at once. */
    fun connect(view: View, outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        outAttrs.contentMimeTypes = arrayOf(IMAGES)
        return Connection(view).also { connection = it }
    }

    /** Handles a key from a hardware keyboard. Returns false for keys the terminal doesn't take. */
    fun keyDown(keyCode: Int, event: KeyEvent): Boolean {
        val pane = focused() ?: return false
        connection?.flush()
        val sticky = modifiers.flags
        val mods = sticky or mods(event)
        if (pane.terminal.kittyKeyboard) {
            if (event.isMetaPressed) return false
            val char = charOf(event)
            if (char == DEAD_KEY) return true
            val action = if (event.repeatCount > 0) Ghostty.REPEAT else Ghostty.PRESS
            val text = char.takeIf { it != 0 }?.let { String(Character.toChars(it)) }
            if (!pane.kittyKey(keyCode, mods or locks(event), action, text, event.getUnicodeChar(0))) return false
            pressed[keyCode] = pane
            if (sticky != 0) modifiers.used()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_ENTER && mods == Ghostty.Mods.SHIFT) {
            // Shift+Enter adds a line in Claude Code, Codex, and other prompts that read Alt+Enter.
            pane.type("\u001b\r")
            return true
        }
        if (pane.key(keyCode, mods)) {
            if (sticky != 0) modifiers.used()
            return true
        }
        val char = charOf(event)
        if (char == DEAD_KEY) return true
        if (char == 0 || event.isMetaPressed) return false
        if (sticky != 0) modifiers.used()
        pane.type(typed(char, mods))
        return true
    }

    /** Handles a key let go on a hardware keyboard, which only the Kitty keyboard protocol reports. */
    fun keyUp(keyCode: Int, event: KeyEvent): Boolean {
        val pane = pressed.remove(keyCode) ?: return false
        return pane.kittyKey(keyCode, mods(event) or locks(event), Ghostty.RELEASE, null, event.getUnicodeChar(0))
    }

    /** The Ctrl, Alt, and Shift keys held for [event], as [Ghostty.Mods] flags. */
    private fun mods(event: KeyEvent) = (if (event.isCtrlPressed) Ghostty.Mods.CTRL else 0) or
        (if (event.isAltPressed) Ghostty.Mods.ALT else 0) or
        (if (event.isShiftPressed) Ghostty.Mods.SHIFT else 0)

    // The lock keys that are on, which only the Kitty keyboard protocol reports.
    private fun locks(event: KeyEvent) = (if (event.isCapsLockOn) Ghostty.Mods.CAPS_LOCK else 0) or
        (if (event.isNumLockOn) Ghostty.Mods.NUM_LOCK else 0)

    /**
     * The character [event] types without Ctrl, Alt, or Meta, accented by a dead key pressed before it.
     * 0 when it types none, and [DEAD_KEY] for a dead key, which waits for the next key.
     */
    private fun charOf(event: KeyEvent): Int {
        val char = event.getUnicodeChar(
            event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        )
        if (char and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadKey = char and KeyCharacterMap.COMBINING_ACCENT_MASK
            return DEAD_KEY
        }
        if (char == 0 || deadKey == 0) return char
        return (KeyCharacterMap.getDeadChar(deadKey, char).takeIf { it != 0 } ?: char).also { deadKey = 0 }
    }

    /**
     * Sends [sequence] from the extra keys or a shortcut, with the sticky modifiers on its first
     * step. Steps are spaced out, so a program reads Esc, Esc as two presses rather than one Alt+Esc.
     */
    suspend fun play(sequence: KeySequence) {
        sequence.steps.forEachIndexed { index, step ->
            if (index > 0) delay(STEP_DELAY_MS)
            send(step)
        }
    }

    private fun send(step: KeySequence.Step) {
        val pane = focused() ?: return
        connection?.flush()
        when (step) {
            is KeySequence.Step.Text -> typeText(pane, step.text)

            is KeySequence.Step.Char -> {
                val mods = modifiers.flags or step.modifiers
                modifiers.used()
                pane.type(typed(step.codePoint, mods))
            }

            is KeySequence.Step.Key -> {
                val mods = modifiers.flags or step.modifiers
                modifiers.used()
                if (!pane.key(step.keyCode, mods)) {
                    // Keys such as Space type a character.
                    val char = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).get(step.keyCode, 0)
                    if (char != 0) pane.type(typed(char, mods))
                }
            }
        }
    }

    /** Types [text], with the sticky modifiers on its first character. */
    private fun typeText(pane: TerminalPane, text: String) {
        val sticky = modifiers.flags
        if (sticky == 0) {
            pane.type(text)
            return
        }
        modifiers.used()
        val first = text.codePointAt(0)
        pane.type(typed(first, sticky) + text.substring(Character.charCount(first)))
    }

    /** A touch keyboard's connection. Text it is still composing reaches the terminal before later keys. */
    private inner class Connection(view: View) : BaseInputConnection(view, true) {
        override fun commitContent(info: InputContentInfo, flags: Int, opts: Bundle?): Boolean {
            val handle = onImage ?: return false
            if (!info.description.hasMimeType(IMAGES)) return false
            if (flags and InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION != 0) {
                try {
                    info.requestPermission()
                } catch (_: SecurityException) {
                    return false
                }
            }
            handle(info.contentUri) { info.releasePermission() }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            super.commitText(text, newCursorPosition)
            flush()
            return true
        }

        override fun finishComposingText(): Boolean {
            super.finishComposingText()
            flush()
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (editable.isNullOrEmpty()) {
                repeat(beforeLength.coerceIn(0, MAX_DELETE)) { focused()?.type(byteArrayOf(DELETE)) }
                return true
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }

        fun flush() {
            val pending: Editable = editable ?: return
            if (pending.isEmpty()) return
            val text = pending.toString().replace('\n', '\r')
            pending.clear()
            focused()?.let { typeText(it, text) }
        }
    }

    private companion object {
        const val STEP_DELAY_MS = 30L
        const val MAX_DELETE = 128
        const val DELETE: Byte = 0x7f
        const val DEAD_KEY = -1
    }
}

/** [char] typed with [Ghostty.Mods] [modifiers]: Ctrl makes a control character, and Alt adds Escape first. */
internal fun typed(char: Int, modifiers: Int): String {
    var code = char
    if (modifiers and Ghostty.Mods.CTRL != 0) {
        code = when (char) {
            in CONTROL_RANGE -> char and CONTROL_MASK
            ' '.code -> 0
            else -> char
        }
    }
    val alt = if (modifiers and Ghostty.Mods.ALT != 0) "\u001b" else ""
    return alt + String(Character.toChars(code))
}

private val CONTROL_RANGE = 64..127
private const val CONTROL_MASK = 31
private const val IMAGES = "image/*"
