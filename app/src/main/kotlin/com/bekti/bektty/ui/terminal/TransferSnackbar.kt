package com.bekti.bektty.ui.terminal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** How far a file going to or from the server has got. [total] is its size, when known. */
@Stable
internal class TransferProgress(private val total: Long?) {
    var done by mutableLongStateOf(0L)

    val sized = total != null && total > 0

    /** The share done, from 0 to 1, when [sized]. */
    val fraction: Float
        get() = total?.takeIf { it > 0 }?.let { (done.toFloat() / it).coerceIn(0f, 1f) } ?: 0f
}

/** A message about a transfer still going, drawn with a progress bar under its text. */
internal class TransferVisuals(
    override val message: String,
    override val actionLabel: String?,
    val progress: TransferProgress
) : SnackbarVisuals {
    override val withDismissAction = false
    override val duration = SnackbarDuration.Indefinite
}

/** A snackbar, with a progress bar under the text while it reports a transfer. */
@Composable
internal fun TransferSnackbar(data: SnackbarData) {
    val progress = (data.visuals as? TransferVisuals)?.progress ?: return Snackbar(data)
    Snackbar(
        action = data.visuals.actionLabel?.let { label ->
            {
                TextButton(
                    onClick = data::performAction,
                    colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor)
                ) { Text(label) }
            }
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(data.visuals.message)
            val color = SnackbarDefaults.actionColor
            val track = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = TRACK_ALPHA)
            val modifier = Modifier.fillMaxWidth()
            // The bar reads the progress as it draws, so the text doesn't recompose with every chunk.
            if (progress.sized) {
                LinearProgressIndicator({ progress.fraction }, modifier, color = color, trackColor = track)
            } else {
                LinearProgressIndicator(modifier, color = color, trackColor = track)
            }
        }
    }
}

private const val TRACK_ALPHA = 0.24f
