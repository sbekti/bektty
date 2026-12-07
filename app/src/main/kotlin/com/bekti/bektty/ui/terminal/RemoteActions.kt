package com.bekti.bektty.ui.terminal

import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.Forward
import com.bekti.bektty.session.ListeningPort
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.session.isServer
import com.bekti.bektty.session.parsePortForward
import com.bekti.bektty.session.portAddress
import com.bekti.bektty.session.sameHost
import com.bekti.bektty.ui.components.TooltipIconButton
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var query by remember { mutableStateOf("") }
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

/** The name the app sharing [uri] gives it, such as report.pdf, if it gives one. */
private fun Context.displayName(uri: Uri): String? = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }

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
