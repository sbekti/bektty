package com.bekti.bektty.session

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession

/** Where a remote terminal's input goes: what is typed and pasted, and its size. */
internal interface TerminalInput {
    suspend fun write(bytes: ByteArray)

    suspend fun resize(columns: Int, rows: Int)

    /** Closes the terminal. Safe to call more than once. */
    suspend fun close()
}

/** The byte stream of one remote terminal. */
internal interface TerminalStream : TerminalInput {
    /**
     * Returns the next output, or null when the remote program ended.
     * Throws [ConnectFailure] with [ConnectFailure.Reason.Lost] when the connection dropped.
     */
    suspend fun read(): ByteArray?
}

/** A terminal on an SSH session channel. Several can share one [SshClient]. */
internal class SshStream @VisibleForTesting constructor(private val session: SshSession) : TerminalStream {
    val isOpen: Boolean get() = session.isOpen

    override suspend fun read(): ByteArray? {
        val bytes = try {
            session.read()
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            throw ConnectFailure(ConnectFailure.Reason.Lost, failure.message)
        }
        if (bytes != null) return bytes
        // The output ended. The exit status can arrive just after, so wait for it briefly. A channel
        // that closes without one went down with the connection, and sshlib then reports it as null.
        withTimeoutOrNull(EXIT_STATUS_WAIT_MS) { session.exitInfo.await() }
            ?: throw ConnectFailure(ConnectFailure.Reason.Lost)
        return null
    }

    // sshlib writes to the socket on the calling thread.
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) { session.write(bytes) }

    override suspend fun resize(columns: Int, rows: Int) {
        withContext(Dispatchers.IO) { session.resizeTerminal(columns, rows, 0, 0) }
    }

    override suspend fun close() = withContext(Dispatchers.IO + NonCancellable) { session.close() }

    companion object {
        private const val EXIT_STATUS_WAIT_MS = 2_000L

        /** Opens a terminal running the login shell, or [command] when given. */
        suspend fun open(client: SshClient, columns: Int, rows: Int, command: String?): SshStream = SshStream(
            client.openChannel { session ->
                check(session.requestPty(TERM, columns, rows)) { "The server refused a terminal" }
                check(if (command == null) session.requestShell() else session.requestExec(command)) {
                    "The server refused to start the shell"
                }
            }
        )
    }
}

internal suspend fun SshClient.openChannel(start: suspend (SshSession) -> Unit): SshSession =
    acquireOnIo({ it.close() }) {
        val session = openSession() ?: throw ConnectFailure(ConnectFailure.Reason.Lost)
        try {
            start(session)
            session
        } catch (failure: Throwable) {
            withContext(NonCancellable) { bestEffort { session.close() } }
            throw failure
        }
    }

/** IO may finish just before cancellation discards its result on the way back to the caller. */
internal suspend fun <T> acquireOnIo(close: suspend (T) -> Unit, open: suspend () -> T): T {
    var pending: T? = null
    try {
        val result = withContext(Dispatchers.IO) { open().also { pending = it } }
        pending = null
        return result
    } finally {
        pending?.let { withContext(NonCancellable + Dispatchers.IO) { close(it) } }
    }
}

internal const val TERM = "xterm-256color"

/** Disconnects [client] off the main thread, even when the caller is canceled. See [Connector.disconnect]. */
internal suspend fun closeClient(client: SshClient) {
    withContext(Dispatchers.IO + NonCancellable) { bestEffort { client.disconnect() } }
}

/** Runs [block] and ignores its failure, but not cancellation. For cleanup and best-effort sends. */
internal inline fun bestEffort(block: () -> Unit) {
    try {
        block()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (ignored: Exception) {
        // The caller doesn't need the outcome.
    }
}

/** Quotes [value] as one POSIX shell word. */
internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
