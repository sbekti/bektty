package com.bekti.bektty.ui.terminal

import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.find
import com.bekti.bektty.ui.components.TooltipIconButton

/**
 * Finds text in [pane]'s screen and history. The match is selected, so it can be copied.
 * Enter goes to the previous match, up the history, and Shift+Enter to the next. App shortcuts
 * still work, so Ctrl+Shift+C copies the match.
 */
@Composable
internal fun FindBar(pane: TerminalPane?, onShortcut: (KeyEvent) -> Boolean, onClose: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    // The match's number from the top, and how many there are.
    var position by remember { mutableStateOf(0 to 0) }
    val focus = remember { FocusRequester() }

    fun step(older: Boolean, restart: Boolean = false) {
        val pane = pane ?: return
        val matches = pane.emulator.find(query)
        // Search from the selected match, which moves with the text as new lines arrive.
        val from = if (restart) null else pane.selection?.start
        val match = if (older) {
            matches.lastOrNull { from == null || it.start < from } ?: matches.lastOrNull()
        } else {
            matches.firstOrNull { from != null && it.start > from } ?: matches.firstOrNull()
        }
        pane.select(match)
        match?.let { pane.reveal(it.start.row) }
        position = matches.indexOf(match) + 1 to matches.size
    }

    LaunchedEffect(query, pane) {
        pane?.findQuery = query
        step(older = true, restart = true)
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    DisposableEffect(pane) {
        onDispose {
            pane?.select(null)
            pane?.findQuery = null
        }
    }

    CompositionLocalProvider(LocalContentColor provides TerminalForeground) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(painterResource(R.drawable.ic_search), contentDescription = null)
            BasicTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = TerminalForeground),
                cursorBrush = SolidColor(TerminalForeground),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { step(older = true) }),
                decorationBox = { field ->
                    Box {
                        if (query.isEmpty()) {
                            Text(
                                stringResource(R.string.find),
                                style = MaterialTheme.typography.bodyLarge,
                                color = TerminalForeground.copy(alpha = HINT_ALPHA)
                            )
                        }
                        field()
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp)
                    .focusRequester(focus)
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // App shortcuts work here too, except moving between panes, which selects words in a field.
                        val shortcut = Shortcut.of(event.nativeKeyEvent)
                        if (shortcut != null &&
                            shortcut !is Shortcut.FocusPane
                        ) {
                            return@onPreviewKeyEvent onShortcut(event.nativeKeyEvent)
                        }
                        when (event.key) {
                            Key.Escape -> onClose()
                            Key.Enter, Key.NumPadEnter -> step(older = !event.isShiftPressed)
                            else -> return@onPreviewKeyEvent false
                        }
                        true
                    }
            )
            if (query.isNotEmpty()) {
                val (number, count) = position
                Text(
                    if (count ==
                        0
                    ) {
                        stringResource(R.string.find_none)
                    } else {
                        stringResource(R.string.find_count, number, count)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TerminalForeground.copy(alpha = HINT_ALPHA)
                )
            }
            TooltipIconButton(R.drawable.ic_expand_less, stringResource(R.string.find_older), { step(older = true) })
            TooltipIconButton(R.drawable.ic_expand_more, stringResource(R.string.find_newer), { step(older = false) })
            TooltipIconButton(R.drawable.ic_close, stringResource(R.string.close_find), onClose)
        }
    }
}

private const val HINT_ALPHA = 0.6f
