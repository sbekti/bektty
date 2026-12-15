package com.bekti.bektty.data

import com.bekti.bektty.terminal.LocalLayout
import java.util.UUID
import kotlinx.serialization.Serializable

/** Everything BekTTY saves, except secrets, which live in [SecretStore]. */
@Serializable
data class AppData(
    val hosts: List<Host> = emptyList(),
    val keys: List<SshKey> = emptyList(),
    val knownHosts: List<KnownHost> = emptyList(),
    val settings: Settings = Settings(),
    val savedWorkspaces: List<SavedWorkspace> = emptyList()
)

/**
 * A workspace to reopen when the app starts, because its programs kept running on the server: a tmux or
 * Rex session to attach to again, or Eternal Terminal sessions to resume. Plain SSH shells end with the app.
 */
@Serializable
data class SavedWorkspace(
    val hostId: String,
    /** The session it was attached to: a tmux session's name, or a Rex session's ID. */
    val session: String? = null,
    /** Each tab's split layout, for workspaces without tmux. */
    val tabs: List<LocalLayout> = emptyList(),
    /** Eternal Terminal session ids by pane id, or by [TMUX] with tmux. Their keys are stored as secrets. */
    val eternal: Map<String, String> = emptyMap()
) {
    companion object {
        const val TMUX = "tmux"
    }
}

/** A server [port] to forward to this device, reached on the server at [target]. */
@Serializable
data class PortForward(val port: Int, val target: String)

/** Preferences that apply to every host. */
@Serializable
data class Settings(
    val theme: AppTheme = AppTheme.System,
    val colorScheme: String = DEFAULT_SCHEME,
    val font: TerminalFont = TerminalFont.JetBrainsMono,
    val fontSize: Int = DEFAULT_FONT_SIZE,
    /** How much inactive panes fade, from 0 (not at all) to 1 (fully). */
    val dimInactive: Float = DEFAULT_DIM,
    val cursorStyle: CursorStyle = CursorStyle.Block,
    val cursorBlink: Boolean = false,
    /** Two fingers swiped sideways switch tabs. */
    val swipeTabs: Boolean = true,
    val doubleTapPaste: Boolean = true,
    val pinchToZoom: Boolean = true,
    /** Scrolling down past the newest line hides the touch keyboard. */
    val scrollHidesKeyboard: Boolean = true,
    /** Keeps the screen awake while a host is connected. */
    val keepScreenOn: Boolean = false,
    val remoteCopy: Boolean = true,
    val confirmPaste: Boolean = true,
    val copyOnSelect: Boolean = false,
    val vibrateOnBell: Boolean = true,
    /** Notifies when a program in a terminal that isn't on screen sends a notification or rings the bell. */
    val notifications: Boolean = true,
    /** Shows the extra keys row with a hardware keyboard too. It always shows without one. */
    val extraKeysWithKeyboard: Boolean = false,
    /** The extra keys row: built-in key ids and custom key ids, in order. */
    val extraKeys: List<String> = DEFAULT_EXTRA_KEYS,
    val customKeys: List<CustomKey> = emptyList(),
    /** tmux's prefix key, in the key sequence format of [CustomKey.sequence]. */
    val tmuxPrefix: String = DEFAULT_TMUX_PREFIX,
    /** Reopens tmux and Eternal Terminal workspaces that were open when the app last stopped. */
    val reconnectOnLaunch: Boolean = true,
    /** How long the server keeps a disconnected Eternal Terminal session, or 0 for no limit. */
    val eternalTimeoutHours: Int = DEFAULT_ETERNAL_TIMEOUT_HOURS,
    /** While the device is locked, holds back the output of connected hosts until it is unlocked. */
    val pauseOutputWhileLocked: Boolean = true,
    /** How long connected hosts stay connected while the device is locked. They reconnect when it is unlocked. */
    val disconnectAfter: DisconnectAfter = DisconnectAfter.After15Minutes,
    /** Reaches tailnet hosts through BekTTY's own Tailscale node, without the Tailscale app's VPN. */
    val tailscaleEnabled: Boolean = false,
    /** The node's name in the tailnet. Empty uses the device's name with "-bektty". */
    val tailscaleHostname: String = "",
    /** Reaches private networks that tailnet devices serve as subnet routes. */
    val tailscaleSubnetRoutes: Boolean = true,
    /** Looks up names with the tailnet's DNS first: MagicDNS names and split DNS domains. */
    val tailscaleDns: Boolean = true
) {
    enum class AppTheme { System, Light, Dark }

    enum class TerminalFont { JetBrainsMono, System }

    enum class CursorStyle { Block, Bar, Underline }

    enum class DisconnectAfter(
        /** Minutes the device is locked before hosts disconnect, or null for never. */
        val minutes: Int?
    ) {
        Immediately(0),
        After15Minutes(15),
        After1Hour(60),
        Never(null)
    }

    companion object {
        const val DEFAULT_FONT_SIZE = 14
        const val DEFAULT_SCHEME = "bektty"
        const val DEFAULT_DIM = 0.35f
        const val DEFAULT_TMUX_PREFIX = "C-b"
        const val DEFAULT_ETERNAL_TIMEOUT_HOURS = 24
        val ETERNAL_TIMEOUT_CHOICES = listOf(1, 24, 168, 0)
        val DEFAULT_EXTRA_KEYS = listOf(
            "shortcuts", "esc", "tab", "shift_tab", "ctrl", "alt", "ctrl_c",
            "left", "up", "down", "right", "slash", "tilde", "dash", "pipe", "paste"
        )
    }
}

/**
 * A key the user made: a [label] for its button, and the keys or text it sends, such as
 * `C-b, c` or `text:/compact, Enter`.
 */
@Serializable
data class CustomKey(val id: String = "custom:" + UUID.randomUUID(), val label: String, val sequence: String)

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
    /** The terminal multiplexer whose windows and panes become tabs and panes. */
    val multiplexer: Multiplexer = Multiplexer.None,
    /** The tmux or Rex session to attach to, made if missing. Empty asks each time, listing the host's sessions. */
    val session: String = DEFAULT_SESSION,
    /** How BekTTY reaches Rex: through the host's SSH server, or straight to Rex's tailnet listener. */
    val rexTransport: RexTransport = RexTransport.Ssh,
    /** The port of Rex's tailnet listener, as `rex server start --extra-listen tailnet://:PORT` sets. */
    val rexPort: Int = DEFAULT_REX_PORT,
    /** A saved host to connect through, as OpenSSH's ProxyJump does. */
    val jumpHostId: String? = null,
    /** Lets programs on the host sign with this device's keys, as `ssh -A` does. */
    val agentForwarding: Boolean = false,
    val agentKeys: AgentKeys = AgentKeys.ThisKey,
    val agentApproval: AgentApproval = AgentApproval.Session,
    /** Server ports forwarded to this device on every connect, added and removed from the terminal. */
    val portForwards: List<PortForward> = emptyList(),
    /** The folder on the server that pasted files go to. ~ means the home folder. */
    val uploadFolder: String = DEFAULT_UPLOAD_FOLDER
) {
    val displayName: String get() = name.ifBlank { address }

    /** `user@host`, with the port when it isn't the default. */
    val destination: String get() = buildString {
        append(username).append('@').append(address)
        if (port != DEFAULT_SSH_PORT) append(':').append(port)
    }

    enum class Auth { Password, Key }

    enum class Multiplexer { None, Tmux, Rex }

    enum class RexTransport { Ssh, Tailscale }

    /** The keys agent forwarding offers: this host's key, or every key on the device. */
    enum class AgentKeys { ThisKey, AllKeys }

    /** When agent forwarding asks before signing: never, once per session, or every time. */
    enum class AgentApproval { Auto, Session, Ask }

    companion object {
        const val DEFAULT_SSH_PORT = 22
        const val DEFAULT_ET_PORT = 2022
        const val DEFAULT_SESSION = "main"
        const val DEFAULT_REX_PORT = 7297

        // The standard place for short-lived files, which the system cleans.
        const val DEFAULT_UPLOAD_FOLDER = "/tmp"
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
