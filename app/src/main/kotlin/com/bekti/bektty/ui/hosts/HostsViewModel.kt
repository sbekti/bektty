package com.bekti.bektty.ui.hosts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.KeyImport
import com.bekti.bektty.data.SshKey
import com.bekti.bektty.data.Vault
import com.bekti.bektty.session.Sessions
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.ui.keys.KeyActions
import java.util.UUID
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HostsState(
    val hosts: List<Host> = emptyList(),
    val keys: List<SshKey> = emptyList(),
    /** Open workspaces by host id. */
    val open: Map<String, Workspace> = emptyMap(),
    val loaded: Boolean = false
)

class HostsViewModel(private val vault: Vault, private val sessions: Sessions) :
    ViewModel(),
    KeyActions {
    val state: StateFlow<HostsState> = combine(vault.data, sessions.workspaces) { data, workspaces ->
        HostsState(
            hosts = data.hosts.sortedBy { it.displayName.lowercase() },
            keys = data.keys,
            open = workspaces.associateBy { it.host.id },
            loaded = true
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), HostsState())

    suspend fun password(hostId: String): String = vault.password(hostId).orEmpty()

    /** Saves [host], with [password] when it changed, or null to keep the saved one. */
    fun save(host: Host, password: String?) {
        viewModelScope.launch { vault.saveHost(host, password) }
    }

    fun delete(host: Host) {
        sessions.disconnect(host.id)
        viewModelScope.launch { vault.deleteHost(host.id) }
    }

    /** Saves a copy of [host], with its saved password, and returns it. */
    suspend fun duplicate(host: Host, name: String): Host {
        val copy = host.copy(id = UUID.randomUUID().toString(), name = name)
        vault.saveHost(copy, password(host.id))
        return copy
    }

    override suspend fun generateKey(name: String): SshKey = vault.generateKey(name)

    override suspend fun importKey(name: String, text: String, passphrase: String?): KeyImport =
        vault.importKey(name, text, passphrase)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
