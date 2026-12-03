package com.bekti.bektty.ui.hosts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.ui.components.ConfirmDialog
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.onSecondaryClick
import com.bekti.bektty.ui.theme.BekttyTheme
import kotlinx.coroutines.launch

@Composable
fun HostsScreen(viewModel: HostsViewModel, onConnect: (Host) -> Unit, onSettings: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // The host being edited: its id, NEW_HOST for a new one, or null when the form is closed.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }

    HostsContent(
        state = state,
        onConnect = onConnect,
        onSettings = onSettings,
        onAdd = { editing = NEW_HOST },
        onEdit = { editing = it.id },
        onDuplicate = { host ->
            scope.launch {
                editing = viewModel.duplicate(host, resources.getString(R.string.host_copy_name, host.displayName)).id
            }
        },
        onDelete = { deleting = it.id }
    )

    editing?.let { id ->
        val existing = state.hosts.firstOrNull { it.id == id }
        if (id != NEW_HOST && existing == null) return@let
        val password by produceState<String?>(null, id) { value = if (existing == null) "" else viewModel.password(id) }
        password?.let { saved ->
            HostFormDialog(
                initial = existing ?: remember(id) { Host() },
                initialPassword = saved,
                isNew = existing == null,
                keys = state.keys,
                keyActions = viewModel,
                onSave = { host, newPassword ->
                    viewModel.save(host, newPassword)
                    editing = null
                },
                onDismiss = { editing = null }
            )
        }
    }

    deleting?.let { id ->
        val host = state.hosts.firstOrNull { it.id == id } ?: return@let
        ConfirmDialog(
            title = stringResource(R.string.delete_host_title, host.displayName),
            text = stringResource(R.string.delete_host_body),
            confirmLabel = stringResource(R.string.delete),
            onConfirm = { viewModel.delete(host) },
            onDismiss = { deleting = null }
        )
    }
}

private const val NEW_HOST = "new"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HostsContent(
    state: HostsState,
    onConnect: (Host) -> Unit,
    onSettings: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (Host) -> Unit,
    onDuplicate: (Host) -> Unit,
    onDelete: (Host) -> Unit
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = { TooltipIconButton(R.drawable.ic_settings, stringResource(R.string.settings), onSettings) },
                scrollBehavior = scrollBehavior
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAdd,
                // Material hides the FAB's text from accessibility services, so the icon carries the label.
                icon = {
                    Icon(painterResource(R.drawable.ic_add), contentDescription = stringResource(R.string.add_host))
                },
                text = { Text(stringResource(R.string.add_host)) }
            )
        }
    ) { padding ->
        when {
            !state.loaded -> Unit

            state.hosts.isEmpty() -> EmptyHosts(Modifier.padding(padding))

            // Rows span the window so names line up under the title and menus under the app bar actions.
            else -> LazyColumn(
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding(),
                    // Room for the floating action button over the last row.
                    bottom = padding.calculateBottomPadding() + 88.dp
                )
            ) {
                items(state.hosts, key = Host::id) { host ->
                    HostRow(
                        host = host,
                        onClick = { onConnect(host) },
                        onEdit = { onEdit(host) },
                        onDuplicate = { onDuplicate(host) },
                        onDelete = { onDelete(host) }
                    )
                }
            }
        }
    }
}

@Composable
private fun HostRow(
    host: Host,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val features = listOfNotNull(
        stringResource(R.string.tag_eternal_terminal).takeIf { host.eternalTerminal },
        stringResource(R.string.tag_tmux).takeIf { host.tmux }
    )
    ListItem(
        onClick = onClick,
        onLongClick = { menu = true },
        onLongClickLabel = stringResource(R.string.more_options),
        supportingContent = {
            Column {
                Text(host.destination, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (features.isNotEmpty()) {
                    Text(
                        features.joinToString(", "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        leadingContent = {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_dns), contentDescription = null)
                }
            }
        },
        trailingContent = {
            Box {
                TooltipIconButton(R.drawable.ic_more_vert, stringResource(R.string.more_options), { menu = true })
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    val close = { menu = false }
                    MenuItem(R.string.edit, R.drawable.ic_edit, close, onEdit)
                    MenuItem(R.string.duplicate, R.drawable.ic_content_copy, close, onDuplicate)
                    MenuItem(R.string.delete, R.drawable.ic_delete, close, onDelete)
                }
            }
        },
        modifier = Modifier.onSecondaryClick { menu = true }
    ) {
        Text(host.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun MenuItem(label: Int, icon: Int, close: () -> Unit, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        onClick = {
            close()
            onClick()
        }
    )
}

@Composable
private fun EmptyHosts(modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            painterResource(R.drawable.ic_dns),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(48.dp)
        )
        Text(stringResource(R.string.hosts_empty_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(R.string.hosts_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

@Preview(name = "Phone", device = "spec:width=411dp,height=891dp")
@Preview(name = "Tablet", device = "spec:width=1280dp,height=800dp,dpi=240")
@Composable
private fun HostsPreview() {
    BekttyTheme {
        HostsContent(
            state = HostsState(
                hosts = listOf(
                    Host(name = "devvm", address = "devvm.example.com", username = "dev", tmux = true),
                    Host(name = "nas", address = "nas.example.com", username = "root", port = 2222),
                    Host(address = "build.example.com", username = "ci", eternalTerminal = true, tmux = true)
                ),
                loaded = true
            ),
            onConnect = {},
            onSettings = {},
            onAdd = {},
            onEdit = {},
            onDuplicate = {},
            onDelete = {}
        )
    }
}
