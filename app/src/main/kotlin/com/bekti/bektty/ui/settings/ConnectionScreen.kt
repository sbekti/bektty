package com.bekti.bektty.ui.settings

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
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
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.components.ConfirmDialog

/**
 * What happens to sessions that outlive the app: reopening them when it starts, what they do while
 * the device is locked, how long the server keeps a disconnected Eternal Terminal session, and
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

        SectionTitle(stringResource(R.string.while_locked))
        HelpText(stringResource(R.string.while_locked_summary))
        SwitchRow(
            stringResource(R.string.pause_output),
            stringResource(R.string.pause_output_summary),
            settings.pauseOutputWhileLocked
        ) { on -> access.update { it.copy(pauseOutputWhileLocked = on) } }
        ListItem(supportingContent = { Text(stringResource(R.string.disconnect_after_summary)) }) {
            Text(stringResource(R.string.disconnect_after))
        }
        val disconnectChoices = Settings.DisconnectAfter.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            disconnectChoices.forEachIndexed { index, choice ->
                SegmentedButton(
                    selected = settings.disconnectAfter == choice,
                    onClick = { access.update { it.copy(disconnectAfter = choice) } },
                    shape = SegmentedButtonDefaults.itemShape(index, disconnectChoices.size)
                ) {
                    Text(choice.label())
                }
            }
        }
        BackgroundBatteryRow()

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

@Composable
private fun Settings.DisconnectAfter.label(): String = when (val minutes = minutes) {
    null -> stringResource(R.string.never)

    0 -> stringResource(R.string.now)

    else -> if (minutes % MINUTES_PER_HOUR == 0) {
        pluralStringResource(R.plurals.hours, minutes / MINUTES_PER_HOUR, minutes / MINUTES_PER_HOUR)
    } else {
        pluralStringResource(R.plurals.minutes_short, minutes, minutes)
    }
}

private const val MINUTES_PER_HOUR = 60

/** How Android lets BekTTY use the battery in the background, in the words of Android's settings. */
private enum class BackgroundUsage(@StringRes val summary: Int) {
    Restricted(R.string.background_restricted),
    Optimized(R.string.background_optimized),
    Unrestricted(R.string.background_unrestricted);

    companion object {
        fun of(context: Context): BackgroundUsage = when {
            context.getSystemService(ActivityManager::class.java).isBackgroundRestricted -> Restricted

            context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) ->
                Unrestricted

            else -> Optimized
        }
    }
}

/** BekTTY's [BackgroundUsage], with a button to change it. It updates when the user comes back. */
@Composable
private fun BackgroundBatteryRow() {
    val context = LocalContext.current
    var usage by remember { mutableStateOf(BackgroundUsage.of(context)) }
    LifecycleResumeEffect(Unit) {
        usage = BackgroundUsage.of(context)
        onPauseOrDispose {}
    }
    ListItem(
        supportingContent = { Text(stringResource(usage.summary)) },
        trailingContent = {
            TextButton(onClick = { context.startActivity(changeIntent(context, usage)) }) {
                Text(stringResource(R.string.change))
            }
        }
    ) {
        Text(stringResource(R.string.background_battery))
    }
}

// From Optimized, Android's own dialog makes BekTTY Unrestricted in one step. BekTTY is installed from
// source, not Google Play, and asks only when the user taps the button. Other changes are on App info.
@SuppressLint("BatteryLife")
private fun changeIntent(context: Context, usage: BackgroundUsage): Intent {
    val app = "package:${context.packageName}".toUri()
    return if (usage == BackgroundUsage.Optimized) {
        Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
    } else {
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    }
}
