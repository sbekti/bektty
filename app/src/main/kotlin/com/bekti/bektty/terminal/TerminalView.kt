package com.bekti.bektty.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Draws one tab: its panes at their cell positions, with dividers between them and inactive panes
 * dimmed. Sends keys and typed text to the focused pane. Handles touch and mouse: scrolling,
 * selecting text, opening links, pinching to resize text, dragging dividers, and moving panes.
 */
class TerminalView(context: Context) : View(context) {
    /** Called with the grid size, in cells, that fits the view. */
    var onGrid: (columns: Int, rows: Int) -> Unit = { _, _ -> }

    /** Called when the user taps or clicks a pane. */
    var onFocusPane: (String) -> Unit = {}

    /** Called first with every key pressed. Returns true for app shortcuts, which then don't reach the terminal. */
    var onShortcut: (KeyEvent) -> Boolean = { false }

    /** Called to paste the clipboard into the focused pane. */
    var onPaste: () -> Unit = {}

    /** Called with text to copy: selected here, or sent by the remote program when [remote]. */
    var onCopy: (text: String, remote: Boolean) -> Unit = { _, _ -> }

    /** Called when a divider is dragged: child [index] of [group] should become [size] cells. */
    var onResizeSplit: (group: SplitTree.Group, index: Int, size: Int) -> Unit = { _, _, _ -> }

    /**
     * Called when pane [paneId] is dropped on pane [target]: to go beside it on [side], or to swap
     * with it when [side] is null.
     */
    var onMovePane: (paneId: String, target: String, side: Direction?) -> Unit = { _, _, _ -> }

    /**
     * While true, the next touch or click moves the focused pane to where it lands, as a Ctrl+drag
     * does. Touching the focused pane itself moves nothing. Either way, [onMoveEnd] is called.
     */
    var moving = false
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    var onMoveEnd: () -> Unit = {}

    /** Called when pinching asks for a text size, in sp. */
    var onFontSize: (Int) -> Unit = {}

    /** Called with a link to open. */
    var onOpenLink: (String) -> Unit = { context.openLink(it) }

    /** The font. */
    var typeface: Typeface = Typeface.MONOSPACE
        set(value) {
            if (value == field) return
            field = value
            newPainter()
        }

    /** The text size in sp. */
    var fontSize = 0
        set(value) {
            if (value == field) return
            field = value
            newPainter()
        }

    /** The colors panes start from, and of the dividers and handles drawn here. */
    var scheme: TerminalScheme = TerminalScheme.DEFAULT
        set(value) {
            val changed = value != field
            field = value
            dividerPaint.color = value.foreground
            dividerPaint.alpha = DIVIDER_ALPHA
            draggedDividerPaint.color = value.foreground
            handlePaint.color = value.foreground
            outsidePaint.color = value.foreground
            outsidePaint.alpha = OUTSIDE_ALPHA
            movingPaint.color = value.foreground
            dropPaint.color = value.foreground
            dropPaint.alpha = DROP_ALPHA
            dimPaint.color = value.background
            dimPaint.alpha = (dim * OPAQUE).roundToInt()
            if (changed) invalidate()
        }

    /** How much inactive panes fade, from 0 to 1. */
    var dim: Float = Settings.DEFAULT_DIM
        set(value) {
            val changed = value != field
            field = value
            dimPaint.alpha = (value * OPAQUE).roundToInt()
            if (changed) invalidate()
        }

    /** Copies text as soon as it is selected. */
    var copyOnSelect = false

    /** Vibrates when a program on screen rings the bell. */
    var vibrateOnBell = true

    /** The user's cursor shape. */
    var cursor = Ghostty.Cursor.Block
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    /** How many lines of history each terminal keeps. */
    var scrollbackLines = Settings.DEFAULT_SCROLLBACK_LINES
        set(value) {
            if (value == field) return
            field = value
            invalidate()
        }

    /** Blinks the focused pane's cursor. */
    var cursorBlink = false
        set(value) {
            if (value == field) return
            field = value
            restartBlink()
        }

    /** Called when two fingers swipe sideways: true for the next tab, false for the previous one. */
    var onSwipeTab: (next: Boolean) -> Unit = {}

    // Gestures the user can turn off.
    var swipeTabs = true
    var doubleTapPaste = true
    var pinchToZoom = true
    var scrollHidesKeyboard = true

    private var tree: SplitTree? = null
    private var panes: Map<String, TerminalPane> = emptyMap()
    private var focusedId = ""

    private lateinit var painter: TerminalPainter
    private val cellWidth get() = painter.cellWidth
    private val cellHeight get() = painter.cellHeight
    private val density = resources.displayMetrics.density
    private val inset = (INSET_DP * density).roundToInt()
    private val viewer = object : TerminalPane.Viewer {
        override fun changed() = invalidate()

        override fun copy(text: String) = onCopy(text, true)

        override fun bell() {
            if (vibrateOnBell) performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        }
    }

    private val dividerPaint = Paint().apply { strokeWidth = density }
    private val draggedDividerPaint = Paint().apply { strokeWidth = density * 2 }
    private val dimPaint = Paint()
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outsidePaint = Paint()
    private val linkPaint = Paint().apply { strokeWidth = density }
    private val movingPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 2
    }
    private val dropPaint = Paint()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** What a touch or mouse drag is doing, once it is known. */
    private sealed interface Drag {
        /**
         * Extending a selection from [anchor], the word or cell where it started. A plain mouse click
         * selects nothing until the pointer leaves its cell, so [keep] is false for it.
         */
        data class Select(val paneId: String, val anchor: Selection, val keep: Boolean = true) : Drag

        /** Moving one end of the selection by its handle. The other end stays at [fixed]. */
        data class Handle(val paneId: String, val fixed: Cell) : Drag

        data class Divider(val group: SplitTree.Group, val index: Int, var size: Int) : Drag

        /** Sending the mouse to a program that tracks it. */
        data class Mouse(val paneId: String) : Drag

        /**
         * Moving pane [paneId] onto another pane. A Ctrl+drag that started at ([x], [y]) moves the pane
         * only once it leaves the touch slop. Until then it is a Ctrl+click, which opens [link]. If
         * dropped now, the pane lands on [target], at [side] as [dropSide] gives it.
         */
        data class Pane(
            val paneId: String,
            val x: Float,
            val y: Float,
            val link: String?,
            var moved: Boolean,
            var target: String? = null,
            var side: Direction? = null
        ) : Drag
    }

    private var drag: Drag? = null

    /** Whether the selection came from touch, which shows handles to adjust it. */
    private var handles = false
    private var toolbar: ActionMode? = null
    private var toolbarAnchor = RectF()
    private var toolbarForSelection = false

    private var scrollRemainder = 0f
    private var scrollPane: String? = null
    private var pinchScale = 1f
    private var lastClick = 0L
    private var lastClickCell: Cell? = null

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scrollPane = paneAt(e.x, e.y)
                scrollRemainder = 0f
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (clearSelection()) return true
                linkUnder(e.x, e.y)?.let { (_, link) ->
                    open(link.url)
                    return true
                }
                val paneId = paneAt(e.x, e.y) ?: return false
                focus(paneId)
                if (!resources.configuration.hasHardwareKeyboard()) {
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(this@TerminalView, 0)
                }
                return performClick()
            }

            override fun onLongPress(e: MotionEvent) {
                val paneId = paneAt(e.x, e.y) ?: return
                val cell = cellAt(paneId, e.x, e.y) ?: return
                val pane = panes[paneId] ?: return
                // A link is selected whole, and the toolbar offers to open it.
                val word = pane.terminal.linkAt(cell)?.cells ?: pane.terminal.wordAt(cell) ?: Selection(cell, cell)
                focus(paneId)
                select(pane, word, touch = true)
                drag = Drag.Select(paneId, word)
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!doubleTapPaste) return false
                onPaste()
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                // Two fingers pinch or switch tabs rather than scroll.
                if (pinch.isInProgress || e2.pointerCount > 1) return true
                val pane = panes[scrollPane ?: return false] ?: return false
                scrollRemainder += distanceY / cellHeight
                val rows = scrollRemainder.toInt()
                scrollRemainder -= rows
                // Dragging down shows older lines, like dragging a page.
                if (rows != 0) {
                    if (rows > 0 && scrollHidesKeyboard && pane.atNewestLine()) hideKeyboard()
                    scroll(pane, rows, e2.x, e2.y)
                }
                return true
            }
        }
    )

    private val pinch = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pinchScale = 1f
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScale *= detector.scaleFactor
                val step = when {
                    pinchScale > PINCH_STEP -> 1
                    pinchScale < 1 / PINCH_STEP -> -1
                    else -> return true
                }
                pinchScale = 1f
                onFontSize((fontSize + step).coerceIn(MIN_FONT_SP, MAX_FONT_SP))
                return true
            }
        }
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isContextClickable = true
        // Focus returns here from the keyboard, as after closing find. A terminal shows focus with its cursor.
        defaultFocusHighlightEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        fontSize = Settings.DEFAULT_FONT_SIZE
        scheme = TerminalScheme.DEFAULT
    }

    /** Shows [tree] with [panes], [focusedId] being the pane that gets input. */
    fun show(tree: SplitTree, panes: Map<String, TerminalPane>, focusedId: String) {
        // The panes a zoom hides are in the background, like other tabs' panes.
        val shown = tree.leaves().mapTo(HashSet()) { it.id }
        val shownPanes = panes.filterKeys { it in shown }
        if (tree == this.tree && shownPanes == this.panes && focusedId == this.focusedId) return
        // Programs that asked to know about focus learn when it moves between panes.
        val wasFocused = focused
        if (hasWindowFocus() && wasFocused !== panes[focusedId]) {
            wasFocused?.focus(false)
            panes[focusedId]?.focus(true)
        }
        this.panes.values.forEach(::release)
        this.tree = tree
        this.panes = shownPanes
        this.focusedId = focusedId
        if (isAttachedToWindow) this.panes.values.forEach(::watch)
        invalidate()
    }

    // Only the panes on screen may copy, so a program in the background can't fill the clipboard.
    private fun watch(pane: TerminalPane) = pane.attach(viewer)

    private fun release(pane: TerminalPane) = pane.detach(viewer)

    private fun newPainter() {
        if (fontSize == 0) return
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSize.toFloat(), resources.displayMetrics)
        painter = TerminalPainter(px.roundToInt(), typeface)
        reportGrid()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        panes.values.forEach(::watch)
        restartBlink()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        focused?.focus(hasWindowFocus)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        removeCallbacks(drawLater)
        recordings.values.forEach { it.node.discardDisplayList() }
        recordings.clear()
        focused?.focus(false)
        panes.values.forEach(::release)
        toolbar?.finish()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = reportGrid()

    private fun reportGrid() {
        if (width == 0 || height == 0) return
        val columns = ((width - inset * 2) / cellWidth).toInt()
        val rows = (height - inset * 2) / cellHeight
        if (columns > 0 && rows > 0) onGrid(columns, rows)
    }

    /**
     * Shades the part of the view beyond the panes. With tmux, another client can make the window
     * smaller than this view, and the shading shows its edge, as iTerm2 does.
     */
    private fun drawOutside(canvas: Canvas, tree: SplitTree) {
        val right = left(tree.rect.columns)
        val bottom = top(tree.rect.rows)
        if (right < width - inset - cellWidth) canvas.drawRect(right, 0f, width.toFloat(), bottom, outsidePaint)
        if (bottom <
            height - inset - cellHeight
        ) {
            canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), outsidePaint)
        }
    }

    /**
     * Shades the part of a pane's space that its terminal doesn't fill. With Rex, another client can keep
     * a pane smaller than its space here.
     */
    private fun drawUnfilled(canvas: Canvas, pane: TerminalPane, width: Float, height: Float) {
        val right = pane.terminal.columns * cellWidth
        val bottom = (pane.terminal.rows * cellHeight).toFloat()
        if (right < width) canvas.drawRect(right, 0f, width, minOf(bottom, height), outsidePaint)
        if (bottom < height) canvas.drawRect(0f, bottom, width, height, outsidePaint)
    }

    // Drawing

    override fun onDraw(canvas: Canvas) {
        // Compose hosts views without clipping, so stay inside this view's bounds.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(scheme.background)
        val tree = tree ?: return
        val leaves = tree.leaves()
        val hovered = hoveredLink()
        for (leaf in leaves) {
            val pane = panes[leaf.id] ?: continue
            pane.applyScheme(scheme)
            pane.applyCursor(cursor)
            pane.applyHistoryLimit(scrollbackLines)
            val rect = leaf.rect
            val width = rect.columns * cellWidth
            val height = (rect.rows * cellHeight).toFloat()
            val selection = pane.selection
            canvas.withTranslation(left(rect.x), top(rect.y)) {
                clipRect(0f, 0f, width, height)
                val focused = leaf.id == focusedId
                // Only the focused pane's cursor blinks.
                val cursorOn = blinkOn || !(cursorBlink && focused)
                val cursorShown = if (isHardwareAccelerated) {
                    val look = Look(
                        pane,
                        pane.version,
                        rect.rows,
                        width,
                        focused,
                        cursorOn,
                        painter,
                        pane.drawDelay() == 0L
                    )
                    drawRecorded(this, leaf.id, look, height) { painter.draw(it, pane, rect.rows, focused, cursorOn) }
                } else {
                    painter.draw(this, pane, rect.rows, focused, cursorOn)
                }
                if (focused) blinkingCursorShown = cursorShown
                drawUnfilled(this, pane, width, height)
                if (hovered?.first === pane) drawUnderline(this, pane, hovered.second.cells, rect.rows)
                if (!focused && leaves.size > 1) drawRect(0f, 0f, width, height, dimPaint)
            }
            if (handles && selection != null) drawHandles(canvas, leaf, pane, selection)
        }
        if (panes.values.none { it.selection != null }) {
            handles = false
            // Typing or pasting cleared the selection the toolbar was for.
            if (toolbarForSelection) toolbar?.finish()
        }
        // Panes no longer shown let go of their drawings.
        val shown = leaves.map { it.id }.toSet()
        recordings.entries.removeAll { (id, recording) ->
            (id !in shown).also { if (it) recording.node.discardDisplayList() }
        }
        drawOutside(canvas, tree)
        drawDividers(canvas, tree)
        (drag as? Drag.Divider)?.let { drawDraggedDivider(canvas, it) }
        drawMove(canvas, leaves)
        toolbar?.invalidateContentRect()
        drawHeldFramesLater()
    }

    /** What a pane's drawing depends on: while it stays the same, the last drawing is shown again. */
    private data class Look(
        val pane: TerminalPane,
        val version: Long,
        val rows: Int,
        val width: Float,
        val focused: Boolean,
        val cursorOn: Boolean,
        val painter: TerminalPainter,
        val live: Boolean
    )

    private class Recording(val node: RenderNode, var look: Look? = null, var cursorShown: Boolean = false)

    // Each shown pane's last drawing, by pane id, so a pane that didn't change isn't drawn again.
    private val recordings = mutableMapOf<String, Recording>()

    /** Shows pane [id]'s drawing for [look], made with [draw] when it isn't the one recorded. */
    private fun drawRecorded(
        canvas: Canvas,
        id: String,
        look: Look,
        height: Float,
        draw: (Canvas) -> Boolean
    ): Boolean {
        val recording = recordings.getOrPut(id) {
            // Drawn once into a layer of its own, which is shown again as is while the pane doesn't change.
            Recording(RenderNode("pane").apply { setUseCompositingLayer(true, null) })
        }
        val node = recording.node
        if (recording.look != look || !node.hasDisplayList()) {
            node.setPosition(0, 0, ceil(look.width).toInt(), ceil(height).toInt())
            val recorder = node.beginRecording()
            try {
                recording.cursorShown = draw(recorder)
            } finally {
                node.endRecording()
            }
            recording.look = look
        }
        canvas.drawRenderNode(node)
        return recording.cursorShown
    }

    private val drawLater = Runnable(::invalidate)

    /** Draws again when the first pane that shows its last finished frame should show its screen as it is. */
    private fun drawHeldFramesLater() {
        removeCallbacks(drawLater)
        var wait = Long.MAX_VALUE
        for (pane in panes.values) {
            val delay = pane.drawDelay()
            if (delay in 1 until wait) wait = delay
        }
        if (wait != Long.MAX_VALUE) postDelayed(drawLater, wait)
    }

    /** Underlines [cells] of [pane], as iTerm2 underlines the link under the pointer while Cmd is down. */
    private fun drawUnderline(canvas: Canvas, pane: TerminalPane, cells: Selection, rows: Int) {
        linkPaint.color = scheme.foreground
        for (row in cells.start.row..cells.end.row) {
            val shown = row + pane.scrollback
            if (shown !in 0 until rows) continue
            val first = if (row == cells.start.row) cells.start.column else 0
            val last = if (row == cells.end.row) cells.end.column else pane.terminal.columns - 1
            val y = (shown + 1) * cellHeight - linkPaint.strokeWidth
            canvas.drawLine(first * cellWidth, y, (last + 1) * cellWidth, y, linkPaint)
        }
    }

    /** Draws a line through the middle of each one-cell gap between panes. */
    private fun drawDividers(canvas: Canvas, tree: SplitTree) {
        for (group in tree.groups()) {
            for (index in 0 until group.children.lastIndex) {
                val (x0, y0, x1, y1) = dividerLine(group, index, group.children[index].size(group))
                canvas.drawLine(x0, y0, x1, y1, dividerPaint)
            }
        }
    }

    private fun drawDraggedDivider(canvas: Canvas, divider: Drag.Divider) {
        val (x0, y0, x1, y1) = dividerLine(divider.group, divider.index, divider.size)
        canvas.drawLine(x0, y0, x1, y1, draggedDividerPaint)
    }

    /** The line between child [index] of [group] and the next, when that child is [size] cells. */
    private fun dividerLine(group: SplitTree.Group, index: Int, size: Int): FloatArray {
        val child = group.children[index].rect
        val r = group.rect
        return if (group.horizontal) {
            val x = left(child.x + size) + cellWidth * HALF
            floatArrayOf(x, top(r.y), x, top(r.y + r.rows))
        } else {
            val y = top(child.y + size) + cellHeight * HALF
            floatArrayOf(left(r.x), y, left(r.x + r.columns), y)
        }
    }

    private fun SplitTree.size(parent: SplitTree.Group) = if (parent.horizontal) rect.columns else rect.rows

    /** Outlines the pane being moved, and shades where it would land. */
    private fun drawMove(canvas: Canvas, leaves: List<SplitTree.Leaf>) {
        val move = (drag as? Drag.Pane)?.takeIf { it.moved }
        val source = move?.paneId ?: focusedId.takeIf { moving } ?: return
        leaves.firstOrNull { it.id == source }?.let { canvas.drawRect(bounds(it.rect), movingPaint) }
        val target = leaves.firstOrNull { it.id == move?.target }?.let { bounds(it.rect) } ?: return
        val zone = when (move?.side) {
            Direction.Left -> RectF(target.left, target.top, target.centerX(), target.bottom)
            Direction.Right -> RectF(target.centerX(), target.top, target.right, target.bottom)
            Direction.Up -> RectF(target.left, target.top, target.right, target.centerY())
            Direction.Down -> RectF(target.left, target.centerY(), target.right, target.bottom)
            null -> target
        }
        canvas.drawRect(zone, dropPaint)
    }

    private fun bounds(r: CellRect) = RectF(left(r.x), top(r.y), left(r.x + r.columns), top(r.y + r.rows))

    /** Round handles under the start and end of a touch selection, to drag them. */
    private fun drawHandles(canvas: Canvas, leaf: SplitTree.Leaf, pane: TerminalPane, selection: Selection) {
        val radius = HANDLE_RADIUS_DP * density
        val r = bounds(leaf.rect)
        // Handles hang below the text, but stay inside their pane.
        canvas.withClip(r.left, r.top, r.right, r.bottom + radius * 2) {
            handleCenter(leaf, pane, selection.start, end = false)?.let { (x, y) ->
                drawCircle(x, y + radius, radius, handlePaint)
            }
            handleCenter(leaf, pane, selection.end, end = true)?.let { (x, y) ->
                drawCircle(x, y + radius, radius, handlePaint)
            }
        }
    }

    /** The bottom corner of [cell] where its handle hangs, or null when the cell is scrolled out of view. */
    private fun handleCenter(leaf: SplitTree.Leaf, pane: TerminalPane, cell: Cell, end: Boolean): Pair<Float, Float>? {
        val row = cell.row + pane.scrollback
        if (row !in 0 until leaf.rect.rows) return null
        val column = cell.column + if (end) 1 else 0
        return left(leaf.rect.x + column) to top(leaf.rect.y + row + 1)
    }

    private fun left(column: Int) = inset + column * cellWidth

    private fun top(row: Int) = (inset + row * cellHeight).toFloat()

    // Hit testing

    private fun paneAt(x: Float, y: Float): String? {
        leafAt(x, y)?.let { return it.id }
        val column = ((x - inset) / cellWidth).toInt()
        val row = ((y - inset) / cellHeight).toInt()
        return tree?.leaves()?.minByOrNull { leaf ->
            // A tap on a divider or the margin goes to the nearest pane.
            val r = leaf.rect
            abs(column - (r.x + r.columns / 2)) + abs(row - (r.y + r.rows / 2))
        }?.id
    }

    /** The pane under a point, if any. */
    private fun leafAt(x: Float, y: Float): SplitTree.Leaf? =
        tree?.leaves()?.firstOrNull { bounds(it.rect).contains(x, y) }

    /**
     * The cell of pane [paneId] under a point, clamped to the pane. tmux resizes a pane's terminal
     * before the new layout reaches this view, so clamp to the terminal's screen too.
     */
    private fun cellAt(paneId: String, x: Float, y: Float): Cell? {
        val leaf = tree?.leaves()?.firstOrNull { it.id == paneId } ?: return null
        val pane = panes[paneId] ?: return null
        val r = leaf.rect
        val columns = minOf(r.columns, pane.terminal.columns)
        val rows = minOf(r.rows, pane.terminal.rows)
        val column = ((x - inset) / cellWidth).toInt() - r.x
        val row = ((y - inset) / cellHeight).toInt() - r.y
        return Cell(column.coerceIn(0, columns - 1), row.coerceIn(0, rows - 1) - pane.scrollback)
    }

    /** The divider within [slop] pixels of a point. */
    private fun dividerAt(x: Float, y: Float, slop: Float): Drag.Divider? {
        for (group in tree?.groups().orEmpty()) {
            for (index in 0 until group.children.lastIndex) {
                if (splitSpace(group, index) < 2 * MIN_PANE) continue
                val size = group.children[index].size(group)
                val (x0, y0, x1, y1) = dividerLine(group, index, size)
                val near = if (group.horizontal) {
                    abs(x - x0) <= slop && y in y0..y1
                } else {
                    abs(y - y0) <= slop &&
                        x in x0..x1
                }
                if (near) return Drag.Divider(group, index, size)
            }
        }
        return null
    }

    /** The cells the panes on either side of divider [index] share. */
    private fun splitSpace(group: SplitTree.Group, index: Int): Int =
        group.children[index].size(group) + group.children[index + 1].size(group)

    /** The selection handle within reach of a touch, as the drag that moves it. */
    private fun handleAt(x: Float, y: Float): Drag.Handle? {
        if (!handles) return null
        val reach = HANDLE_REACH_DP * density
        val radius = HANDLE_RADIUS_DP * density
        for (leaf in tree?.leaves().orEmpty()) {
            val pane = panes[leaf.id] ?: continue
            val selection = pane.selection ?: continue
            for ((cell, fixed) in listOf(selection.start to selection.end, selection.end to selection.start)) {
                val (hx, hy) = handleCenter(leaf, pane, cell, end = cell == selection.end) ?: continue
                if (hypot(x - hx, y - hy - radius) <= reach) return Drag.Handle(leaf.id, fixed)
            }
        }
        return null
    }

    // Touch

    // performClick runs from the tap gesture in onSingleTapUp.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return touchpadGesture(event) ?: onMouse(event)
        if (pinchToZoom) pinch.onTouchEvent(event)
        if (swipeTabs) swipe(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            drag = moveDrag(event.x, event.y) ?: handleAt(event.x, event.y)
                ?: dividerAt(event.x, event.y, DIVIDER_REACH_DP * density)
            if (drag != null) {
                parent?.requestDisallowInterceptTouchEvent(true)
                toolbar?.finish()
            }
        }
        val current = drag
        if (current != null && current !is Drag.Mouse) {
            if (event.pointerCount == 1) dragTo(current, event)
            // A long press starts selecting inside the gesture detector, which must still see the lift.
            if (current is Drag.Select) gestures.onTouchEvent(event)
            return true
        }
        return gestures.onTouchEvent(event) || super.onTouchEvent(event)
    }

    /** Moves the current drag to the event's position, and finishes it when the finger or button lifts. */
    private fun dragTo(current: Drag, event: MotionEvent) {
        val x = event.x
        val y = event.y
        when (current) {
            is Drag.Select -> panes[current.paneId]?.let { pane ->
                val cell = cellAt(current.paneId, x, y) ?: return@let
                val anchor = current.anchor
                pane.select(
                    when {
                        cell < anchor.start -> Selection(cell, anchor.end)
                        cell > anchor.end -> Selection(anchor.start, cell)
                        current.keep -> anchor
                        else -> null
                    }
                )
            }

            is Drag.Handle -> panes[current.paneId]?.let { pane ->
                // The finger sits below the text, on the handle.
                val cell = cellAt(current.paneId, x, y - HANDLE_RADIUS_DP * density * 2) ?: return@let
                pane.select(Selection.between(current.fixed, cell))
            }

            is Drag.Divider -> {
                val child = current.group.children[current.index]
                val total = splitSpace(current.group, current.index)
                val position = if (current.group.horizontal) {
                    ((x - inset) / cellWidth).toInt() - child.rect.x
                } else {
                    ((y - inset) / cellHeight).toInt() - child.rect.y
                }
                current.size = position.coerceIn(MIN_PANE, total - MIN_PANE)
                invalidate()
            }

            is Drag.Pane -> {
                if (!current.moved && panes.size > 1 && hypot(x - current.x, y - current.y) > touchSlop) {
                    current.moved = true
                }
                if (current.moved) aim(current, x, y)
            }

            is Drag.Mouse -> Unit
        }
        val action = event.actionMasked
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return
        drag = null
        when (current) {
            is Drag.Select, is Drag.Handle -> {
                if (copyOnSelect) selectedText()?.takeIf { it.isNotEmpty() }?.let { onCopy(it, false) }
                if (handles) showToolbar(null)
            }

            is Drag.Divider -> {
                if (action == MotionEvent.ACTION_UP &&
                    current.size != current.group.children[current.index].size(current.group)
                ) {
                    onResizeSplit(current.group, current.index, current.size)
                }
                invalidate()
            }

            is Drag.Pane -> {
                val target = current.target
                when {
                    action == MotionEvent.ACTION_CANCEL -> Unit
                    target != null -> onMovePane(current.paneId, target, current.side)
                    !current.moved -> current.link?.let(::open)
                }
                if (moving) onMoveEnd()
                invalidate()
            }

            is Drag.Mouse -> Unit
        }
    }

    /** In the move mode, a touch or click starts moving the focused pane to where it lands. */
    private fun moveDrag(x: Float, y: Float): Drag.Pane? =
        if (moving) Drag.Pane(focusedId, x, y, link = null, moved = true).also { aim(it, x, y) } else null

    /** Points [move] at the pane under ([x], [y]), other than the one moving. */
    private fun aim(move: Drag.Pane, x: Float, y: Float) {
        val leaf = leafAt(x, y)?.takeIf { it.id != move.paneId }
        move.target = leaf?.id
        move.side = leaf?.let {
            val r = bounds(it.rect)
            dropSide((x - r.left) / r.width(), (y - r.top) / r.height())
        }
        invalidate()
    }

    // Mouse

    // Where the fingers were in a touchpad swipe, and the part of a row it moved that is left over.
    private var swipeY = 0f
    private var swipeRemainder = 0f

    /**
     * Handles a touchpad gesture, which Android reports as a drag from the mouse: two fingers scroll,
     * as dragging does on a touch screen, and a pinch resizes the text. Returns null for other events.
     */
    private fun touchpadGesture(event: MotionEvent): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return null
        when (event.classification) {
            MotionEvent.CLASSIFICATION_TWO_FINGER_SWIPE -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    swipeY = event.y
                    swipeRemainder = 0f
                    return true
                }
                swipeRemainder += (swipeY - event.y) / cellHeight
                swipeY = event.y
                val rows = swipeRemainder.toInt()
                swipeRemainder -= rows
                val pane = panes[paneAt(event.x, event.y) ?: return true] ?: return true
                if (rows != 0) scroll(pane, rows, event.x, event.y)
            }

            MotionEvent.CLASSIFICATION_PINCH -> if (pinchToZoom) pinch.onTouchEvent(event)

            else -> return null
        }
        return true
    }

    private fun onMouse(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        val current = drag
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            // Right and middle clicks aren't for selecting. Some pointers report no button at all.
            if (event.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY) != 0) return true
            toolbar?.finish()
            drag = mouseDown(event)
            return true
        }
        when (current) {
            is Drag.Mouse -> {
                val pane = panes[current.paneId] ?: return true
                val cell = cellAt(current.paneId, x, y) ?: return true
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> pane.mouse(
                        Ghostty.Mouse.MOTION,
                        Ghostty.Mouse.LEFT,
                        cell,
                        pressed = true
                    )

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        pane.mouse(Ghostty.Mouse.RELEASE, Ghostty.Mouse.LEFT, cell, pressed = false)
                        drag = null
                    }
                }
            }

            null -> Unit

            else -> dragTo(current, event)
        }
        return true
    }

    /** A left click: drag a divider, send the click to a program that tracks the mouse, open a link, or select. */
    private fun mouseDown(event: MotionEvent): Drag? {
        val x = event.x
        val y = event.y
        moveDrag(x, y)?.let { return it }
        dividerAt(x, y, cellWidth * HALF)?.let { return it }
        val paneId = paneAt(x, y) ?: return null
        val pane = panes[paneId] ?: return null
        val cell = cellAt(paneId, x, y) ?: return null
        focus(paneId)
        handles = false
        // Ctrl+drag moves the pane, as Cmd+Option+Shift+drag does in iTerm2. Ctrl+click opens a link even
        // in programs that track the mouse, as Cmd+click does in iTerm2.
        if (event.metaState and KeyEvent.META_CTRL_ON != 0) {
            clearSelection()
            return Drag.Pane(paneId, x, y, pane.terminal.linkAt(cell)?.url, moved = false)
        }
        // Shift selects even in programs that track the mouse, as in other terminals.
        if (pane.terminal.mouseTracking && pane.scrollback == 0 &&
            event.metaState and KeyEvent.META_SHIFT_ON == 0
        ) {
            clearSelection()
            pane.mouse(Ghostty.Mouse.PRESS, Ghostty.Mouse.LEFT, cell, pressed = true)
            return Drag.Mouse(paneId)
        }
        val now = event.eventTime
        val double = cell == lastClickCell && now - lastClick <= ViewConfiguration.getDoubleTapTimeout()
        lastClick = now
        lastClickCell = cell
        val anchor = if (double) pane.terminal.wordAt(cell) ?: Selection(cell, cell) else Selection(cell, cell)
        clearSelection()
        if (double) select(pane, anchor, touch = false)
        return Drag.Select(paneId, anchor, keep = double)
    }

    // A right click opens the copy and paste menu. On a link, it selects the link, as a long press does.
    override fun performContextClick(x: Float, y: Float): Boolean {
        super.performContextClick(x, y)
        val (pane, link) = linkUnder(x, y) ?: run {
            showToolbar(RectF(x, y, x, y))
            return true
        }
        select(pane, link.cells, touch = false)
        showToolbar(null)
        return true
    }

    /** The pane and link under the point, if any. */
    private fun linkUnder(x: Float, y: Float): Pair<TerminalPane, Link>? {
        val paneId = paneAt(x, y) ?: return null
        val pane = panes[paneId] ?: return null
        val link = cellAt(paneId, x, y)?.let(pane.terminal::linkAt) ?: return null
        return pane to link
    }

    private var wheelRemainder = 0f

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            val pane = panes[paneAt(event.x, event.y) ?: return true] ?: return true
            // A positive wheel value means up, toward older lines. Precise wheels and touchpads send
            // parts of a step, which add up.
            wheelRemainder += event.getAxisValue(MotionEvent.AXIS_VSCROLL) * WHEEL_ROWS
            val rows = wheelRemainder.toInt()
            wheelRemainder -= rows
            if (rows != 0) scroll(pane, -rows, event.x, event.y)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    // Where the mouse pointer is, NaN when it isn't over the view, and whether Ctrl is down.
    private var hoverX = Float.NaN
    private var hoverY = Float.NaN
    private var ctrlDown = false

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) {
            hoverX = Float.NaN
            hoverY = Float.NaN
        } else {
            hoverX = event.x
            hoverY = event.y
        }
        val wasUnderlined = hoveredLink() != null
        ctrlDown = event.metaState and KeyEvent.META_CTRL_ON != 0
        if (wasUnderlined || hoveredLink() != null) invalidate()
        super.onHoverEvent(event)
        // Taking hover events keeps them coming while the pointer is over the view.
        return true
    }

    /** Underlines the link under the pointer as soon as Ctrl goes down or up, without waiting for the pointer to move. */
    private fun ctrlChanged(event: KeyEvent) {
        if (event.isCtrlPressed == ctrlDown) return
        ctrlDown = event.isCtrlPressed
        if (hoverX.isNaN()) return
        invalidate()
        // Asks the system to resolve the pointer again, with the new state.
        pointerIcon = null
    }

    /** The link under the mouse pointer while Ctrl is down, which Ctrl+click opens. */
    private fun hoveredLink(): Pair<TerminalPane, Link>? =
        if (ctrlDown && !hoverX.isNaN()) linkUnder(hoverX, hoverY) else null

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon {
        val divider = dividerAt(event.getX(pointerIndex), event.getY(pointerIndex), cellWidth * HALF)
        val type = when {
            divider == null && hoveredLink() != null -> PointerIcon.TYPE_HAND
            divider == null -> PointerIcon.TYPE_TEXT
            divider.group.horizontal -> PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW
            else -> PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW
        }
        return PointerIcon.getSystemIcon(context, type)
    }

    /**
     * Scrolls [pane] by [rows], negative for older lines. Programs that track the mouse get wheel
     * events, and full-screen programs without it get arrow keys, as in other terminals.
     */
    private fun scroll(pane: TerminalPane, rows: Int, x: Float, y: Float) {
        val terminal = pane.terminal
        // One report per row, at most 32 at a time as in iTerm2, sent together.
        val steps = abs(rows).coerceAtMost(MAX_WHEEL_REPORTS)
        when {
            pane.scrollback == 0 && terminal.mouseTracking -> {
                val cell = cellAt(pane.id, x, y) ?: return
                val button = if (rows < 0) Ghostty.Mouse.WHEEL_UP else Ghostty.Mouse.WHEEL_DOWN
                pane.batched { repeat(steps) { pane.mouse(Ghostty.Mouse.PRESS, button, cell, pressed = false) } }
            }

            pane.scrollback == 0 && terminal.alternateScreen -> {
                val key = if (rows < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
                pane.batched { repeat(steps) { pane.key(key, 0) } }
            }

            else -> pane.scrollBy(-rows)
        }
    }

    /** At the newest line of a plain screen, where dragging up has nothing more to show. */
    private fun TerminalPane.atNewestLine() = scrollback == 0 && !terminal.mouseTracking && !terminal.alternateScreen

    /** Puts the touch keyboard away, to see more of the screen. */
    private fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // Selection, copy, and paste

    private fun focus(paneId: String) {
        onFocusPane(paneId)
        requestFocus()
    }

    /** Selects [selection] in [pane], and nothing in the other panes. */
    private fun select(pane: TerminalPane, selection: Selection, touch: Boolean) {
        panes.values.forEach { if (it !== pane) it.select(null) }
        handles = touch
        pane.select(selection)
    }

    /** Clears any selection. Returns true if there was one. */
    private fun clearSelection(): Boolean {
        toolbar?.finish()
        val selected = panes.values.filter { it.selection != null }
        selected.forEach { it.select(null) }
        return selected.isNotEmpty()
    }

    /** Shows Copy and Paste above the selection, or above [at] when given. */
    private fun showToolbar(at: RectF?) {
        val anchor = at ?: selectionBounds() ?: return
        toolbarAnchor = anchor
        toolbarForSelection = at == null
        toolbar?.finish()
        toolbar = startActionMode(
            object : ActionMode.Callback2() {
                override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                    if (selectedLink() != null) menu.add(Menu.NONE, OPEN, Menu.NONE, R.string.open_link)
                    if (selected() != null) menu.add(Menu.NONE, COPY, Menu.NONE, android.R.string.copy)
                    menu.add(Menu.NONE, PASTE, Menu.NONE, android.R.string.paste)
                    return true
                }

                override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

                override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                    when (item.itemId) {
                        OPEN -> selectedLink()?.let { link ->
                            clearSelection()
                            open(link.url)
                        }

                        COPY -> copySelection()

                        PASTE -> onPaste()
                    }
                    mode.finish()
                    return true
                }

                override fun onDestroyActionMode(mode: ActionMode) {
                    if (toolbar === mode) toolbar = null
                }

                override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                    // Follow the selection as it scrolls.
                    val bounds = if (at == null) selectionBounds() ?: toolbarAnchor else toolbarAnchor
                    bounds.roundOut(outRect)
                }
            },
            ActionMode.TYPE_FLOATING
        )
    }

    private fun selected(): TerminalPane? = panes.values.firstOrNull { it.selection != null }

    fun selectedText(): String? = selected()?.let { pane -> pane.selection?.let(pane.terminal::text) }

    /** The link the selection covers exactly, as after a long press on one. */
    private fun selectedLink(): Link? {
        val pane = selected() ?: return null
        val selection = pane.selection ?: return null
        return pane.terminal.linkAt(selection.start)?.takeIf { it.cells == selection }
    }

    /** Copies the selected text, or the address of a selected link, then clears the selection. */
    fun copySelection(): Boolean {
        val text = selectedLink()?.url ?: selectedText() ?: return false
        clearSelection()
        if (text.isNotEmpty()) onCopy(text, false)
        return true
    }

    /** Where the selection is on screen, from the top of its first row to the bottom of its last. */
    private fun selectionBounds(): RectF? {
        val pane = selected() ?: return null
        val selection = pane.selection ?: return null
        val leaf = tree?.leaves()?.firstOrNull { it.id == pane.id } ?: return null
        val r = leaf.rect
        val first = (selection.start.row + pane.scrollback).coerceIn(0, r.rows - 1)
        val last = (selection.end.row + pane.scrollback).coerceIn(0, r.rows - 1)
        val single = selection.start.row == selection.end.row
        return RectF(
            left(r.x + if (single) selection.start.column else 0),
            top(r.y + first),
            left(r.x + if (single) selection.end.column + 1 else r.columns),
            top(r.y + last + 1)
        )
    }

    private fun open(link: String) = onOpenLink(link)

    // Keys and typed text

    private val focused: TerminalPane? get() = panes[focusedId]

    /** Keys and typed text, for the focused pane. */
    val input = TerminalInput { focused }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection = input.connect(this, outAttrs)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        ctrlChanged(event)
        if (moving && keyCode == KeyEvent.KEYCODE_ESCAPE) {
            onMoveEnd()
            return true
        }
        // The cursor shows while typing, then blinks again.
        restartBlink()
        return onShortcut(event) || input.keyDown(keyCode, event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        ctrlChanged(event)
        return input.keyUp(keyCode, event) || super.onKeyUp(keyCode, event)
    }

    private var blinkOn = true

    // Whether the focused pane showed its cursor when last drawn. A hidden cursor needs no drawing to blink.
    private var blinkingCursorShown = false
    private val blink = object : Runnable {
        override fun run() {
            blinkOn = !blinkOn
            if (blinkingCursorShown) invalidate()
            postDelayed(this, BLINK_MS)
        }
    }

    private fun restartBlink() {
        removeCallbacks(blink)
        // Only a cursor blinked off looks different once shown again.
        val wasOff = !blinkOn
        blinkOn = true
        if (cursorBlink && isAttachedToWindow) postDelayed(blink, BLINK_MS)
        if (wasOff) invalidate()
    }

    // Where two fingers started, and whether this gesture already switched tabs.
    private var swipeStart = 0f
    private var swipeSpan = 0f
    private var swiped = false

    /** Switches tabs when two fingers move sideways together, without pinching. */
    private fun swipe(event: MotionEvent) {
        if (event.pointerCount != 2) {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) swiped = false
            return
        }
        val x = (event.getX(0) + event.getX(1)) / 2
        val span = abs(event.getX(0) - event.getX(1)) + abs(event.getY(0) - event.getY(1))
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                swipeStart = x
                swipeSpan = span
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = x - swipeStart
                if (!swiped && abs(dx) > SWIPE_DP * density && abs(span - swipeSpan) < abs(dx) / 2) {
                    swiped = true
                    // Swiping left brings the next tab, as pages turn.
                    onSwipeTab(dx < 0)
                }
            }
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.EditText"
        info.isEditable = true
        val pane = focused ?: return
        val terminal = pane.terminal
        val top = -pane.scrollback
        info.text = terminal.text(Selection(Cell(0, top), Cell(terminal.columns - 1, top + terminal.rows - 1)))
    }

    companion object {
        const val MIN_FONT_SP = 8
        const val MAX_FONT_SP = 32

        private const val INSET_DP = 4
        private const val HALF = 0.5f
        private const val OPAQUE = 255
        private const val DIVIDER_ALPHA = 64
        private const val OUTSIDE_ALPHA = 20
        private const val DROP_ALPHA = 48
        private const val DIVIDER_REACH_DP = 12
        private const val HANDLE_RADIUS_DP = 9
        private const val HANDLE_REACH_DP = 28
        private const val MIN_PANE = 2
        private const val PINCH_STEP = 1.1f
        private const val BLINK_MS = 500L
        private const val SWIPE_DP = 80
        private const val WHEEL_ROWS = 3
        private const val MAX_WHEEL_REPORTS = 32
        private const val COPY = 1
        private const val PASTE = 2
        private const val OPEN = 3
    }
}

/** True when a hardware keyboard is attached and open. */
internal fun Configuration.hasHardwareKeyboard(): Boolean =
    keyboard != Configuration.KEYBOARD_NOKEYS && hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
