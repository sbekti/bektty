package com.bekti.bektty.ui.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.ListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.components.ConfirmDialog

/**
 * What happens to sessions that outlive the app: reopening them when it starts, what they do while
 * the screen is off, how long the server keeps a disconnected Eternal Terminal session, and
 * forgetting the [saved] ones.
 */
@Composable
fun ConnectionScreen(access: SettingsAccess, saved: Int, onForget: () -> Unit, onBack: (() -> Unit)?) {
    val settings = access.settings
    var forgetting by rememberSaveable { mutableStateOf(false) }
    SettingsPage(stringResource(R.string.connection), onBack) {
        SectionTitle(stringResource(R.string.on_launch))
        SwitchRow(
            stringResource(R.string.reconnect_on_launch),
            stringResource(R.string.reconnect_on_launch_summary),
            settings.reconnectOnLaunch
        ) { on -> access.update { it.copy(reconnectOnLaunch = on) } }

        SectionTitle(stringResource(R.string.screen_off))
        Settings.ScreenOff.entries.forEach { choice ->
            val selected = settings.screenOff == choice
            ListItem(
                leadingContent = { RadioButton(selected = selected, onClick = null) },
                supportingContent = { Text(stringResource(choice.summary())) },
                modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                    access.update { it.copy(screenOff = choice) }
                }
            ) {
                Text(stringResource(choice.label()))
            }
        }
        BatteryOptimizationRow()

        SectionTitle(stringResource(R.string.eternal_terminal))
        HelpText(stringResource(R.string.eternal_timeout_summary))
        val choices = Settings.ETERNAL_TIMEOUT_CHOICES
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
            choices.forEachIndexed { index, hours ->
                SegmentedButton(
                    selected = settings.eternalTimeoutHours == hours,
                    onClick = { access.update { it.copy(eternalTimeoutHours = hours) } },
                    shape = SegmentedButtonDefaults.itemShape(index, choices.size)
                ) {
                    Text(timeoutLabel(hours))
                }
            }
        }

        SectionTitle(stringResource(R.string.saved_sessions))
        ListItem(
            supportingContent = {
                Text(
                    if (saved == 0) {
                        stringResource(R.string.no_saved_sessions)
                    } else {
                        pluralStringResource(R.plurals.saved_sessions_summary, saved, saved)
                    }
                )
            },
            trailingContent = {
                TextButton(onClick = { forgetting = true }, enabled = saved > 0) {
                    Text(stringResource(R.string.forget))
                }
            }
        ) {
            Text(stringResource(R.string.forget_saved_sessions))
        }
    }

    if (forgetting) {
        ConfirmDialog(
            title = stringResource(R.string.forget_saved_sessions_title),
            text = stringResource(R.string.forget_saved_sessions_body),
            confirmLabel = stringResource(R.string.forget),
            onConfirm = onForget,
            onDismiss = { forgetting = false }
        )
    }
}

@Composable
private fun timeoutLabel(hours: Int): String = when {
    hours == 0 -> stringResource(R.string.no_limit)
    hours % HOURS_PER_DAY == 0 -> pluralStringResource(R.plurals.days, hours / HOURS_PER_DAY, hours / HOURS_PER_DAY)
    else -> pluralStringResource(R.plurals.hours, hours, hours)
}

private const val HOURS_PER_DAY = 24

/**
 * Whether Android may pause BekTTY in deep sleep, with a button to change it. Android asks the user,
 * and the status updates when they come back.
 */
@Composable
private fun BatteryOptimizationRow() {
    val context = LocalContext.current
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var exempt by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    LifecycleResumeEffect(Unit) {
        exempt = power.isIgnoringBatteryOptimizations(context.packageName)
        onPauseOrDispose {}
    }
    ListItem(
        supportingContent = {
            Text(stringResource(if (exempt) R.string.battery_optimization_off else R.string.battery_optimization_on))
        },
        trailingContent = {
            TextButton(onClick = { context.startActivity(batteryOptimizationIntent(context, exempt)) }) {
                Text(stringResource(if (exempt) R.string.settings else R.string.turn_off))
            }
        }
    ) {
        Text(stringResource(R.string.battery_optimization))
    }
}

// BekTTY is installed from source, not Google Play, and asks only when the user taps the button.
@SuppressLint("BatteryLife")
private fun batteryOptimizationIntent(context: Context, exempt: Boolean): Intent = if (exempt) {
    Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
} else {
    Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
}

private fun Settings.ScreenOff.label(): Int = when (this) {
    Settings.ScreenOff.StayConnected -> R.string.screen_off_stay_connected
    Settings.ScreenOff.StayAwake -> R.string.screen_off_stay_awake
    Settings.ScreenOff.DisconnectAfter15Minutes -> R.string.screen_off_disconnect_15
    Settings.ScreenOff.DisconnectAfter1Hour -> R.string.screen_off_disconnect_60
}

private fun Settings.ScreenOff.summary(): Int = when (this) {
    Settings.ScreenOff.StayConnected -> R.string.screen_off_stay_connected_summary

    Settings.ScreenOff.StayAwake -> R.string.screen_off_stay_awake_summary

    Settings.ScreenOff.DisconnectAfter15Minutes, Settings.ScreenOff.DisconnectAfter1Hour ->
        R.string.screen_off_disconnect_summary
}
