package com.bekti.bektty.data

/** What connecting to hosts and keeping their workspaces read and save. [Vault] keeps it on the device. */
interface SessionStore {
    suspend fun host(id: String): Host?

    suspend fun updatePortForwards(hostId: String, change: (List<PortForward>) -> List<PortForward>)

    suspend fun password(hostId: String): String?

    /** Saves the password typed when connecting, if the host still exists. */
    suspend fun savePassword(hostId: String, password: String)

    suspend fun keys(): List<SshKey>

    suspend fun privateKey(id: String): String?

    suspend fun knownHost(address: String, port: Int): KnownHost?

    /** Trusts [host], replacing any key saved for the same address and port. */
    suspend fun trustHost(host: KnownHost)

    /** Saves [saved] in place of the host's earlier one, with [passkeys] by Eternal Terminal session id. */
    suspend fun saveWorkspace(saved: SavedWorkspace, passkeys: Map<String, String>)

    suspend fun eternalPasskey(sessionId: String): String?

    /** Forgets the host's saved workspace, or every saved workspace when [hostId] is null. */
    suspend fun forgetWorkspaces(hostId: String? = null)
}
