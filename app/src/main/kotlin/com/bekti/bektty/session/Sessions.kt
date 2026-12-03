package com.bekti.bektty.session

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.Settings
import com.bekti.bektty.data.Vault
import com.bekti.bektty.terminal.Alert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** The open workspaces, one per host. They run while [SessionService] keeps the app alive. */
class Sessions(private val context: Context, private val vault: Vault) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val open = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = open.asStateFlow()

    // Emits when the device joins a network, so reconnecting doesn't wait out its backoff.
    private val network = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val alerts = AlertNotifier(context)
    private var settings = Settings()

    // The workspace whose terminal is on screen, if any.
    private var showing: Workspace? = null

    init {
        scope.launch { vault.settings.collect { settings = it } }
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    this@Sessions.network.tryEmit(Unit)
                }
            }
        )
    }

    fun workspace(hostId: String): Workspace? = open.value.firstOrNull { it.host.id == hostId }

    /** Returns the host's workspace, connecting a new one if it has none. */
    fun open(host: Host): Workspace {
        workspace(host.id)?.let { return it }
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        val onEnd = { ended: Workspace -> open.update { it - ended } }
        val workspace = if (host.tmux) {
            TmuxWorkspace(host, vault, child, network, onEnd)
        } else {
            PlainWorkspace(host, vault, child, network, onEnd)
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
