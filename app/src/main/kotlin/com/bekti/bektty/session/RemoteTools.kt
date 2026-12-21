package com.bekti.bektty.session

import androidx.compose.runtime.mutableStateListOf
import com.bekti.bektty.diag.Logger
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Serializable
import java.net.InetSocketAddress
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.PortForwarder
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpException
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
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

/** The server answered, and [path] there can't be used. */
sealed class PathProblem(val path: String, message: String) : IOException(message)

/** [path] names a folder, or something else that isn't a file, such as a device. */
class NotAFile(path: String) : PathProblem(path, "Not a file: $path")

/** There's no folder at [path] to upload into. */
class NoFolder(path: String) : PathProblem(path, "No folder at $path")

/** A file on the server: its full path, and its size when the server says. */
data class RemoteFile(val path: String, val size: Long?) : Serializable

/** Where an upload goes on the server, and whether a file is already there. */
class UploadTarget(val path: String, val exists: Boolean)

/**
 * Work beside the terminals, over one more SSH connection opened when first needed: listing the
 * server's ports, forwarding them to this device, and uploading and downloading files. The terminals
 * may run over Eternal Terminal, so this doesn't share their connection.
 */
class RemoteTools internal constructor(private val connector: Connector, private val scope: CoroutineScope) {
    private val log = Logger("forwards")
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
            } catch (error: Exception) {
                log.warn("Port ${forward.port} to ${forward.target} did not restart", error)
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
            files.write(path, bytes.inputStream(), SftpAttributes(permissions = PRIVATE_FILE))
            path
        }
    }

    /**
     * Uploads [input] to the file at [path], replacing it when [replace], with the server's usual permissions.
     * Calls [onProgress] with the bytes sent so far.
     */
    suspend fun upload(input: InputStream, path: String, replace: Boolean, onProgress: (Long) -> Unit) {
        // Only getting the connection holds its lock, so forwards keep working during a long upload.
        val client = withClient { it }
        withContext(Dispatchers.IO) {
            client.openSftp().getOrThrow().use { files ->
                if (replace) {
                    files.replace(client, path, input, onProgress)
                } else {
                    files.write(path, input, SftpAttributes(), onProgress)
                }
            }
        }
    }

    /**
     * Uploads [input] beside the file at [path], then moves it over that file, so the file is whole, old or
     * new, even if the upload fails or is canceled. SFTP's own rename won't replace a file, so mv does.
     */
    private suspend fun SftpClient.replace(
        client: SshClient,
        path: String,
        input: InputStream,
        onProgress: (Long) -> Unit
    ) {
        // Through a symbolic link to the file it names, so the link stays.
        val target = realpath(path).getOrThrow()
        val permissions = stat(target).getOrThrow().permissions?.and(PERMISSION_BITS)
        val upload = "${target.substringBeforeLast('/')}/.${target.substringAfterLast('/')}.bektty-${UUID.randomUUID()}"
        write(upload, input, SftpAttributes(permissions = PRIVATE_FILE), onProgress)
        try {
            if (permissions != null) setstat(upload, SftpAttributes(permissions = permissions)).getOrThrow()
            client.exec("mv -f -- ${shellQuote(upload)} ${shellQuote(target)}")
                ?: throw IOException("Couldn't move the upload over $target")
        } catch (failure: Throwable) {
            withContext(NonCancellable) { remove(upload) }
            throw failure
        }
    }

    /** Where a file named [fileName] uploads to for [path], as scp decides. See [Uploads.destination]. */
    suspend fun uploadTarget(path: String, fileName: String): UploadTarget = withClient { client ->
        client.openSftp().getOrThrow().use { files ->
            val home = files.realpath(".").getOrThrow()
            val target = Uploads.destination(path, fileName, home) { files.entry(it) }
            UploadTarget(target, exists = files.entry(target) != ServerEntry.Missing)
        }
    }

    /**
     * Returns the file at [path] on the server, which may start with ~ or be relative to [directory], or to
     * the home folder when that is null. Throws [SftpException] when there is nothing there or it can't be
     * read, and [NotAFile] for a folder.
     */
    suspend fun findFile(path: String, directory: String?): RemoteFile = withClient { client ->
        client.openSftp().getOrThrow().use { files ->
            val home = files.realpath(".").getOrThrow()
            val full = Uploads.resolve(path, home, directory ?: home)
            val attributes = files.stat(full).getOrThrow()
            if (attributes.entry != ServerEntry.File) throw NotAFile(full)
            RemoteFile(full, attributes.size)
        }
    }

    /** Downloads the server file at [path] into [output]. Calls [onProgress] with the bytes saved so far. */
    suspend fun download(path: String, output: OutputStream, onProgress: (Long) -> Unit) {
        // Only getting the connection holds its lock, so forwards keep working during a long download.
        val client = withClient { it }
        withContext(Dispatchers.IO) {
            client.openSftp().getOrThrow().use { files -> files.read(path, output, onProgress) }
        }
    }

    private suspend fun SftpClient.entry(path: String): ServerEntry =
        stat(path).getOrNull()?.entry ?: ServerEntry.Missing

    private val SftpAttributes.entry: ServerEntry
        get() = when (permissions?.and(FILE_TYPE)) {
            null, REGULAR_FILE -> ServerEntry.File
            FOLDER -> ServerEntry.Folder
            else -> ServerEntry.Other
        }

    /**
     * Reads the file at [path] into [output], with [MAX_REQUESTS] reads on their way at once, as OpenSSH's
     * sftp and scp do. Waiting for each reply before asking for the next would leave the connection idle
     * for most of each round trip.
     */
    private suspend fun SftpClient.read(path: String, output: OutputStream, onProgress: (Long) -> Unit) {
        val handle = open(path, setOf(SftpOpenFlag.READ)).getOrThrow()
        try {
            coroutineScope {
                val reads = ArrayDeque<Deferred<ByteArray>>()
                var next = 0L
                fun readNext() {
                    val offset = next
                    reads.addLast(async { readChunk(handle, offset) })
                    next += CHUNK_BYTES
                }
                repeat(MAX_REQUESTS) { readNext() }
                var saved = 0L
                while (reads.isNotEmpty()) {
                    val chunk = reads.removeFirst().await()
                    output.write(chunk)
                    saved += chunk.size
                    onProgress(saved)
                    // A short chunk is the end of the file. The reads after it find nothing.
                    if (chunk.size < CHUNK_BYTES) break
                    readNext()
                }
            }
        } finally {
            withContext(NonCancellable) { close(handle) }
        }
    }

    /** Reads [CHUNK_BYTES] at [offset], or less at the end of the file. */
    private suspend fun SftpClient.readChunk(handle: SftpFileHandle, offset: Long): ByteArray {
        val chunk = ByteArrayOutputStream(CHUNK_BYTES)
        // A server may send less than asked for before the end of the file. Then ask for the rest.
        while (chunk.size() < CHUNK_BYTES) {
            val reply = read(handle, offset + chunk.size(), CHUNK_BYTES - chunk.size())
            if (reply is SftpResult.ServerError && reply.statusCode == SftpStatusCode.EOF) break
            val bytes = reply.getOrThrow()?.takeIf { it.isNotEmpty() } ?: break
            chunk.write(bytes)
        }
        return chunk.toByteArray()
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

    /**
     * Writes [input] to a new file at [path], with up to [MAX_REQUESTS] writes on their way at once. Calls
     * [onProgress] with the bytes written so far. A write that fails or is canceled removes the file.
     */
    private suspend fun SftpClient.write(
        path: String,
        input: InputStream,
        attributes: SftpAttributes,
        onProgress: (Long) -> Unit = {}
    ) {
        val handle = open(path, NEW_FILE, attributes).getOrThrow()
        try {
            coroutineScope {
                val writes = Semaphore(MAX_REQUESTS)
                // Writes finish in any order, so the count only grows under the lock.
                val counting = Any()
                var written = 0L
                var offset = 0L
                while (true) {
                    val chunk = input.readUpTo(CHUNK_BYTES).takeIf { it.isNotEmpty() } ?: break
                    writes.acquire()
                    val at = offset
                    launch {
                        try {
                            write(handle, at, chunk).getOrThrow()
                            synchronized(counting) {
                                written += chunk.size
                                onProgress(written)
                            }
                        } finally {
                            writes.release()
                        }
                    }
                    offset += chunk.size
                }
            }
            close(handle).getOrThrow()
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                close(handle)
                remove(path)
            }
            throw failure
        }
    }

    /** Reads [size] bytes, or fewer at the end of the stream. */
    private fun InputStream.readUpTo(size: Int): ByteArray {
        val bytes = ByteArray(size)
        var count = 0
        while (count < size) {
            val read = read(bytes, count, size - count)
            if (read < 0) break
            count += read
        }
        return if (count == size) bytes else bytes.copyOf(count)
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
            } catch (error: Exception) {
                if (!reused || error.sparesConnection) throw error
                attempt(block)
            }
        }
    }

    private suspend fun <T> attempt(block: suspend (SshClient) -> T): T {
        val current = client?.takeIf { it.isAuthenticated } ?: open()
        try {
            return block(current)
        } catch (error: Exception) {
            if (!error.sparesConnection) closeClient()
            throw error
        }
    }

    // The caller stopped, or the server answered that one file operation or path won't do.
    private val Exception.sparesConnection
        get() = this is CancellationException || this is SftpException || this is PathProblem

    private suspend fun open(): SshClient {
        closeClient()
        val opened = connector.connect()
        client = opened
        // Forwards stop when the connection drops, as nothing can reach the server through them. Then they
        // start again, as the terminals may keep running over Eternal Terminal, which survives network changes.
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
        const val PERMISSION_BITS = 0x1FF // 0777

        // Below the 32 KiB that every SFTP server accepts in one read or write, with room for the header.
        const val CHUNK_BYTES = 32_000

        // OpenSSH's sftp and scp keep as many requests on their way, 2 MB in all.
        const val MAX_REQUESTS = 64

        // The file type bits of a file's mode, as in stat(2).
        const val FILE_TYPE = 0xF000 // 0170000
        const val FOLDER = 0x4000 // 0040000
        const val REGULAR_FILE = 0x8000 // 0100000

        val NEW_FILE = setOf(SftpOpenFlag.WRITE, SftpOpenFlag.CREATE, SftpOpenFlag.EXCLUDE)

        val RESTORE_DELAYS_MS = listOf(1_000L, 5_000L, 15_000L)
    }
}
