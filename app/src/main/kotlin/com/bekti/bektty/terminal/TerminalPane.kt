package com.bekti.bektty.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput

/**
 * One terminal: the emulator that holds its screen and history, and where its input goes.
 * Lives as long as its pane, across screen rotation and window resizing.
 */
class TerminalPane(val id: String, columns: Int, rows: Int, private val send: (ByteArray) -> Unit) {
    /** The title the remote program set, if any. */
    var title by mutableStateOf<String?>(null)
        private set

    /** How many rows the view is scrolled back into history. 0 shows the live screen. */
    var scrollback = 0
        private set

    /** Called after the screen changes, to redraw. */
    var onChange: (() -> Unit)? = null

    /** Called after the grid size changes, to tell the server. */
    var onResize: ((columns: Int, rows: Int) -> Unit)? = null

    private val output = object : TerminalOutput() {
        // Replies the emulator generates, such as cursor position reports.
        override fun write(data: ByteArray, offset: Int, count: Int) = send(data.copyOfRange(offset, offset + count))

        override fun titleChanged(oldTitle: String?, newTitle: String?) {
            title = newTitle?.filterNot(Char::isISOControl)?.take(MAX_TITLE)?.ifBlank { null }
        }

        override fun onCopyTextToClipboard(text: String?) = Unit

        override fun onPasteTextFromClipboard() = Unit

        override fun onBell() = Unit

        override fun onColorsChanged() = Unit
    }

    var emulator = newEmulator(columns, rows)
        private set

    private fun newEmulator(columns: Int, rows: Int) =
        TerminalEmulator(output, columns, rows, CELL_WIDTH_PX, CELL_HEIGHT_PX, HISTORY_ROWS, null).apply {
            mColors.setTheme(TerminalTheme.FOREGROUND, TerminalTheme.BACKGROUND)
        }

    val history: Int get() = emulator.screen.activeTranscriptRows

    fun receive(bytes: ByteArray) {
        emulator.append(bytes, bytes.size)
        // Keep the same lines in view while scrolled back.
        if (scrollback > 0) scrollback = (scrollback + emulator.scrollCounter).coerceAtMost(history)
        emulator.clearScrollCounter()
        onChange?.invoke()
    }

    /** Sends what the user typed and returns to the live screen. */
    fun type(bytes: ByteArray) {
        if (scrollback != 0) {
            scrollback = 0
            onChange?.invoke()
        }
        send(bytes)
    }

    fun type(text: String) = type(text.toByteArray())

    fun scrollBy(rows: Int) {
        val next = (scrollback + rows).coerceIn(0, history)
        if (next == scrollback) return
        scrollback = next
        onChange?.invoke()
    }

    fun resize(columns: Int, rows: Int) {
        if (columns == emulator.mColumns && rows == emulator.mRows) return
        emulator.resize(columns.coerceAtLeast(MIN_SIZE), rows.coerceAtLeast(MIN_SIZE), CELL_WIDTH_PX, CELL_HEIGHT_PX)
        scrollback = scrollback.coerceAtMost(history)
        onResize?.invoke(emulator.mColumns, emulator.mRows)
        onChange?.invoke()
    }

    /** Starts over with an empty screen and history, for tmux to load the pane's current content. */
    fun reset(columns: Int, rows: Int) {
        emulator = newEmulator(columns.coerceAtLeast(MIN_SIZE), rows.coerceAtLeast(MIN_SIZE))
        scrollback = 0
        onChange?.invoke()
    }

    private companion object {
        const val HISTORY_ROWS = 10_000
        const val MAX_TITLE = 100
        const val MIN_SIZE = 2

        // Reported to programs that ask for the cell size in pixels. Few do.
        const val CELL_WIDTH_PX = 8
        const val CELL_HEIGHT_PX = 16
    }
}
