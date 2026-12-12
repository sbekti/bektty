package com.bekti.bektty.ui.terminal

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.terminal.KeySequence
import com.bekti.bektty.terminal.StickyModifiers
import com.bekti.bektty.terminal.StickyModifiers.Companion.next
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keys that touch keyboards lack, in one row above the keyboard. Settings chooses [keys] and their
 * order. Ctrl and Alt apply to the next key, or stay on after a second tap. Arrows repeat while
 * held. On narrow screens the row scrolls sideways.
 */
@Composable
internal fun ExtraKeys(
    keys: List<ExtraKey>,
    modifiers: StickyModifiers,
    panelOpen: Boolean,
    onSend: (KeySequence) -> Unit,
    onPaste: () -> Unit,
    onPanel: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp)) {
        // Every key at least a touch target wide, sharing any extra space.
        val width = maxOf(MIN_KEY_WIDTH, maxWidth / keys.size.coerceAtLeast(1))
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            keys.forEach { key ->
                val name = key.name()
                when (key) {
                    is ExtraKey.Modifier -> {
                        val ctrl = key.id == ExtraKey.CTRL
                        val state = if (ctrl) modifiers.ctrl else modifiers.alt
                        Key(
                            name,
                            width,
                            repeats = false,
                            on = state != StickyModifiers.State.Off,
                            locked = state == StickyModifiers.State.Locked,
                            onPress = { if (ctrl) modifiers.ctrl = state.next() else modifiers.alt = state.next() }
                        ) { color -> Cap(key, color) }
                    }

                    is ExtraKey.Action -> {
                        val panel = key.id == ExtraKey.SHORTCUTS
                        Key(
                            name,
                            width,
                            repeats = false,
                            on = panel && panelOpen,
                            onPress = if (panel) onPanel else onPaste
                        ) { color ->
                            Cap(key, color)
                        }
                    }

                    is ExtraKey.Send -> Key(name, width, key.repeats, onPress = { onSend(key.sequence) }) { color ->
                        Cap(key, color)
                    }
                }
            }
        }
    }
}

/** A key's [ExtraKey.cap] or [ExtraKey.icon]. */
@Composable
internal fun Cap(key: ExtraKey, color: Color) {
    val icon = key.icon
    if (icon != null) {
        Icon(painterResource(icon), contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
    } else {
        Text(
            key.cap.orEmpty(),
            style = MaterialTheme.typography.labelLarge,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * One key. It presses when the finger lifts, or repeats while held, and doesn't take focus, so
 * the terminal keeps the keyboard open.
 */
@Composable
private fun Key(
    description: String,
    width: Dp,
    repeats: Boolean,
    on: Boolean = false,
    locked: Boolean = false,
    onPress: () -> Unit,
    content: @Composable (color: Color) -> Unit
) {
    val view = LocalView.current
    val press by rememberUpdatedState(onPress)
    fun fire() {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        press()
    }
    val lockedLabel = stringResource(R.string.key_locked)
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .semantics {
                contentDescription = description
                role = Role.Button
                if (on) selected = true
                if (locked) stateDescription = lockedLabel
                onClick {
                    press()
                    true
                }
            }
            .pointerInput(repeats) {
                coroutineScope {
                    awaitEachGesture {
                        awaitFirstDown()
                        var held = false
                        val repeat = if (repeats) {
                            launch {
                                delay(REPEAT_DELAY_MS)
                                held = true
                                while (true) {
                                    fire()
                                    delay(REPEAT_INTERVAL_MS)
                                }
                            }
                        } else {
                            null
                        }
                        // Null when the touch became a scroll of the row, which presses nothing.
                        val up = waitForUpOrCancellation()
                        repeat?.cancel()
                        if (up != null && !held) fire()
                    }
                }
            }
            // After the pointer input, so the gap between keys still counts toward the 48 dp touch target.
            .padding(2.dp)
            .background(if (on) TerminalForeground else TerminalBackground, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        content(if (on) TerminalBackground else TerminalForeground)
        if (locked) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 6.dp)
                    .size(width = 16.dp, height = 2.dp)
                    .background(TerminalBackground, RoundedCornerShape(1.dp))
            )
        }
    }
}

private val MIN_KEY_WIDTH = 48.dp
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L
