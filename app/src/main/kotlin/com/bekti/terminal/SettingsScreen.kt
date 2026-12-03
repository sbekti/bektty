package com.bekti.terminal

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

internal enum class SettingsPage(val title: String) {
    Home("Settings"),
    Credentials("SSH Keys"),
    Appearance("Appearance"),
    Keyboard("Keyboard & clipboard"),
}

internal const val NEW_HOST = "new"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    workspace: Workspace,
    page: SettingsPage,
    binding: Action?,
    snackbar: SnackbarHostState,
    onPage: (SettingsPage) -> Unit,
    onBinding: (Action?) -> Unit,
    back: () -> Unit,
) {
    BackHandler(onBack = back)
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing, snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(title = { Text(page.title) },
                navigationIcon = { ToolbarButton(R.drawable.ic_back, "Back", back) })
        }) { padding ->
        val content = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
        when (page) {
            SettingsPage.Home -> SettingsColumn(content) {
                SettingsRow("SSH Keys", "Import and manage SSH keys") { onPage(SettingsPage.Credentials) }
                SettingsRow("Appearance", "Text size, colors and pane dimming") { onPage(SettingsPage.Appearance) }
                SettingsRow("Keyboard & clipboard", "Shortcuts and paste confirmation") { onPage(SettingsPage.Keyboard) }
            }
            SettingsPage.Credentials -> CredentialSettings(workspace, content)
            SettingsPage.Appearance -> SettingsColumn(content) {
                ListItem(
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedIconButton(onClick = { workspace.changeFont(-1) }, enabled = workspace.fontSize > 9) {
                                Icon(painterResource(R.drawable.ic_remove), contentDescription = "Smaller text")
                            }
                            Text("${workspace.fontSize} sp", Modifier.widthIn(min = 42.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            OutlinedIconButton(onClick = { workspace.changeFont(1) }, enabled = workspace.fontSize < 30) {
                                Icon(painterResource(R.drawable.ic_add), contentDescription = "Larger text")
                            }
                        }
                    },
                ) { Text("Text size") }
                val dimming = remember { SliderState(workspace.inactivePaneDim.toFloat(), steps = 11, trackRange = 0f..60f) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Dim inactive panes", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("${dimming.value.roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
                }
                Slider(
                    state = dimming,
                    onValueChange = { dimming.value = it },
                    onValueChangeFinished = { workspace.changeInactivePaneDim(dimming.value.roundToInt()) },
                    modifier = Modifier.semantics { contentDescription = "Dim inactive panes" },
                )
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Text("Terminal colors", style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    listOf("Slate", "Midnight", "Paper").forEach { palette ->
                        val selected = workspace.palette == palette
                        ListItem(modifier = Modifier.selectable(selected, role = Role.RadioButton,
                            onClick = { workspace.changePalette(palette) }),
                            leadingContent = { RadioButton(selected, onClick = null) }) { Text(palette) }
                    }
                }
            }
            SettingsPage.Keyboard -> SettingsColumn(content) {
                ListItem(modifier = Modifier.toggleable(workspace.previewMultiline, role = Role.Switch,
                    onValueChange = workspace::changePastePreview),
                    supportingContent = { Text("Review text containing a line break before sending it.") },
                    trailingContent = { Switch(workspace.previewMultiline, onCheckedChange = null) }) {
                    Text("Confirm multiline paste")
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                var resetting by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Keyboard shortcuts", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { resetting = true }) { Text("Reset to defaults") }
                }
                if (resetting) ConfirmRemoval("Reset keyboard shortcuts?", "Your custom bindings will be replaced by the defaults.",
                    "Reset", dismiss = { resetting = false }) { workspace.resetShortcuts(); onBinding(null) }
                Action.entries.forEach { action ->
                    val recording = binding == action
                    ListItem(modifier = Modifier.clickable(onClickLabel = "Change shortcut") { onBinding(action) },
                        supportingContent = if (recording) ({ Text("Press Ctrl or Alt with a key") }) else null,
                        trailingContent = {
                            if (recording) {
                                TextButton(onClick = { workspace.bind(action, null); onBinding(null) }) { Text("Clear") }
                            } else {
                                Text(workspace.bindings[action]?.label() ?: "Disabled")
                            }
                        }) { Text(action.label) }
                }
            }
        }
    }
}

@Composable
private fun SettingsColumn(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun SettingsRow(title: String, detail: String, onClick: () -> Unit) {
    ListItem(modifier = Modifier.clickable(onClick = onClick),
        supportingContent = { Text(detail) }) { Text(title) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostsScreen(
    workspace: Workspace,
    snackbar: SnackbarHostState,
    onConnect: (Host) -> Unit,
    onSettings: () -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<Host?>(null) }
    Scaffold(contentWindowInsets = WindowInsets.safeDrawing, snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(title = { Text("Hosts") }, actions = {
                ToolbarButton(R.drawable.ic_settings, "Settings", onSettings)
                ToolbarButton(R.drawable.ic_add, "Add host") { selected = NEW_HOST }
            })
        }) { padding ->
        SettingsColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (workspace.hosts.isEmpty()) {
                Text("No saved hosts", style = MaterialTheme.typography.titleMedium)
            } else {
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    Column {
                        workspace.hosts.forEachIndexed { index, host ->
                            key(host.id) {
                                if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                                HostRow(host, workspace.hostStatus(host),
                                    open = { onConnect(host) }, edit = { selected = host.id },
                                    delete = { deleting = host }, disconnect = { workspace.disconnectHost(host) })
                            }
                        }
                    }
                }
            }
        }
    }
    val editor = if (selected == NEW_HOST) {
        val id = rememberSaveable { UUID.randomUUID().toString() }
        remember(id) { Host(id = id, label = "", address = "", user = "") }
    } else workspace.hosts.firstOrNull { it.id == selected }
    if (editor != null) key(editor.id) {
        HostEditor(editor, workspace, adding = selected == NEW_HOST, dismiss = { selected = null })
    }
    deleting?.let { host ->
        val connected = workspace.hostStatus(host) in listOf("Connected", "Connecting")
        val detail = if (connected) "This removes the saved profile and disconnects it. Plain shell work may stop."
            else "This removes the saved profile and its password."
        ConfirmRemoval("Delete ${host.label}?", detail, "Delete", dismiss = { deleting = null }) {
            if (selected == host.id) selected = null
            workspace.removeHost(host)
        }
    }
}

@Composable
private fun HostRow(host: Host, status: String?, open: () -> Unit, edit: () -> Unit,
    delete: () -> Unit, disconnect: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val transport = if (host.eternal) "Eternal Terminal" else "SSH"
    ListItem(
        modifier = Modifier.clickable(onClickLabel = if (status == "Connected") "Open terminal" else "Connect", onClick = open)
            .semantics { if (status != null) stateDescription = status },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        leadingContent = {
            val color = when (status) {
                "Connected" -> MaterialTheme.colorScheme.primary
                "Connecting" -> MaterialTheme.colorScheme.tertiary
                else -> MaterialTheme.colorScheme.outlineVariant
            }
            Box(Modifier.size(8.dp).background(color, CircleShape))
        },
        supportingContent = {
            Text(listOfNotNull("${host.user}@${host.address}", transport, status).joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            Box {
                ToolbarButton(R.drawable.ic_more, "Actions for ${host.label}") { menu = true }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Edit") }, onClick = { menu = false; edit() })
                    if (status == "Connected" || status == "Connecting") {
                        DropdownMenuItem(text = { Text("Disconnect") }, onClick = { menu = false; disconnect() })
                    }
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { menu = false; delete() })
                }
            }
        },
    ) {
        Text(host.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostEditor(host: Host, workspace: Workspace, adding: Boolean, dismiss: () -> Unit) {
    var label by rememberSaveable { mutableStateOf(host.label) }
    var address by rememberSaveable { mutableStateOf(host.address) }
    var user by rememberSaveable { mutableStateOf(host.user) }
    var port by rememberSaveable { mutableStateOf(host.port.toString()) }
    var tmux by rememberSaveable { mutableStateOf(host.tmuxIntegration) }
    var session by rememberSaveable { mutableStateOf(host.workspace) }
    var eternal by rememberSaveable { mutableStateOf(host.eternal) }
    var etPort by rememberSaveable { mutableStateOf(host.eternalPort.toString()) }
    var credentialId by rememberSaveable { mutableStateOf(host.credentialId) }
    var trusted by remember(host) { mutableStateOf(workspace.trustedFingerprint(host)) }
    var confirmTrust by remember { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val password = remember { TextFieldState() }
    var clearPassword by rememberSaveable { mutableStateOf(false) }
    val passwordSaved = workspace.store.hasPassword(host)
    val portNumber = port.toIntOrNull()
    val etPortNumber = etPort.toIntOrNull()
    val valid = address.isNotBlank() && user.isNotBlank() && portNumber != null && portNumber in 1..65535 &&
        (!eternal || (etPortNumber != null && etPortNumber in 1..65535)) &&
        (!tmux || session.isNotBlank() && session.none { it == ':' || it == '.' || it.isISOControl() })
    val assigned = workspace.credentials.firstOrNull { it.id == credentialId }

    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false,
    )) {
        Surface(
            Modifier.padding(horizontal = 20.dp, vertical = 12.dp).widthIn(max = 540.dp)
                .fillMaxWidth().heightIn(max = 740.dp),
            shape = AlertDialogDefaults.shape,
            color = AlertDialogDefaults.containerColor,
        ) {
            Column {
                Text(if (adding) "Add host" else "Edit host", Modifier.padding(start = 24.dp, top = 20.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.headlineSmall)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(),
                        label = { Text("Hostname or IP address") }, singleLine = true)
                    OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Username") }, singleLine = true)
                    OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), label = { Text("Display name (optional)") },
                        singleLine = true)

                    KeyImportActions(workspace, onImported = { credentialId = it.id }, onError = { error = it }) { busy, browse, paste ->
                        var selecting by remember { mutableStateOf(false) }
                        ExposedDropdownMenuBox(expanded = selecting, onExpandedChange = { selecting = it && !busy }) {
                            OutlinedTextField(assigned?.label ?: "None", {}, Modifier.fillMaxWidth()
                                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                                label = { Text("SSH key") }, readOnly = true, singleLine = true,
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(selecting) })
                            ExposedDropdownMenu(expanded = selecting, onDismissRequest = { selecting = false }) {
                                DropdownMenuItem(text = { Text("None") }, onClick = { credentialId = null; selecting = false })
                                workspace.credentials.forEach { entry ->
                                    DropdownMenuItem(text = { Text(entry.label) }, onClick = { credentialId = entry.id; selecting = false })
                                }
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text("Import SSH key") }, onClick = { selecting = false; browse() })
                                DropdownMenuItem(text = { Text("Paste SSH key") }, onClick = { selecting = false; paste() })
                            }
                        }
                    }
                    OutlinedSecureTextField(password, Modifier.fillMaxWidth(),
                        label = { Text(if (passwordSaved && !clearPassword) "Replace saved password" else "SSH password (optional)") },
                        supportingText = if (passwordSaved && !clearPassword) ({ Text("Password saved on this device") }) else null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                    if (passwordSaved && !clearPassword) TextButton(onClick = {
                        clearPassword = true
                        password.edit { replace(0, length, "") }
                    }) { Text("Forget saved password") }

                    TextButton(onClick = { options = !options }, modifier = Modifier.semantics {
                        stateDescription = if (options) "Expanded" else "Collapsed"
                    }) { Text(if (options) "Hide connection options" else "Connection options") }

                    if (options) {
                        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth(),
                            label = { Text("SSH port") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        HostSwitch("Eternal Terminal", eternal) { eternal = it }
                        if (eternal) OutlinedTextField(etPort, { etPort = it.filter(Char::isDigit).take(5) }, Modifier.fillMaxWidth(),
                            label = { Text("Eternal Terminal port") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        HostSwitch("tmux integration", tmux) { tmux = it }
                        if (tmux) OutlinedTextField(session, { session = it }, Modifier.fillMaxWidth(),
                            label = { Text("tmux workspace") }, singleLine = true)
                        trusted?.let {
                            Text("Trusted host fingerprint", style = MaterialTheme.typography.labelLarge)
                            Text(it, style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = { confirmTrust = true }) { Text("Clear trusted host key") }
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = dismiss) { Text("Cancel") }
                    Button(enabled = valid, onClick = {
                        val value = host.copy(label = label.trim().ifBlank { address.trim() }, address = address.trim(),
                            user = user.trim(), port = checkNotNull(portNumber), workspace = session.trim().ifBlank { host.workspace },
                            eternal = eternal, eternalPort = etPortNumber ?: host.eternalPort,
                            credentialId = assigned?.id, tmuxIntegration = tmux)
                        val updatedPassword = password.text.toString().takeIf(String::isNotEmpty) ?: "".takeIf { clearPassword }
                        if (workspace.save(value, updatedPassword)) dismiss()
                        else error = "Could not save the password."
                    }) { Text("Save") }
                }
            }
        }
    }
    if (confirmTrust) ConfirmRemoval("Clear trusted host key?", "The next connection will ask you to verify the server fingerprint.",
        "Clear", dismiss = { confirmTrust = false }) { workspace.forgetFingerprint(host); trusted = null }
}

@Composable
private fun HostSwitch(label: String, checked: Boolean, update: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(checked, role = Role.Switch, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = null)
    }
}

@Composable
private fun CredentialSettings(workspace: Workspace, modifier: Modifier) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val credential = workspace.credentials.firstOrNull { it.id == editing }
    var removing by remember { mutableStateOf(false) }
    SettingsColumn(modifier) {
        KeyImportActions(workspace)
        if (workspace.credentials.isEmpty()) Text("No imported SSH keys", style = MaterialTheme.typography.bodyMedium)
        workspace.credentials.forEach { entry ->
            val count = workspace.hosts.count { it.credentialId == entry.id }
            SettingsRow(entry.label, when (count) {
                0 -> "Unassigned"
                1 -> "Assigned to 1 host"
                else -> "Assigned to $count hosts"
            }) { editing = entry.id }
        }
    }
    credential?.let { entry ->
        val dismiss = { editing = null; removing = false }
        if (removing) {
            ConfirmRemoval("Remove ${entry.label}?", "Hosts using this key will prompt for credentials on their next connection.",
                "Remove", dismiss = dismiss) { workspace.removeCredential(entry) }
        } else {
            var label by rememberSaveable(entry.id) { mutableStateOf(entry.label) }
            AlertDialog(onDismissRequest = dismiss, title = { Text("Manage SSH key") }, text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(label, { label = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Key name") })
                    KeyImportActions(workspace, replacement = entry, onImported = { dismiss() })
                    TextButton(onClick = { removing = true }) { Text("Remove SSH key", color = MaterialTheme.colorScheme.error) }
                }
            }, confirmButton = {
                TextButton(enabled = label.isNotBlank(), onClick = {
                    workspace.renameCredential(entry.copy(label = label.trim()))
                    dismiss()
                }) { Text("Save") }
            }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
        }
    }
}

@Composable
private fun KeyImportActions(workspace: Workspace, replacement: SshCredential? = null,
    onImported: (SshCredential) -> Unit = {},
    onError: (String) -> Unit = { workspace.notice = it },
    actions: (@Composable (Boolean, () -> Unit, () -> Unit) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var pasting by rememberSaveable { mutableStateOf(false) }
    var keyName by rememberSaveable { mutableStateOf("") }
    var pasteError by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            try {
                onImported(workspace.importCredential(replacement, uri))
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                onError(failure.message ?: "Could not import the SSH key.")
            } finally {
                importing = false
            }
        }
    }
    val browse = { picker.launch(arrayOf("*/*")) }
    val paste = {
        keyName = replacement?.label.orEmpty()
        pasteError = null
        pasting = true
    }
    if (actions != null) actions(importing, browse, paste)
    else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(enabled = !importing, onClick = browse) {
            Text(if (replacement == null) "Import SSH key" else "Replace from file")
        }
        OutlinedButton(enabled = !importing, onClick = paste) {
            Text(if (replacement == null) "Paste SSH key" else "Replace from clipboard")
        }
    }
    if (pasting) AlertDialog(onDismissRequest = { if (!importing) pasting = false },
        title = { Text(if (replacement == null) "Paste SSH key" else "Replace SSH key?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Copy the contents of an OpenSSH private key, then paste it here.")
                if (replacement == null) OutlinedTextField(keyName, { keyName = it.take(80) }, Modifier.fillMaxWidth(),
                    singleLine = true, label = { Text("Key name") })
                pasteError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = {
            TextButton(enabled = !importing && keyName.isNotBlank(), onClick = {
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val value = clip?.let { if (it.itemCount > 0) it.getItemAt(0).text else null }
                if (value.isNullOrBlank()) pasteError = "Your clipboard has no text to import."
                else scope.launch {
                    importing = true
                    try {
                        val key = workspace.importPastedCredential(keyName, replacement, value)
                        pasting = false
                        onImported(key)
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        pasteError = failure.message ?: "Could not import the SSH key."
                    } finally { importing = false }
                }
            }) { Text(if (replacement == null) "Paste and import" else "Paste and replace") }
        }, dismissButton = {
            TextButton(enabled = !importing, onClick = { pasting = false }) { Text("Cancel") }
        })
}

@Composable
private fun ConfirmRemoval(title: String, message: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = { confirm(); dismiss() }) { Text(action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
