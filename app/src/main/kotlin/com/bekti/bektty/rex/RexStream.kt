package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import io.ktor.websocket.CloseReason
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** What a Rex terminal stream carries, in order. */
internal sealed interface RexOutput {
    /** What the terminal's program printed. */
    class Bytes(val bytes: ByteArray) : RexOutput

    /** The Ghostty snapshot a new stream opens with: the terminal's screen, history, and modes. A [Size] follows at once. */
    class Snapshot(val bytes: ByteArray) : RexOutput

    /** The terminal's size, and the client it follows. Sent after the snapshot and on every change. */
    data class Size(val columns: Int, val rows: Int, val owner: String?) : RexOutput
}

/**
 * One pane's terminal stream, on a data connection of its own, as the server's `/llms.txt` describes
 * under "Data Connections". A dropped connection resumes from the last byte read, so nothing is lost
 * or shown twice. When Rex can't resume it, the stream starts over. The stream outlives a connection:
 * each [open] says how to reach Rex on the connection in use.
 */
internal class RexStream {
    private var socket: RexSocket? = null
    private var decoder: RexStreamDecoder? = null
    private var token: ByteArray? = null

    // Every stream byte read so far, across connections: what a resume tells Rex it doesn't need again.
    private var received = 0L

    /**
     * Connects, resuming the stream when Rex still holds it, and starting a new one otherwise. Returns
     * true when it resumed, with nothing lost or shown twice. [connect] opens a WebSocket at `/api/data`
     * with [PROTOCOL], and [ticket] asks the control connection for a ticket to start a stream.
     */
    suspend fun open(connect: suspend () -> RexSocket, ticket: suspend () -> String): Boolean {
        drop()
        token?.let { held ->
            if (handshake(connect, resume(held, received)) is Welcome.Accepted) return true
        }
        when (val answer = handshake(connect, hello(Base64.getUrlDecoder().decode(ticket())))) {
            is Welcome.Accepted -> {
                received = 0
                decoder = RexStreamDecoder(answer.nonce)
                return false
            }

            is Welcome.Rejected -> throw ConnectFailure(
                Reason.Rex,
                "Rex refused the terminal stream (${answer.reason})"
            )
        }
    }

    /**
     * Returns what the stream carried next, or null when it ended for good, as when its pane closed.
     * Throws [ConnectFailure] with [Reason.Lost] when the connection dropped. [open] then resumes it.
     * A caller that doesn't show all of what it read calls [forgetResume].
     */
    suspend fun read(): List<RexOutput>? {
        val socket = socket ?: throw ConnectFailure(Reason.Lost)
        val bytes = socket.receive()
        if (bytes == null) {
            val code = socket.closeReason?.code
            if (code == CLOSE_BLOCK_CLOSED || code == CloseReason.Codes.NORMAL.code) return null
            // Too much output piled up while away, or the server ended the stream: a new one starts.
            if (code == CloseReason.Codes.TRY_AGAIN_LATER.code) token = null
            throw ConnectFailure(Reason.Lost, socket.closeReason?.message)
        }
        val outputs = try {
            checkNotNull(decoder).feed(bytes)
        } catch (failure: Exception) {
            // The decoder lost its place, so only a new stream can follow.
            token = null
            throw failure
        }
        received += bytes.size
        return outputs
    }

    /** Makes the next [open] start a new stream, with a snapshot, as a resume would skip output read and not shown. */
    fun forgetResume() {
        token = null
    }

    /**
     * Reads what has already arrived, until nothing more comes for a moment, before a deliberate [drop].
     * Rex refuses to resume a stream that counts fewer bytes than it sent, so every byte on the way must
     * be read first. Stops early on a busy stream, which then starts over instead of resuming.
     */
    suspend fun drain(): List<RexOutput> {
        val out = mutableListOf<RexOutput>()
        try {
            withTimeoutOrNull(DRAIN_LIMIT_MS) {
                while (true) out += withTimeoutOrNull(DRAIN_QUIET_MS) { read() } ?: break
            }
        } catch (dropped: ConnectFailure) {
            // Nothing more can arrive, and what did is in [out].
        } catch (cancel: CancellationException) {
            forgetResume()
            throw cancel
        }
        return out
    }

    /** Ends the stream. Rex stops holding its output. */
    suspend fun close() {
        socket?.close()
        socket = null
        token = null
    }

    /** Drops the connection and keeps the stream, which [open] resumes within Rex's resume window. */
    suspend fun drop() {
        socket?.abandon()
        socket = null
    }

    private suspend fun handshake(connect: suspend () -> RexSocket, message: ByteArray): Welcome {
        val socket = connect()
        try {
            socket.send(message)
            val answer = welcome(socket.answer() ?: throw ConnectFailure(Reason.Lost, socket.closeReason?.message))
            if (answer is Welcome.Accepted) {
                token = answer.token
                this.socket = socket
            } else {
                // Rex closes after a refusal. A refused resume leaves only a new stream.
                token = null
                socket.abandon()
            }
            return answer
        } catch (failure: Exception) {
            socket.abandon()
            throw failure
        }
    }

    sealed interface Welcome {
        class Accepted(val token: ByteArray, val nonce: ULong) : Welcome

        class Rejected(val reason: Int) : Welcome
    }

    companion object {
        const val PROTOCOL = "rex.data.terminal.v1"

        private const val DRAIN_QUIET_MS = 250L
        private const val DRAIN_LIMIT_MS = 1_000L

        /** Rex closes with this when the pane closed. Reconnecting can't help. */
        private const val CLOSE_BLOCK_CLOSED: Short = 4000
        private const val HELLO: Byte = 0x01
        private const val RESUME: Byte = 0x02
        private const val WELCOME = 0x81
        private const val REJECT = 0x82
        private const val TOKEN_BYTES = 16
        private const val WELCOME_BYTES = 32
        private const val NONCE_AT = 24

        /** HELLO: a new stream for the 16 bytes of a ticket from `data.connect`. */
        fun hello(ticket: ByteArray): ByteArray {
            require(ticket.size == TOKEN_BYTES) { "A ticket is $TOKEN_BYTES bytes" }
            return byteArrayOf(HELLO) + ticket
        }

        /** RESUME: the stream of [token], from the [received] bytes on, as a 64-bit little-endian count. */
        fun resume(token: ByteArray, received: Long): ByteArray =
            byteArrayOf(RESUME) + token + ByteArray(Long.SIZE_BYTES) { (received ushr (8 * it)).toByte() }

        /** Reads Rex's answer to a HELLO or RESUME: a WELCOME with the token and nonce, or a REJECT. */
        fun welcome(bytes: ByteArray): Welcome = when {
            bytes.size == WELCOME_BYTES && bytes[0] == WELCOME.toByte() -> Welcome.Accepted(
                token = bytes.copyOfRange(1, 1 + TOKEN_BYTES),
                nonce = (0 until Long.SIZE_BYTES).fold(0uL) { nonce, i ->
                    nonce or (bytes[NONCE_AT + i].toUByte().toULong() shl (8 * i))
                }
            )

            bytes.size == 2 && bytes[0] == REJECT.toByte() -> Welcome.Rejected(bytes[1].toInt())

            else -> Welcome.Rejected(0)
        }
    }
}

/**
 * Splits a terminal stream into what it carries. A new stream opens with a Ghostty snapshot. After it come the program's output and Rex's own messages, each an
 * `ESC _ rex1;<nonce>;<json> ESC \`. One with another nonce was printed by a program and is output.
 * Not thread-safe: one reader feeds it in order.
 */
internal class RexStreamDecoder(nonce: ULong) {
    private val messageStart = "\u001b_rex1;$nonce;".toByteArray()
    private val snapshot = SnapshotReader()

    // The start of a message whose end hasn't arrived yet.
    private var held = ByteArray(0)

    fun feed(bytes: ByteArray): List<RexOutput> {
        val out = mutableListOf<RexOutput>()
        var data = bytes
        if (!snapshot.done) {
            val end = snapshot.read(data)
            if (!snapshot.done) return out
            out += RexOutput.Snapshot(snapshot.take())
            data = data.copyOfRange(end, data.size)
        }
        if (held.isNotEmpty()) data = held + data
        held = ByteArray(0)
        val output = ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            val escape = data.indexOf(ESC, i)
            output.write(data, i, escape - i)
            i = escape
            if (i == data.size) break
            val matched = (0 until minOf(messageStart.size, data.size - i)).all { data[i + it] == messageStart[it] }
            val end = if (matched) messageEnd(data, i + messageStart.size) else NOT_FOUND
            when {
                !matched -> output.write(data[i++].toInt())

                end == NOT_FOUND && data.size - i <= MAX_HELD -> {
                    held = data.copyOfRange(i, data.size)
                    break
                }

                // A program that prints the start of a message and never ends it must not stall the pane.
                end == NOT_FOUND -> output.write(data[i++].toInt())

                else -> {
                    if (output.size() > 0) out += RexOutput.Bytes(output.toByteArray()).also { output.reset() }
                    message(data.copyOfRange(i + messageStart.size, end).decodeToString())?.let(out::add)
                    i = end + ST.size
                }
            }
        }
        if (output.size() > 0) out += RexOutput.Bytes(output.toByteArray())
        return out
    }

    /** The index of the first [byte] from [from] on, or the size when there is none. */
    private fun ByteArray.indexOf(byte: Byte, from: Int): Int {
        for (i in from until size) if (this[i] == byte) return i
        return size
    }

    /** Where the message body from [from] ends, at its `ESC \`, or [NOT_FOUND] if it hasn't arrived yet. */
    private fun messageEnd(data: ByteArray, from: Int): Int {
        for (i in from until data.size - 1) if (data[i] == ESC && data[i + 1] == ST[1]) return i
        return NOT_FOUND
    }

    // A message type BekTTY doesn't use, such as the theme or the program's exit, is skipped.
    private fun message(json: String): RexOutput? {
        val fields = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull() ?: return null
        return when (fields.string("type")) {
            "resize" -> RexOutput.Size(
                fields.int("cols") ?: return null,
                fields.int("rows") ?: return null,
                fields.string("owner")
            )

            else -> null
        }
    }

    private fun JsonObject.int(key: String) = get(key)?.jsonPrimitive?.intOrNull

    private companion object {
        const val ESC: Byte = 0x1b
        val ST = byteArrayOf(ESC, '\\'.code.toByte())
        const val NOT_FOUND = -1
        const val MAX_HELD = 64 * 1024
    }
}

/**
 * Collects the Ghostty snapshot that opens a new terminal stream: the magic `GHOSTSNP`, a 16-bit
 * version, then records, each a 10-byte header (16-bit tag, 32-bit payload length, 32-bit CRC, all
 * little-endian) and its payload. The record tagged [FINISH] is the last.
 */
private class SnapshotReader {
    var done = false
        private set
    private var bytes = ByteArrayOutputStream()
    private var magicSeen = 0
    private var versionLeft = VERSION_BYTES
    private val header = ByteArray(HEADER_BYTES)
    private var headerSize = 0
    private var payloadLeft = 0L
    private var finishing = false

    /** Reads the snapshot's bytes at the start of [data], and returns how many there were. */
    fun read(data: ByteArray): Int {
        var i = 0
        while (i < data.size && !done) {
            when {
                magicSeen < MAGIC.size -> {
                    if (data[i++] != MAGIC[magicSeen++]) {
                        throw ConnectFailure(Reason.Rex, "Rex sent a terminal stream BekTTY can't read")
                    }
                }

                versionLeft > 0 -> {
                    i++
                    versionLeft--
                }

                payloadLeft > 0 -> {
                    val payload = minOf(payloadLeft, (data.size - i).toLong()).toInt()
                    i += payload
                    payloadLeft -= payload
                }

                else -> {
                    header[headerSize++] = data[i++]
                    if (headerSize == HEADER_BYTES) {
                        headerSize = 0
                        finishing = littleEndian(0, 2) == FINISH
                        payloadLeft = littleEndian(2, 4)
                    }
                }
            }
            done = finishing && payloadLeft == 0L
        }
        bytes.write(data, 0, i)
        return i
    }

    /** The whole snapshot, once [done]. */
    fun take(): ByteArray = bytes.toByteArray().also { bytes = ByteArrayOutputStream() }

    private fun littleEndian(at: Int, size: Int): Long =
        (0 until size).fold(0L) { value, i -> value or ((header[at + i].toLong() and 0xff) shl (8 * i)) }

    private companion object {
        val MAGIC = "GHOSTSNP".toByteArray()
        const val VERSION_BYTES = 2
        const val HEADER_BYTES = 10
        const val FINISH = 6L
    }
}
