package com.bekti.bektty.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One terminal: the emulator that holds its screen and history, and where its input goes.
 * Lives as long as its pane, across screen rotation and window resizing.
 * [paste] sends pasted text, when the server should bracket it rather than this emulator.
 */
class TerminalPane(
    val id: String,
    columns: Int,
    rows: Int,
    private var paste: ((String) -> Unit)? = null,
    /** Milliseconds on a clock that only moves forward. */
    private val clock: () -> Long = { System.nanoTime().nanoseconds.inWholeMilliseconds },
    private var send: (ByteArray) -> Unit
) {
    /** The title the remote program set, if any. */
    var title by mutableStateOf<String?>(null)
        private set

    /** How many rows the view is scrolled back into history. 0 shows the live screen. */
    var scrollback = 0
        private set

    /** The selected text, which moves with it as new lines arrive. */
    var selection: Selection? = null
        private set

    /** A view that shows this pane. */
    interface Viewer {
        /** The screen changed, so redraw. */
        fun changed()

        /** The remote program copied text, with OSC 52. */
        fun copy(text: String)

        /** The remote program rang the bell. */
        fun bell()
    }

    // The views showing this pane, oldest first. Two can show it at once, as while switching screens:
    // each redraws, and each stops watching only for itself. The newest copies and rings.
    private val viewers = mutableListOf<Viewer>()

    fun attach(viewer: Viewer) {
        if (viewer !in viewers) viewers += viewer
    }

    fun detach(viewer: Viewer) {
        viewers -= viewer
    }

    /** The remote side copied [text]. Only a pane on screen passes it on, to the clipboard. */
    fun copied(text: String) {
        viewers.lastOrNull()?.copy(text)
    }

    private fun changed() = viewers.forEach(Viewer::changed)

    /** Called when the remote program prints, for activity on tabs in the background. */
    var onOutput: (() -> Unit)? = null

    /** Called when the remote program wants attention: a notification it sent, or the bell. */
    var onAlert: ((Alert) -> Unit)? = null

    /** The colors this terminal starts from. Programs may change some of them. */
    var scheme: TerminalScheme = TerminalScheme.DEFAULT
        private set

    /** The user's cursor style, one of TerminalEmulator's TERMINAL_CURSOR_STYLE values. Programs may change it. */
    var cursorStyle = TerminalEmulator.DEFAULT_TERMINAL_CURSOR_STYLE
        private set

    /** Called after the grid size changes, to tell the server. */
    var onResize: ((columns: Int, rows: Int) -> Unit)? = null

    private val output = object : TerminalOutput() {
        // Replies the emulator generates, such as cursor position reports.
        override fun write(data: ByteArray, offset: Int, count: Int) = deliver(data.copyOfRange(offset, offset + count))

        override fun titleChanged(oldTitle: String?, newTitle: String?) {
            title = newTitle?.filterNot(Char::isISOControl)?.take(MAX_TITLE)?.ifBlank { null }
        }

        override fun onCopyTextToClipboard(text: String?) {
            if (!text.isNullOrEmpty()) copied(text)
        }

        override fun onPasteTextFromClipboard() = Unit

        override fun onBell() {
            viewers.lastOrNull()?.bell()
            onAlert?.invoke(Alert.Bell)
        }

        override fun onNotification(title: String?, body: String?) {
            fun clean(text: String?) = text?.filterNot(Char::isISOControl)?.take(MAX_ALERT)?.ifBlank { null }
            onAlert?.invoke(Alert.Notification(clean(title), clean(body)))
        }

        override fun onColorsChanged() = Unit
    }

    var emulator = newEmulator(columns, rows)
        private set

    private fun newEmulator(columns: Int, rows: Int) =
        TerminalEmulator(output, columns, rows, CELL_WIDTH_PX, CELL_HEIGHT_PX, HISTORY_ROWS, null).apply {
            mColors.setTheme(scheme.ansi, scheme.foreground, scheme.background, scheme.cursor)
            setDefaultCursorStyle(this@TerminalPane.cursorStyle)
        }

    val history: Int get() = emulator.screen.activeTranscriptRows

    /** Shows what the remote program printed. */
    fun receive(bytes: ByteArray) {
        append(bytes)
        onOutput?.invoke()
    }

    // When the program began the frame it is drawing with synchronized output, if it is drawing one.
    private var synchronizedSince: Long? = null

    /**
     * How many milliseconds to hold back drawing this pane, while the program draws a frame with
     * synchronized output (DEC mode 2026), so the frame shows whole. A program that doesn't end its
     * frame in [SYNCHRONIZED_OUTPUT_MS] is drawn anyway, as other terminals do.
     */
    fun drawDelay(): Long {
        val since = synchronizedSince ?: return 0
        return (since + SYNCHRONIZED_OUTPUT_MS - clock()).coerceAtLeast(0)
    }

    private fun append(bytes: ByteArray) {
        emulator.append(bytes, bytes.size)
        synchronizedSince = if (emulator.isSynchronizedOutput) synchronizedSince ?: clock() else null
        // Keep the same lines in view while scrolled back.
        val scrolled = emulator.scrollCounter
        if (scrollback > 0) scrollback = (scrollback + scrolled).coerceAtMost(history)
        selection = selection?.shifted(scrolled)?.takeIf { it.start.row >= -history }
        emulator.clearScrollCounter()
        changed()
    }

    /** Sends what the user typed and returns to the live screen. */
    fun type(bytes: ByteArray) {
        toLive()
        deliver(bytes)
    }

    private fun toLive() {
        if (scrollback == 0 && selection == null) return
        scrollback = 0
        selection = null
        changed()
    }

    fun type(text: String) = type(text.toByteArray())

    /**
     * Sends key [keyCode] with [modifiers], KeyHandler's KEYMOD flags, as the program expects it.
     * Returns false for keys that type characters.
     */
    // What the pane sends during batched(), sent there as one write.
    private var batch: ByteArrayOutputStream? = null

    private fun deliver(bytes: ByteArray) {
        batch?.write(bytes) ?: send(bytes)
    }

    /** Runs [block] and sends what it sends as one write, as several wheel steps go to tmux as one command. */
    fun batched(block: () -> Unit) {
        val bytes = ByteArrayOutputStream()
        batch = bytes
        try {
            block()
        } finally {
            batch = null
        }
        if (bytes.size() > 0) send(bytes.toByteArray())
    }

    fun key(keyCode: Int, modifiers: Int): Boolean {
        val code = KeyHandler.getCode(
            keyCode,
            modifiers,
            emulator.isCursorKeysApplicationMode,
            emulator.isKeypadApplicationMode
        ) ?: return false
        type(code)
        return true
    }

    /** Pastes [text], bracketed when the program asked for that, so a shell doesn't run it line by line. */
    fun paste(text: String) {
        toLive()
        // The emulator writes bracketed paste's start, the text, and its end separately.
        paste?.invoke(text) ?: batched { emulator.paste(text) }
    }

    /** What find looks for, which the view highlights wherever it appears. */
    var findQuery: String? = null
        set(value) {
            if (value == field) return
            field = value
            changed()
        }

    fun select(selection: Selection?) {
        if (selection == this.selection) return
        this.selection = selection
        changed()
    }

    /** Tells the program whether the user is looking at this pane, if it asked to know. */
    fun focus(focused: Boolean) = emulator.sendFocusEvent(focused)

    fun applyCursorStyle(style: Int) {
        if (style == cursorStyle) return
        cursorStyle = style
        emulator.setDefaultCursorStyle(style)
        changed()
    }

    fun applyScheme(scheme: TerminalScheme) {
        if (scheme === this.scheme) return
        this.scheme = scheme
        emulator.mColors.setTheme(scheme.ansi, scheme.foreground, scheme.background, scheme.cursor)
        changed()
    }

    /** Scrolls so that [row] is in view, near the middle. */
    fun reveal(row: Int) {
        if (row >= -scrollback && row < -scrollback + emulator.mRows) return
        scrollback = (emulator.mRows / 2 - row).coerceIn(0, history)
        changed()
    }

    fun scrollBy(rows: Int) {
        val next = (scrollback + rows).coerceIn(0, history)
        if (next == scrollback) return
        scrollback = next
        changed()
    }

    fun resize(columns: Int, rows: Int) {
        if (columns == emulator.mColumns && rows == emulator.mRows) return
        emulator.resize(columns.coerceAtLeast(MIN_SIZE), rows.coerceAtLeast(MIN_SIZE), CELL_WIDTH_PX, CELL_HEIGHT_PX)
        scrollback = scrollback.coerceAtMost(history)
        // Lines rewrap, so the cells no longer hold the selected text.
        selection = null
        onResize?.invoke(emulator.mColumns, emulator.mRows)
        changed()
    }

    /** Draws [content] over the screen, keeping the history, as tmux sends a pane's screen. Not new output. */
    fun repaint(content: ByteArray) = append(content)

    /**
     * Starts over with [content] as the screen and history, as tmux sends a pane's current content.
     * Unlike [receive], this isn't new output.
     */
    fun restore(content: ByteArray) {
        val kept = scrollback
        emulator = newEmulator(emulator.mColumns, emulator.mRows)
        scrollback = 0
        selection = null
        append(content)
        // Back in history, the view stays as far from the newest line as it was, as far as the new history goes.
        if (kept > 0) {
            scrollback = kept.coerceAtMost(history)
            changed()
        }
    }

    /** Sends input and pastes through [send] and [paste] from now on, as a new connection does after reconnecting. */
    internal fun rebind(paste: ((String) -> Unit)?, send: (ByteArray) -> Unit) {
        this.paste = paste
        this.send = send
    }

    private companion object {
        const val HISTORY_ROWS = 10_000
        const val SYNCHRONIZED_OUTPUT_MS = 150L
        const val MAX_TITLE = 100
        const val MAX_ALERT = 300
        const val MIN_SIZE = 2

        // Reported to programs that ask for the cell size in pixels. Few do.
        const val CELL_WIDTH_PX = 8
        const val CELL_HEIGHT_PX = 16
    }
}

/** Something a program wants the user to notice. */
sealed interface Alert {
    /** A notification sent with OSC 9 or OSC 777, as Codex and Claude Code can send. */
    data class Notification(val title: String?, val body: String?) : Alert

    data object Bell : Alert
}
