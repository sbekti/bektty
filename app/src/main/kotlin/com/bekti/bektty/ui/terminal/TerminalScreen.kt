package com.bekti.bektty.ui.terminal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.ui.components.TooltipIconButton

/** Placeholder until the terminal is rebuilt in the next milestone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(host: Host?, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(host?.displayName.orEmpty()) },
                navigationIcon = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.back), onBack) }
            )
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.terminal_coming), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
