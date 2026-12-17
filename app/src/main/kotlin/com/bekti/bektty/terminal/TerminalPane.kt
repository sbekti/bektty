package com.bekti.bektty.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.bekti.bektty.data.Settings
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * One terminal: the [terminal] that holds its screen and history, and where its input goes.
 * Lives as long as its pane, across screen rotation and window resizing, until [close].
 * [paste] sends pasted text, when the server should bracket it rather than this terminal. Unless
 * [answersQueries], the program's queries, such as for the cursor position, get no answer from here:
 * a server that runs its own terminal for the program, as tmux and Rex do, answers them itself.
 */
class TerminalPane(
    val id: String,
    columns: Int,
    rows: Int,
    private var paste: ((String) -> Unit)? = null,
    private val answersQueries: Boolean = true,
    /** Milliseconds on a clock that only moves forward. */
    private val clock: () -> Long = { System.nanoTime().nanoseconds.inWholeMilliseconds },
    private var send: (ByteArray) -> Unit
) {
    /** The title the remote program set, if any. */
    var title by mutableStateOf<String?>(null)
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

    /** Goes up whenever the pane looks different, as when output arrives or the selection moves. */
    var version = 0L
        private set

    private fun changed() {
        version++
        viewers.forEach(Viewer::changed)
    }

    /** Called when the remote program prints, for activity on tabs in the background. */
    var onOutput: (() -> Unit)? = null

    internal var compressionScope: CoroutineScope? = null
    private var compression: Job? = null
    private var activity = 0L

    /** Called when the remote program wants attention: a notification it sent, or the bell. */
    var onAlert: ((Alert) -> Unit)? = null

    /** The colors this terminal starts from. Programs may change some of them. */
    var scheme: TerminalScheme = TerminalScheme.DEFAULT
        private set

    /** The user's cursor shape. Programs may change it. */
    var cursor = Ghostty.Cursor.Block
        private set

    /** Called after the grid size changes, to tell the server. */
    var onResize: ((columns: Int, rows: Int) -> Unit)? = null

    private val events = object : Ghostty.Events {
        // Answers to the program's queries, such as cursor position reports.
        override fun reply(bytes: ByteArray) {
            if (answersQueries) deliver(bytes)
        }

        override fun bell() {
            viewers.lastOrNull()?.bell()
            onAlert?.invoke(Alert.Bell)
        }

        override fun title(title: String) {
            this@TerminalPane.title = title.filterNot(Char::isISOControl).take(MAX_TITLE).ifBlank { null }
        }

        override fun copy(text: String) {
            if (text.isNotEmpty()) copied(text)
        }

        override fun notify(title: String, body: String) {
            fun clean(text: String) = text.filterNot(Char::isISOControl).take(MAX_ALERT).ifBlank { null }
            onAlert?.invoke(Alert.Notification(clean(title), clean(body)))
        }

        override fun hold(held: Boolean) {
            synchronizedSince = if (held) clock() else null
        }
    }

    /** How many rows of history the terminal keeps. */
    var historyLimit = Settings.DEFAULT_SCROLLBACK_LINES
        private set

    var terminal = newTerminal(columns, rows)
        private set

    private fun newTerminal(columns: Int, rows: Int) = Ghostty.create(columns, rows, historyLimit, events).configured()

    private fun Ghostty.configured() = apply {
        setColors(scheme.foreground, scheme.background, scheme.cursor, scheme.ansi)
        setDefaultCursor(cursor)
    }

    /** How many rows the view is scrolled back into history. 0 shows the live screen. */
    val scrollback: Int get() = terminal.scrollback

    val history: Int get() = terminal.history

    /** Shows what the remote program printed. */
    fun receive(bytes: ByteArray) {
        append(ignoreScreenTitles(bytes))
        onOutput?.invoke()
    }

    // Whether the last byte received was ESC, which may start a screen title in the next bytes.
    private var afterEscape = false

    /**
     * Shells inside tmux name their window with screen's title string, ESC k title ESC \, which tmux
     * control mode passes on. It becomes an APC string, ESC _, which terminals ignore.
     */
    private fun ignoreScreenTitles(bytes: ByteArray): ByteArray {
        var out = bytes
        for (i in bytes.indices) {
            if (bytes[i] == SCREEN_TITLE && (if (i == 0) afterEscape else bytes[i - 1] == ESC)) {
                if (out === bytes) out = bytes.copyOf()
                out[i] = APC
            }
        }
        afterEscape = bytes.lastOrNull() == ESC
        return out
    }

    // When the program began the frame it is drawing with synchronized output, if it is drawing one.
    private var synchronizedSince: Long? = null

    /**
     * How many more milliseconds this pane shows the last frame the program finished, while it draws
     * the next with synchronized output (DEC mode 2026), so frames show whole. A program that doesn't
     * end its frame in [SYNCHRONIZED_OUTPUT_MS] is drawn as it is, as other terminals do.
     */
    fun drawDelay(): Long {
        val since = synchronizedSince ?: return 0
        return (since + SYNCHRONIZED_OUTPUT_MS - clock()).coerceAtLeast(0)
    }

    /** The screen to draw now: see [drawDelay]. */
    fun frame(): Ghostty.Frame = terminal.frame(live = drawDelay() == 0L)

    private fun append(bytes: ByteArray) {
        // The terminal keeps the same lines in view while scrolled back. The selection moves with its text.
        val scrolled = terminal.write(bytes)
        compressWhenIdle()
        selection = selection?.shifted(scrolled)?.takeIf { it.start.row >= -history }
        changed()
    }

    // Ghostty is confined to the pane's thread. Yield between pages and pause again if output resumes.
    private fun compressWhenIdle() {
        val scope = compressionScope ?: return
        activity++
        if (compression?.isActive == true || terminal.closed) return
        compression = scope.launch {
            while (true) {
                val before = activity
                delay(COMPRESS_IDLE_MS)
                while (activity == before) {
                    if (!terminal.compress()) return@launch
                    yield()
                }
            }
        }
    }

    /** Sends what the user typed and returns to the live screen. */
    fun type(bytes: ByteArray) {
        toLive()
        deliver(bytes)
    }

    fun type(text: String) = type(text.toByteArray())

    private fun toLive() {
        if (scrollback == 0 && selection == null) return
        terminal.scrollBack(0)
        selection = null
        changed()
    }

    // What the pane sends during batched(), sent there as one write.
    private var batch: ByteArrayOutputStream? = null

    private fun deliver(bytes: ByteArray) {
        if (bytes.isEmpty()) return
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

    /**
     * Sends the Android key [keyCode] with [mods], [Ghostty.Mods] flags, as the program expects it.
     * Returns false for keys that type characters, which [type] sends.
     */
    fun key(keyCode: Int, mods: Int): Boolean {
        val key = namedKey(keyCode) ?: return false
        val bytes = terminal.key(key, mods)
        if (bytes.isEmpty()) return false
        type(bytes)
        return true
    }

    /**
     * Sends the Android key [keyCode] as the Kitty keyboard protocol reports it, for a program that
     * turned the protocol on: [action] as in [Ghostty.key], [text] what the key types without Ctrl or
     * Alt, and [unshifted] the character it types without Shift. Returns false when it sends nothing.
     */
    fun kittyKey(keyCode: Int, mods: Int, action: Int, text: String?, unshifted: Int): Boolean {
        val key = physicalKey(keyCode) ?: UNIDENTIFIED_KEY.takeIf { text != null } ?: return false
        val bytes = terminal.key(key, mods, action, text, unshifted)
        if (bytes.isEmpty()) return false
        // Letting go of a key isn't typing, so the view stays where it is.
        if (action == Ghostty.RELEASE) deliver(bytes) else type(bytes)
        return true
    }

    /**
     * Sends a mouse event at [cell] to a program that tracks the mouse: [action] and [button] as in
     * [Ghostty.Mouse], [pressed] while a button is down.
     */
    fun mouse(action: Int, button: Int, cell: Cell, pressed: Boolean) =
        deliver(terminal.mouse(action, button, 0, cell, pressed))

    /** Pastes [text], bracketed when the program asked for that, so a shell doesn't run it line by line. */
    fun paste(text: String) {
        toLive()
        paste?.invoke(text) ?: deliver(terminal.paste(text))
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
    fun focus(focused: Boolean) {
        if (terminal.focusEvents) deliver(if (focused) FOCUS_IN else FOCUS_OUT)
    }

    fun applyCursor(cursor: Ghostty.Cursor) {
        if (cursor == this.cursor) return
        this.cursor = cursor
        terminal.setDefaultCursor(cursor)
        changed()
    }

    fun applyHistoryLimit(rows: Int) {
        if (rows == historyLimit) return
        historyLimit = rows
        terminal.setHistoryLimit(rows)
        selection = selection?.takeIf { it.start.row >= -history }
        changed()
    }

    fun applyScheme(scheme: TerminalScheme) {
        if (scheme === this.scheme) return
        this.scheme = scheme
        terminal.setColors(scheme.foreground, scheme.background, scheme.cursor, scheme.ansi)
        changed()
    }

    /** Scrolls so that [row] is in view, near the middle. */
    fun reveal(row: Int) {
        if (row >= -scrollback && row < -scrollback + terminal.rows) return
        terminal.scrollBack(terminal.rows / 2 - row)
        changed()
    }

    fun scrollBy(rows: Int) {
        val before = scrollback
        terminal.scrollBack(before + rows)
        if (scrollback != before) changed()
    }

    fun resize(columns: Int, rows: Int) {
        if (columns == terminal.columns && rows == terminal.rows) return
        terminal.resize(columns.coerceAtLeast(MIN_SIZE), rows.coerceAtLeast(MIN_SIZE))
        compressWhenIdle()
        // Lines rewrap, so the cells no longer hold the selected text.
        selection = null
        onResize?.invoke(terminal.columns, terminal.rows)
        changed()
    }

    /** Draws [content] over the screen, keeping the history, as tmux sends a pane's screen. Not new output. */
    fun repaint(content: ByteArray) = append(content)

    /**
     * Starts over with [content] as the screen and history, as tmux sends a pane's current content.
     * Unlike [receive], this isn't new output.
     */
    fun restore(content: ByteArray) {
        if (terminal.closed) return
        val kept = scrollback
        replace(newTerminal(terminal.columns, terminal.rows))
        append(content)
        // Back in history, the view stays as far from the newest line as it was, as far as the new history goes.
        if (kept > 0) {
            terminal.scrollBack(kept)
            changed()
        }
    }

    /**
     * Starts over from a Ghostty [snapshot] of the screen, history, and modes, as a new Rex stream opens
     * with. It is read off the main thread. Returns false when it can't be read. Throws when the caller was
     * canceled meanwhile, without showing it, as a newer screen may have taken its place.
     */
    suspend fun load(snapshot: ByteArray): Boolean {
        val caller = currentCoroutineContext().job
        // Not canceled midway, so the terminal it reads is always kept or freed.
        return withContext(NonCancellable) {
            val next = withContext(Dispatchers.Default) {
                Ghostty.decode(snapshot, snapshot.size, historyLimit, events)
            } ?: run {
                caller.ensureActive()
                return@withContext false
            }
            if (!caller.isActive || terminal.closed) {
                next.close()
                caller.ensureActive()
                return@withContext true
            }
            replace(next.configured())
            compressWhenIdle()
            events.title(next.title)
            changed()
            true
        }
    }

    private fun replace(next: Ghostty) {
        compression?.cancel()
        terminal.close()
        terminal = next
        selection = null
        afterEscape = false
        synchronizedSince = null
    }

    /** Sends input and pastes through [send] and [paste] from now on, as a new connection does after reconnecting. */
    internal fun rebind(paste: ((String) -> Unit)?, send: (ByteArray) -> Unit) {
        this.paste = paste
        this.send = send
    }

    /** Frees the terminal. The pane then shows nothing and sends nothing. */
    fun close() {
        compression?.cancel()
        terminal.close()
    }

    private companion object {
        const val COMPRESS_IDLE_MS = 5_000L
        const val SYNCHRONIZED_OUTPUT_MS = 150L
        const val MAX_TITLE = 100
        const val MAX_ALERT = 300
        const val MIN_SIZE = 2
        const val UNIDENTIFIED_KEY = 0

        const val ESC: Byte = 0x1b
        const val SCREEN_TITLE = 'k'.code.toByte()
        const val APC = '_'.code.toByte()
        val FOCUS_IN = "\u001b[I".toByteArray()
        val FOCUS_OUT = "\u001b[O".toByteArray()
    }
}

/** Something a program wants the user to notice. */
sealed interface Alert {
    /** A notification sent with OSC 9 or OSC 777, as Codex and Claude Code can send. */
    data class Notification(val title: String?, val body: String?) : Alert

    data object Bell : Alert
}
