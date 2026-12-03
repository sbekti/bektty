package com.bekti.bektty.ui.terminal

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.session.Tab
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.ui.components.MenuItem
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.isCompactWidth

/**
 * The terminal's top bar, in the terminal's colors. Wide windows show a tab strip, as a desktop
 * browser does. Phone-sized windows show the tab's title and a tab switcher with the tab count.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalTopBar(
    workspace: Workspace,
    onBack: () -> Unit,
    onCloseTab: (Tab) -> Unit,
    onClosePane: () -> Unit,
    onFind: () -> Unit,
    onPasteImage: () -> Unit,
    onPorts: () -> Unit,
    onSettings: () -> Unit,
    onDisconnect: () -> Unit,
    extraKeys: ExtraKeysToggle?
) {
    val compact = isCompactWidth()
    val hostName = workspace.host.displayName
    TopAppBar(
        navigationIcon = {
            TooltipIconButton(
                R.drawable.ic_arrow_back,
                stringResource(R.string.back),
                onBack,
                keys = Shortcut.keys(Shortcut.Hosts),
                focusable = false
            )
        },
        // The host is always named: as the title with the tab's title under it on phones,
        // and before the tab strip elsewhere.
        title = {
            // A tab row with no tabs crashes, and tmux reports its windows just after connecting.
            if (compact || !workspace.started || workspace.tabs.isEmpty()) {
                Text(hostName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(hostName, maxLines = 1, modifier = Modifier.padding(end = 8.dp).widthIn(max = 200.dp))
                    TabStrip(workspace, onCloseTab)
                }
            }
        },
        subtitle = {
            val tabTitle = workspace.selected?.title
            if (compact && tabTitle != null) Text(tabTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        actions = {
            if (compact) {
                TabSwitcher(workspace, onCloseTab)
            } else {
                TooltipIconButton(
                    R.drawable.ic_add,
                    stringResource(R.string.new_tab),
                    workspace::newTab,
                    keys = Shortcut.keys(Shortcut.NewTab),
                    focusable = false
                )
            }
            TerminalMenu(workspace, onClosePane, onFind, onPasteImage, onPorts, onSettings, onDisconnect, extraKeys)
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = TerminalBackground,
            titleContentColor = TerminalForeground,
            subtitleContentColor = TerminalForeground.copy(alpha = UNSELECTED_ALPHA),
            navigationIconContentColor = TerminalForeground,
            actionIconContentColor = TerminalForeground
        )
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabStrip(workspace: Workspace, onCloseTab: (Tab) -> Unit) {
    val selected = workspace.tabs.indexOf(workspace.selected).coerceAtLeast(0)
    SecondaryScrollableTabRow(
        selectedTabIndex = selected,
        containerColor = Color.Transparent,
        contentColor = TerminalForeground,
        edgePadding = 0.dp,
        indicator = {
            TabRowDefaults.SecondaryIndicator(Modifier.tabIndicatorOffset(selected), color = TerminalForeground)
        },
        divider = {}
    ) {
        workspace.tabs.forEach { tab ->
            val title = tab.title ?: stringResource(R.string.shell)
            Tab(
                selected = tab == workspace.selected,
                onClick = { workspace.select(tab) },
                modifier = NotFocusable,
                selectedContentColor = TerminalForeground,
                unselectedContentColor = TerminalForeground.copy(alpha = UNSELECTED_ALPHA)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.size(12.dp))
                    Text(
                        title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.widthIn(max = 200.dp)
                    )
                    TooltipIconButton(
                        R.drawable.ic_close,
                        stringResource(R.string.close_tab, title),
                        { onCloseTab(tab) },
                        focusable = false
                    )
                }
            }
        }
    }
}

/** A button with the tab count, as in mobile browsers, that lists the tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabSwitcher(workspace: Workspace, onCloseTab: (Tab) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val count = workspace.tabs.size
    val label = pluralStringResource(R.plurals.tab_count, count, count)
    Box {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(stringResource(R.string.tabs)) } },
            state = rememberTooltipState()
        ) {
            IconButton(onClick = { open = true }, modifier = NotFocusable.semantics { contentDescription = label }) {
                Box(
                    Modifier
                        .size(22.dp)
                        .border(2.dp, TerminalForeground, RoundedCornerShape(5.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("$count", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            workspace.tabs.forEach { tab ->
                val title = tab.title ?: stringResource(R.string.shell)
                DropdownMenuItem(
                    text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        open = false
                        workspace.select(tab)
                    },
                    leadingIcon = {
                        if (tab == workspace.selected) {
                            Icon(painterResource(R.drawable.ic_check), contentDescription = null)
                        } else {
                            Spacer(Modifier.size(24.dp))
                        }
                    },
                    trailingIcon = {
                        IconButton(onClick = {
                            open = false
                            onCloseTab(tab)
                        }) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close_tab, title))
                        }
                    }
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.new_tab)) },
                onClick = {
                    open = false
                    workspace.newTab()
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) }
            )
        }
    }
}

@Composable
private fun TerminalMenu(
    workspace: Workspace,
    onClosePane: () -> Unit,
    onFind: () -> Unit,
    onPasteImage: () -> Unit,
    onPorts: () -> Unit,
    onSettings: () -> Unit,
    onDisconnect: () -> Unit,
    extraKeys: ExtraKeysToggle?
) {
    var open by remember { mutableStateOf(false) }
    Box {
        TooltipIconButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), {
            open = true
        }, focusable = false)
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val close = { open = false }
            if (workspace.selected != null) {
                MenuItem(
                    R.string.split_right,
                    R.drawable.ic_splitscreen_right,
                    close,
                    Shortcut.keys(Shortcut.SplitRight)
                ) {
                    workspace.split(horizontal = true)
                }
                MenuItem(
                    R.string.split_down,
                    R.drawable.ic_splitscreen_bottom,
                    close,
                    Shortcut.keys(Shortcut.SplitDown)
                ) {
                    workspace.split(horizontal = false)
                }
                if ((workspace.selected?.panes?.size ?: 0) > 1) {
                    MenuItem(
                        R.string.close_pane,
                        R.drawable.ic_close,
                        close,
                        Shortcut.keys(Shortcut.Close),
                        onClosePane
                    )
                }
                HorizontalDivider()
                MenuItem(R.string.find, R.drawable.ic_search, close, Shortcut.keys(Shortcut.Find), onFind)
                MenuItem(R.string.paste_image, R.drawable.ic_image, close, onClick = onPasteImage)
                MenuItem(R.string.open_port, R.drawable.ic_open_in_browser, close, onClick = onPorts)
                extraKeys?.let { toggle ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.extra_keys)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_keyboard), contentDescription = null) },
                        trailingIcon = {
                            if (toggle.shown) Icon(painterResource(R.drawable.ic_check), contentDescription = null)
                        },
                        modifier = Modifier.semantics { selected = toggle.shown },
                        onClick = {
                            close()
                            toggle.onToggle()
                        }
                    )
                }
                HorizontalDivider()
            }
            MenuItem(R.string.settings, R.drawable.ic_settings, close, onClick = onSettings)
            MenuItem(
                if (workspace.keepsRunning) R.string.detach else R.string.disconnect,
                R.drawable.ic_link_off,
                close,
                onClick = onDisconnect
            )
        }
    }
}

/** Shows or hides the extra keys while a hardware keyboard is attached. */
internal class ExtraKeysToggle(val shown: Boolean, val onToggle: () -> Unit)

private const val UNSELECTED_ALPHA = 0.7f

// Controls over the terminal leave keyboard focus with it, so typed keys always reach the shell.
private val NotFocusable = Modifier.focusProperties { canFocus = false }
