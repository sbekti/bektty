package com.bekti.bektty.session

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import com.bekti.bektty.session.ConnectFailure.Reason
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The Eternal Terminal client in libterminal-et, which reads and writes the app end of a socket pair. */
internal class EternalBridge(columns: Int, rows: Int) {
    @Volatile
    private var grid = 0L

    init {
        resize(columns, rows)
    }

    fun resize(columns: Int, rows: Int) {
        grid = (columns.toLong() shl 32) or rows.toLong()
    }

    /** Called by the native client to read the window size: columns in the high 32 bits, rows in the low. */
    @Keep
    fun windowGrid(): Long = grid

    /** Runs the client until the session ends. Returns 0 when the remote shell exits, or a negative error. */
    external fun run(fd: Int, address: String, port: Int, id: String, passkey: String, command: String): Int
}

/**
 * A terminal over Eternal Terminal, which survives network changes and sleep.
 * SSH is used only to start `etterminal` on the server and fetch the session key.
 */
internal class EternalStream private constructor(
    private val socket: ParcelFileDescriptor,
    private val bridge: EternalBridge,
    private val exit: CompletableDeferred<Int>
) : TerminalStream {
    private val input = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(socket.fileDescriptor))
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(socket.fileDescriptor))
    private val buffer = ByteArray(BUFFER_BYTES)

    override suspend fun read(): ByteArray? {
        val count = withContext(Dispatchers.IO) { runCatching { input.read(buffer) }.getOrDefault(-1) }
        if (count >= 0) return buffer.copyOf(count)
        if (exit.await() < 0) throw ConnectFailure(Reason.Lost)
        return null
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) { output.write(bytes) }

    override suspend fun resize(columns: Int, rows: Int) = bridge.resize(columns, rows)

    override suspend fun close() = withContext(Dispatchers.IO + NonCancellable) {
        // Shutting down the socket wakes a blocked read and tells the native client to stop.
        bestEffort { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
        bestEffort { input.close() }
        bestEffort { output.close() }
        bestEffort { socket.close() }
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_LOGIN_BYTES = 64 * 1024
        private const val LOGIN_TIMEOUT_MS = 20_000L
        private val passkeyLine = Regex("""(?:^|\s)IDPASSKEY:([A-Za-z0-9]{16})/([A-Za-z0-9]{32})(?:\s|$)""")
        private val random = SecureRandom()
        private val alphabet = ('0'..'9') + ('A'..'Z') + ('a'..'z')

        private val library by lazy { runCatching { System.loadLibrary("terminal-et") }.isSuccess }

        /** Signs in over SSH, starts the session on [port], and runs [command] in it, or the login shell. */
        suspend fun open(
            connector: Connector,
            address: String,
            port: Int,
            command: String?,
            columns: Int,
            rows: Int
        ): EternalStream {
            if (!library) throw ConnectFailure(Reason.EternalTerminal, "This build has no Eternal Terminal client")
            val (id, passkey) = login(connector)
            val (app, native) = ParcelFileDescriptor.createSocketPair()
            val bridge = EternalBridge(columns, rows)
            val exit = CompletableDeferred<Int>()
            val fd = native.detachFd()
            thread(name = "eternal-terminal", isDaemon = true) {
                exit.complete(bridge.run(fd, address, port, id, passkey, command.orEmpty()))
            }
            return EternalStream(app, bridge, exit)
        }

        /** Runs `etterminal` over SSH, the way the `et` command does, and returns the session id and key. */
        private suspend fun login(connector: Connector): Pair<String, String> =
            withContext(Dispatchers.IO) { loginNow(connector) }

        private suspend fun loginNow(connector: Connector): Pair<String, String> {
            val client = connector.connect()
            try {
                return withTimeoutOrNull(LOGIN_TIMEOUT_MS) {
                    val request = "XXX${token(13)}/${token(32)}_$TERM"
                    val session = client.openSession() ?: throw ConnectFailure(Reason.Lost)
                    session.use {
                        check(it.requestExec("printf '%s\\n' ${shellQuote(request)} | etterminal --verbose=0"))
                        val reply = ByteArrayOutputStream()
                        for (bytes in it.stdout) {
                            if (reply.size() + bytes.size > MAX_LOGIN_BYTES) break
                            reply.write(bytes)
                            passkeyLine.find(reply.toString())?.let { match ->
                                return@withTimeoutOrNull match.groupValues[1] to match.groupValues[2]
                            }
                        }
                        val stderr = generateSequence { it.stderr.tryReceive().getOrNull() }
                            .fold(ByteArrayOutputStream()) { all, bytes -> all.apply { write(bytes) } }
                        val said = (stderr.toString() + reply.toString()).lines().lastOrNull { line ->
                            line.isNotBlank()
                        }
                        throw ConnectFailure(Reason.EternalTerminal, said)
                    }
                } ?: throw ConnectFailure(Reason.EternalTerminal)
            } finally {
                disconnect(client)
            }
        }

        private fun token(length: Int) = buildString(length) {
            repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) }
        }
    }
}
