package com.bekti.bektty.ui.keys

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.KeyImport
import com.bekti.bektty.data.SshKey
import com.bekti.bektty.ui.components.copyText
import com.bekti.bektty.ui.components.pasteText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the screen that adds keys does with them. */
interface KeyActions {
    suspend fun generateKey(name: String): SshKey
    suspend fun importKey(name: String, text: String, passphrase: String?): KeyImport
}

/**
 * Adds SSH keys from a menu: generate one, paste one from the clipboard, or import a file.
 * [onAdded] receives the key and whether it was generated (so its public key is new to the server).
 * Show [KeyAdderDialog] next to the menu for the passphrase prompt of an encrypted key.
 */
@Stable
class KeyAdder internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val clipboard: Clipboard,
    private val actions: KeyActions,
    private val onAdded: () -> (SshKey, Boolean) -> Unit,
    private val onError: () -> (Int) -> Unit
) {
    internal lateinit var openFile: ManagedActivityResultLauncher<Array<String>, Uri?>

    /** A key that needs its passphrase before it can be added. */
    internal var locked by mutableStateOf<LockedKey?>(null)

    fun generate() {
        scope.launch {
            onAdded()(actions.generateKey(context.getString(R.string.default_key_name, deviceName())), true)
        }
    }

    fun paste() {
        scope.launch {
            val text = clipboard.pasteText()
            if (text.isNullOrBlank()) {
                onError()(
                    R.string.clipboard_no_key
                )
            } else {
                add(context.getString(R.string.pasted_key_name), text, R.string.clipboard_no_key)
            }
        }
    }

    fun importFile() = openFile.launch(arrayOf("*/*"))

    internal fun onFile(uri: Uri) {
        scope.launch {
            val text = withContext(Dispatchers.IO) { readSmallText(uri) }
            if (text ==
                null
            ) {
                onError()(R.string.file_unreadable)
            } else {
                add(fileName(uri) ?: context.getString(R.string.imported_key_name), text, R.string.file_no_key)
            }
        }
    }

    internal fun unlock(passphrase: String) {
        val key = locked ?: return
        scope.launch {
            when (val result = actions.importKey(key.name, key.text, passphrase)) {
                is KeyImport.Added -> {
                    locked = null
                    onAdded()(result.key, false)
                }

                else -> locked = key.copy(wrongPassphrase = true)
            }
        }
    }

    /** Adds the key in [text], or reports [notAKey] if it isn't one. */
    private suspend fun add(name: String, text: String, notAKey: Int) {
        when (val result = actions.importKey(name, text, null)) {
            is KeyImport.Added -> onAdded()(result.key, false)
            KeyImport.NeedsPassphrase -> locked = LockedKey(name, text)
            KeyImport.WrongPassphrase, KeyImport.Invalid -> onError()(notAKey)
        }
    }

    /** The device name from Android Settings, such as "Lenovo Tab", or the model. */
    private fun deviceName(): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL

    /** Reads a key file as text, or returns null if it can't be read or is too large to be a key. */
    private fun readSmallText(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(MAX_KEY_FILE_BYTES + 1)
            var size = 0
            while (size < buffer.size) {
                val read = input.read(buffer, size, buffer.size - size)
                if (read < 0) break
                size += read
            }
            buffer.takeIf { size <= MAX_KEY_FILE_BYTES }?.decodeToString(0, size)
        }
    }.getOrNull()

    private fun fileName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    private companion object {
        const val MAX_KEY_FILE_BYTES = 64 * 1024
    }
}

internal data class LockedKey(val name: String, val text: String, val wrongPassphrase: Boolean = false)

@Composable
fun rememberKeyAdder(actions: KeyActions, onAdded: (SshKey, Boolean) -> Unit, onError: (Int) -> Unit): KeyAdder {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val added by rememberUpdatedState(onAdded)
    val failed by rememberUpdatedState(onError)
    val adder = remember(actions) { KeyAdder(context, scope, clipboard, actions, { added }, { failed }) }
    adder.openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(adder::onFile)
    }
    return adder
}

/** The three ways to add a key, as items for a dropdown menu. [close] dismisses the menu. */
@Composable
fun AddKeyMenuItems(adder: KeyAdder, close: () -> Unit) {
    listOf(
        Triple(R.string.generate_key, R.drawable.ic_key, adder::generate),
        Triple(R.string.paste_key, R.drawable.ic_content_paste, adder::paste),
        Triple(R.string.import_key, R.drawable.ic_upload_file, adder::importFile)
    ).forEach { (label, icon, action) ->
        DropdownMenuItem(
            text = { Text(stringResource(label)) },
            leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
            onClick = {
                close()
                action()
            }
        )
    }
}

/** Asks for the passphrase of an encrypted key, when one is waiting. */
@Composable
fun KeyAdderDialog(adder: KeyAdder) {
    val key = adder.locked ?: return
    val passphrase = rememberTextFieldState()
    AlertDialog(
        onDismissRequest = { adder.locked = null },
        title = { Text(stringResource(R.string.passphrase_title, key.name)) },
        text = {
            OutlinedSecureTextField(
                state = passphrase,
                label = { Text(stringResource(R.string.field_passphrase)) },
                isError = key.wrongPassphrase,
                supportingText = {
                    Text(
                        stringResource(
                            if (key.wrongPassphrase) R.string.passphrase_wrong else R.string.passphrase_needed
                        )
                    )
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                onKeyboardAction = { adder.unlock(passphrase.text.toString()) },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { adder.unlock(passphrase.text.toString()) }) { Text(stringResource(R.string.add)) }
        },
        dismissButton = { TextButton(onClick = { adder.locked = null }) { Text(stringResource(R.string.cancel)) } }
    )
}

/** Shows a key's public line so the user can add it to the server. */
@Composable
fun KeyReadyDialog(key: SshKey, onDone: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(stringResource(R.string.key_ready_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.key_ready_body))
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = MaterialTheme.shapes.small) {
                    SelectionContainer {
                        Text(
                            key.authorizedKeysLine,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.heightIn(
                                max = 160.dp
                            ).verticalScroll(rememberScrollState()).padding(12.dp)
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(stringResource(R.string.done)) } },
        dismissButton = {
            TextButton(onClick = { scope.launch { clipboard.copyText(key.authorizedKeysLine) } }) {
                Text(stringResource(R.string.copy_public_key))
            }
        }
    )
}
