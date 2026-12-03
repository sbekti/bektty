package com.bekti.bektty.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.util.TypedValue
import android.view.GestureDetector
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.core.graphics.withTranslation
import com.termux.terminal.KeyHandler
import com.termux.view.TerminalRenderer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Draws one tab: its panes at their cell positions, with dividers between them and inactive panes
 * dimmed. Sends keys and typed text to the focused pane, and scrolls the pane under the finger.
 */
class TerminalView(context: Context) : View(context) {
    /** Called with the grid size, in cells, that fits the view. */
    var onGrid: (columns: Int, rows: Int) -> Unit = { _, _ -> }

    /** Called when the user taps or clicks a pane. */
    var onFocusPane: (String) -> Unit = {}

    private var tree: SplitTree? = null
    private var panes: Map<String, TerminalPane> = emptyMap()
    private var focusedId = ""

    private var fontSizeSp = 0
    private lateinit var renderer: TerminalRenderer
    private val cellWidth get() = renderer.fontWidth
    private val cellHeight get() = renderer.fontLineSpacing
    private val inset = (INSET_DP * resources.displayMetrics.density).roundToInt()
    private val redraw: () -> Unit = ::postInvalidateOnAnimation

    private val dividerPaint = Paint().apply {
        color = TerminalTheme.FOREGROUND
        alpha = DIVIDER_ALPHA
        strokeWidth = resources.displayMetrics.density
    }
    private val dimPaint = Paint().apply {
        color = TerminalTheme.BACKGROUND
        alpha = (TerminalTheme.INACTIVE_DIM * OPAQUE).roundToInt()
    }

    private var scrollRemainder = 0f
    private var scrollPane: String? = null
    private var deadKey = 0

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                scrollPane = paneAt(e.x, e.y)
                scrollRemainder = 0f
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                paneAt(e.x, e.y)?.let(onFocusPane)
                requestFocus()
                if (!hasHardwareKeyboard()) {
                    context.getSystemService(InputMethodManager::class.java).showSoftInput(this@TerminalView, 0)
                }
                return performClick()
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                val pane = panes[scrollPane ?: return false] ?: return false
                scrollRemainder += distanceY / cellHeight
                val rows = scrollRemainder.toInt()
                scrollRemainder -= rows
                // Dragging down shows older lines, like dragging a page.
                if (rows != 0) scroll(pane, rows, e2.x, e2.y)
                return true
            }
        }
    )

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setFontSize(DEFAULT_FONT_SP)
    }

    private fun setFontSize(sp: Int) {
        if (sp == fontSizeSp) return
        fontSizeSp = sp
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), resources.displayMetrics)
        renderer = TerminalRenderer(px.roundToInt(), Typeface.MONOSPACE)
        reportGrid()
        invalidate()
    }

    /** Shows [tree] with [panes], [focusedId] being the pane that gets input. */
    fun show(tree: SplitTree, panes: Map<String, TerminalPane>, focusedId: String) {
        this.panes.values.forEach { if (it.onChange === redraw) it.onChange = null }
        this.tree = tree
        this.panes = panes
        this.focusedId = focusedId
        if (isAttachedToWindow) panes.values.forEach { it.onChange = redraw }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        panes.values.forEach { it.onChange = redraw }
    }

    override fun onDetachedFromWindow() {
        panes.values.forEach { if (it.onChange === redraw) it.onChange = null }
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = reportGrid()

    private fun reportGrid() {
        if (width == 0 || height == 0) return
        val columns = ((width - inset * 2) / cellWidth).toInt()
        val rows = (height - inset * 2) / cellHeight
        if (columns > 0 && rows > 0) onGrid(columns, rows)
    }

    override fun onDraw(canvas: Canvas) {
        // Compose hosts views without clipping, so stay inside this view's bounds.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(TerminalTheme.BACKGROUND)
        val tree = tree ?: return
        val leaves = tree.leaves()
        for (leaf in leaves) {
            val pane = panes[leaf.id] ?: continue
            val rect = leaf.rect
            val width = rect.columns * cellWidth
            val height = (rect.rows * cellHeight).toFloat()
            canvas.withTranslation(inset + rect.x * cellWidth, (inset + rect.y * cellHeight).toFloat()) {
                clipRect(0f, 0f, width, height)
                val focused = leaf.id == focusedId
                renderer.render(
                    pane.emulator, this, -pane.scrollback, rect.rows,
                    NO_SELECTION, NO_SELECTION, 0, -1, false, focused
                )
                if (!focused && leaves.size > 1) drawRect(0f, 0f, width, height, dimPaint)
            }
        }
        drawDividers(canvas, tree)
    }

    /** Draws a line through the middle of each one-cell gap between panes. */
    private fun drawDividers(canvas: Canvas, node: SplitTree) {
        if (node !is SplitTree.Group) return
        for (child in node.children.dropLast(1)) {
            val r = child.rect
            if (node.horizontal) {
                val x = inset + (r.x + r.columns + HALF) * cellWidth
                canvas.drawLine(x, top(node.rect.y), x, top(node.rect.y + node.rect.rows), dividerPaint)
            } else {
                val y = top(r.y + r.rows) + cellHeight * HALF
                canvas.drawLine(left(node.rect.x), y, left(node.rect.x + node.rect.columns), y, dividerPaint)
            }
        }
        node.children.forEach { drawDividers(canvas, it) }
    }

    private fun left(column: Int) = inset + column * cellWidth

    private fun top(row: Int) = (inset + row * cellHeight).toFloat()

    private fun paneAt(x: Float, y: Float): String? {
        val column = ((x - inset) / cellWidth).toInt()
        val row = ((y - inset) / cellHeight).toInt()
        val leaves = tree?.leaves().orEmpty()
        return leaves.firstOrNull { leaf ->
            val r = leaf.rect
            column in r.x until r.x + r.columns && row in r.y until r.y + r.rows
        }?.id ?: leaves.minByOrNull { leaf ->
            // A tap on a divider or the margin goes to the nearest pane.
            val r = leaf.rect
            abs(column - (r.x + r.columns / 2)) + abs(row - (r.y + r.rows / 2))
        }?.id
    }

    /**
     * Scrolls [pane] by [rows], negative for older lines. Programs that track the mouse get wheel
     * events, and full-screen programs without it get arrow keys, as in other terminals.
     */
    private fun scroll(pane: TerminalPane, rows: Int, x: Float, y: Float) {
        val emulator = pane.emulator
        when {
            pane.scrollback == 0 && emulator.isMouseTrackingActive -> {
                val leaf = tree?.leaves()?.firstOrNull { it.id == pane.id } ?: return
                val column = ((x - inset) / cellWidth).toInt() - leaf.rect.x + 1
                val row = ((y - inset) / cellHeight).toInt() - leaf.rect.y + 1
                val button = if (rows < 0) WHEEL_UP else WHEEL_DOWN
                repeat(abs(rows)) { emulator.sendMouseEvent(button, column, row, true) }
            }

            pane.scrollback == 0 && emulator.isAlternateBufferActive -> {
                val key = if (rows < 0) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_DOWN
                val code = KeyHandler.getCode(key, 0, emulator.isCursorKeysApplicationMode, false)
                repeat(abs(rows)) { pane.type(code) }
            }

            else -> pane.scrollBy(-rows)
        }
    }

    // performClick runs from the tap gesture in onSingleTapUp.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean = gestures.onTouchEvent(event) || super.onTouchEvent(event)

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            val pane = panes[paneAt(event.x, event.y) ?: return true] ?: return true
            val ticks = event.getAxisValue(MotionEvent.AXIS_VSCROLL).roundToInt()
            // A positive wheel value means up, toward older lines.
            if (ticks != 0) scroll(pane, -ticks * WHEEL_ROWS, event.x, event.y)
            return true
        }
        if (event.action == MotionEvent.ACTION_BUTTON_PRESS) {
            paneAt(event.x, event.y)?.let(onFocusPane)
            requestFocus()
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    private fun hasHardwareKeyboard(): Boolean = resources.configuration.let {
        it.keyboard != Configuration.KEYBOARD_NOKEYS && it.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    }

    private val focused: TerminalPane? get() = panes[focusedId]

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // Character-based input: no suggestions or composing, so each key reaches the terminal at once.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true), PendingText {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flush(editable)
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flush(editable)
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val pending = editable
                if (pending.isNullOrEmpty()) {
                    repeat(beforeLength.coerceIn(0, MAX_DELETE)) { focused?.type(byteArrayOf(DELETE)) }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun flush() = flush(editable)

            private fun flush(pending: Editable?) {
                if (pending.isNullOrEmpty()) return
                val text = pending.toString().replace('\n', '\r')
                pending.clear()
                focused?.type(text)
            }
        }.also { input = it }
    }

    /** Text a keyboard is still composing, which must reach the terminal before later keys. */
    private interface PendingText {
        fun flush()
    }

    private var input: PendingText? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val pane = focused ?: return super.onKeyDown(keyCode, event)
        input?.flush()
        val emulator = pane.emulator
        val modifiers = (if (event.isCtrlPressed) KeyHandler.KEYMOD_CTRL else 0) or
            (if (event.isAltPressed) KeyHandler.KEYMOD_ALT else 0) or
            (if (event.isShiftPressed) KeyHandler.KEYMOD_SHIFT else 0)
        KeyHandler.getCode(keyCode, modifiers, emulator.isCursorKeysApplicationMode, emulator.isKeypadApplicationMode)
            ?.let { code ->
                pane.type(code)
                return true
            }
        val meta =
            event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        var char = event.getUnicodeChar(meta)
        if (char and KeyCharacterMap.COMBINING_ACCENT != 0) {
            deadKey = char and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (char == 0 || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        if (deadKey != 0) {
            char = KeyCharacterMap.getDeadChar(deadKey, char).takeIf { it != 0 } ?: char
            deadKey = 0
        }
        if (event.isCtrlPressed && char in CONTROL_RANGE) char = char and CONTROL_MASK
        pane.type((if (event.isAltPressed) "\u001b" else "") + String(Character.toChars(char)))
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.EditText"
        info.isEditable = true
        val pane = focused ?: return
        val emulator = pane.emulator
        info.text = emulator.screen.getSelectedText(
            0,
            -pane.scrollback,
            emulator.mColumns - 1,
            -pane.scrollback + emulator.mRows - 1
        )
    }

    private companion object {
        const val DEFAULT_FONT_SP = 14
        const val INSET_DP = 4
        const val HALF = 0.5f
        const val OPAQUE = 255
        const val DIVIDER_ALPHA = 64
        const val NO_SELECTION = Int.MIN_VALUE
        const val WHEEL_UP = 64
        const val WHEEL_DOWN = 65
        const val WHEEL_ROWS = 3
        const val MAX_DELETE = 128
        const val DELETE: Byte = 0x7f
        val CONTROL_RANGE = 64..127
        const val CONTROL_MASK = 31
    }
}
