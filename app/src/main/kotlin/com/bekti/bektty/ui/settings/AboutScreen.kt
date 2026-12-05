package com.bekti.bektty.ui.settings

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.bekti.bektty.BekttyApplication
import com.bekti.bektty.R
import com.bekti.bektty.diag.DiagnosticsLog
import com.bekti.bektty.diag.shareDiagnostics
import kotlinx.coroutines.launch

@Composable
fun AboutScreen(onBack: (() -> Unit)?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    var logSize by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) { logSize = DiagnosticsLog.size() }
    SettingsPage(stringResource(R.string.about), onBack) {
        ListItem(supportingContent = { Text(version) }) { Text(stringResource(R.string.version)) }
        ListItem(supportingContent = { Text(stringResource(R.string.licenses_body)) }) {
            Text(stringResource(R.string.licenses))
        }
        ListItem(supportingContent = { Text(stringResource(R.string.trademarks_body)) }) {
            Text(stringResource(R.string.trademarks))
        }
        SectionTitle(stringResource(R.string.diagnostics))
        ListItem(
            supportingContent = { Text(stringResource(R.string.share_log_summary)) },
            modifier = Modifier.clickable {
                val sessions = (context.applicationContext as BekttyApplication).sessions
                scope.launch { shareDiagnostics(context, sessions.workspaces.value) }
            }
        ) { Text(stringResource(R.string.share_log)) }
        ListItem(
            supportingContent = {
                Text(stringResource(R.string.log_size, Formatter.formatShortFileSize(context, logSize)))
            },
            modifier = Modifier.clickable {
                scope.launch {
                    DiagnosticsLog.clear()
                    logSize = DiagnosticsLog.size()
                }
            }
        ) { Text(stringResource(R.string.clear_log)) }
    }
}
