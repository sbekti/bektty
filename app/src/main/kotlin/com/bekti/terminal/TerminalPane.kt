package com.bekti.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.InputDevice
import android.view.Menu
import android.view.MenuItem
import android.view.ViewConfiguration
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.terminal.KeyHandler
import com.termux.terminal.TerminalEmulator
import com.termux.terminal.TerminalOutput
import com.termux.terminal.TextStyle
import com.termux.view.TerminalRenderer
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class TerminalPalette(val foreground: Int, val background: Int)

internal fun terminalPalette(name: String): TerminalPalette = when (name) {
    "Paper" -> TerminalPalette(0xff252c35.toInt(), 0xffeae8e2.toInt())
    "Midnight" -> TerminalPalette(0xffcfdae8.toInt(), 0xff07121f.toInt())
    else -> TerminalPalette(0xffd6dbe4.toInt(), 0xff101217.toInt())
}

class TerminalPane(
    val host: Host,
    var send: (ByteArray) -> Unit = {},
    var resizeRemote: (Int, Int) -> Unit = { _, _ -> },
) {
    var title by mutableStateOf(host.label)
    var status by mutableStateOf("Connecting")
    var connectionError by mutableStateOf<String?>(null)
    var focused by mutableStateOf(false)
    var softCtrl by mutableStateOf(false)
    var observer: (() -> Unit)? = null
    var historyMode by mutableStateOf(false)
    val screen get() = if (historyMode) emulator.primaryBuffer else emulator.screen
    var applicationKeyMode = 0
    var remotePaste: ((String) -> Unit)? = null
    var remoteKey: ((String) -> Unit)? = null
    var scroll by mutableIntStateOf(0)
        private set
    var viewportRows = Int.MAX_VALUE
    val visibleRows get() = minOf(viewportRows, emulator.mRows)
    private val liveTopRow get() = (emulator.cursorRow + 1 - visibleRows).coerceAtLeast(0)
    val topRow get() = (liveTopRow + scroll).coerceIn(-screen.activeTranscriptRows, liveTopRow)

    private val terminalOutput = object : TerminalOutput() {
        override fun write(data: ByteArray, offset: Int, count: Int) {
            if (status == "Connected") send(data.copyOfRange(offset, offset + count))
        }
        override fun titleChanged(oldTitle: String?, newTitle: String?) {
            title = newTitle?.filterNot(Char::isISOControl)?.take(100)?.takeIf(String::isNotBlank) ?: host.label
        }
        override fun onCopyTextToClipboard(text: String?) = Unit
        override fun onPasteTextFromClipboard() = Unit
        override fun onBell() = Unit
        override fun onColorsChanged() = Unit
    }
    var colorScheme = "Slate"
        private set

    var emulator = newEmulator(80, 24)
        private set

    private fun newEmulator(columns: Int, rows: Int) =
        TerminalEmulator(terminalOutput, columns, rows, 8, 16, 10_000, null).apply {
            val palette = terminalPalette(colorScheme)
            mColors.setTheme(palette.foreground, palette.background)
        }

    fun applyScheme(scheme: String) {
        colorScheme = scheme
        val palette = terminalPalette(scheme)
        emulator.mColors.setTheme(palette.foreground, palette.background)
        observer?.invoke()
    }

    fun reset(columns: Int, rows: Int) {
        emulator = newEmulator(columns.coerceAtLeast(2), rows.coerceAtLeast(2))
        scroll = 0
        observer?.invoke()
    }

    fun receive(bytes: ByteArray) {
        val previousTop = topRow
        emulator.clearScrollCounter()
        emulator.append(bytes, bytes.size)
        if (scroll < 0) scrollTo(previousTop - emulator.scrollCounter - liveTopRow)
        else observer?.invoke()
    }

    fun scrollTo(row: Int) {
        scroll = row.coerceIn(-screen.activeTranscriptRows - liveTopRow, 0)
        observer?.invoke()
    }

    fun sendText(text: String) = terminalOutput.write(text)

    fun jumpToLive() {
        historyMode = false
        scrollTo(0)
    }

    fun paste(text: String) {
        if (status != "Connected") return
        jumpToLive()
        val remote = remotePaste
        if (remote == null) emulator.paste(text) else remote(text)
    }

    fun search(query: String, fromRow: Int = topRow + visibleRows - 1): Int? {
        if (query.isBlank()) return null
        val earliest = -screen.activeTranscriptRows
        var end = fromRow.coerceAtMost(emulator.mRows - 1)
        while (end >= earliest) {
            var start = end
            while (start > earliest && screen.getLineWrap(start - 1)) start--
            if (screen.getSelectedText(0, start, emulator.mColumns - 1, end).contains(query, ignoreCase = true)) {
                scrollTo(start - liveTopRow)
                return start
            }
            end = start - 1
        }
        return null
    }
}

class TerminalView(context: Context) : View(context) {
    private var renderer = makeRenderer(14)
    private var sizeSp = 14
    private var model: TerminalPane? = null
    private var lastScrollPosition = 0
    private val redraw: () -> Unit = {
        val position = computeVerticalScrollOffset()
        if (lastScrollPosition != position && model?.scroll != 0) awakenScrollBars()
        lastScrollPosition = position
        postInvalidateOnAnimation()
    }
    private var selectingFrom: Pair<Int, Int>? = null
    private var selectingTo: Pair<Int, Int>? = null
    private var wheelRemainder = 0f
    private var touchRemainder = 0f
    private var accentKey = 0
    var autoResize = true
    private var horizontalOffset = 0f
    var onFocusPane: () -> Unit = {}
    var onPaste: () -> Unit = {}
    var onPasteText: (String) -> Unit = {}
    var onZoom: (Int) -> Unit = {}

    private var selectionMode: ActionMode? = null
    private var touchHandles = false
    private var draggingHandle: Boolean? = null
    private var wordAnchor: Pair<Pair<Int, Int>, Pair<Int, Int>>? = null
    private var pointerStart: Pair<Int, Int>? = null
    private var pointerDownX = 0f
    private var pointerDownY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff83b5f2.toInt() }
    private val density get() = resources.displayMetrics.density

    private var multitouch = false
    private val zoom = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val factor = detector.scaleFactor
            if (factor in .93f..1.07f) return false
            onZoom(if (factor > 1f) 1 else -1)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            clearSelection()
            requestFocus()
            onFocusPane()
            val configuration = resources.configuration
            if (e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                (configuration.keyboard == android.content.res.Configuration.KEYBOARD_NOKEYS ||
                    configuration.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES)) {
                context.getSystemService(InputMethodManager::class.java).showSoftInput(this@TerminalView, InputMethodManager.SHOW_IMPLICIT)
            }
            invalidate()
            return performClick()
        }

        override fun onLongPress(e: MotionEvent) {
            requestFocus()
            onFocusPane()
            val cell = position(e)
            wordAnchor = wordAt(cell)
            selectingFrom = wordAnchor?.first
            selectingTo = wordAnchor?.second
            touchHandles = selectingFrom != null
            showSelectionToolbar(cell)
            invalidate()
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            val pane = model ?: return false
            if (selectingFrom != null || selectionMode != null) clearSelection()
            if (!autoResize && abs(distanceX) > abs(distanceY)) { pan(distanceX); return true }
            touchRemainder += distanceY / renderer.fontLineSpacing
            val lines = touchRemainder.toInt()
            touchRemainder -= lines
            if (lines != 0) pane.scrollTo(pane.scroll + lines)
            return true
        }
    })

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        isVerticalScrollBarEnabled = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun makeRenderer(sp: Int): TerminalRenderer {
        val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp.toFloat(), resources.displayMetrics)
        return TerminalRenderer(px.roundToInt().coerceAtLeast(8), Typeface.MONOSPACE)
    }

    fun isBoundTo(pane: TerminalPane): Boolean = model === pane

    fun bind(pane: TerminalPane, fontSize: Int, resize: Boolean) {
        val changed = model !== pane || sizeSp != fontSize || autoResize != resize
        if (model !== pane) {
            clearSelection()
            detachObserver()
            model = pane
            horizontalOffset = 0f
            pane.observer = redraw
        }
        if (sizeSp != fontSize) {
            sizeSp = fontSize
            renderer = makeRenderer(fontSize)
        }
        autoResize = resize
        if (changed) post { updateGrid() }
    }

    private fun detachObserver() {
        model?.let { if (it.observer === redraw) it.observer = null }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        model?.observer = redraw
    }

    override fun onDetachedFromWindow() {
        clearSelection()
        detachObserver()
        super.onDetachedFromWindow()
    }

    private fun updateGrid() {
        val pane = model ?: return
        if (width == 0 || height == 0) return
        val cellWidth = renderer.fontWidth
        val cellHeight = renderer.fontLineSpacing
        val cols = ((width - inset * 2) / cellWidth).toInt().coerceAtLeast(2)
        val rows = ((height - inset * 2) / cellHeight).coerceAtLeast(2)
        if (autoResize && (pane.emulator.mColumns != cols || pane.emulator.mRows != rows)) {
            pane.emulator.resize(cols, rows, cellWidth.roundToInt(), cellHeight)
            pane.resizeRemote(cols, rows)
            pane.scrollTo(pane.scroll)
        }
        pane.viewportRows = rows
        pane.scrollTo(pane.scroll)
        invalidate()
    }

    private val inset get() = (8 * resources.displayMetrics.density).roundToInt()
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = updateGrid()

    override fun onDraw(canvas: Canvas) {
        val pane = model ?: return
        canvas.save()
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(pane.emulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_BACKGROUND])
        canvas.translate(inset.toFloat() - horizontalOffset, inset.toFloat())
        val selection = sortedSelection()
        renderer.render(pane.emulator, canvas, pane.topRow, pane.visibleRows,
            selection?.first?.second ?: Int.MIN_VALUE, selection?.second?.second ?: Int.MIN_VALUE,
            selection?.first?.first ?: 0, selection?.second?.first ?: -1, pane.historyMode, pane.focused)
        canvas.restore()
        if (touchHandles && selection != null) {
            for ((cell, end) in listOf(selection.first to false, selection.second to true)) {
                val (x, y) = handlePosition(cell, end)
                if (y > 0 && y < height) {
                    canvas.drawRect(x - density, y - 8 * density, x + density, y, handlePaint)
                    canvas.drawCircle(x, y, 6 * density, handlePaint)
                }
            }
        }
    }

    private fun position(event: MotionEvent): Pair<Int, Int> = position(event.x, event.y)

    private fun position(x: Float, y: Float): Pair<Int, Int> {
        val pane = model ?: return 0 to 0
        val col = ((x - inset + horizontalOffset) / renderer.fontWidth).toInt().coerceIn(0, pane.emulator.mColumns - 1)
        val row = (((y - inset) / renderer.fontLineSpacing).toInt() + pane.topRow)
            .coerceIn(-pane.screen.activeTranscriptRows, pane.emulator.mRows - 1)
        return col to row
    }

    private fun cellOrder(first: Pair<Int, Int>, second: Pair<Int, Int>): Int =
        first.second.compareTo(second.second).takeIf { it != 0 } ?: first.first.compareTo(second.first)

    private fun sortedSelection(): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
        val start = selectingFrom ?: return null
        val end = selectingTo ?: return null
        return if (cellOrder(start, end) <= 0) start to end else end to start
    }

    private fun wordAt(cell: Pair<Int, Int>): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
        val pane = model ?: return null
        val (column, row) = cell
        fun hasText(x: Int) = pane.screen.getSelectedText(x, row, x, row).isNotBlank()
        if (!hasText(column)) return null
        var start = column
        var end = column
        while (start > 0 && hasText(start - 1)) start--
        while (end < pane.emulator.mColumns - 1 && hasText(end + 1)) end++
        return (start to row) to (end to row)
    }

    private fun selectedText(): String? {
        val (first, last) = sortedSelection() ?: return null
        val pane = model ?: return null
        val minimum = -pane.screen.activeTranscriptRows
        return pane.screen.getSelectedText(first.first, first.second.coerceAtLeast(minimum),
            last.first, last.second.coerceAtLeast(minimum)).takeIf(String::isNotEmpty)
    }

    fun copySelection(): Boolean {
        val text = selectedText() ?: return false
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Terminal selection", text))
        clearSelection()
        return true
    }

    private fun clearSelection() {
        selectingFrom = null
        selectingTo = null
        touchHandles = false
        selectionMode?.finish()
        selectionMode = null
        invalidate()
    }

    private fun handlePosition(cell: Pair<Int, Int>, end: Boolean): Pair<Float, Float> {
        val row = cell.second - (model?.topRow ?: 0)
        val x = inset + (cell.first + if (end) 1 else 0) * renderer.fontWidth - horizontalOffset
        val y = inset + (row + 1) * renderer.fontLineSpacing + 3 * density
        return x to y
    }

    private fun handleAt(event: MotionEvent): Boolean? {
        if (!touchHandles) return null
        val selection = sortedSelection() ?: return null
        for ((cell, end) in listOf(selection.first to false, selection.second to true)) {
            val (x, y) = handlePosition(cell, end)
            if (abs(event.x - x) <= 18 * density && abs(event.y - y) <= 18 * density) return end
        }
        return null
    }

    private fun showSelectionToolbar(cell: Pair<Int, Int>) {
        selectionMode?.let {
            it.invalidate()
            it.invalidateContentRect()
            return
        }
        selectionMode = startActionMode(object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(Menu.NONE, android.R.id.copy, 0, android.R.string.copy).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(Menu.NONE, android.R.id.paste, 1, android.R.string.paste).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.findItem(android.R.id.copy).isVisible = selectingFrom != null
                menu.findItem(android.R.id.paste).isEnabled = model?.status == "Connected"
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = when (item.itemId) {
                android.R.id.copy -> copySelection()
                android.R.id.paste -> { clearSelection(); onPaste(); true }
                else -> false
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (selectionMode == mode) {
                    selectionMode = null
                    selectingFrom = null
                    selectingTo = null
                    touchHandles = false
                    invalidate()
                }
            }

            override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
                val (start, end) = sortedSelection() ?: (cell to cell)
                val (left, firstBottom) = handlePosition(start, false)
                val (right, bottom) = handlePosition(end, true)
                val top = (firstBottom - renderer.fontLineSpacing).toInt().coerceIn(0, height)
                val sameRow = start.second == end.second
                outRect.set(if (sameRow) left.toInt().coerceIn(0, width) else inset, top,
                    if (sameRow) right.toInt().coerceIn(0, width) else (width - inset).coerceAtLeast(inset),
                    bottom.toInt().coerceIn(top, height))
            }
        }, ActionMode.TYPE_FLOATING)
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun pointerEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                onFocusPane()
                if ((event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0) {
                    showSelectionToolbar(position(event))
                } else {
                    clearSelection()
                    pointerStart = position(event)
                    pointerDownX = event.x
                    pointerDownY = event.y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val start = pointerStart ?: return true
                if (selectingFrom != null || abs(event.x - pointerDownX) > touchSlop ||
                    abs(event.y - pointerDownY) > touchSlop) {
                    selectingFrom = start
                    selectingTo = position(event)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> pointerStart = null
        }
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE) || event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
            return pointerEvent(event)
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            multitouch = false
            wordAnchor = null
            draggingHandle = handleAt(event)
            if (draggingHandle != null) return true
            onFocusPane()
            requestFocus()
        }
        draggingHandle?.let { end ->
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val (first, last) = sortedSelection() ?: return true
                    val x = if (end) event.x - renderer.fontWidth / 2 else event.x
                    val cell = position(x, event.y - 8 * density)
                    selectingFrom = if (!end && cellOrder(cell, last) <= 0) cell else first
                    selectingTo = if (end && cellOrder(cell, first) >= 0) cell else last
                    selectionMode?.invalidateContentRect()
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> draggingHandle = null
            }
            return true
        }
        zoom.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN && !multitouch) {
            multitouch = true
            clearSelection()
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            gesture.onTouchEvent(cancel)
            cancel.recycle()
        }
        wordAnchor?.let { (first, last) ->
            if (event.actionMasked == MotionEvent.ACTION_MOVE && !multitouch) {
                val cell = position(event)
                selectingFrom = if (cellOrder(cell, first) < 0) cell else first
                selectingTo = if (cellOrder(cell, last) > 0) cell else last
                selectionMode?.invalidateContentRect()
                invalidate()
                return true
            }
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) wordAnchor = null
        }
        return multitouch || gesture.onTouchEvent(event) || event.actionMasked == MotionEvent.ACTION_UP
    }

    override fun computeVerticalScrollRange(): Int = model?.let { it.screen.activeTranscriptRows + it.emulator.mRows } ?: 0
    override fun computeVerticalScrollExtent(): Int = model?.visibleRows ?: 0
    override fun computeVerticalScrollOffset(): Int = model?.let { it.topRow + it.screen.activeTranscriptRows } ?: 0

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val pane = model ?: return super.onGenericMotionEvent(event)
        if (event.action == MotionEvent.ACTION_BUTTON_PRESS && event.actionButton == MotionEvent.BUTTON_PRIMARY) {
            onFocusPane()
            requestFocus()
            return true
        }
        if (event.action == MotionEvent.ACTION_BUTTON_PRESS && event.actionButton == MotionEvent.BUTTON_SECONDARY) {
            requestFocus()
            onFocusPane()
            showSelectionToolbar(position(event))
            return true
        }
        if (event.action != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (event.metaState and KeyEvent.META_CTRL_ON != 0 && vertical != 0f) {
            onZoom(if (vertical > 0f) 1 else -1)
            return true
        }
        if (!autoResize) pan(event.getAxisValue(MotionEvent.AXIS_HSCROLL) * -renderer.fontWidth * 3)
        wheelRemainder += vertical
        val ticks = wheelRemainder.toInt().coerceIn(-16, 16)
        wheelRemainder -= ticks
        if (ticks != 0) {
            if (!pane.historyMode && pane.scroll == 0 && pane.emulator.isMouseTrackingActive) {
                val (x, y) = position(event)
                repeat(abs(ticks)) { pane.emulator.sendMouseEvent(if (ticks > 0) 64 else 65, x + 1, y + 1, true) }
            } else pane.scrollTo(pane.scroll - ticks * 3)
        }
        return true
    }

    private fun pan(delta: Float) {
        val pane = model ?: return
        val limit = (pane.emulator.mColumns * renderer.fontWidth + inset * 2 - width).coerceAtLeast(0f)
        horizontalOffset = (horizontalOffset + delta).coerceIn(0f, limit)
        invalidate()
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): BaseInputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                model?.let { pane ->
                    val value = text?.toString().orEmpty()
                    if (value.length > 1 && value.any { it == '\n' || it == '\r' }) {
                        pane.softCtrl = false
                        onPasteText(value)
                        return true
                    }
                    pane.jumpToLive()
                    if (pane.softCtrl && value.length == 1 && value[0].code in 64..127) {
                        pane.sendText((value[0].code and 31).toChar().toString())
                    } else pane.sendText(value)
                    pane.softCtrl = false
                }
                return true
            }

            override fun performContextMenuAction(id: Int): Boolean = when (id) {
                android.R.id.copy -> copySelection()
                android.R.id.paste, android.R.id.pasteAsPlainText -> { onPaste(); true }
                else -> super.performContextMenuAction(id)
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                model?.sendText("\u007f".repeat(beforeLength.coerceIn(0, 128)))
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val pane = model ?: return super.onKeyDown(keyCode, event)
        val meta = (if (event.isCtrlPressed || pane.softCtrl) KeyHandler.KEYMOD_CTRL else 0) or
            (if (event.isAltPressed) KeyHandler.KEYMOD_ALT else 0) or
            (if (event.isShiftPressed) KeyHandler.KEYMOD_SHIFT else 0)
        if (keyCode == KeyEvent.KEYCODE_ENTER && event.isShiftPressed && pane.remoteKey != null) {
            pane.jumpToLive()
            pane.remoteKey?.invoke("S-Enter")
            return true
        }
        val code = KeyHandler.getCode(keyCode, meta, pane.emulator.isCursorKeysApplicationMode, pane.emulator.isKeypadApplicationMode)
        if (code != null) {
            pane.jumpToLive()
            pane.sendText(code)
            pane.softCtrl = false
            return true
        }
        var unicode = event.getUnicodeChar(event.metaState and
            (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv())
        if (unicode and KeyCharacterMap.COMBINING_ACCENT != 0) {
            accentKey = unicode and KeyCharacterMap.COMBINING_ACCENT_MASK
            return true
        }
        if (unicode == 0 || event.isMetaPressed) return super.onKeyDown(keyCode, event)
        if (accentKey != 0) {
            unicode = KeyCharacterMap.getDeadChar(accentKey, unicode).takeIf { it != 0 } ?: unicode
            accentKey = 0
        }
        if (meta and KeyHandler.KEYMOD_CTRL != 0 && unicode in 64..127) unicode = unicode and 31
        val prefix = if (event.isAltPressed) "\u001b" else ""
        pane.jumpToLive()
        pane.sendText(prefix + String(Character.toChars(unicode)))
        pane.softCtrl = false
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.EditText"
        info.isEditable = true
        val pane = model ?: return
        info.contentDescription = "${pane.title}, ${pane.status}"
        val end = (pane.topRow + pane.visibleRows - 1).coerceAtMost(pane.emulator.mRows - 1)
        info.text = pane.screen.getSelectedText(0, pane.topRow, pane.emulator.mColumns - 1, end)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (selectingFrom != null) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_COPY)
        if (pane.status == "Connected") info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val pane = model ?: return super.performAccessibilityAction(action, arguments)
        return when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { pane.scrollTo(pane.scroll - pane.emulator.mRows); true }
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { pane.scrollTo(pane.scroll + pane.emulator.mRows); true }
            AccessibilityNodeInfo.ACTION_COPY -> copySelection()
            AccessibilityNodeInfo.ACTION_PASTE -> { onPaste(); true }
            else -> super.performAccessibilityAction(action, arguments)
        }
    }
}
