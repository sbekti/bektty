package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.KnownHost
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure.Reason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyFingerprint
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PortForwarder
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig

/**
 * Opens signed-in SSH connections to one host, through its jump host if it has one, or through
 * Tailscale when the tailnet routes the host and BekTTY's own Tailscale node is on. Verifies the
 * server key against known hosts, then signs in with the host's key or password, and asks the user
 * only for what is missing. A password typed here is remembered for reconnecting until the workspace
 * closes. [through] lists the hosts already on the way, to catch jump hosts that form a loop.
 */
internal class Connector(
    private val host: Host,
    private val vault: SessionStore,
    private val prompts: Asker,
    private val through: Set<String> = emptySet()
) {
    private var typedPassword: String? = null
    private val agent = if (host.agentForwarding) Agent(host, vault, prompts) else null

    // The jump host's own connector, and each connection's jump connection, closed along with it.
    private var jump: Connector? = null
    private val jumps = mutableMapOf<SshClient, SshClient>()

    // A tunnel through the jump host to the Eternal Terminal port, and the connection it runs on.
    private var eternalTunnel: Pair<SshClient, PortForwarder>? = null
    private val tunnelLock = Mutex()

    // Loopback ports that reach the host's ports over Tailscale, by host port.
    private val tailnetPorts = mutableMapOf<Int, Int>()
    private var generation = 0L
    private val log = Logger("connect")

    /**
     * Connects and signs in. sshlib does socket work on the calling thread, so this moves to the IO pool.
     * A server key seen for the first time ends the connection, so the timeouts don't run while the user
     * decides. Once trusted, it connects again.
     */
    suspend fun connect(): SshClient = acquireOnIo(::disconnect) {
        try {
            connectNow()
        } catch (untrusted: UntrustedKey) {
            val key = untrusted.key
            prompts.ask(Prompt.TrustHost(host.displayName, key.endpoint, key.algorithm, key.fingerprint))
                ?: throw ConnectFailure(Reason.Canceled)
            vault.trustHost(key)
            connectNow()
        }
    }

    /** Disconnects [client], and its connection to the jump host. */
    suspend fun disconnect(client: SshClient?) {
        client ?: return
        closeClient(client)
        val via = synchronized(jumps) { jumps.remove(client) }
        jump?.disconnect(via)
    }

    /**
     * Where Eternal Terminal connects for [port]: the host itself, a loopback port that reaches it over
     * Tailscale, or a local tunnel through the jump host, which stays open for reconnecting until the
     * jump connection drops.
     */
    suspend fun eternalEndpoint(port: Int): Pair<String, Int> = tunnelLock.withLock {
        val jumpHost = jumpHost() ?: return tailnetPort(port)?.let { LOOPBACK to it } ?: (host.address to port)
        eternalTunnel?.let { (client, tunnel) ->
            if (client.isAuthenticated && tunnel.isActive) return tunnel.boundHost to tunnel.boundPort
            eternalTunnel = null
            jump?.disconnect(client)
        }
        val via = jumpConnector(jumpHost).connect()
        val tunnel = try {
            withContext(Dispatchers.IO) { via.localPortForward(0, host.address, port) }
                ?: throw ConnectFailure(Reason.Lost)
        } catch (failure: Throwable) {
            jump?.disconnect(via)
            throw failure
        }
        eternalTunnel = via to tunnel
        tunnel.boundHost to tunnel.boundPort
    }

    /** Closes the tunnels to the host, when the workspace ends or sleeps. Connecting opens them again. */
    suspend fun release() {
        synchronized(tailnetPorts) {
            generation++
            tailnetPorts.values.toList().also { tailnetPorts.clear() }
        }
            .forEach(Tailnet::closeForward)
        tunnelLock.withLock {
            val via = eternalTunnel?.first
            eternalTunnel = null
            jump?.disconnect(via)
            jump?.release()
        }
    }

    /** A loopback port that reaches [port] on the host over Tailscale, or null when the tailnet doesn't. */
    private suspend fun tailnetPort(port: Int): Int? {
        val expected = synchronized(tailnetPorts) {
            tailnetPorts[port]?.takeIf(Tailnet::isOpen)?.let { return it }
            generation
        }
        val local = Tailnet.forward(host.address, port) ?: return null
        // Another connection may have opened one meanwhile. Keep the first.
        val first = synchronized(tailnetPorts) {
            if (generation != expected) {
                Tailnet.closeForward(local)
                throw ConnectFailure(Reason.Lost)
            }
            tailnetPorts[port]?.takeIf(Tailnet::isOpen).also { if (it == null) tailnetPorts[port] = local }
        }
        if (first != null) {
            Tailnet.closeForward(local)
            return first
        }
        log.info("${host.displayName} port $port goes through Tailscale")
        return local
    }

    private suspend fun jumpHost(): Host? {
        val id = host.jumpHostId ?: return null
        val jumpHost = vault.host(id) ?: throw ConnectFailure(Reason.JumpHostMissing)
        if (jumpHost.id == host.id || jumpHost.id in through) throw ConnectFailure(Reason.JumpHostLoop)
        return jumpHost
    }

    @Synchronized
    private fun jumpConnector(jumpHost: Host): Connector =
        jump ?: Connector(jumpHost, vault, prompts, through + host.id).also { jump = it }

    private suspend fun connectNow(): SshClient {
        val jumpHost = jumpHost()
        val via = jumpHost?.let { jumpConnector(it).connect() }
        val tailnetPort = if (via == null) tailnetPort(host.port) else null
        var changedKey: String? = null
        var newKey: KnownHost? = null
        val verifier = object : HostKeyVerifier {
            override suspend fun verify(key: PublicKey): Boolean {
                val fingerprint = KeyFingerprint.sha256(key.encoded)
                val known = vault.knownHost(host.address, host.port)
                return when {
                    known?.fingerprint == fingerprint -> true

                    known != null -> {
                        changedKey = fingerprint
                        false
                    }

                    else -> {
                        newKey = KnownHost(host.address, host.port, key.type, fingerprint)
                        false
                    }
                }
            }
        }
        val config = SshClientConfig.Builder().apply {
            this.host = if (tailnetPort != null) LOOPBACK else this@Connector.host.address
            port = tailnetPort ?: this@Connector.host.port
            hostKeyVerifier = verifier
            keepAliveIntervalMs = KEEP_ALIVE_MS
            // Terminal output and the history tmux sends on reconnecting compress well. Servers that
            // don't allow compression negotiate none.
            enableCompression = true
            // sshlib, like OpenSSH 9.5+, sends keystrokes on a 20 ms schedule with chaff, which hides
            // typing rhythm from someone watching the network, at a cost on every key and every slow
            // link. Encryption already hides what is typed, and Eternal Terminal doesn't do this either.
            obscureKeystrokeTimingIntervalMs = 0
            // BekTTY closes connections itself. Otherwise a command that ends, such as listing ports,
            // would close a connection that forwards and tunnels still use.
            autoDisconnectOnLastChannelClose = false
            // While the device is locked, a plain SSH terminal stops reading, and the server stops sending
            // once this window is full. sshlib's 2 MB lets that much arrive per terminal; 256 KB still
            // carries about 2.5 MB/s over a 100 ms round trip.
            sessionWindowSize = SESSION_WINDOW_BYTES
            handshakeTimeoutMs = TIMEOUT_MS
            if (via != null) {
                transportFactory = via.openDirectTcpipTransport(this@Connector.host.address, this@Connector.host.port)
                    ?: run {
                        jump?.disconnect(via)
                        throw ConnectFailure(Reason.Lost)
                    }
            }
        }.build()
        val client = SshClient(config)
        try {
            // sshlib has no timeout for the TCP connect itself, and a blocked network never answers.
            val connected = withTimeoutOrNull(TIMEOUT_MS) { client.connect() }
                ?: throw ConnectFailure(Reason.Unreachable)
            when (val result = connected) {
                ConnectResult.Success -> Unit

                is ConnectResult.HostKeyRejected -> throw newKey?.let(::UntrustedKey)
                    ?: ConnectFailure(Reason.HostKeyChanged, changedKey)

                is ConnectResult.TransportError -> throw ConnectFailure.from(result.cause)

                is ConnectResult.AlgorithmMismatch -> throw ConnectFailure(Reason.Other, result.message)

                is ConnectResult.ProtocolError -> throw ConnectFailure(Reason.Other, result.message)
            }
            signIn(client)
            agent?.let(client::enableAgentForwarding)
            if (via != null) synchronized(jumps) { jumps[client] = via }
            return client
        } catch (failure: Throwable) {
            closeClient(client)
            jump?.disconnect(via)
            if (failure is CancellationException || failure is UntrustedKey) throw failure
            throw ConnectFailure.from(failure)
        }
    }

    private suspend fun signIn(client: SshClient) {
        val allowed = if (host.auth == Host.Auth.Key) {
            val key = host.keyId?.let { vault.privateKey(it) } ?: throw ConnectFailure(Reason.KeyMissing)
            when (val result = client.authenticatePublicKey(host.username, key, null)) {
                is AuthResult.Success -> return
                is AuthResult.Failure -> result.allowedMethods
                is AuthResult.Error -> throw ConnectFailure(Reason.Other, result.message)
            }
        } else {
            setOf(PASSWORD)
        }
        // After a key, the server may still want a password or a one-time code (two-factor sign-in).
        when {
            PASSWORD in allowed && host.auth == Host.Auth.Password -> signInWithPassword(client)
            KEYBOARD_INTERACTIVE in allowed -> signInInteractively(client, null)
            PASSWORD in allowed -> signInWithPassword(client)
            else -> throw ConnectFailure(Reason.SignInRejected)
        }
    }

    private suspend fun signInWithPassword(client: SshClient) {
        var candidate = typedPassword ?: vault.password(host.id)
        var retry = false
        repeat(PASSWORD_ATTEMPTS) {
            val answer = candidate?.let { PasswordAnswer(it, save = false) }
                ?: prompts.ask(Prompt.Password(host.displayName, host.destination, retry))
                ?: throw ConnectFailure(Reason.Canceled)
            candidate = null
            when (val result = client.authenticatePassword(host.username, answer.password)) {
                is AuthResult.Success -> {
                    typedPassword = answer.password
                    if (answer.save) vault.savePassword(host.id, answer.password)
                    return
                }

                // Servers that use PAM often take the password only through keyboard-interactive.
                is AuthResult.Failure -> if (PASSWORD !in result.allowedMethods) {
                    if (KEYBOARD_INTERACTIVE !in result.allowedMethods) throw ConnectFailure(Reason.SignInRejected)
                    return signInInteractively(client, answer.password)
                }

                is AuthResult.Error -> throw ConnectFailure(Reason.Other, result.message)
            }
            retry = true
        }
        throw ConnectFailure(Reason.SignInRejected)
    }

    /** Answers the server's questions. A single hidden question gets [password] when there is one. */
    private suspend fun signInInteractively(client: SshClient, password: String?) {
        var unused = password
        val callback = object : KeyboardInteractiveCallback {
            override suspend fun onInfoRequest(
                name: String,
                instruction: String,
                prompts: List<KeyboardInteractiveCallback.Prompt>,
                respond: suspend (List<String>) -> Unit
            ) {
                val known = unused
                val answers = when {
                    prompts.isEmpty() -> emptyList()

                    known != null && prompts.size == 1 && !prompts[0].echo -> listOf(known).also { unused = null }

                    else -> this@Connector.prompts.ask(
                        Prompt.Questions(
                            host.displayName,
                            name,
                            instruction,
                            prompts.map {
                                Question(it.text, it.echo)
                            }
                        )
                    ) ?: throw ConnectFailure(Reason.Canceled)
                }
                respond(answers)
            }
        }
        when (val result = client.authenticateKeyboardInteractive(host.username, callback)) {
            is AuthResult.Success -> if (password != null) typedPassword = password
            is AuthResult.Error -> throw ConnectFailure(Reason.Other, result.message)
            else -> throw ConnectFailure(Reason.SignInRejected)
        }
    }

    private companion object {
        const val PASSWORD = "password"
        const val KEYBOARD_INTERACTIVE = "keyboard-interactive"
        const val PASSWORD_ATTEMPTS = 3
        const val KEEP_ALIVE_MS = 15_000L
        const val TIMEOUT_MS = 15_000L
        const val SESSION_WINDOW_BYTES = 256 * 1024
    }
}

/** The server's key isn't known yet. [Connector.connect] asks the user whether to trust it. */
private class UntrustedKey(val key: KnownHost) : Exception()

/** Shows prompts to the user. */
internal interface Asker {
    /** Shows [prompt] and waits for the answer, or null if the user cancels. */
    suspend fun <T> ask(prompt: Prompt<T>): T?
}
