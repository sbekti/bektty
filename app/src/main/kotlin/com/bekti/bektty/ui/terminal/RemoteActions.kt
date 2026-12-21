package com.bekti.bektty.ui.terminal

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.Forward
import com.bekti.bektty.session.ListeningPort
import com.bekti.bektty.session.NoFolder
import com.bekti.bektty.session.NotAFile
import com.bekti.bektty.session.RemoteFile
import com.bekti.bektty.session.RemoteTools
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.session.isServer
import com.bekti.bektty.session.parsePortForward
import com.bekti.bektty.session.portAddress
import com.bekti.bektty.session.sameHost
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.displayName
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.Serializable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SftpException
import org.connectbot.sshlib.SftpStatusCode

/**
 * Forwards server ports to this device, where apps reach them at localhost. The field suggests the
 * ports programs listen on, filtered by what is typed, and takes any other port, or a host:port the
 * server reaches.
 *
 * The menu has a fixed maximum height because Material 3 sizes it from the screen, not the window.
 * In desktop windowing it would run past the window's edge, cut off and unable to scroll.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PortForwardingDialog(workspace: Workspace, onCopy: (String) -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val host = workspace.host.displayName
    val tools = workspace.tools
    val scope = rememberCoroutineScope()
    var listening by remember { mutableStateOf(emptyList<ListeningPort>()) }
    var failure by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            listening = tools.listeningPorts()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure = resources.toolFailure(error, host)
        }
    }

    fun add(port: Int, target: String, program: String? = null) {
        query = ""
        expanded = false
        failure = null
        scope.launch {
            try {
                workspace.forward(port, target, program)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val reason = resources.toolFailure(error, host)
                failure = resources.getString(R.string.port_failed, portAddress(port, target), reason)
            }
        }
    }

    fun isForwarded(port: Int, target: String) = tools.forwards.any { it.isTo(port, target) }
    val search = query.trim()
    val typed = parsePortForward(search)?.takeUnless { isForwarded(it.port, it.target) }
    val suggestions = listening.filter { port ->
        !isForwarded(port.port, port.target) &&
            (search in port.port.toString() || port.program?.contains(search, ignoreCase = true) == true)
    }
    // A typed port that a program listens on forwards to the address it listens on.
    val match = typed?.let { typed ->
        suggestions.firstOrNull { it.port == typed.port && sameHost(it.target, typed.target) }
    }
    fun addTyped() = match?.let { add(it.port, it.target, it.program) } ?: typed?.let { add(it.port, it.target) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.port_forwarding)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.port_forwarding_hint, host), style = MaterialTheme.typography.bodyMedium)
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    modifier = Modifier.padding(top = 16.dp)
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = {
                            query = it
                            expanded = true
                        },
                        label = { Text(stringResource(R.string.port_add)) },
                        placeholder = { Text(stringResource(R.string.port_add_hint)) },
                        supportingText = failure?.let { { Text(it) } },
                        isError = failure != null,
                        singleLine = true,
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addTyped() }),
                        modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = expanded && (typed != null || suggestions.isNotEmpty()),
                        onDismissRequest = { expanded = false },
                        modifier = Modifier.heightIn(max = SUGGESTIONS_MAX_HEIGHT)
                    ) {
                        if (typed != null && match == null) {
                            DropdownMenuItem(
                                text = {
                                    val label = portAddress(typed.port, typed.target)
                                    Text(stringResource(R.string.port_forward_typed, label))
                                },
                                onClick = { add(typed.port, typed.target) }
                            )
                        }
                        suggestions.forEach { port ->
                            DropdownMenuItem(
                                text = { PortLabel(port.port, port.describe()) },
                                onClick = { add(port.port, port.target, port.program) }
                            )
                        }
                    }
                }
                if (tools.forwards.isEmpty()) {
                    Text(
                        stringResource(R.string.port_none_forwarded),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                tools.forwards.forEach { forward ->
                    ForwardRow(forward, onCopy) { scope.launch { workspace.stopForwarding(forward) } }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) } }
    )
}

/** A forwarded port, where to reach it on this device, and buttons to copy that and stop forwarding. */
@Composable
private fun ForwardRow(forward: Forward, onCopy: (String) -> Unit, onRemove: () -> Unit) {
    val address = forward.local?.let { "localhost:$it" }
    val stop = stringResource(R.string.port_stop, portAddress(forward.port, forward.target))
    ListItem(
        headlineContent = { PortLabel(forward.port, forward.program ?: forward.target.takeUnless(::isServer)) },
        supportingContent = { Text(address ?: stringResource(R.string.port_reconnecting)) },
        trailingContent = {
            Row {
                if (address != null) {
                    TooltipIconButton(R.drawable.ic_content_copy, stringResource(R.string.port_copy, address), {
                        onCopy(address)
                    })
                }
                TooltipIconButton(R.drawable.ic_close, stop, onRemove)
            }
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
}

/** A port number, then what listens on it in a quieter color. */
@Composable
private fun PortLabel(port: Int, detail: String?) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(port.toString())
        detail?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun ListeningPort.describe(): String? {
    val everywhere = target != address
    return when {
        program == null -> if (everywhere) null else address
        everywhere -> program
        else -> stringResource(R.string.ports_program, program, address)
    }
}

/**
 * Asks which server file to download, starting with [initial], such as a path selected in the terminal.
 * It checks that the file is there before Android's save picker opens with [onFound]'s full path, so a
 * mistyped path is fixed here rather than after choosing where to save.
 */
@Composable
internal fun DownloadDialog(
    workspace: Workspace,
    initial: String,
    onFound: (RemoteFile) -> Unit,
    onDismiss: () -> Unit
) {
    val resources = LocalResources.current
    val host = workspace.host.displayName
    val scope = rememberCoroutineScope()
    var path by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length)))
    }
    var failure by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    // Relative paths start where the focused pane's shell is, as they would typed there.
    val directory = remember { scope.async { workspace.directory() } }
    val shownDirectory by produceState<String?>(null) { value = directory.await() }
    val focus = remember { FocusRequester() }

    fun download() {
        val typed = path.text.trim()
        if (typed.isEmpty() || checking) return
        checking = true
        failure = null
        scope.launch {
            try {
                onFound(workspace.tools.findFile(typed, directory.await()))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = when {
                    error is NotAFile -> resources.getString(R.string.download_folder, typed)

                    error is SftpException && error.statusCode == SftpStatusCode.NO_SUCH_FILE ->
                        resources.getString(R.string.download_not_found, typed)

                    error is SftpException && error.statusCode == SftpStatusCode.PERMISSION_DENIED ->
                        resources.getString(R.string.download_denied, typed)

                    else -> resources.toolFailure(error, host)
                }
            } finally {
                checking = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.download_file)) },
        text = {
            OutlinedTextField(
                value = path,
                onValueChange = {
                    path = it
                    failure = null
                },
                label = { Text(stringResource(R.string.server_path, host)) },
                supportingText = {
                    Text(
                        failure ?: shownDirectory?.let { stringResource(R.string.download_from, it) }
                            ?: stringResource(R.string.download_from_home)
                    )
                },
                isError = failure != null,
                // A path edited during the check would get the answer for the old one.
                readOnly = checking,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(onDone = { download() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
            )
        },
        confirmButton = {
            TextButton(onClick = ::download, enabled = path.text.isNotBlank() && !checking) {
                Text(stringResource(R.string.download))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/**
 * Android's save picker, told the file's type from its name, so the right apps and folders offer to
 * keep it.
 */
internal class SaveDocument : ActivityResultContracts.CreateDocument(GENERIC_TYPE) {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).setType(typeOf(input))
}

/**
 * Downloads the server file at [path] into the document at [uri]. A download that fails or is
 * canceled deletes the document, so no partial file is left.
 */
internal suspend fun Context.saveDownload(tools: RemoteTools, path: String, uri: Uri, onProgress: (Long) -> Unit) =
    withContext(Dispatchers.IO) {
        try {
            val output = contentResolver.openOutputStream(uri) ?: throw IOException("Can't write to $uri")
            output.use { tools.download(path, it, onProgress) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { runCatching { DocumentsContract.deleteDocument(contentResolver, uri) } }
            throw failure
        }
    }

/**
 * Asks where on the server to upload [fileName], as scp takes a path: into a folder under its own name, or
 * as the file the path names. The path is checked before the upload starts, and a file already there is
 * replaced only after the button has changed to Replace.
 */
@Composable
internal fun UploadDialog(
    workspace: Workspace,
    fileName: String,
    onUpload: (path: String, replace: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val resources = LocalResources.current
    val host = workspace.host.displayName
    val scope = rememberCoroutineScope()
    var path by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(HOME, TextRange(HOME.length)))
    }
    var failure by remember { mutableStateOf<String?>(null) }
    // The file already at the path, which the next press replaces.
    var replacing by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }

    fun upload() {
        val existing = replacing
        if (existing != null) return onUpload(existing, true)
        if (checking) return
        checking = true
        failure = null
        scope.launch {
            try {
                val target = workspace.tools.uploadTarget(path.text, fileName)
                if (target.exists) replacing = target.path else onUpload(target.path, false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                failure = when (error) {
                    is NoFolder -> resources.getString(R.string.upload_no_folder, error.path)
                    is NotAFile -> resources.getString(R.string.upload_not_file, error.path)
                    else -> resources.toolFailure(error, host)
                }
            } finally {
                checking = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.upload_title, fileName)) },
        text = {
            OutlinedTextField(
                value = path,
                onValueChange = {
                    if (it.text != path.text) {
                        failure = null
                        replacing = null
                    }
                    path = it
                },
                label = { Text(stringResource(R.string.server_path, host)) },
                supportingText = {
                    Text(
                        failure ?: replacing?.let { stringResource(R.string.upload_exists, it) }
                            ?: stringResource(R.string.upload_hint, fileName)
                    )
                },
                isError = failure != null,
                // A path edited during the check would get the answer for the old one.
                readOnly = checking,
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Done
                ),
                // Replacing a file takes the button, not a second Enter.
                keyboardActions = KeyboardActions(onDone = { if (replacing == null) upload() }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus)
            )
        },
        confirmButton = {
            TextButton(onClick = ::upload, enabled = !checking) {
                Text(stringResource(if (replacing != null) R.string.replace else R.string.upload))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** A file picked on this device to upload: its link, its name, and its size when known. */
internal data class PickedFile(val uri: String, val name: String, val size: Long?) : Serializable

internal suspend fun Context.pickedFile(uri: Uri): PickedFile = withContext(Dispatchers.IO) {
    PickedFile(uri.toString(), displayName(uri) ?: UNNAMED_FILE, fileSize(uri))
}

/** Uploads the file at [uri] to [path] on the server, as [RemoteTools.upload] does. */
internal suspend fun Context.sendUpload(
    tools: RemoteTools,
    uri: Uri,
    path: String,
    replace: Boolean,
    onProgress: (Long) -> Unit
) = withContext(Dispatchers.IO) {
    val input = contentResolver.openInputStream(uri) ?: throw IOException("Can't open $uri")
    input.use { tools.upload(it, path, replace, onProgress) }
}

/** The size of the file at [uri], if the app sharing it says. */
private fun Context.fileSize(uri: Uri): Long? = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
    }
}.getOrNull()

/** Opens the document at [uri] in the app the user chooses for its type. False when no app can. */
internal fun Context.openDocument(uri: Uri): Boolean = try {
    startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, contentResolver.getType(uri))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    )
    true
} catch (_: ActivityNotFoundException) {
    false
}

private fun typeOf(fileName: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
        ?: GENERIC_TYPE

/** A file ready to upload, and the name it had here. */
internal class PastedFile(val bytes: ByteArray, val name: String)

/**
 * Reads the file at [uri], as it is. Images in formats coding agents can't read, such as HEIC, become
 * PNG. Agents read PNG, JPEG, GIF, and WebP.
 */
internal suspend fun Context.readFile(uri: Uri): PastedFile = withContext(Dispatchers.IO) {
    val type = contentResolver.getType(uri)
    val name = displayName(uri)
        ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(type)?.let { ".$it" }
        ?: ""
    if (type?.startsWith("image/") == true && type !in READABLE) {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, _, _ ->
            // Hardware bitmaps can't be compressed.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it) }
        if (png.size() > MAX_UPLOAD_BYTES) throw FileTooLarge()
        PastedFile(png.toByteArray(), name.substringBeforeLast('.') + ".png")
    } else {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readAtMost(MAX_UPLOAD_BYTES + 1) }
            ?: throw IOException("Can't open $uri")
        if (bytes.size > MAX_UPLOAD_BYTES) throw FileTooLarge()
        PastedFile(bytes, name)
    }
}

private fun InputStream.readAtMost(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (output.size() < limit) {
        val count = read(buffer, 0, buffer.size.coerceAtMost(limit - output.size()))
        if (count < 0) break
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal class FileTooLarge : IOException("The file is larger than 20 MB")

/** Says in plain words why listing ports, forwarding one, or uploading failed. */
internal fun Resources.toolFailure(error: Throwable, host: String): String = when (error) {
    is FileTooLarge -> getString(R.string.upload_too_large)

    is ConnectFailure -> if (error.reason == ConnectFailure.Reason.Other && error.detail != null) {
        error.detail
    } else {
        failureMessage(error, host)
    }

    else -> error.message ?: failureMessage(ConnectFailure.from(error), host)
}

// Four and a half menu rows, so the cut-off row shows that the list scrolls.
private val SUGGESTIONS_MAX_HEIGHT = 216.dp

// Claude Code and Codex read these.
private val READABLE = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
private const val MAX_UPLOAD_BYTES = 20 * 1024 * 1024
private const val PNG_QUALITY = 100
private const val GENERIC_TYPE = "application/octet-stream"
private const val HOME = "~"

// For a file whose app gives it no name.
private const val UNNAMED_FILE = "file"
