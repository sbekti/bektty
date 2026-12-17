package com.bekti.bektty.session

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class InputIssue { Disconnected, Uncertain, Full }

/**
 * One connection's input. The workspace thread owns admission, recovery and close. Only the
 * blocking write runs on IO. A failed write may already have executed, so never retry its batch.
 */
internal class Link(
    private val stream: TerminalInput,
    private val scope: CoroutineScope,
    private val report: (InputIssue) -> Unit,
    private val recover: suspend (Link) -> Boolean,
    private val writeContext: CoroutineContext = Dispatchers.IO
) {
    private val queue = ArrayDeque<ByteArray>()
    private var pendingBytes = 0
    private var accepting = true
    private var writer: Job? = null
    private var resizing: Job? = null

    fun send(bytes: ByteArray): Boolean {
        if (!accepting) {
            report(InputIssue.Disconnected)
            return false
        }
        if (bytes.size > MAX_PENDING_BYTES - pendingBytes || queue.size >= MAX_ITEMS) {
            report(InputIssue.Full)
            return false
        }
        pendingBytes += bytes.size
        queue.addLast(bytes)
        if (writer?.isActive != true) {
            writer = scope.launch(start = CoroutineStart.LAZY) { flush() }
            writer?.start()
        }
        return true
    }

    private suspend fun flush() {
        while (queue.isNotEmpty()) {
            val batch = takeBatch()
            try {
                withContext(writeContext) { stream.write(batch) }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                accepting = false
                discard()
                report(InputIssue.Uncertain)
                accepting = recover(this)
                return
            }
            pendingBytes -= batch.size
        }
    }

    // Never split an individual write here. Rex chunks pastes at Unicode boundaries.
    private fun takeBatch(): ByteArray {
        val first = queue.removeFirst()
        if (queue.isEmpty()) return first
        var size = first.size
        var count = 0
        for (part in queue) {
            if (size + part.size > MAX_BATCH_BYTES) break
            size += part.size
            count++
        }
        if (count == 0) return first
        val batch = first.copyOf(size)
        var offset = first.size
        repeat(count) {
            val part = queue.removeFirst()
            part.copyInto(batch, offset)
            offset += part.size
        }
        return batch
    }

    private fun discard() {
        queue.clear()
        pendingBytes = 0
    }

    fun resize(columns: Int, rows: Int) {
        resizing?.cancel()
        resizing = scope.launch {
            delay(RESIZE_DELAY_MS)
            bestEffort { stream.resize(columns, rows) }
        }
    }

    suspend fun close() {
        accepting = false
        writer?.cancel()
        resizing?.cancel()
        if (pendingBytes > 0) report(InputIssue.Uncertain)
        discard()
        withContext(NonCancellable) { bestEffort { stream.close() } }
    }

    companion object {
        const val MAX_PENDING_BYTES = 1024 * 1024
        private const val MAX_ITEMS = 4096
        private const val MAX_BATCH_BYTES = 16 * 1024
        private const val RESIZE_DELAY_MS = 100L
    }
}
