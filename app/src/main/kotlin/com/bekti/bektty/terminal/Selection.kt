package com.bekti.bektty.terminal

import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalRow
import com.termux.terminal.WcWidth

/** A cell in a pane: its column, and its row from the top of the screen, negative in history. */
data class Cell(val column: Int, val row: Int) : Comparable<Cell> {
    override fun compareTo(other: Cell) = compareValuesBy(this, other, Cell::row, Cell::column)
}

/** The cells from [start] to [end], both included, in reading order. */
data class Selection(val start: Cell, val end: Cell) {
    /** The same text after the screen moved up [rows] rows. */
    fun shifted(rows: Int) = Selection(start.copy(row = start.row - rows), end.copy(row = end.row - rows))

    companion object {
        fun between(a: Cell, b: Cell) = if (a <= b) Selection(a, b) else Selection(b, a)
    }
}

fun TerminalEmulator.text(selection: Selection): String =
    screen.getSelectedText(selection.start.column, selection.start.row, selection.end.column, selection.end.row)

/** The word at [cell], following lines that wrapped. Null on a space. */
fun TerminalEmulator.wordAt(cell: Cell): Selection? = span(cell, chars { !it.isWhitespace() && it !in WORD_BREAKS })

/** A web address on screen, and the cells that show it. */
data class Link(val url: String, val cells: Selection)

/**
 * The web address at [cell], if there is one: the OSC 8 hyperlink a program put there, or an
 * address in the text. Only web links open, so a program can't open other apps through one.
 */
fun TerminalEmulator.linkAt(cell: Cell): Link? {
    screen.getLink(cell.column, cell.row)?.let { url ->
        if (WEB_SCHEMES.none { url.startsWith(it, ignoreCase = true) }) return null
        val cells = span(cell) { screen.getLink(it.column, it.row) == url } ?: return null
        return Link(url, cells)
    }
    val span = span(cell, chars { !it.isWhitespace() }) ?: return null
    val text = text(span)
    // How far into the text the cell is. Each cell holds one character of a link.
    val offset = cellsBetween(span.start, cell)
    return LINK.findAll(text)
        .map { match -> match.range.first to trimLink(match.value) }
        .firstOrNull { (start, url) -> offset in start until start + url.length }
        ?.let { (start, url) ->
            val first = cellAfter(span.start, start)
            Link(url, Selection(first, cellAfter(first, url.length - 1)))
        }
}

/** Every place [query] appears, ignoring case, from the oldest line to the newest. */
fun TerminalEmulator.find(query: String): List<Selection> = (-screen.activeTranscriptRows until mRows).flatMap { row ->
    findInRow(query, row).map { Selection(Cell(it.first, row), Cell(it.last, row)) }
}

/** The columns where [query] appears in [row], ignoring case. */
fun TerminalEmulator.findInRow(query: String, row: Int): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row))
    val text = String(line.mText, 0, line.spaceUsed)
    var index = text.indexOf(query, ignoreCase = true)
    if (index < 0) return emptyList()
    val columns = RowColumns(line)
    val matches = mutableListOf<IntRange>()
    while (index >= 0) {
        matches += columns.first[index]..columns.last[index + query.length - 1]
        index = text.indexOf(query, index + query.length, ignoreCase = true)
    }
    return matches
}

/**
 * The columns that each char of [line]'s text covers, from one pass over the row: both columns of a
 * wide character, and for a combining character, those of the character it joins.
 */
private class RowColumns(line: TerminalRow) {
    val first = IntArray(line.spaceUsed)
    val last = IntArray(line.spaceUsed)

    init {
        var column = 0
        var index = 0
        while (index < line.spaceUsed) {
            val codePoint = Character.codePointAt(line.mText, index)
            val width = WcWidth.width(codePoint)
            val start = if (width > 0) {
                column
            } else if (index > 0) {
                first[index - 1]
            } else {
                0
            }
            val end = if (width > 0) {
                column + width - 1
            } else if (index > 0) {
                last[index - 1]
            } else {
                0
            }
            repeat(Character.charCount(codePoint)) {
                first[index + it] = start
                last[index + it] = end
            }
            column += width.coerceAtLeast(0)
            index += Character.charCount(codePoint)
        }
    }
}

private fun TerminalEmulator.codePointAt(cell: Cell): Int {
    val line = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(cell.row))
    val index = line.findStartOfColumn(cell.column)
    return if (index < line.spaceUsed) Character.codePointAt(line.mText, index) else ' '.code
}

/** Whether a cell's character passes [take]. Characters outside the BMP always pass. */
private fun TerminalEmulator.chars(take: (Char) -> Boolean): (Cell) -> Boolean =
    { cell -> codePointAt(cell).let { !Character.isBmpCodePoint(it) || take(it.toChar()) } }

/** The run of cells around [cell] that pass [takes], following lines that wrapped, or null if [cell] doesn't. */
private fun TerminalEmulator.span(cell: Cell, takes: (Cell) -> Boolean): Selection? {
    if (!takes(cell)) return null
    var start = cell
    while (true) start = before(start)?.takeIf(takes) ?: break
    var end = cell
    while (true) end = after(end)?.takeIf(takes) ?: break
    return Selection(start, end)
}

private fun TerminalEmulator.before(cell: Cell): Cell? = when {
    cell.column > 0 -> cell.copy(column = cell.column - 1)
    cell.row > -screen.activeTranscriptRows && screen.getLineWrap(cell.row - 1) -> Cell(mColumns - 1, cell.row - 1)
    else -> null
}

private fun TerminalEmulator.after(cell: Cell): Cell? = when {
    cell.column < mColumns - 1 -> cell.copy(column = cell.column + 1)
    cell.row < mRows - 1 && screen.getLineWrap(cell.row) -> Cell(0, cell.row + 1)
    else -> null
}

private fun TerminalEmulator.cellsBetween(from: Cell, to: Cell): Int =
    (to.row - from.row) * mColumns + to.column - from.column

/** The cell [count] cells after [from], following lines that wrapped. */
private fun TerminalEmulator.cellAfter(from: Cell, count: Int): Cell {
    val index = from.column + count
    return Cell(index % mColumns, from.row + index / mColumns)
}

/** Drops punctuation that ends the sentence around a link, keeping a closing bracket the link opened. */
private fun trimLink(link: String): String {
    var end = link.length
    while (end > 0) {
        val last = link[end - 1]
        val open = OPENERS[last]
        val keep = open != null && link.take(end).count { it == open } >= link.take(end).count { it == last }
        if (keep || last !in TRAILING) break
        end--
    }
    return link.take(end)
}

private val WORD_BREAKS = "()[]{}<>\"'`|;,".toSet()
private val LINK = Regex("""(?:https?|ftp)://[^\s<>"'`]+""")
private val TRAILING = ".,;:!?)]}'\"".toSet()
private val OPENERS = mapOf(')' to '(', ']' to '[', '}' to '{')

private val WEB_SCHEMES = listOf("https://", "http://")
