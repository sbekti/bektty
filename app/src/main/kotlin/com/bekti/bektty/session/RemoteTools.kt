package com.bekti.bektty.session

import androidx.compose.runtime.mutableStateListOf
import java.io.IOException
import java.net.InetSocketAddress
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.PortForwarder
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpException
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.getOrNull
import org.connectbot.sshlib.getOrThrow

/**
 * A port forwarded to this device, which apps here reach at localhost:[local]. The server connects
 * to [port] at [target]: the address the server's program listens on, or another host it reaches.
 * [local] is null while the connection is down.
 */
data class Forward(val port: Int, val target: String, val program: String?, val local: Int?) {
    fun isTo(port: Int, target: String) = this.port == port && sameHost(this.target, target)
}

/**
 * Work beside the terminals, over one more SSH connection opened when first needed: listing the
 * server's ports, forwarding them to this device, and uploading pasted files. The terminals may
 * run over Eternal Terminal, so this doesn't share their connection.
 */
class RemoteTools internal constructor(private val connector: Connector, private val scope: CoroutineScope) {
    private val lock = Mutex()
    private var client: SshClient? = null

    /** The ports forwarded, in the order added. They last until the workspace ends. */
    val forwards = mutableStateListOf<Forward>()
    private val forwarders = mutableMapOf<Pair<Int, String>, PortForwarder>()

    /** The TCP ports programs listen on, on the server. */
    suspend fun listeningPorts(): List<ListeningPort> {
        val output = withClient { it.exec(LISTENING_PORTS_COMMAND) }
            ?: throw ConnectFailure(ConnectFailure.Reason.Other, "Neither ss nor netstat can list ports")
        return parseListeningPorts(output)
    }

    /**
     * Forwards [port] at [target], as the server reaches it, to this device, listening on loopback only,
     * and returns the port here. Forwarding it again returns the same port.
     */
    suspend fun forward(port: Int, target: String = LOOPBACK, program: String? = null): Int = withClient { client ->
        val index = forwards.indexOfFirst { it.isTo(port, target) }
        val forward = forwards.getOrNull(index) ?: Forward(port, target, program, local = null)
        forward.local?.let { return@withClient it }
        val local = listen(client, forward.port, forward.target)
        if (index < 0) forwards += forward.copy(local = local) else forwards[index] = forward.copy(local = local)
        local
    }

    /** Lists [port] at [target] as forwarded but not listening yet, for [restoreForwards] to start. */
    internal fun remember(port: Int, target: String) {
        if (forwards.none { it.isTo(port, target) }) forwards += Forward(port, target, program = null, local = null)
    }

    /** Stops forwarding [forward]. */
    suspend fun stopForwarding(forward: Forward) = lock.withLock {
        val key = forward.port to forward.target
        withContext(NonCancellable) { forwarders.remove(key)?.let { runCatching { it.stop() } } }
        forwards.removeAll { it.port == forward.port && it.target == forward.target }
    }

    /**
     * Forwards the listed ports that aren't listening, as after the connection dropped. One that fails
     * stays listed as not listening, for the next try.
     */
    suspend fun restoreForwards() {
        for (forward in forwards.filter { it.local == null }) {
            try {
                forward(forward.port, forward.target, forward.program)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Listed as not listening.
            }
        }
    }

    /** Listens on this device for [port] at [target] and returns the local port: the same number when it's free. */
    private suspend fun listen(client: SshClient, port: Int, target: String): Int {
        // Apps can't listen below 1024, and another app may hold the number.
        val same = if (port >= FIRST_UNPRIVILEGED_PORT) {
            try {
                client.localPortForward(InetSocketAddress(LOOPBACK, port), target, port)
            } catch (_: IOException) {
                null
            }
        } else {
            null
        }
        val forwarder = same
            ?: client.localPortForward(InetSocketAddress(LOOPBACK, 0), target, port)
            ?: throw ConnectFailure(ConnectFailure.Reason.Other, "This device couldn't listen for port $port")
        forwarders[port to target] = forwarder
        return forwarder.boundPort
    }

    /**
     * Uploads [bytes] as [fileName] to [folder] on the server, readable only by the user, and returns its
     * full path. Missing folders are made, readable only by the user too.
     */
    suspend fun upload(bytes: ByteArray, fileName: String, folder: String): String = withClient { client ->
        val sftp = client.openSftp().getOrThrow()
        sftp.use { files ->
            val directory = Uploads.resolve(folder, files.realpath(".").getOrThrow())
            files.makeDirectories(directory)
            val path = "$directory/${Uploads.name(LocalDateTime.now(ZoneId.systemDefault()), fileName)}"
            files.write(path, bytes)
            path
        }
    }

    private suspend fun SftpClient.makeDirectories(path: String) {
        var directory = ""
        for (name in path.split('/').filter(String::isNotEmpty)) {
            directory = "$directory/$name"
            if (stat(directory).getOrNull() == null) {
                mkdir(directory, SftpAttributes(permissions = PRIVATE_DIRECTORY)).getOrThrow()
            }
        }
    }

    private suspend fun SftpClient.write(path: String, bytes: ByteArray) {
        val flags = setOf(SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.EXCLUDE)
        val handle = open(path, flags, SftpAttributes(permissions = PRIVATE_FILE)).getOrThrow()
        try {
            for (offset in bytes.indices step CHUNK_BYTES) {
                val end = (offset + CHUNK_BYTES).coerceAtMost(bytes.size)
                write(handle, offset.toLong(), bytes.copyOfRange(offset, end)).getOrThrow()
            }
        } finally {
            close(handle)
        }
    }

    /**
     * Runs [block] with the connection, opening it if needed. A failure closes it. When the failed
     * connection was an old one, which may have dropped while the device slept, [block] runs once
     * more on a new one.
     */
    private suspend fun <T> withClient(block: suspend (SshClient) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            val reused = client != null
            try {
                attempt(block)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (refused: SftpException) {
                throw refused
            } catch (error: Exception) {
                if (!reused) throw error
                attempt(block)
            }
        }
    }

    private suspend fun <T> attempt(block: suspend (SshClient) -> T): T {
        val current = client?.takeIf { it.isAuthenticated } ?: open()
        try {
            return block(current)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (refused: SftpException) {
            // The server refused one file operation. The connection is fine.
            throw refused
        } catch (error: Exception) {
            closeClient()
            throw error
        }
    }

    private suspend fun open(): SshClient {
        closeClient()
        val opened = connector.connect()
        client = opened
        // Forwards must stop when the connection drops. sshlib would fail the next connection an app
        // opens to one, on a background thread, which ends the app. Then they start again, as the
        // terminals may keep running over Eternal Terminal, which survives network changes.
        scope.launch {
            opened.disconnectedFlow.first()
            lock.withLock { if (client === opened) closeClient() }
            for (wait in RESTORE_DELAYS_MS) {
                if (forwards.none { it.local == null }) break
                delay(wait)
                restoreForwards()
            }
        }
        return opened
    }

    private suspend fun closeClient() = withContext(NonCancellable) {
        forwarders.values.forEach { runCatching { it.stop() } }
        forwarders.clear()
        forwards.replaceAll { it.copy(local = null) }
        connector.disconnect(client)
        client = null
    }

    /** Closes the connection, keeping the forwards, which [restoreForwards] starts again. */
    internal suspend fun pause() = lock.withLock { closeClient() }

    /** Stops every forward and closes the connection. */
    internal suspend fun close() = lock.withLock {
        closeClient()
        forwards.clear()
    }

    private companion object {
        const val FIRST_UNPRIVILEGED_PORT = 1024
        const val PRIVATE_DIRECTORY = 0x1C0 // 0700
        const val PRIVATE_FILE = 0x180 // 0600

        // Below the 32 KiB that every SFTP server accepts in one write, with room for the header.
        const val CHUNK_BYTES = 32_000
        val RESTORE_DELAYS_MS = listOf(1_000L, 5_000L, 15_000L)
    }
}
