package com.bekti.terminal

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SshClient
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.security.SecureRandom
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class EternalBridge(columns: Int, rows: Int) {
    @Volatile private var size: Long = 0
    init { resize(columns, rows) }

    fun resize(columns: Int, rows: Int) { size = (columns.toLong() shl 32) or rows.toLong() }
    @Suppress("unused") // Read by the upstream client's console adapter.
    fun windowGrid(): Long = size
    external fun run(fd: Int, address: String, port: Int, id: String, credential: String, command: String): Int
}

internal class EternalStream private constructor(
    private val socket: ParcelFileDescriptor,
    private val input: ParcelFileDescriptor.AutoCloseInputStream,
    private val output: ParcelFileDescriptor.AutoCloseOutputStream,
    private val bridge: EternalBridge,
    private val result: CompletableDeferred<Int>,
) : TerminalStream {
    private val closed = AtomicBoolean()
    private suspend fun <T> socketIO(action: () -> T): T = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { pending ->
            // Closing the socket wakes a blocking Android file-descriptor read or write.
            pending.invokeOnCancellation { abort() }
            try { pending.resume(action()) }
            catch (failure: Exception) { pending.resumeWithException(failure) }
        }
    }

    override suspend fun read(): ByteArray? {
        val bytes = socketIO {
            val buffer = ByteArray(64 * 1024)
            val count = input.read(buffer)
            if (count < 0) null else buffer.copyOf(count)
        }
        if (bytes == null && !closed.get() && result.await() < 0) {
            error("Eternal Terminal disconnected. Check etserver and its TCP port.")
        }
        return bytes
    }

    override suspend fun write(bytes: ByteArray) = socketIO { output.write(bytes) }
    override suspend fun resize(columns: Int, rows: Int) = bridge.resize(columns, rows)

    override fun abort() {
        runCatching { Os.shutdown(socket.fileDescriptor, OsConstants.SHUT_RDWR) }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(Dispatchers.IO + NonCancellable) {
            abort()
            runCatching { input.close() }
            runCatching { output.close() }
            runCatching { socket.close() }
        }
    }

    companion object {
        private val random = SecureRandom()
        private val alphabet = ('0'..'9') + ('A'..'Z') + ('a'..'z')
        private fun token(length: Int) = buildString(length) { repeat(length) { append(alphabet[random.nextInt(alphabet.size)]) } }

        suspend fun open(client: SshClient, host: Host, command: String?, columns: Int, rows: Int): EternalStream {
            try {
                try { System.loadLibrary("terminal-et") }
                catch (_: UnsatisfiedLinkError) { error("This build is missing the Eternal Terminal library.") }
                val credentials = withTimeout(20_000) {
                    val initial = "XXX${token(13)}/${token(32)}_xterm-256color"
                    val channel = checkNotNull(client.openSession()) { "Could not open ET authentication channel." }
                    channel.use {
                        check(it.requestExec("printf '%s\\n' ${shellQuote(initial)} | etterminal --verbose=0")) { "Could not start etterminal." }
                        val buffer = ByteArrayOutputStream()
                        for (bytes in it.stdout) {
                            check(buffer.size() + bytes.size <= 65_536) { "Unexpected Eternal Terminal login response." }
                            buffer.write(bytes)
                            val match = Regex("(?:^|\\s)IDPASSKEY:([A-Za-z0-9]{16})/([A-Za-z0-9]{32})(?:\\s|$)")
                                .find(buffer.toString(Charsets.UTF_8.name()))
                            if (match != null) return@withTimeout match.groupValues[1] to match.groupValues[2]
                        }
                        error("etterminal did not return a session key. Check the host's Eternal Terminal installation.")
                    }
                }
                val (app, native) = ParcelFileDescriptor.createSocketPair()
                val input = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(app.fileDescriptor))
                val output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(app.fileDescriptor))
                val bridge = EternalBridge(columns, rows)
                val result = CompletableDeferred<Int>()
                val fd = native.detachFd()
                Thread({
                    val code = bridge.run(fd, host.address, host.eternalPort, credentials.first, credentials.second, command.orEmpty())
                    result.complete(code)
                }, "et-client").apply { isDaemon = true; start() }
                return EternalStream(app, input, output, bridge, result)
            } finally {
                withContext(NonCancellable) { client.disconnect() }
            }
        }
    }
}
