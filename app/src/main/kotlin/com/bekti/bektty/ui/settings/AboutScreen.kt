package com.bekti.bektty.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.bekti.bektty.R
import com.bekti.bektty.ui.components.TooltipIconButton

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(onBack: (() -> Unit)?) {
    val context = LocalContext.current
    val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about)) },
                navigationIcon = {
                    onBack?.let { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.back), it) }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding)) {
            ListItem(supportingContent = { Text(version) }) { Text(stringResource(R.string.version)) }
            ListItem(supportingContent = { Text(stringResource(R.string.licenses_body)) }) {
                Text(stringResource(R.string.licenses))
            }
        }
    }
}
