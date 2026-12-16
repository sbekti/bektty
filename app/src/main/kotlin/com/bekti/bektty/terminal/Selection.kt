package com.bekti.bektty.terminal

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

/** The word at [cell], following lines that wrapped. Null on a space. */
fun Ghostty.wordAt(cell: Cell): Selection? = span(cell, chars { !it.isWhitespace() && it !in WORD_BREAKS })

/** A web address on screen, and the cells that show it. */
data class Link(val url: String, val cells: Selection)

/**
 * The web address at [cell], if there is one: the OSC 8 hyperlink a program put there, or an
 * address in the text. Only web links open, so a program can't open other apps through one.
 */
fun Ghostty.linkAt(cell: Cell): Link? {
    link(cell)?.let { url ->
        if (WEB_SCHEMES.none { url.startsWith(it, ignoreCase = true) }) return null
        val cells = span(cell) { link(it) == url } ?: return null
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

/**
 * The columns where [query] appears in a row holding [codepoints], one per column as [Ghostty.Row] has
 * them, ignoring case, in the first [width] columns. A match covers both columns of a wide character.
 */
fun findInRow(query: String, codepoints: IntArray, width: Int = codepoints.size): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    // The row's text, and the column each of its chars is in.
    val text = StringBuilder()
    val columns = mutableListOf<Int>()
    for (column in 0 until width) {
        val codepoint = codepoints[column]
        if (codepoint == Ghostty.WIDE_TAIL) continue
        val chars = Character.toChars(codepoint.takeIf { it > 0 } ?: ' '.code)
        text.append(chars)
        repeat(chars.size) { columns += column }
    }
    fun lastColumn(index: Int): Int {
        val column = columns[index]
        return if (column + 1 < width && codepoints[column + 1] == Ghostty.WIDE_TAIL) column + 1 else column
    }
    val matches = mutableListOf<IntRange>()
    var index = text.indexOf(query, ignoreCase = true)
    while (index >= 0) {
        matches += columns[index]..lastColumn(index + query.length - 1)
        index = text.indexOf(query, index + query.length, ignoreCase = true)
    }
    return matches
}

private fun Ghostty.codePointAt(cell: Cell): Int =
    row(cell.row)?.codepoints?.getOrNull(cell.column)?.takeIf { it > 0 } ?: ' '.code

/** Whether a cell's character passes [take]. Characters outside the BMP always pass. */
private fun Ghostty.chars(take: (Char) -> Boolean): (Cell) -> Boolean =
    { cell -> codePointAt(cell).let { !Character.isBmpCodePoint(it) || take(it.toChar()) } }

/** The run of cells around [cell] that pass [takes], following lines that wrapped, or null if [cell] doesn't. */
private fun Ghostty.span(cell: Cell, takes: (Cell) -> Boolean): Selection? {
    if (!takes(cell)) return null
    var start = cell
    while (true) start = before(start)?.takeIf(takes) ?: break
    var end = cell
    while (true) end = after(end)?.takeIf(takes) ?: break
    return Selection(start, end)
}

private fun Ghostty.before(cell: Cell): Cell? = when {
    cell.column > 0 -> cell.copy(column = cell.column - 1)
    row(cell.row - 1)?.wrapped == true -> Cell(columns - 1, cell.row - 1)
    else -> null
}

private fun Ghostty.after(cell: Cell): Cell? = when {
    cell.column < columns - 1 -> cell.copy(column = cell.column + 1)
    cell.row < rows - 1 && row(cell.row)?.wrapped == true -> Cell(0, cell.row + 1)
    else -> null
}

private fun Ghostty.cellsBetween(from: Cell, to: Cell): Int = (to.row - from.row) * columns + to.column - from.column

/** The cell [count] cells after [from], following lines that wrapped. */
private fun Ghostty.cellAfter(from: Cell, count: Int): Cell {
    val index = from.column + count
    return Cell(index % columns, from.row + index / columns)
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
