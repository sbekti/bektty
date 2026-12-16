package com.bekti.bektty.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import java.text.NumberFormat

/** How much history terminals keep, and how they handle the clipboard, notifications, gestures, and the bell. */
@Composable
fun TerminalSettingsScreen(access: SettingsAccess, onBack: (() -> Unit)?) {
    val settings = access.settings
    SettingsPage(stringResource(R.string.terminal), onBack) {
        SectionTitle(stringResource(R.string.scrollback))
        HelpText(stringResource(R.string.scrollback_summary))
        val choices = Settings.SCROLLBACK_CHOICES
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
            choices.forEachIndexed { index, lines ->
                SegmentedButton(
                    selected = settings.scrollbackLines == lines,
                    onClick = { access.update { it.copy(scrollbackLines = lines) } },
                    shape = SegmentedButtonDefaults.itemShape(index, choices.size)
                ) {
                    Text(NumberFormat.getIntegerInstance().format(lines))
                }
            }
        }

        SectionTitle(stringResource(R.string.clipboard))
        SwitchRow(
            stringResource(R.string.remote_copy),
            stringResource(R.string.remote_copy_summary),
            settings.remoteCopy
        ) { on -> access.update { it.copy(remoteCopy = on) } }
        SwitchRow(
            stringResource(R.string.confirm_paste),
            stringResource(R.string.confirm_paste_summary),
            settings.confirmPaste
        ) { on -> access.update { it.copy(confirmPaste = on) } }
        SwitchRow(
            stringResource(R.string.copy_on_select),
            stringResource(R.string.copy_on_select_summary),
            settings.copyOnSelect
        ) { on -> access.update { it.copy(copyOnSelect = on) } }

        SectionTitle(stringResource(R.string.notifications))
        SwitchRow(
            stringResource(R.string.notify_programs),
            stringResource(R.string.notify_programs_summary),
            settings.notifications
        ) { on -> access.update { it.copy(notifications = on) } }

        SwitchRow(
            stringResource(R.string.keep_screen_on),
            stringResource(R.string.keep_screen_on_summary),
            settings.keepScreenOn
        ) { on ->
            access.update { it.copy(keepScreenOn = on) }
        }

        SectionTitle(stringResource(R.string.gestures))
        SwitchRow(
            stringResource(R.string.gesture_swipe_tabs),
            stringResource(R.string.gesture_swipe_tabs_summary),
            settings.swipeTabs
        ) { on ->
            access.update { it.copy(swipeTabs = on) }
        }
        SwitchRow(stringResource(R.string.gesture_double_tap), null, settings.doubleTapPaste) { on ->
            access.update { it.copy(doubleTapPaste = on) }
        }
        SwitchRow(stringResource(R.string.gesture_pinch), null, settings.pinchToZoom) { on ->
            access.update { it.copy(pinchToZoom = on) }
        }
        SwitchRow(
            stringResource(R.string.gesture_hide_keyboard),
            stringResource(R.string.gesture_hide_keyboard_summary),
            settings.scrollHidesKeyboard
        ) { on -> access.update { it.copy(scrollHidesKeyboard = on) } }

        SectionTitle(stringResource(R.string.bell))
        SwitchRow(
            stringResource(R.string.vibrate_on_bell),
            stringResource(R.string.vibrate_on_bell_summary),
            settings.vibrateOnBell
        ) { on -> access.update { it.copy(vibrateOnBell = on) } }
    }
}
