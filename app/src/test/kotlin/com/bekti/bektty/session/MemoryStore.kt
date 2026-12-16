package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.KnownHost
import com.bekti.bektty.data.PortForward
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.data.SshKey

/** A [SessionStore] in memory, holding [hosts] and what workspaces save. */
internal class MemoryStore(vararg hosts: Host) : SessionStore {
    private val hosts = hosts.associateBy { it.id }.toMutableMap()
    val workspaces = mutableMapOf<String, SavedWorkspace>()

    override suspend fun host(id: String) = hosts[id]

    override suspend fun updatePortForwards(hostId: String, change: (List<PortForward>) -> List<PortForward>) {
        hosts.computeIfPresent(hostId) { _, host -> host.copy(portForwards = change(host.portForwards)) }
    }

    override suspend fun password(hostId: String): String? = null

    override suspend fun savePassword(hostId: String, password: String) = Unit

    override suspend fun keys(): List<SshKey> = emptyList()

    override suspend fun privateKey(id: String): String? = null

    override suspend fun knownHost(address: String, port: Int): KnownHost? = null

    override suspend fun trustHost(host: KnownHost) = Unit

    override suspend fun saveWorkspace(saved: SavedWorkspace, passkeys: Map<String, String>) {
        workspaces[saved.hostId] = saved
    }

    override suspend fun eternalPasskey(sessionId: String): String? = null

    override suspend fun forgetWorkspaces(hostId: String?) {
        if (hostId == null) workspaces.clear() else workspaces -= hostId
    }
}
