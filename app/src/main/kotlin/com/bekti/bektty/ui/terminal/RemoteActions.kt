package com.bekti.bektty.ui.terminal

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ListeningPort
import com.bekti.bektty.session.Workspace
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lists the ports programs listen on, on the server. Choosing one opens it in the browser. */
@Composable
internal fun PortsDialog(workspace: Workspace, onOpen: (ListeningPort) -> Unit, onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val host = workspace.host.displayName
    var ports by remember { mutableStateOf<List<ListeningPort>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var refreshes by remember { mutableIntStateOf(0) }
    LaunchedEffect(refreshes) {
        ports = null
        failure = null
        try {
            ports = workspace.tools.listeningPorts()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure = resources.toolFailure(error, host)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ports_title, host)) },
        text = {
            val listed = ports
            when {
                failure != null -> Text(failure.orEmpty())

                listed == null -> Box(Modifier.fillMaxWidth().padding(16.dp), Alignment.Center) {
                    CircularProgressIndicator()
                }

                listed.isEmpty() -> Text(stringResource(R.string.ports_none))

                else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        stringResource(R.string.ports_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    listed.forEach { port ->
                        ListItem(
                            headlineContent = { Text(port.port.toString()) },
                            supportingContent = { Text(port.describe()) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { onOpen(port) }
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) } },
        dismissButton = {
            TextButton(onClick = { refreshes++ }) { Text(stringResource(R.string.refresh)) }
        }
    )
}

@Composable
private fun ListeningPort.describe(): String {
    val everywhere = target != address
    return when {
        program == null -> if (everywhere) stringResource(R.string.ports_all_addresses) else address
        everywhere -> stringResource(R.string.ports_program_everywhere, program)
        else -> stringResource(R.string.ports_program, program, address)
    }
}

/** An image ready to upload, in a format coding agents read. */
internal class PastedImage(val bytes: ByteArray, val extension: String)

/** Reads the image at [uri]. Formats other than PNG, JPEG, GIF and WebP, such as HEIC, become PNG. */
internal suspend fun Context.readImage(uri: Uri): PastedImage = withContext(Dispatchers.IO) {
    val type = contentResolver.getType(uri)
    if (type in READABLE) {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readAtMost(MAX_IMAGE_BYTES + 1) }
            ?: throw IOException("Can't open $uri")
        if (bytes.size > MAX_IMAGE_BYTES) throw ImageTooLarge()
        PastedImage(bytes, MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "png")
    } else {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, _, _ ->
            // Hardware bitmaps can't be compressed.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, it) }
        if (png.size() > MAX_IMAGE_BYTES) throw ImageTooLarge()
        PastedImage(png.toByteArray(), "png")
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

internal class ImageTooLarge : IOException("The image is larger than 20 MB")

/** Says in plain words why listing ports, forwarding one, or uploading failed. */
internal fun Resources.toolFailure(error: Throwable, host: String): String = when (error) {
    is ImageTooLarge -> getString(R.string.image_too_large)

    is ActivityNotFoundException -> getString(R.string.no_browser)

    is ConnectFailure -> if (error.reason == ConnectFailure.Reason.Other && error.detail != null) {
        error.detail
    } else {
        failureMessage(error, host)
    }

    else -> error.message ?: failureMessage(ConnectFailure.from(error), host)
}

// Claude Code and Codex read these.
private val READABLE = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
private const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
private const val PNG_QUALITY = 100
