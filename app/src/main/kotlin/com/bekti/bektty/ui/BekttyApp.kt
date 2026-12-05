package com.bekti.bektty.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.togetherWith
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfoV2
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.bekti.bektty.BekttyApplication
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.hosts.HostsScreen
import com.bekti.bektty.ui.hosts.HostsViewModel
import com.bekti.bektty.ui.settings.AboutScreen
import com.bekti.bektty.ui.settings.AppearanceScreen
import com.bekti.bektty.ui.settings.ConnectionScreen
import com.bekti.bektty.ui.settings.KeyboardScreen
import com.bekti.bektty.ui.settings.KeysScreen
import com.bekti.bektty.ui.settings.KeysViewModel
import com.bekti.bektty.ui.settings.SettingsAccess
import com.bekti.bektty.ui.settings.SettingsCategory
import com.bekti.bektty.ui.settings.SettingsPlaceholder
import com.bekti.bektty.ui.settings.SettingsScreen
import com.bekti.bektty.ui.settings.TailscaleScreen
import com.bekti.bektty.ui.settings.TerminalSettingsScreen
import com.bekti.bektty.ui.terminal.TerminalScreen
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data object HostsRoute : NavKey

@Serializable
data class TerminalRoute(val hostId: String) : NavKey

@Serializable
data object SettingsRoute : NavKey

@Serializable
data class SettingsDetailRoute(val category: SettingsCategory) : NavKey

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun BekttyApp(hostToOpen: String?, onHostOpened: () -> Unit) {
    val app = LocalContext.current.applicationContext as BekttyApplication
    val vault = app.vault
    val sessions = app.sessions
    val settings by vault.settings.collectAsStateWithLifecycle(Settings())
    val savedWorkspaces by remember(vault) { vault.data.map { it.savedWorkspaces.size } }
        .collectAsStateWithLifecycle(0)
    val scope = rememberCoroutineScope()
    val backStack = rememberNavBackStack(HostsRoute)
    val windowInfo = currentWindowAdaptiveInfoV2()
    val directive = remember(windowInfo) {
        calculatePaneScaffoldDirective(windowInfo).copy(horizontalPartitionSpacerSize = 0.dp)
    }
    val twoPane = directive.maxHorizontalPartitions > 1
    val listDetail = rememberListDetailSceneStrategy<NavKey>(directive = directive)

    fun openSettings(category: SettingsCategory) {
        val top = backStack.lastOrNull()
        if (top is SettingsDetailRoute) {
            backStack[backStack.lastIndex] = SettingsDetailRoute(category)
        } else {
            backStack.add(SettingsDetailRoute(category))
        }
    }

    // The host list always stays.
    fun pop() {
        if (backStack.size > 1) backStack.removeLastOrNull()
    }

    /** The back arrow. Side by side, the category list and its page are one screen, so it leaves both. */
    fun back() {
        if (twoPane && backStack.lastOrNull() is SettingsDetailRoute) pop()
        pop()
    }

    // A notification asked to open a host's terminal.
    LaunchedEffect(hostToOpen) {
        val id = hostToOpen ?: return@LaunchedEffect
        val route = TerminalRoute(id)
        if (sessions.workspace(id) != null && backStack.lastOrNull() != route) backStack.add(route)
        onHostOpened()
    }

    fun openSettings() {
        backStack.add(SettingsRoute)
        if (twoPane) backStack.add(SettingsDetailRoute(SettingsCategory.entries.first()))
    }

    NavDisplay(
        backStack = backStack,
        // Screens change at once, without sliding. The predictive back gesture keeps its preview.
        transitionSpec = { INSTANT },
        popTransitionSpec = { INSTANT },
        // System Back. Navigation 3 calls this once for each entry of the screen it leaves.
        onBack = ::pop,
        sceneStrategies = listOf(listDetail),
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator()
        ),
        entryProvider = entryProvider {
            entry<HostsRoute> {
                HostsScreen(
                    viewModel = viewModel { HostsViewModel(vault, sessions) },
                    onConnect = { host ->
                        sessions.open(host)
                        backStack.add(TerminalRoute(host.id))
                    },
                    onSettings = ::openSettings
                )
            }
            entry<TerminalRoute> { route ->
                val workspaces by sessions.workspaces.collectAsStateWithLifecycle()
                val workspace = workspaces.firstOrNull { it.host.id == route.hostId }
                if (workspace != null) {
                    // While this terminal shows, its programs' alerts don't need notifications.
                    LifecycleResumeEffect(workspace) {
                        sessions.showing(workspace)
                        onPauseOrDispose { sessions.showing(null) }
                    }
                    TerminalScreen(
                        workspace = workspace,
                        settings = settings,
                        onSettings = { change -> scope.launch { vault.updateSettings(change) } },
                        onOpenSettings = ::openSettings,
                        onBack = ::back
                    )
                } else {
                    // The workspace ended, or didn't survive the app being stopped.
                    LaunchedEffect(route) { if (backStack.lastOrNull() == route) backStack.removeLastOrNull() }
                }
            }
            entry<SettingsRoute>(
                metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { SettingsPlaceholder() })
            ) {
                SettingsScreen(
                    selected = (backStack.lastOrNull() as? SettingsDetailRoute)?.category?.takeIf { twoPane },
                    onSelect = ::openSettings,
                    onBack = ::back
                )
            }
            entry<SettingsDetailRoute>(metadata = ListDetailSceneStrategy.detailPane()) { route ->
                // Detail pages show a back arrow only when they fill the window.
                val onBack = if (twoPane) null else ::back
                val access = SettingsAccess(settings) { change -> scope.launch { vault.updateSettings(change) } }
                when (route.category) {
                    SettingsCategory.Appearance -> AppearanceScreen(access, onBack)

                    SettingsCategory.Terminal -> TerminalSettingsScreen(access, onBack)

                    SettingsCategory.Keyboard -> KeyboardScreen(access, onBack)

                    SettingsCategory.Connection -> ConnectionScreen(
                        access = access,
                        saved = savedWorkspaces,
                        onForget = { scope.launch { vault.forgetWorkspaces() } },
                        onBack = onBack
                    )

                    SettingsCategory.Tailscale -> TailscaleScreen(access, onBack)

                    SettingsCategory.Keys -> KeysScreen(viewModel { KeysViewModel(vault) }, onBack)

                    SettingsCategory.About -> AboutScreen(onBack)
                }
            }
        }
    )
}

private val INSTANT = EnterTransition.None togetherWith ExitTransition.None
