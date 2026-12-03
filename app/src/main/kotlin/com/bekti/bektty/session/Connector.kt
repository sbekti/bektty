package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.KnownHost
import com.bekti.bektty.data.Vault
import com.bekti.bektty.session.ConnectFailure.Reason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyFingerprint
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig

/**
 * Opens signed-in SSH connections to one host. Verifies the server key against known hosts,
 * then signs in with the host's key or password, and asks the user only for what is missing.
 * A password typed here is remembered for reconnecting until the workspace closes.
 */
internal class Connector(private val host: Host, private val vault: Vault, private val prompts: Asker) {
    private var typedPassword: String? = null

    /** Connects and signs in. sshlib does socket work on the calling thread, so this moves to the IO pool. */
    suspend fun connect(): SshClient = withContext(Dispatchers.IO) { connectNow() }

    private suspend fun connectNow(): SshClient {
        var changedKey: String? = null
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
                        val endpoint = KnownHost(host.address, host.port, key.type, fingerprint)
                        prompts.ask(Prompt.TrustHost(endpoint.endpoint, key.type, fingerprint)) ?: return false
                        vault.trustHost(endpoint)
                        true
                    }
                }
            }
        }
        val config = SshClientConfig.Builder().apply {
            this.host = this@Connector.host.address
            port = this@Connector.host.port
            hostKeyVerifier = verifier
            keepAliveIntervalMs = KEEP_ALIVE_MS
            handshakeTimeoutMs = TIMEOUT_MS
        }.build()
        val client = SshClient(config)
        try {
            // sshlib has no timeout for the TCP connect itself, and a blocked network never answers.
            val connected = withTimeoutOrNull(TIMEOUT_MS) { client.connect() }
                ?: throw ConnectFailure(Reason.Unreachable)
            when (val result = connected) {
                ConnectResult.Success -> Unit

                is ConnectResult.HostKeyRejected -> throw ConnectFailure(
                    if (changedKey != null) Reason.HostKeyChanged else Reason.Canceled,
                    changedKey
                )

                is ConnectResult.TransportError -> throw ConnectFailure.from(result.cause)

                is ConnectResult.AlgorithmMismatch -> throw ConnectFailure(Reason.Other, result.message)

                is ConnectResult.ProtocolError -> throw ConnectFailure(Reason.Other, result.message)
            }
            signIn(client)
            return client
        } catch (failure: Throwable) {
            disconnect(client)
            if (failure is CancellationException) throw failure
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
                ?: prompts.ask(Prompt.Password(host.destination, retry))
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
                        Prompt.Questions(name, instruction, prompts.map { Question(it.text, it.echo) })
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
    }
}

/** Shows prompts to the user. */
internal interface Asker {
    /** Shows [prompt] and waits for the answer, or null if the user cancels. */
    suspend fun <T> ask(prompt: Prompt<T>): T?
}
