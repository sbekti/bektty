package com.bekti.bektty.ui.hosts

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.KeyImport
import com.bekti.bektty.data.SshKey
import com.bekti.bektty.data.Vault
import com.bekti.bektty.ui.keys.KeyActions
import java.util.UUID
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HostsState(
    val hosts: List<Host> = emptyList(),
    val keys: List<SshKey> = emptyList(),
    val loaded: Boolean = false
)

class HostsViewModel(private val vault: Vault) :
    ViewModel(),
    KeyActions {
    val state: StateFlow<HostsState> = vault.data
        .map { data -> HostsState(data.hosts.sortedBy { it.displayName.lowercase() }, data.keys, loaded = true) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), HostsState())

    suspend fun password(hostId: String): String = vault.password(hostId).orEmpty()

    fun save(host: Host, password: String) {
        viewModelScope.launch { vault.saveHost(host, password) }
    }

    fun delete(host: Host) {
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
