package com.bekti.bektty.diag

import android.util.Log
import java.io.File
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A local log of connection and tmux events, for explaining problems after they happen. It holds
 * metadata only: never keys typed, pasted text, terminal output, passwords, or keys. Writing never
 * blocks. Until [start], as in unit tests, events go nowhere.
 */
object DiagnosticsLog {
    private const val TAG = "BekTTY"
    private const val MAX_FILE_BYTES = 1_000_000L
    private const val QUEUED_LINES = 4_096
    private val time = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX")

    private val lines = Channel<String>(QUEUED_LINES, BufferOverflow.DROP_OLDEST)
    private val files = Mutex()

    @Volatile
    private var folder: File? = null

    /** Starts writing to `bektty.log` in [folder], which rotates to `bektty.1.log`. */
    fun start(folder: File) {
        if (this.folder != null) return
        folder.mkdirs()
        this.folder = folder
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // A failed write, such as on a full disk, loses that line only.
            for (line in lines) files.withLock { runCatching { append(folder, line) } }
        }
    }

    fun write(level: Char, source: String, message: String, error: Throwable? = null) {
        if (folder == null) return
        val text = text(source, message, error)
        if (level == 'I') Log.i(TAG, text) else Log.w(TAG, text)
        lines.trySend(stamped(level, text))
    }

    /** Writes [error] at once, as the process is about to end. */
    fun crash(thread: Thread, error: Throwable) {
        val folder = folder ?: return
        val text = text("app", "crash on thread ${thread.name}", error)
        Log.e(TAG, text)
        runBlocking { files.withLock { runCatching { append(folder, stamped('E', text)) } } }
    }

    private fun text(source: String, message: String, error: Throwable?) =
        "$source: $message" + (error?.let { "\n" + it.stackTraceToString().trimEnd() } ?: "")

    private fun stamped(level: Char, text: String) = "${OffsetDateTime.now().format(time)} $level $text\n"

    /** Writes [header], then the log, oldest first, to [into]. */
    suspend fun export(into: File, header: String) = withContext(Dispatchers.IO) {
        files.withLock {
            into.writeText(header)
            val folder = folder ?: return@withLock
            listOf(rotated(folder), current(folder)).filter(File::exists).forEach { into.appendBytes(it.readBytes()) }
        }
    }

    /** The log's size in bytes. */
    suspend fun size(): Long = withContext(Dispatchers.IO) {
        files.withLock { folder?.let { current(it).length() + rotated(it).length() } ?: 0 }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        files.withLock {
            val folder = folder ?: return@withLock
            current(folder).delete()
            rotated(folder).delete()
        }
    }

    private fun append(folder: File, line: String) {
        val file = current(folder)
        if (file.length() > MAX_FILE_BYTES) file.renameTo(rotated(folder).also { it.delete() })
        file.appendText(line)
    }

    private fun current(folder: File) = File(folder, "bektty.log")

    private fun rotated(folder: File) = File(folder, "bektty.1.log")
}

/** Writes events from one [source], such as a host's tmux client, to [DiagnosticsLog]. */
class Logger(private val source: String) {
    fun info(message: String) = DiagnosticsLog.write('I', source, message)

    fun warn(message: String, error: Throwable? = null) = DiagnosticsLog.write('W', source, message, error)
}
