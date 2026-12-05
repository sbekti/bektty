package com.bekti.bektty.ui.settings

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.components.TooltipIconButton

/** Reads and changes [Settings]. Pages call [update] with how to change them. */
class SettingsAccess(val settings: Settings, val update: ((Settings) -> Settings) -> Unit)

/** A settings page that scrolls. The back arrow shows when the page fills the window. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPage(title: String, onBack: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    onBack?.let { TooltipIconButton(R.drawable.ic_arrow_back, stringResource(R.string.back), it) }
                }
            )
        }
    ) { padding ->
        // When the terminal closes, Android hands focus to the window, and Compose would give it to a
        // slider, the one control that takes focus under touch, and scroll to it. Under touch, focus
        // stays out of the page. A key press switches to keyboard mode, so Tab still moves focus in.
        val inputMode = LocalInputModeManager.current
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .focusProperties { onEnter = { if (inputMode.inputMode == InputMode.Touch) cancelFocusChange() } }
                .focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
            content = content
        )
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
    )
}

/** A paragraph that explains the settings around it. */
@Composable
internal fun HelpText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

/** A setting that is on or off. The whole row toggles it. */
@Composable
internal fun SwitchRow(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        supportingContent = summary?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null) },
        modifier = Modifier.toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
    ) {
        Text(title)
    }
}
