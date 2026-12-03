package com.bekti.bektty.session

import java.io.IOException
import java.net.InetSocketAddress
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
 * Work beside the terminals, over one more SSH connection opened when first needed: listing the
 * server's ports, forwarding them to this device, and uploading pasted images. The terminals may
 * run over Eternal Terminal, so this doesn't share their connection.
 */
class RemoteTools internal constructor(private val connector: Connector, private val scope: CoroutineScope) {
    private val lock = Mutex()
    private var client: SshClient? = null

    // Forwards by server port. They last until the workspace ends.
    private val forwards = mutableMapOf<Int, PortForwarder>()

    /** The TCP ports programs listen on, on the server. */
    suspend fun listeningPorts(): List<ListeningPort> {
        val output = withClient { it.exec(LISTENING_PORTS_COMMAND) }
            ?: throw ConnectFailure(ConnectFailure.Reason.Other, "Neither ss nor netstat can list ports")
        return parseListeningPorts(output)
    }

    /**
     * Forwards [port] to this device and returns the local port, the same number when it's free.
     * Opening it again reuses the forward.
     */
    suspend fun forward(port: ListeningPort): Int = withClient { client ->
        forwards[port.port]?.takeIf { it.isActive }?.let { return@withClient it.boundPort }
        // Apps can't listen below 1024, and another app may hold the number.
        val same = if (port.port >= FIRST_UNPRIVILEGED_PORT) {
            try {
                client.localPortForward(InetSocketAddress(LOOPBACK, port.port), port.target, port.port)
            } catch (_: IOException) {
                null
            }
        } else {
            null
        }
        val forward = same
            ?: client.localPortForward(InetSocketAddress(LOOPBACK, 0), port.target, port.port)
            ?: throw ConnectFailure(ConnectFailure.Reason.Other, "This device couldn't listen for port ${port.port}")
        forwards[port.port] = forward
        forward.boundPort
    }

    /**
     * Uploads an image to ~/.cache/bektty/images, readable only by the user, and returns its full path.
     * Also deletes images BekTTY uploaded more than a week ago.
     */
    suspend fun uploadImage(bytes: ByteArray, extension: String): String = withClient { client ->
        val sftp = client.openSftp().getOrThrow()
        sftp.use { files ->
            var directory = files.realpath(".").getOrThrow()
            for (name in Images.DIRECTORY) {
                directory = "$directory/$name"
                if (files.stat(directory).getOrNull() == null) {
                    files.mkdir(directory, SftpAttributes(permissions = PRIVATE_DIRECTORY)).getOrThrow()
                }
            }
            files.deleteExpired(directory)
            val now = LocalDateTime.now(ZoneId.systemDefault())
            val path = "$directory/${Images.name(now, extension)}"
            files.write(path, bytes)
            path
        }
    }

    private suspend fun SftpClient.deleteExpired(directory: String) {
        val now = System.currentTimeMillis() / MILLIS
        for (entry in listdir(directory).getOrNull().orEmpty()) {
            if (Images.expired(entry.filename, entry.attrs.mtime?.toLong(), now)) remove("$directory/${entry.filename}")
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
        // Forwards must stop when the connection drops. sshlib would fail the next one that a
        // browser opens on a background thread, which ends the app.
        scope.launch {
            opened.disconnectedFlow.first()
            lock.withLock { if (client === opened) closeClient() }
        }
        return opened
    }

    private suspend fun closeClient() = withContext(NonCancellable) {
        forwards.values.forEach { runCatching { it.stop() } }
        forwards.clear()
        connector.disconnect(client)
        client = null
    }

    /** Stops every forward and closes the connection. */
    internal suspend fun close() = lock.withLock { closeClient() }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val FIRST_UNPRIVILEGED_PORT = 1024
        const val PRIVATE_DIRECTORY = 0x1C0 // 0700
        const val PRIVATE_FILE = 0x180 // 0600

        // Below the 32 KiB that every SFTP server accepts in one write, with room for the header.
        const val CHUNK_BYTES = 32_000
        const val MILLIS = 1_000
    }
}
