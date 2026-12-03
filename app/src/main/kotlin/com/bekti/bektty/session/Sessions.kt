package com.bekti.bektty.session

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.Vault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job

/** The open workspaces, one per host. They run while [SessionService] keeps the app alive. */
class Sessions(private val context: Context, private val vault: Vault) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val open = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = open.asStateFlow()

    // Emits when the device joins a network, so reconnecting doesn't wait out its backoff.
    private val network = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    init {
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
        open.update { it + workspace }
        context.startForegroundService(Intent(context, SessionService::class.java))
        workspace.start()
        return workspace
    }

    fun disconnect(hostId: String) {
        workspace(hostId)?.disconnect()
    }

    fun disconnectAll() = open.value.forEach { it.disconnect() }
}
