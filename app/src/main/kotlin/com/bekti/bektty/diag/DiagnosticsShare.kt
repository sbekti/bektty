package com.bekti.bektty.diag

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.bekti.bektty.session.Workspace
import java.io.File
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Writes one text file with the state of each open [workspaces] and the diagnostics log, and opens
 * the share sheet for it. Only the latest export is kept.
 */
suspend fun shareDiagnostics(context: Context, workspaces: List<Workspace>) {
    val state = workspaces.joinToString("\n") { "${it.host.displayName}: ${it.diagnose()}" }.ifEmpty { "No open hosts" }
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName
    val file = withContext(Dispatchers.IO) {
        val folder = File(context.cacheDir, "diagnostics").apply {
            deleteRecursively()
            mkdirs()
        }
        File(folder, "bektty-diagnostics-${LocalDateTime.now().format(FILE_TIME)}.txt")
    }
    DiagnosticsLog.export(
        file,
        "BekTTY $version diagnostics, ${OffsetDateTime.now()}\n\nOpen hosts now:\n$state\n\nLog:\n"
    )
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, null))
}

private val FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
