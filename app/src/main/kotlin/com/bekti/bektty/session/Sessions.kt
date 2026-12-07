package com.bekti.bektty.session

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.Settings
import com.bekti.bektty.data.Vault
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.terminal.Alert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** The open workspaces, one per host. They run while [SessionService] keeps the app alive. */
class Sessions(private val context: Context, private val vault: Vault) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val open = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = open.asStateFlow()

    // The device's default network, or null while it has none. Reconnecting waits for one, and
    // doesn't wait out its backoff when the device joins one.
    private val network = MutableStateFlow<Network?>(null)

    private val alerts = AlertNotifier(context)
    private val log = Logger("network")
    private var settings = Settings()
    private val savedWorkspaces = vault.data.map { it.savedWorkspaces }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    // The workspace whose terminal is on screen, if any.
    private var showing: Workspace? = null

    init {
        scope.launch { vault.settings.collect { settings = it } }
        scope.launch { reopen() }
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    log.info("network available")
                    this@Sessions.network.value = network
                    // Connections made over the previous network may be dead without knowing it yet.
                    scope.launch { open.value.forEach { it.checkConnection() } }
                }

                override fun onLost(network: Network) {
                    // Another network may have become the default first.
                    if (this@Sessions.network.compareAndSet(network, null)) log.info("network lost")
                }
            }
        )
    }

    fun workspace(hostId: String): Workspace? = open.value.firstOrNull { it.host.id == hostId }

    /** Reopens the workspaces saved when the app last stopped, if the user wants that. */
    private suspend fun reopen() {
        val data = vault.data.first()
        if (!data.settings.reconnectOnLaunch) return
        for (saved in data.savedWorkspaces) {
            val host = data.hosts.firstOrNull { it.id == saved.hostId } ?: continue
            if (host.tmux || host.eternalTerminal) open(host, saved)
        }
    }

    /**
     * Returns the host's workspace, connecting a new one if it has none. A new one resumes what the
     * host's saved workspace kept running: its tmux session, or its Eternal Terminal shells.
     */
    fun open(
        host: Host,
        saved: SavedWorkspace? = savedWorkspaces.value.firstOrNull { it.hostId == host.id }
    ): Workspace {
        workspace(host.id)?.let { return it }
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        val onEnd = { ended: Workspace -> open.update { it - ended } }
        val workspace = if (host.tmux) {
            TmuxWorkspace(host, vault, child, network, ::settings, saved, onEnd)
        } else {
            PlainWorkspace(host, vault, child, network, ::settings, saved, onEnd)
        }
        workspace.onAlert = ::alert
        open.update { it + workspace }
        context.startForegroundService(Intent(context, SessionService::class.java))
        workspace.start()
        return workspace
    }

    fun disconnect(hostId: String) {
        workspace(hostId)?.disconnect()
    }

    fun disconnectAll() = open.value.forEach { it.disconnect() }

    /** Records that [workspace]'s terminal is on screen, or that none is when null, and clears its alert. */
    fun showing(workspace: Workspace?) {
        showing = workspace
        workspace?.let { alerts.clear(it.host) }
    }

    /** Notifies about [alert] unless its tab is on screen. */
    private fun alert(workspace: Workspace, tab: Tab?, alert: Alert) {
        if (!settings.notifications) return
        if (workspace === showing && (tab == null || tab === workspace.selected)) return
        alerts.post(workspace.host, tab?.title, alert)
    }
}
