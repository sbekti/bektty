package com.bekti.bektty.terminal

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.bekti.bektty.terminal.Ghostty.Style
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Draws a terminal's [Ghostty.Frame] on a canvas, a cell for each character, in rows [cellHeight]
 * apart. Holds the font's measurements, so a new one is made when the typeface or text size changes.
 */
class TerminalPainter(textSize: Int, typeface: Typeface) {
    private val paint = Paint().apply {
        this.typeface = typeface
        isAntiAlias = true
        this.textSize = textSize.toFloat()
    }
    private val linePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
    }

    val cellWidth: Float = paint.measureText("X")
    val cellHeight: Int = ceil(paint.fontSpacing).toInt()

    // From the top of a row to the text's baseline.
    private val baseline = -ceil(paint.ascent())
    private val lineWidth = max(1f, paint.underlineThickness)
    private val underlineY = baseline + paint.underlinePosition
    private val strikeY = baseline + paint.strikeThruPosition
    private val dotted = DashPathEffect(floatArrayOf(lineWidth, lineWidth * 2), 0f)
    private val dashed = DashPathEffect(floatArrayOf(cellWidth / 2, cellWidth / 4), 0f)
    private val curve = Path()

    // Whether each ASCII character fills exactly one cell in this font, measured once.
    private val asciiFits = BooleanArray(ASCII) { fits(paint.measureText(Character.toString(it)), 1) }

    // Per row, reused: each column's code point (for find), text color, and the text of a run.
    private var codepoints = IntArray(0)
    private var colors = IntArray(0)
    private val run = StringBuilder()

    /** What to draw over the screen: a [selection], [find] matches, and how the cursor looks. */
    class Marks(
        val selection: Selection?,
        val find: String?,
        /** How many rows the view is scrolled back, to place [selection], whose rows count from the screen's top. */
        val scrollback: Int,
        /** Whether the pane has focus. Other panes show a hollow block cursor. */
        val focused: Boolean,
        /** False while a blinking cursor is off. */
        val cursorOn: Boolean
    )

    /** Draws [rows] rows of [frame] with their top left at the canvas origin. */
    fun draw(canvas: Canvas, frame: Ghostty.Frame, rows: Int, marks: Marks) {
        val columns = frame.columns
        if (codepoints.size != columns) {
            codepoints = IntArray(columns)
            colors = IntArray(columns)
        }
        for (row in 0 until minOf(rows, frame.rows)) {
            val top = (row * cellHeight).toFloat()
            for (column in 0 until columns) {
                val wide = Style.width(frame.attributes(column, row)) == Style.WIDE_TAIL
                codepoints[column] = if (wide) Ghostty.WIDE_TAIL else frame.codepoint(column, row)
            }
            val found = marks.find?.let { findInRow(it, codepoints) }.orEmpty()
            val selected = selectedColumns(marks.selection, row - marks.scrollback, columns)
            val cursorAt = if (marks.cursorOn && frame.cursorRow == row) frame.cursorColumn else -1
            val cursorColor = frame.cursorColor.orDefault(frame.foreground)
            val filledCursor = frame.cursor == Ghostty.Cursor.Block && marks.focused
            // Backgrounds, and the text color over each.
            for (column in 0 until columns) {
                val attributes = frame.attributes(column, row)
                var foreground = frame.foreground(column, row).orDefault(frame.foreground)
                var background = frame.background(column, row).orDefault(frame.background)
                if ((attributes and Style.INVERSE != 0) != (column in selected)) {
                    foreground = background.also { background = foreground }
                }
                if (column !in selected && found.any { column in it }) {
                    foreground = HIGHLIGHT_FOREGROUND
                    background = HIGHLIGHT_BACKGROUND
                }
                // A cursor on a wide character covers both its columns.
                val onCursor = column == cursorAt || (column == cursorAt + 1 && codepoints[column] == Ghostty.WIDE_TAIL)
                if (onCursor && cursorAt >= 0 && filledCursor) {
                    foreground = background
                    background = cursorColor
                }
                if (attributes and Style.FAINT != 0) foreground = faint(foreground)
                colors[column] = foreground
                if (background != frame.background) {
                    paint.color = background
                    val left = column * cellWidth
                    canvas.drawRect(left, top, left + cellWidth, top + cellHeight, paint)
                }
            }
            drawText(canvas, frame, row, top)
            for (column in 0 until columns) {
                val attributes = frame.attributes(column, row)
                if (attributes and LINES != 0) drawLines(canvas, frame, column, row, attributes, top)
            }
            if (cursorAt >= 0 && !filledCursor) {
                val wide = Style.width(frame.attributes(cursorAt, row)) == Style.WIDE
                drawCursor(canvas, frame.cursor, marks.focused, cursorColor, cursorAt, if (wide) 2 else 1, top)
            }
        }
    }

    private fun Int.orDefault(default: Int) = if (this == 0) default else this

    /** The columns of a screen row that [selection] covers, or none. */
    private fun selectedColumns(selection: Selection?, row: Int, columns: Int): IntRange {
        val (start, end) = selection ?: return IntRange.EMPTY
        if (row < start.row || row > end.row) return IntRange.EMPTY
        return (if (row == start.row) start.column else 0)..(if (row == end.row) end.column else columns - 1)
    }

    /**
     * Draws a row's text in runs of cells with the same look. A character the font draws wider or
     * narrower than its cells, as some symbols and emoji are, is drawn alone and scaled to fit them.
     */
    private fun drawText(canvas: Canvas, frame: Ghostty.Frame, row: Int, top: Float) {
        var start = -1
        var runAttributes = 0
        fun flush() {
            if (start >= 0) drawRun(canvas, start, run, colors[start], runAttributes, top, 1f)
            start = -1
            run.setLength(0)
        }
        var column = 0
        while (column < frame.columns) {
            val attributes = frame.attributes(column, row)
            val width = if (Style.width(attributes) == Style.WIDE) 2 else 1
            val codepoint = frame.codepoint(column, row)
            if (codepoint <= ' '.code || attributes and Style.INVISIBLE != 0) {
                flush()
                column += width
                continue
            }
            val graphemes = frame.graphemes[row * frame.columns + column]
            val plain = width == 1 && graphemes == null && codepoint < ASCII && asciiFits[codepoint]
            val look = attributes and TEXT_LOOK
            if (plain && start >= 0 && look == runAttributes && colors[column] == colors[start] &&
                start + run.length == column
            ) {
                run.append(codepoint.toChar())
            } else {
                flush()
                if (plain) {
                    start = column
                    runAttributes = look
                    run.append(codepoint.toChar())
                } else {
                    run.appendCodePoint(codepoint)
                    graphemes?.forEach { run.appendCodePoint(it) }
                    val measured = paint.also { style(it, look) }.measureText(run, 0, run.length)
                    val scale = if (measured > 0 && !fits(measured, width)) width * cellWidth / measured else 1f
                    drawRun(canvas, column, run, colors[column], look, top, scale)
                    run.setLength(0)
                }
            }
            column += width
        }
        flush()
    }

    private fun drawRun(
        canvas: Canvas,
        column: Int,
        text: CharSequence,
        color: Int,
        look: Int,
        top: Float,
        scale: Float
    ) {
        style(paint, look)
        paint.color = color
        val left = column * cellWidth
        if (scale != 1f) {
            canvas.save()
            canvas.scale(scale, 1f, left, 0f)
        }
        canvas.drawText(text, 0, text.length, left, top + baseline, paint)
        if (scale != 1f) canvas.restore()
    }

    private fun style(paint: Paint, look: Int) {
        paint.isFakeBoldText = look and Style.BOLD != 0
        paint.textSkewX = if (look and Style.ITALIC != 0) ITALIC_SKEW else 0f
    }

    private fun fits(measured: Float, width: Int) = abs(measured - width * cellWidth) <= width * cellWidth * WIDTH_SLACK

    /** Underlines in their style and color, strikethrough, and overline. */
    private fun drawLines(canvas: Canvas, frame: Ghostty.Frame, column: Int, row: Int, attributes: Int, top: Float) {
        val color = colors[column]
        val left = column * cellWidth
        val right = left + cellWidth
        linePaint.strokeWidth = lineWidth
        val underline = Style.underline(attributes)
        if (underline != Style.UNDERLINE_NONE) {
            linePaint.color =
                if (attributes and Style.UNDERLINE_COLOR != 0) frame.underlineColor(column, row) else color
            val y = top + underlineY
            when (underline) {
                Style.UNDERLINE_DOUBLE -> {
                    canvas.drawLine(left, y - lineWidth, right, y - lineWidth, linePaint)
                    canvas.drawLine(left, y + lineWidth, right, y + lineWidth, linePaint)
                }

                Style.UNDERLINE_CURLY -> {
                    val half = cellWidth / 2
                    curve.reset()
                    curve.moveTo(left, y)
                    curve.quadTo(left + half / 2, y - lineWidth * 2, left + half, y)
                    curve.quadTo(left + half * 3 / 2, y + lineWidth * 2, right, y)
                    canvas.drawPath(curve, linePaint)
                }

                else -> {
                    linePaint.pathEffect = when (underline) {
                        Style.UNDERLINE_DOTTED -> dotted
                        Style.UNDERLINE_DASHED -> dashed
                        else -> null
                    }
                    canvas.drawLine(left, y, right, y, linePaint)
                    linePaint.pathEffect = null
                }
            }
        }
        linePaint.color = color
        if (attributes and Style.STRIKETHROUGH !=
            0
        ) {
            canvas.drawLine(left, top + strikeY, right, top + strikeY, linePaint)
        }
        if (attributes and Style.OVERLINE !=
            0
        ) {
            canvas.drawLine(left, top + lineWidth, right, top + lineWidth, linePaint)
        }
    }

    /** A bar, an underline, or a block outline in an unfocused pane. A focused block shows as the cell's colors. */
    private fun drawCursor(
        canvas: Canvas,
        cursor: Ghostty.Cursor,
        focused: Boolean,
        color: Int,
        column: Int,
        width: Int,
        top: Float
    ) {
        val left = column * cellWidth
        val right = left + width * cellWidth
        val bottom = top + cellHeight
        paint.color = color
        when (cursor) {
            Ghostty.Cursor.Bar -> canvas.drawRect(left, top, left + cellWidth / CURSOR_THIN, bottom, paint)

            Ghostty.Cursor.Underline -> canvas.drawRect(left, bottom - cellHeight / CURSOR_THIN, right, bottom, paint)

            Ghostty.Cursor.Block -> if (!focused) {
                linePaint.color = color
                linePaint.strokeWidth = 1f
                canvas.drawRect(left + HALF_PIXEL, top + HALF_PIXEL, right - HALF_PIXEL, bottom - HALF_PIXEL, linePaint)
            }
        }
    }

    /** Faint text, at two thirds of its color, as xterm draws it. */
    private fun faint(color: Int): Int {
        val r = (color shr 16 and 0xff) * 2 / 3
        val g = (color shr 8 and 0xff) * 2 / 3
        val b = (color and 0xff) * 2 / 3
        return (color and 0xff000000.toInt()) or (r shl 16) or (g shl 8) or b
    }

    private companion object {
        const val ASCII = 128

        // The attributes that change how text itself looks, and those drawn as lines.
        const val TEXT_LOOK = Style.BOLD or Style.ITALIC
        const val LINES = (0x7 shl 8) or Style.STRIKETHROUGH or Style.OVERLINE

        // Find matches are black on yellow, as in iTerm2.
        const val HIGHLIGHT_BACKGROUND = 0xFFFFFF00.toInt()
        const val HIGHLIGHT_FOREGROUND = 0xFF000000.toInt()
        const val ITALIC_SKEW = -0.35f
        const val WIDTH_SLACK = 0.01f
        const val CURSOR_THIN = 4
        const val HALF_PIXEL = 0.5f
    }
}
