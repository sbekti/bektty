package com.bekti.bektty.session

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure.Reason
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.SecureRandom
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Eternal Terminal client in libterminal-et, which reads and writes the app end of a socket pair. The
 * client waits for events, so a resize also writes to [waker], whose other end it watches.
 */
internal class EternalBridge(columns: Int, rows: Int, waker: ParcelFileDescriptor) : AutoCloseable {
    @Volatile
    private var grid = grid(columns, rows)

    private var waker: ParcelFileDescriptor? = waker

    /** Completes when the client reaches the server. */
    val reached = CompletableDeferred<Unit>()

    @Synchronized
    fun resize(columns: Int, rows: Int) {
        grid = grid(columns, rows)
        waker?.let { wake(it.fd) }
    }

    @Synchronized
    override fun close() {
        waker?.close()
        waker = null
    }

    private fun grid(columns: Int, rows: Int) = (columns.toLong() shl 32) or rows.toLong()

    /** Called by the native client to read the window size: columns in the high 32 bits, rows in the low. */
    @Keep
    fun windowGrid(): Long = grid

    /** Called by the native client once it reaches the server. */
    @Keep
    fun connected() {
        reached.complete(Unit)
    }

    /** Writes a byte to socket [fd] without blocking. */
    private external fun wake(fd: Int)

    /**
     * Runs the client until the session ends: a new session running [command], or with [resume], the
     * session [id] that an earlier run of the app started. The server closes the session after it is
     * disconnected for [disconnectTimeoutMinutes], or never for 0. Returns 0 when the remote shell exits,
     * [INVALID_SESSION] when the server no longer has a session to resume, or another negative error.
     */
    external fun run(
        fd: Int,
        wake: Int,
        address: String,
        port: Int,
        id: String,
        passkey: String,
        command: String,
        resume: Boolean,
        disconnectTimeoutMinutes: Int
    ): Int

    companion object {
        const val INVALID_SESSION = -2

        /** Ends session [id] on the server. Returns true when the server confirms. Blocks. */
        external fun kill(address: String, port: Int, id: String, passkey: String): Boolean
    }
}

/** An Eternal Terminal session on the server. Its id and key resume it, even after the app restarts. */
internal data class EternalSession(val id: String, val passkey: String) {
    /** The start of the id, enough to tell sessions apart in the diagnostics log. */
    val label: String get() = id.take(LABEL_CHARS) + "…"

    private companion object {
        const val LABEL_CHARS = 4
    }
}

/**
 * A terminal over Eternal Terminal, which survives network changes and sleep.
 * SSH is used only to start `etterminal` on the server and fetch the session key.
 */
internal class EternalStream private constructor(
    private val socket: ParcelFileDescriptor,
    private val bridge: EternalBridge,
    private val exit: CompletableDeferred<Int>,
    val session: EternalSession,
    /** True when this continues a session that was running, rather than starting one. */
    val resumed: Boolean
) : TerminalStream {
    private val input = FileInputStream(socket.fileDescriptor)
    private val output = FileOutputStream(socket.fileDescriptor)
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
        bestEffort { bridge.close() }
    }

    companion object {
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_LOGIN_BYTES = 64 * 1024
        private const val LOGIN_TIMEOUT_MS = 20_000L
        private val passkeyLine = Regex("""(?:^|\s)IDPASSKEY:([A-Za-z0-9]{16})/([A-Za-z0-9]{32})(?:\s|$)""")
        private val random = SecureRandom()
        private val alphabet = ('0'..'9') + ('A'..'Z') + ('a'..'z')

        private val library by lazy { runCatching { System.loadLibrary("terminal-et") }.isSuccess }

        /**
         * Resumes [saved] when the server still has it. Otherwise signs in over SSH, starts a new session
         * on [port], and runs [command] in it, or the login shell. The server ends the session after it
         * is disconnected for [timeoutMinutes], or never for 0.
         */
        suspend fun open(
            connector: Connector,
            port: Int,
            command: String?,
            columns: Int,
            rows: Int,
            timeoutMinutes: Int,
            saved: EternalSession?,
            log: Logger
        ): EternalStream {
            if (!library) throw ConnectFailure(Reason.EternalTerminal, "This build has no Eternal Terminal client")
            val (address, etPort) = connector.eternalEndpoint(port)
            saved?.let {
                start(address, etPort, it, "", columns, rows, timeoutMinutes, resume = true)
            }?.let {
                log.info("resumed Eternal Terminal session ${it.session.label}")
                return it
            }
            if (saved != null) log.info("Eternal Terminal session ${saved.label} is gone on the server")
            val session = login(connector)
            val stream =
                start(address, etPort, session, command.orEmpty(), columns, rows, timeoutMinutes, resume = false)
                    ?: throw ConnectFailure(Reason.EternalTerminal)
            log.info("started Eternal Terminal session ${session.label}")
            return stream
        }

        /** Ends [session] on the server, so its programs stop. */
        suspend fun kill(connector: Connector, port: Int, session: EternalSession) {
            if (!library) return
            withContext(Dispatchers.IO + NonCancellable) {
                bestEffort {
                    val (address, etPort) = connector.eternalEndpoint(port)
                    EternalBridge.kill(address, etPort, session.id, session.passkey)
                }
            }
        }

        /** Runs the client, and returns once it reaches the server, or null if the session to resume is gone. */
        private suspend fun start(
            address: String,
            port: Int,
            session: EternalSession,
            command: String,
            columns: Int,
            rows: Int,
            timeoutMinutes: Int,
            resume: Boolean
        ): EternalStream? {
            val (app, native) = ParcelFileDescriptor.createSocketPair()
            val (waker, wakee) = try {
                ParcelFileDescriptor.createSocketPair()
            } catch (failure: Throwable) {
                bestEffort { app.close() }
                bestEffort { native.close() }
                throw failure
            }
            val bridge = EternalBridge(columns, rows, waker)
            val exit = CompletableDeferred<Int>()
            var started = false
            var connected = false
            try {
                thread(name = "eternal-terminal", isDaemon = true) {
                    try {
                        val code = native.use {
                            wakee.use {
                                bridge.run(
                                    native.fd, wakee.fd, address, port, session.id, session.passkey,
                                    command, resume, timeoutMinutes
                                )
                            }
                        }
                        exit.complete(code)
                    } catch (failure: Throwable) {
                        exit.completeExceptionally(failure)
                    }
                }
                started = true
                val code = select {
                    bridge.reached.onAwait { null }
                    exit.onAwait { it }
                }
                if (code == null) return EternalStream(app, bridge, exit, session, resume).also { connected = true }
                if (code == EternalBridge.INVALID_SESSION) return null
                throw ConnectFailure(Reason.Unreachable)
            } finally {
                if (!started) {
                    bestEffort { native.close() }
                    bestEffort { wakee.close() }
                }
                if (!connected) {
                    bestEffort { app.close() }
                    bestEffort { bridge.close() }
                }
            }
        }

        /** Runs `etterminal` over SSH, the way the `et` command does, and returns the session id and key. */
        private suspend fun login(connector: Connector): EternalSession =
            withContext(Dispatchers.IO) { loginNow(connector) }

        private suspend fun loginNow(connector: Connector): EternalSession {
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
                                return@withTimeoutOrNull EternalSession(match.groupValues[1], match.groupValues[2])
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
                connector.disconnect(client)
            }
        }

        private fun token(length: Int) = buildString(length) {
            repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) }
        }
    }
}
