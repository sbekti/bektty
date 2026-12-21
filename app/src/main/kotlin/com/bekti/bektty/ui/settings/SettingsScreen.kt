package com.bekti.bektty.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.ui.components.TooltipIconButton

/** A page in Settings, shown beside the category list on wide windows. */
enum class SettingsCategory(val title: Int, val summary: Int, val icon: Int) {
    Appearance(R.string.appearance, R.string.appearance_summary, R.drawable.ic_palette),
    Terminal(R.string.terminal, R.string.terminal_summary, R.drawable.ic_terminal),
    Keyboard(R.string.keyboard, R.string.keyboard_summary, R.drawable.ic_keyboard),
    Connection(R.string.connection, R.string.connection_summary, R.drawable.ic_lan),
    Tailscale(R.string.tailscale, R.string.tailscale_summary, R.drawable.ic_tailscale),
    Keys(R.string.ssh_keys, R.string.ssh_keys_summary, R.drawable.ic_key),
    About(R.string.about, R.string.about_summary, R.drawable.ic_info)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(selected: SettingsCategory?, onSelect: (SettingsCategory) -> Unit, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings)) },
                navigationIcon = { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.back), onBack) }
            )
        }
    ) { padding ->
        Column(Modifier.verticalScroll(rememberScrollState()).padding(padding)) {
            SettingsCategory.entries.forEach { category ->
                ListItem(
                    selected = category == selected,
                    onClick = { onSelect(category) },
                    supportingContent = { Text(stringResource(category.summary)) },
                    leadingContent = { Icon(painterResource(category.icon), contentDescription = null) },
                    modifier = Modifier.padding(horizontal = 12.dp)
                ) {
                    Text(stringResource(category.title))
                }
            }
        }
    }
}

/** Fills the detail pane until a category is chosen. */
@Composable
fun SettingsPlaceholder() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.settings_placeholder), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
