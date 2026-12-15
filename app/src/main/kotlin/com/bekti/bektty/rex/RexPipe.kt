package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.session.shellQuote
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.reader
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SshClient

/**
 * A byte stream to a Rex server's HTTP endpoint: a TCP connection to one of its listeners, or Rex's own
 * `rex __internal dial-stdio` on an SSH connection, which reaches the server's local socket. [problem]
 * says what the server printed when it couldn't start Rex.
 */
internal class RexPipe(
    val input: ByteReadChannel,
    val output: ByteWriteChannel,
    val problem: () -> String? = { null },
    private val onClose: suspend () -> Unit
) {
    /** Closes the stream. Safe to call more than once. */
    suspend fun close() = withContext(NonCancellable) { onClose() }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val STDERR_CHARS = 4_096
        private const val READ_BUFFER_BYTES = 16_384

        // Without a login shell, PATH may miss where Rex installs itself, so the usual places are tried too.
        private val DIAL_STDIO = "/bin/sh -c " + shellQuote(
            """
            command -v rex >/dev/null 2>&1 && exec rex __internal dial-stdio
            for rex in "${'$'}HOME/.local/bin/rex" /usr/local/bin/rex /opt/homebrew/bin/rex; do
              [ -x "${'$'}rex" ] && exec "${'$'}rex" __internal dial-stdio
            done
            echo "rex is not installed on this server" >&2
            exit 127
            """.trimIndent()
        )

        /** Connects to a Rex listener at [host] and [port]. */
        suspend fun tcp(host: String, port: Int): RexPipe {
            val selector = SelectorManager(Dispatchers.IO)
            val socket = try {
                withTimeout(CONNECT_TIMEOUT_MS) { aSocket(selector).tcp().connect(host, port) { noDelay = true } }
            } catch (failure: Exception) {
                selector.close()
                throw ConnectFailure.from(failure)
            }
            return RexPipe(socket.openReadChannel(), socket.openWriteChannel(autoFlush = true)) {
                socket.close()
                selector.close()
            }
        }

        /** Runs `rex __internal dial-stdio` on [client]. The pipe's work runs in [scope]. */
        suspend fun ssh(client: SshClient, scope: CoroutineScope): RexPipe {
            // sshlib does socket work on the calling thread.
            val session = withContext(Dispatchers.IO) {
                val session = client.openSession() ?: throw ConnectFailure(Reason.Lost)
                if (!session.requestExec(DIAL_STDIO)) {
                    session.close()
                    throw ConnectFailure(Reason.Rex, "The server refused to run rex")
                }
                session
            }
            val stderr = StringBuilder()
            val errors = scope.launch(Dispatchers.IO) {
                for (bytes in session.stderr) {
                    synchronized(stderr) { if (stderr.length < STDERR_CHARS) stderr.append(bytes.decodeToString()) }
                }
            }
            val input = scope.writer(Dispatchers.IO) {
                for (bytes in session.stdout) {
                    channel.writeByteArray(bytes)
                    channel.flush()
                }
            }
            val output = scope.reader(Dispatchers.IO) {
                val buffer = ByteArray(READ_BUFFER_BYTES)
                while (true) {
                    val count = channel.readAvailable(buffer)
                    if (count < 0) break
                    session.write(buffer.copyOf(count))
                }
            }
            return RexPipe(input.channel, output.channel, {
                synchronized(stderr) { stderr.lines().lastOrNull { it.isNotBlank() } }
            }) {
                input.job.cancel()
                output.job.cancel()
                errors.cancel()
                withContext(Dispatchers.IO) { session.close() }
            }
        }
    }
}
