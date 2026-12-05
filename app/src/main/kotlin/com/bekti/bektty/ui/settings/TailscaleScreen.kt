package com.bekti.bektty.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bekti.bektty.R
import com.bekti.bektty.session.Tailnet
import com.bekti.bektty.session.TailnetStatus
import com.bekti.bektty.terminal.openLink
import com.bekti.bektty.ui.components.ConfirmDialog
import com.bekti.bektty.ui.components.FormDialog
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.copyText
import kotlinx.coroutines.launch

/** BekTTY's own Tailscale node: the switch, the account, this device's name, and how it connects. */
@Composable
fun TailscaleScreen(access: SettingsAccess, onBack: (() -> Unit)?) {
    val settings = access.settings
    val status by Tailnet.status.collectAsStateWithLifecycle(TailnetStatus())
    val running = status.state == TailnetStatus.RUNNING
    var editingHostname by rememberSaveable { mutableStateOf(false) }
    SettingsPage(stringResource(R.string.tailscale), onBack) {
        SwitchRow(
            stringResource(R.string.use_tailscale),
            stringResource(R.string.use_tailscale_summary),
            settings.tailscaleEnabled
        ) { on -> access.update { it.copy(tailscaleEnabled = on) } }
        if (!settings.tailscaleEnabled) return@SettingsPage

        SectionTitle(stringResource(R.string.tailscale_account))
        AccountRow(status)

        SectionTitle(stringResource(R.string.tailscale_this_device))
        ListItem(
            supportingContent = { Text(settings.tailscaleHostname.ifBlank { Tailnet.defaultHostname }) },
            trailingContent = {
                TooltipIconButton(R.drawable.ic_edit, stringResource(R.string.edit), { editingHostname = true })
            }
        ) { Text(stringResource(R.string.tailscale_hostname)) }
        status.address?.takeIf { running }?.let { AddressRow(it) }

        SectionTitle(stringResource(R.string.tailscale_routing))
        SwitchRow(
            stringResource(R.string.tailscale_subnet_routes),
            stringResource(R.string.tailscale_subnet_routes_summary),
            settings.tailscaleSubnetRoutes
        ) { on -> access.update { it.copy(tailscaleSubnetRoutes = on) } }
        SwitchRow(
            stringResource(R.string.tailscale_dns),
            stringResource(R.string.tailscale_dns_summary),
            settings.tailscaleDns
        ) { on -> access.update { it.copy(tailscaleDns = on) } }

        if (!running) return@SettingsPage
        SectionTitle(stringResource(R.string.tailscale_tailnet))
        status.relay?.let { ValueRow(stringResource(R.string.tailscale_nearest_relay), it) }
        ValueRow(
            stringResource(R.string.tailscale_devices),
            pluralStringResource(R.plurals.tailscale_devices_visible, status.peers, status.peers)
        )

        if (status.connections.isNotEmpty()) {
            SectionTitle(stringResource(R.string.tailscale_connections))
            status.connections.forEach { ValueRow(it.name, pathLabel(it.path)) }
            HelpText(stringResource(R.string.tailscale_connections_help))
        }
    }

    if (editingHostname) {
        HostnameDialog(
            hostname = settings.tailscaleHostname,
            onSave = { hostname -> access.update { it.copy(tailscaleHostname = hostname) } },
            onDismiss = { editingHostname = false }
        )
    }
}

/** Who the node is signed in as, with the one action that fits: sign in, or sign out. */
@Composable
private fun AccountRow(status: TailnetStatus) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var signInFailed by rememberSaveable { mutableStateOf(false) }
    var signingOut by rememberSaveable { mutableStateOf(false) }
    val (title, summary) = when (status.state) {
        TailnetStatus.RUNNING -> stringResource(R.string.tailscale_signed_in) to status.user

        TailnetStatus.NEEDS_LOGIN -> stringResource(R.string.tailscale_signed_out) to stringResource(
            if (signInFailed) R.string.tailscale_sign_in_failed else R.string.tailscale_signed_out_summary
        )

        TailnetStatus.NEEDS_APPROVAL -> stringResource(R.string.tailscale_needs_approval) to
            stringResource(R.string.tailscale_needs_approval_summary)

        else -> stringResource(R.string.tailscale_connecting) to null
    }
    ListItem(
        leadingContent = { Icon(painterResource(R.drawable.ic_tailscale), contentDescription = null) },
        supportingContent = summary?.let {
            {
                Text(it, color = if (signInFailed) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        trailingContent = {
            when (status.state) {
                TailnetStatus.RUNNING -> TextButton(onClick = { signingOut = true }) {
                    Text(stringResource(R.string.tailscale_sign_out))
                }

                TailnetStatus.NEEDS_LOGIN -> FilledTonalButton(onClick = {
                    scope.launch {
                        val url = Tailnet.login()
                        signInFailed = url == null || !context.openLink(url)
                    }
                }) { Text(stringResource(R.string.tailscale_sign_in)) }

                TailnetStatus.NEEDS_APPROVAL -> Unit

                else -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
            }
        }
    ) { Text(title) }

    if (signingOut) {
        ConfirmDialog(
            title = stringResource(R.string.tailscale_sign_out_title),
            text = stringResource(R.string.tailscale_sign_out_body),
            confirmLabel = stringResource(R.string.tailscale_sign_out),
            onConfirm = { scope.launch { Tailnet.logout() } },
            onDismiss = { signingOut = false }
        )
    }
}

@Composable
private fun AddressRow(address: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    ListItem(
        supportingContent = { Text(address) },
        trailingContent = {
            TooltipIconButton(
                R.drawable.ic_content_copy,
                stringResource(R.string.tailscale_copy_address),
                { scope.launch { clipboard.copyText(address) } }
            )
        }
    ) { Text(stringResource(R.string.tailscale_address)) }
}

/** A row that shows a value under its label, as Settings > About does. */
@Composable
private fun ValueRow(label: String, value: String) {
    ListItem(supportingContent = { Text(value) }) { Text(label) }
}

@Composable
private fun HostnameDialog(hostname: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(hostname) }
    val valid = value.isBlank() || Tailnet.hostname(value) == value.trim()
    FormDialog(
        title = stringResource(R.string.tailscale_hostname),
        confirmLabel = stringResource(R.string.save),
        onConfirm = {
            if (valid) {
                onSave(value.trim())
                onDismiss()
            }
        },
        onDismiss = onDismiss
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            singleLine = true,
            isError = !valid,
            placeholder = { Text(Tailnet.defaultHostname) },
            supportingText = {
                Text(
                    if (valid) {
                        stringResource(R.string.tailscale_hostname_help, Tailnet.defaultHostname)
                    } else {
                        stringResource(R.string.tailscale_hostname_invalid)
                    }
                )
            },
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun pathLabel(path: String): String = stringResource(
    when (path) {
        "direct" -> R.string.tailscale_direct
        "peer-relay" -> R.string.tailscale_peer_relay
        else -> R.string.tailscale_relay
    }
)
