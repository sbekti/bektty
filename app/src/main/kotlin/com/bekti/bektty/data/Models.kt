package com.bekti.bektty.data

import java.util.UUID
import kotlinx.serialization.Serializable

/** Everything BekTTY saves, except secrets, which live in [SecretStore]. */
@Serializable
data class AppData(
    val hosts: List<Host> = emptyList(),
    val keys: List<SshKey> = emptyList(),
    val knownHosts: List<KnownHost> = emptyList(),
    val settings: Settings = Settings()
)

/** Preferences that apply to every host. */
@Serializable
data class Settings(val fontSize: Int = DEFAULT_FONT_SIZE) {
    companion object {
        const val DEFAULT_FONT_SIZE = 14
    }
}

@Serializable
data class Host(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val address: String = "",
    val port: Int = DEFAULT_SSH_PORT,
    val username: String = "",
    val auth: Auth = Auth.Password,
    val keyId: String? = null,
    val eternalTerminal: Boolean = false,
    val eternalTerminalPort: Int = DEFAULT_ET_PORT,
    val tmux: Boolean = false,
    val tmuxSession: String = DEFAULT_TMUX_SESSION
) {
    val displayName: String get() = name.ifBlank { address }

    /** `user@host`, with the port when it isn't the default. */
    val destination: String get() = buildString {
        append(username).append('@').append(address)
        if (port != DEFAULT_SSH_PORT) append(':').append(port)
    }

    enum class Auth { Password, Key }

    companion object {
        const val DEFAULT_SSH_PORT = 22
        const val DEFAULT_ET_PORT = 2022
        const val DEFAULT_TMUX_SESSION = "main"
    }
}

/** An SSH key pair. The private key is stored encrypted in [SecretStore]. */
@Serializable
data class SshKey(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** Algorithm and base64 blob, as in authorized_keys but without a comment. */
    val publicKey: String,
    val fingerprint: String
) {
    val algorithm: String get() = publicKey.substringBefore(' ')

    /** The line to add to `~/.ssh/authorized_keys`, with the key name as its comment. */
    val authorizedKeysLine: String get() = "$publicKey $name"
}

/** A server key the user trusted on first connection. */
@Serializable
data class KnownHost(val address: String, val port: Int, val algorithm: String, val fingerprint: String) {
    /** `host:port`, which identifies the entry. */
    val endpoint: String get() = "$address:$port"
}
