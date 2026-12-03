package com.bekti.bektty.ui.terminal

import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import androidx.annotation.DrawableRes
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.terminal.StickyModifiers
import com.bekti.bektty.terminal.StickyModifiers.Companion.next
import com.bekti.bektty.terminal.TerminalInput
import com.termux.terminal.KeyHandler
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keys that touch keyboards lack, in one row above the keyboard, chosen for shells and coding
 * agents: Esc stops Claude Code and Codex, and Shift+Tab switches Claude Code's mode. Ctrl and Alt
 * apply to the next key, or stay on after a second tap. Arrows repeat while held. On narrow
 * screens the row scrolls sideways.
 */
@Composable
internal fun ExtraKeys(input: TerminalInput?, modifiers: StickyModifiers, onPaste: () -> Unit) {
    fun key(code: Int, mods: Int = 0): () -> Unit = { input?.sendKey(code, mods) }
    fun text(text: String): () -> Unit = { input?.sendText(text) }
    BoxWithConstraints(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp)) {
        // Every key at least a touch target wide, sharing any extra space.
        val width = maxOf(MIN_KEY_WIDTH, maxWidth / KEY_COUNT)
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextKey("Esc", width, onPress = key(KeyEvent.KEYCODE_ESCAPE))
            TextKey("Tab", width, onPress = key(KeyEvent.KEYCODE_TAB))
            TextKey("⇧Tab", width, stringResource(R.string.key_shift_tab), key(KeyEvent.KEYCODE_TAB, SHIFT))
            ModifierKey("Ctrl", width, modifiers.ctrl) { modifiers.ctrl = modifiers.ctrl.next() }
            ModifierKey("Alt", width, modifiers.alt) { modifiers.alt = modifiers.alt.next() }
            TextKey("^C", width, stringResource(R.string.key_interrupt), text("\u0003"))
            IconKey(
                R.drawable.ic_chevron_left,
                stringResource(R.string.key_left),
                width,
                key(KeyEvent.KEYCODE_DPAD_LEFT)
            )
            IconKey(R.drawable.ic_expand_less, stringResource(R.string.key_up), width, key(KeyEvent.KEYCODE_DPAD_UP))
            IconKey(
                R.drawable.ic_expand_more,
                stringResource(R.string.key_down),
                width,
                key(KeyEvent.KEYCODE_DPAD_DOWN)
            )
            IconKey(
                R.drawable.ic_chevron_right,
                stringResource(R.string.key_right),
                width,
                key(KeyEvent.KEYCODE_DPAD_RIGHT)
            )
            TextKey("/", width, onPress = text("/"))
            TextKey("~", width, onPress = text("~"))
            TextKey("-", width, onPress = text("-"))
            TextKey("|", width, onPress = text("|"))
            IconKey(R.drawable.ic_content_paste, stringResource(R.string.paste), width, onPaste, repeats = false)
        }
    }
}

@Composable
private fun TextKey(cap: String, width: Dp, description: String = cap, onPress: () -> Unit) =
    Key(description, width, repeats = false, onPress = onPress) { color ->
        Text(cap, style = MaterialTheme.typography.labelLarge, color = color)
    }

/** Ctrl or Alt: filled while on, with a bar under the label while locked. */
@Composable
private fun ModifierKey(cap: String, width: Dp, state: StickyModifiers.State, onPress: () -> Unit) =
    Key(cap, width, repeats = false, state = state, onPress = onPress) { color ->
        Text(cap, style = MaterialTheme.typography.labelLarge, color = color)
    }

@Composable
private fun IconKey(
    @DrawableRes icon: Int,
    description: String,
    width: Dp,
    onPress: () -> Unit,
    repeats: Boolean = true
) = Key(description, width, repeats, onPress = onPress) { color ->
    Icon(painterResource(icon), contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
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
    state: StickyModifiers.State = StickyModifiers.State.Off,
    onPress: () -> Unit,
    content: @Composable (color: Color) -> Unit
) {
    val view = LocalView.current
    val press by rememberUpdatedState(onPress)
    fun fire() {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        press()
    }
    val on = state != StickyModifiers.State.Off
    val locked = state == StickyModifiers.State.Locked
    val lockedLabel = stringResource(R.string.key_locked)
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .padding(2.dp)
            .background(if (on) TerminalForeground else TerminalBackground, RoundedCornerShape(8.dp))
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
            },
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
private const val KEY_COUNT = 15
private const val SHIFT = KeyHandler.KEYMOD_SHIFT
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L
