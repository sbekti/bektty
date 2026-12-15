package com.bekti.bektty.ui.hosts

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SshKey
import com.bekti.bektty.ui.components.FormDialog
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.copyText
import com.bekti.bektty.ui.keys.AddKeyMenuItems
import com.bekti.bektty.ui.keys.KeyActions
import com.bekti.bektty.ui.keys.KeyAdder
import com.bekti.bektty.ui.keys.KeyAdderDialog
import com.bekti.bektty.ui.keys.keyTypeLabel
import com.bekti.bektty.ui.keys.rememberKeyAdder
import kotlinx.coroutines.launch

/**
 * Adds or edits a host. [initial] is a new [Host] when adding. [initialPassword] is the
 * saved password, shown hidden so the user can change or clear it.
 */
@Composable
fun HostFormDialog(
    initial: Host,
    initialPassword: String,
    isNew: Boolean,
    hosts: List<Host>,
    keys: List<SshKey>,
    keyActions: KeyActions,
    onSave: (Host, String) -> Unit,
    onDismiss: () -> Unit
) {
    val name = rememberTextFieldState(initial.name)
    val address = rememberTextFieldState(initial.address)
    val port = rememberTextFieldState(initial.port.toString())
    val username = rememberTextFieldState(initial.username)
    // Not saveable, so the secret stays out of the state Android keeps for the screen.
    val password = remember { TextFieldState(initialPassword) }
    val etPort = rememberTextFieldState(initial.eternalTerminalPort.toString())
    val session = rememberTextFieldState(initial.session)
    val rexPort = rememberTextFieldState(initial.rexPort.toString())
    val uploadFolder = rememberTextFieldState(initial.uploadFolder)
    var auth by rememberSaveable { mutableStateOf(initial.auth) }
    var keyId by rememberSaveable { mutableStateOf(initial.keyId) }
    var eternalTerminal by rememberSaveable { mutableStateOf(initial.eternalTerminal) }
    var multiplexer by rememberSaveable { mutableStateOf(initial.multiplexer) }
    var rexTransport by rememberSaveable { mutableStateOf(initial.rexTransport) }
    var jumpHostId by rememberSaveable { mutableStateOf(initial.jumpHostId) }
    var agentForwarding by rememberSaveable { mutableStateOf(initial.agentForwarding) }
    var agentKeys by rememberSaveable { mutableStateOf(initial.agentKeys) }
    var agentApproval by rememberSaveable { mutableStateOf(initial.agentApproval) }
    var advanced by rememberSaveable {
        mutableStateOf(
            initial.eternalTerminal || initial.multiplexer != Host.Multiplexer.None || initial.jumpHostId != null ||
                initial.agentForwarding ||
                initial.uploadFolder != Host.DEFAULT_UPLOAD_FOLDER
        )
    }
    var submitted by rememberSaveable { mutableStateOf(false) }
    var keyError by rememberSaveable { mutableStateOf<Int?>(null) }
    val keyAdder = rememberKeyAdder(
        actions = keyActions,
        onAdded = { key, _ ->
            keyId = key.id
            keyError = null
        },
        onError = { keyError = it }
    )

    // Each field's problem, or null. Shown only after the first Save, so the form doesn't scold while typing.
    val required = stringResource(R.string.error_required)
    val badPort = stringResource(R.string.error_port)
    fun checkPort(text: CharSequence) = if (text.toString().toIntOrNull() in 1..65535) null else badPort
    val addressProblem = when {
        address.text.isBlank() -> required
        address.text.any(Char::isWhitespace) -> stringResource(R.string.error_no_spaces)
        else -> null
    }
    val portProblem = checkPort(port.text)
    val usernameProblem = if (username.text.isBlank()) required else null
    val keyMissing = auth == Host.Auth.Key && keys.none { it.id == keyId }
    val keyProblem = if (keyMissing) stringResource(R.string.error_choose_key) else null
    // Rex runs the shells itself, so Eternal Terminal and agent forwarding don't reach them.
    val rex = multiplexer == Host.Multiplexer.Rex
    val etPortProblem = if (eternalTerminal && !rex) checkPort(etPort.text) else null
    val rexPortProblem = if (rex && rexTransport == Host.RexTransport.Tailscale) checkPort(rexPort.text) else null
    val advancedValid = etPortProblem == null && rexPortProblem == null
    val valid = advancedValid && listOf(addressProblem, portProblem, usernameProblem, keyProblem).all { it == null }
    fun shown(problem: String?) = problem.takeIf { submitted }

    fun save() {
        submitted = true
        if (!valid) {
            if (!advancedValid) advanced = true
            return
        }
        val host = initial.copy(
            name = name.text.toString().trim(),
            address = address.text.toString().trim(),
            port = port.text.toString().toInt(),
            username = username.text.toString().trim(),
            auth = auth,
            keyId = keyId.takeIf { auth == Host.Auth.Key },
            eternalTerminal = eternalTerminal && !rex,
            eternalTerminalPort = etPort.text.toString().toIntOrNull() ?: Host.DEFAULT_ET_PORT,
            multiplexer = multiplexer,
            session = session.text.toString().trim(),
            rexTransport = rexTransport,
            rexPort = rexPort.text.toString().toIntOrNull() ?: Host.DEFAULT_REX_PORT,
            jumpHostId = jumpHostId,
            agentForwarding = agentForwarding && !rex,
            // Only key sign-in has a key of its own to offer.
            agentKeys = if (auth == Host.Auth.Key) agentKeys else Host.AgentKeys.AllKeys,
            agentApproval = agentApproval,
            uploadFolder = uploadFolder.text.toString().trim().ifEmpty { Host.DEFAULT_UPLOAD_FOLDER }
        )
        onSave(host, password.text.toString())
    }

    val firstField = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (isNew) firstField.requestFocus() }

    FormDialog(
        title = stringResource(if (isNew) R.string.add_host else R.string.edit_host),
        confirmLabel = stringResource(R.string.save),
        onConfirm = ::save,
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FormField(
                    state = address,
                    label = R.string.field_host,
                    error = shown(addressProblem),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                    modifier = Modifier.weight(1f).focusRequester(firstField)
                )
                FormField(
                    state = port,
                    label = R.string.field_port,
                    error = shown(portProblem),
                    keyboard = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.width(112.dp)
                )
            }
            FormField(
                state = username,
                label = R.string.field_username,
                error = shown(usernameProblem),
                keyboard = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Next
                )
            )
            FormField(
                state = name,
                label = R.string.field_name,
                hint = stringResource(R.string.field_name_hint),
                keyboard = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    imeAction = ImeAction.Next
                )
            )

            Text(
                stringResource(R.string.sign_in_with),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 8.dp)
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                Host.Auth.entries.forEachIndexed { index, option ->
                    SegmentedButton(
                        selected = auth == option,
                        onClick = { auth = option },
                        shape = SegmentedButtonDefaults.itemShape(index, Host.Auth.entries.size)
                    ) {
                        val label = when (option) {
                            Host.Auth.Password -> R.string.auth_password
                            Host.Auth.Key -> R.string.auth_key
                        }
                        Text(stringResource(label))
                    }
                }
            }
            when (auth) {
                Host.Auth.Password -> PasswordField(password)

                Host.Auth.Key -> KeyPicker(
                    keys = keys,
                    selectedId = keyId,
                    error = keyError?.let { stringResource(it) } ?: shown(keyProblem),
                    onSelect = { keyId = it },
                    adder = keyAdder
                )
            }

            HorizontalDivider(Modifier.padding(top = 8.dp))
            AdvancedHeader(expanded = advanced, onToggle = { advanced = !advanced })
            AnimatedVisibility(advanced) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Choices(
                        label = R.string.multiplexer,
                        choices = Host.Multiplexer.entries,
                        selected = multiplexer,
                        text = {
                            when (it) {
                                Host.Multiplexer.None -> R.string.multiplexer_none
                                Host.Multiplexer.Tmux -> R.string.multiplexer_tmux
                                Host.Multiplexer.Rex -> R.string.multiplexer_rex
                            }
                        },
                        hint = when (multiplexer) {
                            Host.Multiplexer.None -> null
                            Host.Multiplexer.Tmux -> R.string.multiplexer_tmux_hint
                            Host.Multiplexer.Rex -> R.string.multiplexer_rex_hint
                        },
                        onSelect = { multiplexer = it }
                    )
                    if (multiplexer != Host.Multiplexer.None) {
                        FormField(
                            state = session,
                            label = R.string.field_session,
                            hint = stringResource(R.string.field_session_hint),
                            keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii)
                        )
                    }
                    if (rex) {
                        Choices(
                            label = R.string.rex_transport,
                            choices = Host.RexTransport.entries,
                            selected = rexTransport,
                            text = {
                                when (it) {
                                    Host.RexTransport.Ssh -> R.string.rex_transport_ssh
                                    Host.RexTransport.Tailscale -> R.string.rex_transport_tailscale
                                }
                            },
                            hint = when (rexTransport) {
                                Host.RexTransport.Ssh -> R.string.rex_transport_ssh_hint
                                Host.RexTransport.Tailscale -> R.string.rex_transport_tailscale_hint
                            },
                            onSelect = { rexTransport = it }
                        )
                        if (rexTransport == Host.RexTransport.Tailscale) {
                            FormField(
                                state = rexPort,
                                label = R.string.field_rex_port,
                                error = shown(rexPortProblem),
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
                            )
                        }
                    } else {
                        SwitchRow(R.string.eternal_terminal, R.string.eternal_terminal_hint, eternalTerminal) {
                            eternalTerminal = it
                        }
                        if (eternalTerminal) {
                            FormField(
                                state = etPort,
                                label = R.string.field_et_port,
                                error = shown(etPortProblem),
                                keyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
                            )
                        }
                    }
                    JumpHostPicker(
                        // A host can't jump through itself.
                        hosts = hosts.filter { it.id != initial.id },
                        selectedId = jumpHostId,
                        onSelect = { jumpHostId = it }
                    )
                    if (!rex) {
                        SwitchRow(R.string.agent_forwarding, R.string.agent_forwarding_hint, agentForwarding) {
                            agentForwarding = it
                        }
                    }
                    if (agentForwarding && !rex) {
                        if (auth == Host.Auth.Key) {
                            Choices(
                                label = R.string.agent_keys,
                                choices = Host.AgentKeys.entries,
                                selected = agentKeys,
                                text = {
                                    when (it) {
                                        Host.AgentKeys.ThisKey -> R.string.agent_this_key
                                        Host.AgentKeys.AllKeys -> R.string.agent_all_keys
                                    }
                                },
                                onSelect = { agentKeys = it }
                            )
                        }
                        Choices(
                            label = R.string.agent_approval,
                            choices = Host.AgentApproval.entries,
                            selected = agentApproval,
                            text = {
                                when (it) {
                                    Host.AgentApproval.Auto -> R.string.agent_auto
                                    Host.AgentApproval.Session -> R.string.agent_session
                                    Host.AgentApproval.Ask -> R.string.agent_ask
                                }
                            },
                            onSelect = { agentApproval = it }
                        )
                    }
                    FormField(
                        state = uploadFolder,
                        label = R.string.field_upload_folder,
                        hint = stringResource(R.string.field_upload_folder_hint),
                        keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
                    )
                }
            }
        }
    }

    KeyAdderDialog(keyAdder)
}

/** Picks a saved host to connect through, or none. */
@Composable
private fun JumpHostPicker(hosts: List<Host>, selectedId: String?, onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selected = hosts.firstOrNull { it.id == selectedId }
    val none = stringResource(R.string.jump_host_none)
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected?.displayName ?: none,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(stringResource(R.string.field_jump_host)) },
            supportingText = { Text(selected?.destination ?: stringResource(R.string.field_jump_host_hint)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(none) },
                onClick = {
                    onSelect(null)
                    expanded = false
                }
            )
            hosts.forEach { host ->
                DropdownMenuItem(
                    text = { Text(host.displayName) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_dns), contentDescription = null) },
                    onClick = {
                        onSelect(host.id)
                        expanded = false
                    }
                )
            }
        }
    }
}

/** A labeled row of segmented buttons for one of a few [choices], with a [hint] about the selected one. */
@Composable
private fun <T> Choices(
    label: Int,
    choices: List<T>,
    selected: T,
    text: (T) -> Int,
    onSelect: (T) -> Unit,
    hint: Int? = null
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            choices.forEachIndexed { index, choice ->
                SegmentedButton(
                    selected = choice == selected,
                    onClick = { onSelect(choice) },
                    shape = SegmentedButtonDefaults.itemShape(index, choices.size)
                ) {
                    Text(stringResource(text(choice)))
                }
            }
        }
        hint?.let {
            Text(
                stringResource(it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FormField(
    state: androidx.compose.foundation.text.input.TextFieldState,
    label: Int,
    modifier: Modifier = Modifier,
    error: String? = null,
    hint: String? = null,
    keyboard: KeyboardOptions = KeyboardOptions.Default
) {
    OutlinedTextField(
        state = state,
        label = { Text(stringResource(label)) },
        isError = error != null,
        supportingText = (error ?: hint)?.let { { Text(it) } },
        keyboardOptions = keyboard,
        lineLimits = TextFieldLineLimits.SingleLine,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun PasswordField(state: androidx.compose.foundation.text.input.TextFieldState) {
    var visible by rememberSaveable { mutableStateOf(false) }
    OutlinedSecureTextField(
        state = state,
        label = { Text(stringResource(R.string.field_password)) },
        supportingText = { Text(stringResource(R.string.field_password_hint)) },
        textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.RevealLastTyped,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TooltipIconButton(
                icon = if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                label = stringResource(if (visible) R.string.hide_password else R.string.show_password),
                onClick = { visible = !visible }
            )
        },
        modifier = Modifier.fillMaxWidth()
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeyPicker(
    keys: List<SshKey>,
    selectedId: String?,
    error: String?,
    onSelect: (String) -> Unit,
    adder: KeyAdder
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = keys.firstOrNull { it.id == selectedId }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected?.name ?: "",
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(stringResource(R.string.field_key)) },
            placeholder = { if (keys.isEmpty()) Text(stringResource(R.string.no_keys)) },
            isError = error != null,
            supportingText = (error ?: selected?.let { "${keyTypeLabel(it.algorithm)}, ${it.fingerprint}" })?.let {
                { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            keys.forEach { key ->
                DropdownMenuItem(
                    text = { Text(key.name) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_key), contentDescription = null) },
                    onClick = {
                        onSelect(key.id)
                        expanded = false
                    }
                )
            }
            if (keys.isNotEmpty()) HorizontalDivider()
            AddKeyMenuItems(adder, close = { expanded = false })
        }
    }
    if (selected != null) {
        TextButton(onClick = { scope.launch { clipboard.copyText(selected.authorizedKeysLine) } }) {
            Icon(
                painterResource(R.drawable.ic_content_copy),
                contentDescription = null,
                modifier = Modifier.padding(end = 8.dp)
            )
            Text(stringResource(R.string.copy_public_key))
        }
    }
}

@Composable
private fun AdvancedHeader(expanded: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            stringResource(R.string.advanced),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f)
        )
        Icon(
            painterResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more),
            contentDescription = null
        )
    }
}

@Composable
private fun SwitchRow(title: Int, hint: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(
            checked,
            role = Role.Switch,
            onValueChange = onChange
        ).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}
