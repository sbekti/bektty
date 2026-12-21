package com.bekti.bektty.ui.components

import android.content.ClipData
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.window.core.layout.WindowSizeClass.Companion.WIDTH_DP_MEDIUM_LOWER_BOUND
import com.bekti.bektty.R
import com.bekti.bektty.session.Workspace

/** True when the window is phone-sized (narrower than 600 dp). */
@Composable
fun isCompactWidth(): Boolean =
    !currentWindowAdaptiveInfoV2().windowSizeClass.isWidthAtLeastBreakpoint(WIDTH_DP_MEDIUM_LOWER_BOUND)

/** An icon button with a tooltip, shown on hover and long-press, that also labels it for TalkBack. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TooltipIconButton(
    @DrawableRes icon: Int,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Keys that do the same, shown in the tooltip, such as "Ctrl+Shift+T". */
    keys: String? = null,
    /** False for buttons that keyboard focus shouldn't reach, such as those over a terminal. */
    focusable: Boolean = true
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(keys?.let { "$label ($it)" } ?: label) } },
        state = rememberTooltipState(),
        modifier = modifier
    ) {
        IconButton(onClick = onClick, modifier = Modifier.focusProperties { canFocus = focusable }) {
            Icon(painterResource(icon), contentDescription = label)
        }
    }
}

/** Segmented buttons for one of a few [choices]. */
@Composable
fun <T> ChoiceRow(
    choices: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    label: @Composable (T) -> String
) {
    SingleChoiceSegmentedButtonRow(modifier.fillMaxWidth()) {
        choices.forEachIndexed { index, choice ->
            SegmentedButton(
                selected = choice == selected,
                onClick = { onSelect(choice) },
                shape = SegmentedButtonDefaults.itemShape(index, choices.size)
            ) { Text(label(choice)) }
        }
    }
}

/** A dropdown menu item with an icon, and the [keys] that do the same, if any. Runs [close], then [onClick]. */
@Composable
fun MenuItem(
    @StringRes label: Int,
    @DrawableRes icon: Int,
    close: () -> Unit,
    keys: String? = null,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        trailingIcon = keys?.let { { Text(it, style = MaterialTheme.typography.labelMedium) } },
        onClick = {
            close()
            onClick()
        }
    )
}

/** Asks before ending [workspace]'s connection, which stops its programs. */
@Composable
fun DisconnectDialog(workspace: Workspace, onDismiss: () -> Unit) = ConfirmDialog(
    title = stringResource(R.string.disconnect_title, workspace.host.displayName),
    text = stringResource(R.string.disconnect_body),
    confirmLabel = stringResource(R.string.disconnect),
    onConfirm = workspace::disconnect,
    onDismiss = onDismiss
)

/** A confirmation for an action that can't be undone. */
@Composable
fun ConfirmDialog(title: String, text: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = {
                onConfirm()
                onDismiss()
            }) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

/**
 * A form dialog that follows Material guidance: full screen with Save in the app bar on
 * phone-sized windows, and a centered dialog with Cancel and Save buttons elsewhere.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FormDialog(
    title: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val compact = isCompactWidth()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = !compact, decorFitsSystemWindows = !compact)
    ) {
        if (compact) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = { Text(title) },
                        navigationIcon = {
                            TooltipIconButton(R.drawable.ic_close, stringResource(R.string.close), onDismiss)
                        },
                        actions = { TextButton(onClick = onConfirm) { Text(confirmLabel) } }
                    )
                }
            ) { padding ->
                Column(
                    Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                        .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 8.dp)
                ) { content() }
            }
        } else {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.widthIn(min = 360.dp, max = 560.dp)
            ) {
                Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.headlineSmall,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                    Column(
                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 16.dp)
                    ) { content() }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                    ) {
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                        TextButton(onClick = onConfirm) { Text(confirmLabel) }
                    }
                }
            }
        }
    }
}

/**
 * Calls [action] when the right button is pressed, so pointer users get the same menu as a
 * long-press. It sees the press before the element's own click handling, which then ignores it.
 */
fun Modifier.onSecondaryClick(action: () -> Unit): Modifier = pointerInput(action) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (currentEvent.buttons.isSecondaryPressed) {
            consumeUntilUp()
            action()
        }
    }
}

/** Consumes the current gesture's events until every pointer is up, before other handlers see them. */
suspend fun AwaitPointerEventScope.consumeUntilUp() {
    var event = currentEvent
    while (true) {
        event.changes.forEach { it.consume() }
        if (event.changes.none { it.pressed }) return
        event = awaitPointerEvent(PointerEventPass.Initial)
    }
}

suspend fun Clipboard.copyText(text: String) = setClipEntry(ClipEntry(ClipData.newPlainText(null, text)))

/** Android 13 and later confirm copies themselves, so apps should only confirm on older versions. */
val systemConfirmsCopy: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

suspend fun Clipboard.pasteText(): String? =
    getClipEntry()?.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()

/** The name the app sharing [uri] gives it, such as report.pdf, if it gives one. */
fun Context.displayName(uri: Uri): String? = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }
