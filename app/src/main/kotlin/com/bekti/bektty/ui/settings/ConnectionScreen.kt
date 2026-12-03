package com.bekti.bektty.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.components.ConfirmDialog

/**
 * What happens to sessions that outlive the app: reopening them when it starts, how long the server
 * keeps a disconnected Eternal Terminal session, and forgetting the [saved] ones.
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

        SectionTitle(stringResource(R.string.eternal_terminal))
        Text(
            stringResource(R.string.eternal_timeout_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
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
