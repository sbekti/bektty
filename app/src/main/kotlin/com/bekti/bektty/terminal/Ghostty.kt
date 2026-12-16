package com.bekti.bektty.terminal

import androidx.annotation.Keep
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * One terminal from Ghostty's terminal library, libghostty-vt: the screen and its history, and the
 * modes programs set. Rows count from the top of the screen and are negative in history, as in [Cell].
 *
 * Use one terminal on one thread, which also receives its [Events]. [close] frees it. A closed
 * terminal shows an empty screen and ignores everything, so a view that draws a pane late is safe.
 */
class Ghostty private constructor(private val events: Events) : AutoCloseable {
    /** What the program in the terminal asks for. Called during [write]. */
    interface Events {
        /** Answers to the program's queries, such as where the cursor is, which go back to it. */
        fun reply(bytes: ByteArray)

        fun bell()

        fun title(title: String)

        /** Text the program copied, with OSC 52. */
        fun copy(text: String)

        /** A notification, sent with OSC 9 or OSC 777. The title is empty when the program gave none. */
        fun notify(title: String, body: String)

        /**
         * The program began ([held]) or ended a frame it draws with synchronized output (DEC mode 2026).
         * Meanwhile [frame] can show the last frame it finished.
         */
        fun hold(held: Boolean)
    }

    /** The shapes of the cursor, in the library's order. */
    enum class Cursor { Bar, Block, Underline }

    private var handle = 0L
    private val state = IntArray(STATE_INTS)

    // Made on the first draw, and grown as frames need: the buffer the library fills, and its ints copied into
    // an array, which reads much faster cell by cell.
    private var frame: ByteBuffer? = null
    private var frameInts = IntArray(0)

    // The last row read, until the screen changes, as word and link lookups read one row cell by cell.
    private var rowCache: Pair<Int, Row>? = null

    val columns: Int get() = state[COLUMNS]
    val rows: Int get() = state[ROWS]

    /** How many rows of history are above the screen. */
    val history: Int get() = state[HISTORY]

    /** How many rows the view is scrolled back into history. 0 shows the live screen. */
    val scrollback: Int get() = state[SCROLLBACK]

    val mouseTracking: Boolean get() = mode(MODE_MOUSE)
    val alternateScreen: Boolean get() = mode(MODE_ALTERNATE)

    /** Whether the program asked to know when the terminal gains or loses focus (DEC mode 1004). */
    val focusEvents: Boolean get() = mode(MODE_FOCUS)

    /** Whether the program turned on the Kitty keyboard protocol. */
    val kittyKeyboard: Boolean get() = state[KITTY_FLAGS] != 0

    private fun mode(bit: Int) = state[MODES] and bit != 0

    private fun refresh() {
        rowCache = null
        if (handle != 0L) nativeState(handle, state)
    }

    /** Shows what the program printed. Returns how many rows that scrolled into history. */
    fun write(bytes: ByteArray, length: Int = bytes.size): Int {
        if (handle == 0L) return 0
        val scrolled = nativeWrite(handle, bytes, 0, length)
        refresh()
        return scrolled
    }

    fun resize(columns: Int, rows: Int) {
        if (handle == 0L) return
        nativeResize(handle, columns, rows)
        refresh()
    }

    /** The default colors, which programs can change: [ansi] holds the 16 ANSI colors, all 0xAARRGGBB. */
    fun setColors(foreground: Int, background: Int, cursor: Int, ansi: IntArray) {
        if (handle != 0L) nativeColors(handle, foreground, background, cursor, ansi)
    }

    /** The cursor's shape until a program sets one, and after it asks for the default again. */
    fun setDefaultCursor(cursor: Cursor) {
        if (handle != 0L) nativeCursorStyle(handle, cursor.ordinal)
    }

    /** Shows the screen scrolled back by [rows], 0 for the live screen. */
    fun scrollBack(rows: Int) {
        if (handle == 0L) return
        nativeScrollBack(handle, rows.coerceIn(0, history))
        refresh()
    }

    /**
     * The screen as shown, scrolled back or not, to draw. Unless [live], the last frame the program
     * finished, as while it draws the next with synchronized output. Valid until the next call on this
     * terminal.
     */
    fun frame(live: Boolean = true): Frame {
        if (handle == 0L) return Frame.EMPTY
        var buffer = frame ?: frameBuffer(FRAME_INTS)
        var used = nativeFrame(handle, buffer, live)
        // A frame learns how much room it needs as it goes, as for the extra code points of each cluster.
        while (used < 0) {
            val needed = maxOf(-used.toLong(), buffer.capacity() / Int.SIZE_BYTES * 2L)
            if (needed > MAX_FRAME_INTS) return Frame.EMPTY
            buffer = frameBuffer(needed.toInt())
            used = nativeFrame(handle, buffer, live = false)
        }
        frame = buffer
        if (used <= 0) return Frame.EMPTY
        if (frameInts.size < used) frameInts = IntArray(buffer.capacity() / Int.SIZE_BYTES)
        buffer.asIntBuffer().get(frameInts, 0, used)
        return Frame(frameInts)
    }

    private fun frameBuffer(ints: Int) = ByteBuffer.allocateDirect(ints * Int.SIZE_BYTES).order(ByteOrder.nativeOrder())

    /** What row [row] holds, or null when there is no such row. */
    fun row(row: Int): Row? {
        rowCache?.let { (cached, value) -> if (cached == row) return value }
        if (handle == 0L) return null
        val codepoints = IntArray(columns)
        val wrapped = nativeRow(handle, row, codepoints)
        if (wrapped < 0) return null
        return Row(codepoints, wrapped == 1).also { rowCache = row to it }
    }

    /** The OSC 8 hyperlink a program put on [cell], if any. */
    fun link(cell: Cell): String? =
        if (handle == 0L) null else nativeLink(handle, cell.column, cell.row)?.decodeToString()

    /** The text of [selection], with wrapped lines joined and spaces at line ends dropped, as Ghostty copies. */
    fun text(selection: Selection): String = if (handle == 0L) {
        ""
    } else {
        val (start, end) = selection
        nativeText(handle, start.column, start.row, end.column, end.row).decodeToString()
    }

    /** Every place [query] appears, ignoring the case of ASCII letters, from the oldest line to the newest. */
    fun find(query: String): List<Selection> {
        if (handle == 0L || query.isEmpty()) return emptyList()
        return nativeFind(handle, query.toByteArray()).toList().chunked(SELECTION_INTS).map { (c0, r0, c1, r1) ->
            Selection(Cell(c0, r0), Cell(c1, r1))
        }.sortedBy { it.start }
    }

    /**
     * What a key sends, for the program's keyboard modes: [key] is one of the library's key codes, [mods]
     * its [Mods] flags, [text] what the key types without Ctrl or Alt, if anything, and [unshifted] the
     * character it types without Shift. Empty when the key sends nothing.
     */
    fun key(key: Int, mods: Int, action: Int = PRESS, text: String? = null, unshifted: Int = 0): ByteArray =
        if (handle == 0L) ByteArray(0) else nativeKey(handle, key, mods, action, text?.toByteArray(), unshifted)

    /**
     * What a mouse event at [cell] sends to a program that tracks the mouse. [button] is 0 for none, as when
     * the mouse moves, and [pressed] says whether a button is down. Empty when it sends nothing.
     */
    fun mouse(action: Int, button: Int, mods: Int, cell: Cell, pressed: Boolean): ByteArray = if (handle == 0L) {
        ByteArray(0)
    } else {
        nativeMouse(handle, action, button, mods, cell.column, cell.row, pressed)
    }

    /** [text] as pasted: control characters made harmless, and bracketed when the program asked for that. */
    fun paste(text: String): ByteArray = if (handle == 0L) ByteArray(0) else nativePaste(handle, text.toByteArray())

    /**
     * Compresses part of the history, as much as one short step allows. True while more remains. History
     * read back later, as when scrolling, is restored transparently.
     */
    fun compress(): Boolean = handle != 0L && nativeCompress(handle)

    /** Changes whenever output or other changes give [compress] new work. */
    val activity: Long get() = if (handle == 0L) 0 else nativeActivity(handle)

    /** The physical memory the screens and history use, compressed pages at their compressed size. */
    val residentBytes: Long get() = if (handle == 0L) 0 else nativeResidentBytes(handle)

    /** Keeps up to [rows] rows of history, dropping the oldest beyond that. */
    fun setHistoryLimit(rows: Int) {
        if (handle != 0L) nativeHistoryLimit(handle, rows.toLong())
        refresh()
    }

    /** The title the program set, or an empty string. */
    val title: String get() = if (handle == 0L) "" else nativeTitle(handle).decodeToString()

    /** Whether [close] freed this terminal. */
    val closed: Boolean get() = handle == 0L

    override fun close() {
        if (handle == 0L) return
        nativeFree(handle)
        handle = 0L
        state.fill(0)
        rowCache = null
    }

    @Keep private fun onReply(bytes: ByteArray) = events.reply(bytes)

    @Keep private fun onBell() = events.bell()

    @Keep private fun onTitle(title: ByteArray) = events.title(title.decodeToString())

    @Keep private fun onCopy(text: ByteArray) = events.copy(text.decodeToString())

    @Keep private fun onNotify(title: ByteArray, body: ByteArray) =
        events.notify(title.decodeToString(), body.decodeToString())

    @Keep private fun onHold(held: Boolean) = events.hold(held)

    /** One row: the code point in each column, 0 for none, [WIDE_TAIL] for the second column of a wide character. */
    class Row(val codepoints: IntArray, val wrapped: Boolean)

    /** One frame of the screen, as [frame] copied it. Colors are 0xAARRGGBB, 0 for the default. */
    class Frame internal constructor(private val ints: IntArray) {
        val columns: Int get() = ints[0]
        val rows: Int get() = ints[1]
        val background: Int get() = ints[2]
        val foreground: Int get() = ints[3]

        /** The cursor's color, 0 when no color was set. */
        val cursorColor: Int get() = ints[4]

        /** Where the cursor is: -1 when it is hidden or scrolled out of view. */
        val cursorColumn: Int get() = ints[5]
        val cursorRow: Int get() = ints[6]
        val cursor: Cursor get() = Cursor.entries.getOrElse(ints[7]) { Cursor.Block }

        private fun at(column: Int, row: Int) = HEADER_INTS + (row * columns + column) * CELL_INTS

        fun codepoint(column: Int, row: Int): Int = ints[at(column, row)]
        fun foreground(column: Int, row: Int): Int = ints[at(column, row) + 1]
        fun background(column: Int, row: Int): Int = ints[at(column, row) + 2]
        fun underlineColor(column: Int, row: Int): Int = ints[at(column, row) + 3]

        /** The cell's [Style] flags, its underline style, and how wide it is. */
        fun attributes(column: Int, row: Int): Int = ints[at(column, row) + 4]

        /** The code points after the first of each grapheme cluster, by cell index (row * columns + column). */
        val graphemes: Map<Int, IntArray> by lazy {
            buildMap {
                var i = HEADER_INTS + columns * rows * CELL_INTS
                while (ints[i] >= 0) {
                    val count = ints[i + 1]
                    put(ints[i], IntArray(count) { ints[i + 2 + it] })
                    i += 2 + count
                }
            }
        }

        companion object {
            internal val EMPTY = Frame(IntArray(HEADER_INTS + 1).also { it[HEADER_INTS] = -1 })
        }
    }

    /** Bits of a cell's [Frame.attributes]. */
    object Style {
        const val BOLD = 1 shl 0
        const val ITALIC = 1 shl 1
        const val FAINT = 1 shl 2
        const val INVERSE = 1 shl 4
        const val INVISIBLE = 1 shl 5
        const val STRIKETHROUGH = 1 shl 6
        const val OVERLINE = 1 shl 7
        const val UNDERLINE_COLOR = 1 shl 13

        /** The cell's character has more code points, in [Frame.graphemes]. */
        const val GRAPHEMES = 1 shl 14

        /** The underline style: [UNDERLINE_NONE], or single, double, curly, dotted, or dashed. */
        fun underline(attributes: Int): Int = attributes shr 8 and 0x7

        /** How the cell holds its character: [NARROW], [WIDE], or the second column of a wide one ([WIDE_TAIL]). */
        fun width(attributes: Int): Int = attributes shr 11 and 0x3

        const val UNDERLINE_NONE = 0
        const val UNDERLINE_SINGLE = 1
        const val UNDERLINE_DOUBLE = 2
        const val UNDERLINE_CURLY = 3
        const val UNDERLINE_DOTTED = 4
        const val UNDERLINE_DASHED = 5

        const val NARROW = 0
        const val WIDE = 1
        const val WIDE_TAIL = 2
    }

    /** Modifier flags for [key] and [mouse]. */
    object Mods {
        const val SHIFT = 1 shl 0
        const val CTRL = 1 shl 1
        const val ALT = 1 shl 2
        const val CAPS_LOCK = 1 shl 4
        const val NUM_LOCK = 1 shl 5
    }

    /** Mouse actions and buttons for [mouse]. */
    object Mouse {
        const val PRESS = 0
        const val RELEASE = 1
        const val MOTION = 2

        const val LEFT = 1
        const val WHEEL_UP = 4
        const val WHEEL_DOWN = 5
    }

    private external fun nativeNew(columns: Int, rows: Int, historyLimit: Long): Long
    private external fun nativeDecode(snapshot: ByteArray, length: Int, historyLimit: Long): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeCompress(handle: Long): Boolean
    private external fun nativeActivity(handle: Long): Long
    private external fun nativeResidentBytes(handle: Long): Long
    private external fun nativeWrite(handle: Long, data: ByteArray, offset: Int, length: Int): Int
    private external fun nativeResize(handle: Long, columns: Int, rows: Int)
    private external fun nativeColors(handle: Long, foreground: Int, background: Int, cursor: Int, ansi: IntArray)
    private external fun nativeCursorStyle(handle: Long, style: Int)

    private external fun nativeTitle(handle: Long): ByteArray

    private external fun nativeHistoryLimit(handle: Long, rows: Long)
    private external fun nativeState(handle: Long, out: IntArray)
    private external fun nativeScrollBack(handle: Long, rows: Int)
    private external fun nativeFrame(handle: Long, frame: ByteBuffer, live: Boolean): Int
    private external fun nativeRow(handle: Long, row: Int, out: IntArray): Int
    private external fun nativeLink(handle: Long, column: Int, row: Int): ByteArray?
    private external fun nativeText(
        handle: Long,
        startColumn: Int,
        startRow: Int,
        endColumn: Int,
        endRow: Int
    ): ByteArray
    private external fun nativeFind(handle: Long, needle: ByteArray): IntArray
    private external fun nativeKey(
        handle: Long,
        key: Int,
        mods: Int,
        action: Int,
        text: ByteArray?,
        unshifted: Int
    ): ByteArray
    private external fun nativeMouse(
        handle: Long,
        action: Int,
        button: Int,
        mods: Int,
        column: Int,
        row: Int,
        pressed: Boolean
    ): ByteArray
    private external fun nativePaste(handle: Long, text: ByteArray): ByteArray

    companion object {
        init {
            System.loadLibrary("bektty-vt")
        }

        /** The value of [Row.codepoints] for the second column of a wide character. */
        const val WIDE_TAIL = -1

        /** Key actions for [key]. */
        const val RELEASE = 0
        const val PRESS = 1
        const val REPEAT = 2

        /** A new terminal of [columns] by [rows] that keeps up to [historyLimit] rows of history. */
        fun create(columns: Int, rows: Int, historyLimit: Int, events: Events): Ghostty = Ghostty(events).apply {
            handle = nativeNew(columns, rows, historyLimit.toLong())
            check(handle != 0L) { "Ghostty couldn't make a terminal" }
            refresh()
        }

        /**
         * The terminal that [length] bytes of [snapshot] describe, as Rex sends when a pane's stream
         * starts, or null when they can't be read. Can run on any thread.
         */
        fun decode(snapshot: ByteArray, length: Int, historyLimit: Int, events: Events): Ghostty? =
            Ghostty(events).takeIf { terminal ->
                terminal.handle = terminal.nativeDecode(snapshot, length, historyLimit.toLong())
                terminal.refresh()
                terminal.handle != 0L
            }

        private const val STATE_INTS = 6
        private const val COLUMNS = 0
        private const val ROWS = 1
        private const val HISTORY = 2
        private const val SCROLLBACK = 3
        private const val MODES = 4
        private const val KITTY_FLAGS = 5

        private const val MODE_MOUSE = 1 shl 0
        private const val MODE_ALTERNATE = 1 shl 1
        private const val MODE_FOCUS = 1 shl 2

        private const val HEADER_INTS = 8
        private const val CELL_INTS = 5
        private const val SELECTION_INTS = 4

        // Room for a 200 by 60 screen at first, and a limit on growth of 256 MiB, far above any real screen.
        private const val FRAME_INTS = HEADER_INTS + 200 * 60 * CELL_INTS + 1
        private const val MAX_FRAME_INTS = 64L * 1024 * 1024
    }
}
