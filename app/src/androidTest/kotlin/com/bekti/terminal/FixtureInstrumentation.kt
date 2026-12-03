package com.bekti.terminal

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class FixtureInstrumentation : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        this.arguments = arguments
        start()
    }

    override fun onStart() {
        val response = Bundle()
        val result = runCatching {
            runBlocking {
                withTimeout(90_000) {
                    val mode = requireNotNull(arguments.getString("transport"))
                    val password = requireNotNull(arguments.getString("password"))
                    val fingerprint = requireNotNull(arguments.getString("fingerprint"))
                    val keyMode = arguments.getString("auth") == "key"
                    val credential = if (keyMode) SshCredential(label = "Fixture key") else null
                    val host = Host(
                        label = "Disposable fixture",
                        address = arguments.getString("address") ?: "10.0.2.2",
                        user = "terminal",
                        port = 10022,
                        eternal = mode == "et",
                        eternalPort = arguments.getString("etPort")?.toInt() ?: 12022,
                        credentialId = credential?.id,
                    )
                    withContext(Dispatchers.Main) {
                        val pane = TerminalPane(host).apply { viewportRows = 8 }
                        pane.receive("fixture-prompt".toByteArray())
                        check(pane.topRow == 0) { "A compact pane hid the prompt at the top of the grid." }
                        pane.receive("\u001b[20;1H".toByteArray())
                        check(pane.topRow == 12) { "A compact pane did not follow the cursor down the grid." }
                    }
                    val store = HostStore(targetContext)
                    if (credential != null) {
                        val bytes = File(targetContext.filesDir, "fixture-key").readBytes()
                        try {
                            store.importKey(credential, bytes)
                            verifyCredentialMigration(bytes)
                        } finally { bytes.fill(0) }
                    }
                    val prompts = object : ConnectionPrompts {
                        override suspend fun confirm(title: String, detail: String, action: String): Boolean =
                            title == "Trust this host?" && fingerprint in detail

                        override suspend fun ask(title: String, detail: String, secret: Boolean): String {
                            check(!keyMode || title == "Key passphrase") { "Encrypted key did not authenticate." }
                            return password
                        }
                    }
                    if (mode == "ssh" && !keyMode) verifyPasswordReuse(host, password, fingerprint)
                    val session = "test-" + UUID.randomUUID().toString().take(8)
                    suspend fun connect(command: String, profile: Host = host): TerminalStream {
                        val client = withContext(Dispatchers.Main) { sshConnect(profile, store, prompts) }
                        if (host.eternal) return EternalStream.open(client, host, command, 120, 40)
                        try {
                            val channel = checkNotNull(client.openSession())
                            check(channel.requestPty("xterm-256color", 120, 40))
                            check(channel.requestExec(command))
                            return SshStream(client, channel)
                        } catch (failure: Exception) {
                            client.disconnect()
                            throw failure
                        }
                    }
                    val first = connect("tmux -CC new-session -s ${shellQuote(session)}")
                    val marker = try {
                        withContext(Dispatchers.Main) {
                            verifyTmux(first, host, this, interrupt = arguments.getString("interrupt") == "true")
                        }
                    } finally {
                        first.close()
                    }
                    val otherHost = host.copy(id = UUID.randomUUID().toString(), label = "Second fixture host")
                    val resumed = connect("tmux -CC attach-session -t ${shellQuote("=$session")}", otherHost)
                    try {
                        withContext(Dispatchers.Main) { verifyTmux(resumed, host, this, marker) }
                    } finally {
                        resumed.close()
                    }
                    if (credential != null) store.removeCredential(credential.id, store.hosts())
                    val auth = if (keyMode) " with an encrypted Ed25519 key" else ""
                    response.putString("stream", "$mode completed shell I/O, native split, detach, and history restore$auth")

                }
            }
        }
        result.exceptionOrNull()?.let {
            response.putString("failure", it.message ?: it.javaClass.simpleName)
        }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED, response)
    }

    private suspend fun verifyPasswordReuse(host: Host, password: String, fingerprint: String) {
        val name = "saved-password-" + UUID.randomUUID()
        val store = HostStore(targetContext, name)
        var passwordPrompts = 0
        val prompts = object : ConnectionPrompts {
            override suspend fun confirm(title: String, detail: String, action: String): Boolean =
                title == "Trust this host?" && fingerprint in detail

            override suspend fun ask(title: String, detail: String, secret: Boolean): String? =
                error("Unexpected interactive challenge while testing SSH password authentication.")

            override suspend fun askPassword(host: Host): PasswordResponse {
                passwordPrompts++
                return PasswordResponse(password, true)
            }
        }
        try {
            store.save(listOf(host))
            sshConnect(host, store, prompts).disconnect()
            check(passwordPrompts == 1 && store.password(host) == password)
            sshConnect(host, store, prompts).disconnect()
            check(passwordPrompts == 1) { "A saved password prompted again." }
            store.rememberPassword(host, "stale-" + UUID.randomUUID())
            sshConnect(host, store, prompts).disconnect()
            check(passwordPrompts == 2 && store.password(host) == password) { "A stale password was not replaced." }
            val other = host.copy(user = "other-fixture-user")
            store.save(listOf(other))
            check(!store.hasPassword(other)) { "The previous user's password survived an identity change." }
        } finally {
            targetContext.deleteSharedPreferences(name)
        }
    }

    private fun verifyCredentialMigration(bytes: ByteArray) {
        val name = "credential-migration-" + UUID.randomUUID()
        val key = SshCredential(label = "Legacy host")
        try {
            val previous = HostStore(targetContext, name)
            previous.importKey(key, bytes)
            val legacyHost = JSONObject().put("id", key.id).put("label", key.label).put("address", "10.0.2.2")
                .put("user", "terminal").put("port", 10022).put("workspace", "coding").put("hasKey", true)
            targetContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
                .putString("hosts", JSONArray().put(legacyHost).toString()).remove("sshCredentials").apply()
            val upgraded = HostStore(targetContext, name)
            check(upgraded.credentials().single() == key)
            check(upgraded.hosts().single().credentialId == key.id)
            check(upgraded.hosts().single().tmuxIntegration) { "A legacy host lost tmux integration." }
            val migratedBytes = checkNotNull(upgraded.privateKey(key.id))
            try { check(migratedBytes.contentEquals(bytes)) } finally { migratedBytes.fill(0) }
        } finally {
            targetContext.deleteSharedPreferences(name)
        }
    }

    private suspend fun verifyTmux(
        stream: TerminalStream, host: Host, scope: kotlinx.coroutines.CoroutineScope, existingMarker: String? = null,
        interrupt: Boolean = false,
    ): String {
        val writes = Channel<ByteArray>(256)
        val sender = scope.launch { for (bytes in writes) stream.write(bytes) }
        var connected = false
        var detached = false
        var detachRequested = false
        var shellWrite = existingMarker != null
        var captured = false
        val marker = existingMarker ?: "bekti-${UUID.randomUUID()}"
        val tmux = TmuxSession(host, scope, { check(writes.trySend(it).isSuccess) }, {}, { error(it) })
        val framing = ControlFraming({}, { connected = true }, tmux::accept, { detached = true })
        try {
            while (!detached) {
                if (!shellWrite && tmux.panes.values.any { it.status == "Connected" }) {
                    if (interrupt) {
                        sendStatus(1, Bundle().apply { putString("stream", "Ready to interrupt ET") })
                        delay(2_000)
                    }
                    val id = tmux.panes.keys.first()
                    val pane = tmux.panes.getValue(id)
                    pane.sendText("echo $marker\r")
                    tmux.command("split-window -h -t $id") { checkNotNull(it) }
                    shellWrite = true
                }
                if (shellWrite && tmux.panes.size == 2 && !detachRequested) {
                    val pane = tmux.panes.values.first()
                    if (pane.emulator.screen.transcriptText.lineSequence().any { it.trim() == marker }) {
                        tmux.command("detach-client") { checkNotNull(it) }
                        detachRequested = true
                        captured = true
                    }
                }
                val bytes = stream.read()
                if (bytes == null) {
                    check(detachRequested) { "Transport closed before tmux detached." }
                    break
                }
                framing.receive(bytes)
            }
        } finally {
            writes.close()
            sender.cancel()
        }
        check(connected && captured) { "tmux did not deliver the shell marker and split panes." }
        return marker
    }
}
