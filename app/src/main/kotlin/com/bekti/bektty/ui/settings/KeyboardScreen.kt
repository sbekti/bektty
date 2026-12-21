package com.bekti.bektty.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSerializable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.bekti.bektty.R
import com.bekti.bektty.data.CustomKey
import com.bekti.bektty.data.Settings
import com.bekti.bektty.terminal.KeySequence
import com.bekti.bektty.ui.components.ConfirmDialog
import com.bekti.bektty.ui.components.FormDialog
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.terminal.Cap
import com.bekti.bektty.ui.terminal.ExtraKey
import com.bekti.bektty.ui.terminal.name
import kotlinx.serialization.builtins.nullable

/** The extra keys row, custom keys, and tmux's prefix key. */
@Composable
fun KeyboardScreen(access: SettingsAccess, onBack: (() -> Unit)?) {
    val settings = access.settings
    // A custom key being edited, or a new one, and one waiting for delete confirmation.
    var editing by rememberSerializable(stateSerializer = CustomKey.serializer().nullable) { mutableStateOf(null) }
    var deleting by rememberSerializable(stateSerializer = CustomKey.serializer().nullable) { mutableStateOf(null) }
    var editingPrefix by rememberSaveable { mutableStateOf(false) }

    SettingsPage(stringResource(R.string.keyboard), onBack) {
        SectionTitle(stringResource(R.string.extra_keys))
        Text(
            stringResource(R.string.extra_keys_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        SwitchRow(
            stringResource(R.string.extra_keys_with_keyboard),
            stringResource(R.string.extra_keys_with_keyboard_summary),
            settings.extraKeysWithKeyboard
        ) { on -> access.update { it.copy(extraKeysWithKeyboard = on) } }
        val row = ExtraKey.resolve(settings.extraKeys, settings.customKeys)
        ReorderableKeys(
            keys = row,
            onReorder = { ids -> access.update { it.copy(extraKeys = ids) } },
            onRemove = { key -> access.update { it.copy(extraKeys = it.extraKeys - key.id) } }
        )
        Row(Modifier.padding(horizontal = 8.dp)) {
            AddKeyButton(
                available = (ExtraKey.BUILT_IN + settings.customKeys.mapNotNull(ExtraKey::of)).filter { it !in row },
                onAdd = { key -> access.update { it.copy(extraKeys = it.extraKeys + key.id) } }
            )
            TextButton(onClick = { access.update { it.copy(extraKeys = Settings.DEFAULT_EXTRA_KEYS) } }) {
                Text(stringResource(R.string.restore_default_keys))
            }
        }

        SectionTitle(stringResource(R.string.custom_keys))
        Text(
            stringResource(R.string.custom_keys_summary),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        settings.customKeys.forEach { custom ->
            ListItem(
                supportingContent = { Text(custom.sequence, fontFamily = FontFamily.Monospace) },
                trailingContent = {
                    Row {
                        TooltipIconButton(R.drawable.ic_edit, stringResource(R.string.edit), { editing = custom })
                        TooltipIconButton(R.drawable.ic_delete, stringResource(R.string.delete), { deleting = custom })
                    }
                }
            ) {
                Text(custom.label)
            }
        }
        TextButton(
            onClick = { editing = CustomKey(label = "", sequence = "") },
            modifier = Modifier.padding(horizontal = 8.dp)
        ) {
            Text(stringResource(R.string.new_custom_key))
        }

        SectionTitle(stringResource(R.string.panel_tmux))
        ListItem(
            supportingContent = { Text(settings.tmuxPrefix, fontFamily = FontFamily.Monospace) },
            trailingContent = {
                TooltipIconButton(R.drawable.ic_edit, stringResource(R.string.edit), { editingPrefix = true })
            }
        ) {
            Text(stringResource(R.string.tmux_prefix))
        }
    }

    editing?.let { custom ->
        CustomKeyDialog(
            key = custom,
            onSave = { saved ->
                access.update { settings ->
                    val exists = settings.customKeys.any { it.id == saved.id }
                    settings.copy(
                        customKeys = if (exists) {
                            settings.customKeys.map { if (it.id == saved.id) saved else it }
                        } else {
                            settings.customKeys + saved
                        }
                    )
                }
                editing = null
            },
            onDismiss = { editing = null }
        )
    }

    deleting?.let { custom ->
        ConfirmDialog(
            title = stringResource(R.string.delete_custom_key_title, custom.label),
            text = stringResource(R.string.delete_custom_key_body),
            confirmLabel = stringResource(R.string.delete),
            onConfirm = {
                access.update { settings ->
                    settings.copy(
                        customKeys = settings.customKeys.filterNot { it.id == custom.id },
                        extraKeys = settings.extraKeys - custom.id
                    )
                }
            },
            onDismiss = { deleting = null }
        )
    }

    if (editingPrefix) {
        PrefixDialog(
            prefix = settings.tmuxPrefix,
            onSave = { prefix ->
                access.update { it.copy(tmuxPrefix = prefix) }
                editingPrefix = false
            },
            onDismiss = { editingPrefix = false }
        )
    }
}

/**
 * The keys on the row, reordered by dragging their handles. The new order is saved when the drag
 * ends. TalkBack offers Move up and Move down instead.
 */
@Composable
private fun ReorderableKeys(keys: List<ExtraKey>, onReorder: (List<String>) -> Unit, onRemove: (ExtraKey) -> Unit) {
    var order by remember(keys) { mutableStateOf(keys) }
    var dragging by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<String, Int>() }
    val moveUp = stringResource(R.string.move_up)
    val moveDown = stringResource(R.string.move_down)
    val colors = MaterialTheme.colorScheme

    fun move(from: Int, to: Int) {
        if (to !in order.indices) return
        order = order.toMutableList().apply { add(to, removeAt(from)) }
    }

    Column(Modifier.padding(vertical = 8.dp)) {
        order.forEachIndexed { index, item ->
            key(item.id) {
                val lifted = dragging == item.id
                Row(
                    Modifier
                        .fillMaxWidth()
                        .onSizeChanged { heights[item.id] = it.height }
                        .zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer { translationY = if (lifted) offset else 0f }
                        .background(if (lifted) colors.surfaceContainerHighest else colors.surface)
                        .semantics {
                            customActions = listOf(
                                CustomAccessibilityAction(moveUp) {
                                    move(index, index - 1)
                                    onReorder(order.map(ExtraKey::id))
                                    true
                                },
                                CustomAccessibilityAction(moveDown) {
                                    move(index, index + 1)
                                    onReorder(order.map(ExtraKey::id))
                                    true
                                }
                            )
                        }
                        .padding(start = 4.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painterResource(R.drawable.ic_drag_indicator),
                        contentDescription = null,
                        modifier = Modifier
                            .padding(12.dp)
                            .pointerInput(item.id) {
                                detectDragGestures(
                                    onDragStart = {
                                        dragging = item.id
                                        offset = 0f
                                    },
                                    onDragEnd = {
                                        dragging = null
                                        offset = 0f
                                        onReorder(order.map(ExtraKey::id))
                                    },
                                    onDragCancel = {
                                        dragging = null
                                        offset = 0f
                                    }
                                ) { change, drag ->
                                    change.consume()
                                    offset += drag.y
                                    // Swap with a neighbor once dragged past half of it.
                                    val at = order.indexOfFirst { it.id == item.id }
                                    val below = order.getOrNull(at + 1)?.let { heights[it.id] } ?: 0
                                    val above = order.getOrNull(at - 1)?.let { heights[it.id] } ?: 0
                                    if (below > 0 && offset > below / 2f) {
                                        move(at, at + 1)
                                        offset -= below
                                    } else if (above > 0 && offset < -above / 2f) {
                                        move(at, at - 1)
                                        offset += above
                                    }
                                }
                            }
                    )
                    KeyCap(item)
                    Text(item.name(), modifier = Modifier.weight(1f).padding(horizontal = 16.dp))
                    TooltipIconButton(R.drawable.ic_close, stringResource(R.string.remove_key, item.name()), {
                        onRemove(item)
                    })
                }
            }
        }
    }
}

/** How a key looks on the row. */
@Composable
private fun KeyCap(key: ExtraKey) {
    Box(
        Modifier
            .size(width = 56.dp, height = 36.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center
    ) {
        Cap(key, MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun AddKeyButton(available: List<ExtraKey>, onAdd: (ExtraKey) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }, enabled = available.isNotEmpty()) {
            Text(stringResource(R.string.add_extra_key))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            available.forEach { key ->
                DropdownMenuItem(
                    text = { Text(key.name()) },
                    leadingIcon = { KeyCap(key) },
                    onClick = {
                        open = false
                        onAdd(key)
                    }
                )
            }
        }
    }
}

/** Creates or edits a custom key. Save stays off until the keys parse. */
@Composable
private fun CustomKeyDialog(key: CustomKey, onSave: (CustomKey) -> Unit, onDismiss: () -> Unit) {
    var label by rememberSaveable { mutableStateOf(key.label) }
    var sequence by rememberSaveable { mutableStateOf(key.sequence) }
    var tried by rememberSaveable { mutableStateOf(false) }
    val invalid = try {
        KeySequence.parse(sequence)
        null
    } catch (invalid: KeySequence.Invalid) {
        invalid
    }
    val error = invalid?.let {
        when (it.reason) {
            KeySequence.Invalid.Reason.Empty -> stringResource(R.string.key_sequence_empty)
            KeySequence.Invalid.Reason.EmptyText -> stringResource(R.string.key_sequence_empty_text)
            KeySequence.Invalid.Reason.UnknownKey -> stringResource(R.string.key_sequence_unknown, it.key)
        }
    }
    val title = stringResource(if (key.label.isEmpty()) R.string.new_custom_key else R.string.edit_custom_key)
    FormDialog(
        title = title,
        confirmLabel = stringResource(R.string.save),
        onConfirm = {
            tried = true
            if (error == null && label.isNotBlank()) onSave(key.copy(label = label.trim(), sequence = sequence.trim()))
        },
        onDismiss = onDismiss
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = label,
                onValueChange = { label = it },
                label = { Text(stringResource(R.string.key_label)) },
                singleLine = true,
                isError = tried && label.isBlank(),
                supportingText = { Text(stringResource(R.string.key_label_help)) },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = sequence,
                onValueChange = { sequence = it },
                label = { Text(stringResource(R.string.key_sequence)) },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                isError = tried && error != null,
                supportingText = {
                    Text(if (tried && error != null) error else stringResource(R.string.key_sequence_help))
                },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.size(4.dp))
        }
    }
}

@Composable
private fun PrefixDialog(prefix: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(prefix) }
    val valid = KeySequence.parseOrNull(value) != null
    FormDialog(
        title = stringResource(R.string.tmux_prefix),
        confirmLabel = stringResource(R.string.save),
        onConfirm = { if (valid) onSave(value.trim()) },
        onDismiss = onDismiss
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            singleLine = true,
            isError = !valid,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            supportingText = { Text(stringResource(R.string.tmux_prefix_help)) },
            modifier = Modifier.fillMaxWidth()
        )
    }
}
