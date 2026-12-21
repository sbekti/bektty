package com.bekti.bektty.session

import com.bekti.bektty.rex.RexPipe
import com.bekti.bektty.rex.RexStreamTest
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeStringUtf8
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A Rex server on in-memory pipes, with one session holding one window of one block, block `b1`. Each
 * [transport] is a new connection to it, numbered from 1.
 */
internal class FakeRex(private val scope: CoroutineScope) {
    /** Whether the saved session still exists. Without it, attaching fails as Rex's does. */
    var sessionExists = true
    var holdAttach: CompletableDeferred<Unit>? = null
    var failFirstClose = false
    var pipeCloses = 0
    val resumes = mutableListOf<Boolean>()
    var rejectNextWrite = false
    var dropOnNextWrite = false

    /** The folder block `b1` reports, as its program gave it. */
    var pwd = "/home/me"

    /** Holds the answer to every write until completed, as a slow or dropping connection does. */
    var holdWrites: CompletableDeferred<Unit>? = null

    /** Every method called, in order, on any connection. */
    val methods = mutableListOf<String>()

    /** What reached block `b1`, with the number of the connection it came over. */
    val written = mutableListOf<Pair<Int, String>>()

    var connections = 0
        private set

    // Each connection's control channel, to send events on.
    private val controls = mutableMapOf<Int, ByteChannel>()

    /** Ends the session, as `rex kill` does, telling the client on connection [number]. */
    suspend fun killSession(number: Int) {
        sessionExists = false
        sendText(
            controls.getValue(number),
            """{"type":"event","seq":2,"payload":{"type":"session_destroyed","payload":{"session_id":"session:1"}}}"""
        )
    }
    var closed = 0
        private set

    fun transport(): RexTransport {
        val number = ++connections
        val jobs = mutableListOf<Job>()
        val channels = mutableListOf<ByteChannel>()
        return object : RexTransport {
            override suspend fun pipe(): RexPipe {
                val toServer = ByteChannel()
                val toClient = ByteChannel()
                channels += listOf(toServer, toClient)
                jobs += scope.launch {
                    try {
                        serve(number, toServer, toClient)
                    } catch (closed: IOException) {
                        // The client closed the pipe, which ends this connection's side of it.
                    }
                }
                return RexPipe(toClient, toServer) {
                    toServer.cancel(IOException("closed"))
                    toClient.cancel(IOException("closed"))
                    if (++pipeCloses == 1 &&
                        failFirstClose
                    ) {
                        throw kotlinx.coroutines.CancellationException("pipe stopped")
                    }
                }
            }

            override suspend fun close() {
                closed++
                jobs.forEach { it.cancel() }
                channels.forEach { it.cancel(IOException("closed")) }
            }
        }
    }

    private suspend fun serve(number: Int, input: ByteChannel, output: ByteChannel) {
        val request = buildList {
            while (true) {
                val line = input.readLineStrict(LINE_BYTES)
                if (line.isNullOrEmpty()) break
                add(line)
            }
        }
        fun header(name: String) = request.first { it.startsWith("$name:") }.substringAfter(':').trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((header("Sec-WebSocket-Key") + WEBSOCKET_GUID).toByteArray())
        )
        output.writeStringUtf8(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: ${header("Sec-WebSocket-Protocol")}\r\n\r\n"
        )
        output.flush()
        if (request.first().split(' ')[1] == "/api/control") control(number, input, output) else data(input, output)
    }

    private suspend fun control(number: Int, input: ByteChannel, output: ByteChannel) {
        controls[number] = output
        readFrame(input)
        sendText(
            output,
            """{"type":"welcome","protocol":"rex.control.v1","client":{"id":"c1","reconnect_token":"t","resumed":false}}"""
        )
        while (true) {
            val (opcode, message) = readFrame(input)
            if (opcode == CLOSE) return
            val call = Json.parseToJsonElement(message.decodeToString()).jsonObject
            val id = call.getValue("id").jsonPrimitive.content
            val method = call.getValue("method").jsonPrimitive.content
            methods += method
            val payload = when (method) {
                "session.attach" -> {
                    holdAttach?.await()
                    if (sessionExists) """{"view":$VIEW}""" else null
                }

                "session.view" -> VIEW

                "data.connect" -> """{"ticket":"${Base64.getUrlEncoder().encodeToString(ByteArray(TICKET_BYTES))}"}"""

                "com.superlogical.terminal.pwd" -> """{"pwd":"$pwd"}"""

                "com.superlogical.terminal.write" -> {
                    if (rejectNextWrite) {
                        rejectNextWrite = false
                        sendText(output, """{"type":"response","id":"$id","error":{"code":"internal"}}""")
                        continue
                    }
                    if (dropOnNextWrite) {
                        dropOnNextWrite = false
                        output.cancel(IOException("dropped"))
                        return
                    }
                    holdWrites?.await()
                    val args = (call["payload"] as JsonObject).getValue("args").jsonObject
                    written += number to args.getValue("data").jsonPrimitive.content
                    "{}"
                }

                else -> "{}"
            }
            sendText(
                output,
                if (payload != null) {
                    """{"type":"response","id":"$id","payload":$payload}"""
                } else {
                    """{"type":"response","id":"$id","error":{"code":"session_not_found","message":"gone","status":404}}"""
                }
            )
        }
    }

    // Accepts the stream, then sends the terminal stream Rex recorded: a snapshot, its size and output.
    private suspend fun data(input: ByteChannel, output: ByteChannel) {
        val resume = readFrame(input).second.first() == 0x02.toByte()
        resumes += resume
        val welcome = ByteArray(WELCOME_BYTES).also { it[0] = WELCOME }
        for (i in 0 until Long.SIZE_BYTES) welcome[NONCE_AT + i] = (RexStreamTest.REX_NONCE shr (8 * i)).toByte()
        sendBinary(output, welcome)
        if (resume) awaitCancellation()
        RexStreamTest.rexStream().asList().chunked(CHUNK_BYTES).forEach { sendBinary(output, it.toByteArray()) }
        awaitCancellation()
    }

    /** Reads one masked frame from the client, as RFC 6455 requires clients to send, with its opcode. */
    private suspend fun readFrame(input: ByteChannel): Pair<Int, ByteArray> {
        val opcode = input.readByte().toInt() and OPCODE_MASK
        val length = when (val short = input.readByte().toInt() and LENGTH_MASK) {
            EXTENDED_16 -> input.readByteArray(2).fold(0) { n, b -> (n shl 8) or (b.toInt() and BYTE_MASK) }
            EXTENDED_64 -> input.readByteArray(8).fold(0) { n, b -> (n shl 8) or (b.toInt() and BYTE_MASK) }
            else -> short
        }
        val mask = input.readByteArray(4)
        val payload = input.readByteArray(length)
        return opcode to ByteArray(length) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
    }

    private suspend fun sendText(output: ByteChannel, text: String) = send(output, TEXT, text.toByteArray())

    private suspend fun sendBinary(output: ByteChannel, bytes: ByteArray) = send(output, BINARY, bytes)

    private suspend fun send(output: ByteChannel, opcode: Int, payload: ByteArray) {
        val length = if (payload.size < EXTENDED_16) {
            byteArrayOf(payload.size.toByte())
        } else {
            byteArrayOf(EXTENDED_16.toByte(), (payload.size shr 8).toByte(), payload.size.toByte())
        }
        output.writeByteArray(byteArrayOf((FINAL or opcode).toByte()) + length + payload)
        output.flush()
    }

    private companion object {
        const val VIEW = """{"revision":1,"windows":[{"window_id":"w1","label":"main","focused_block_id":"b1",""" +
            """"layers":[{"kind":"tiled","layout":{"block_id":"b1"},"blocks":[{"block_id":"b1"}]}]}]}"""
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val LINE_BYTES = 8192L
        const val TICKET_BYTES = 16
        const val WELCOME: Byte = 0x81.toByte()
        const val WELCOME_BYTES = 32
        const val NONCE_AT = 24
        const val CHUNK_BYTES = 4096
        const val FINAL = 0x80
        const val TEXT = 1
        const val BINARY = 2
        const val CLOSE = 8
        const val OPCODE_MASK = 0x0f
        const val LENGTH_MASK = 0x7f
        const val BYTE_MASK = 0xff
        const val EXTENDED_16 = 126
        const val EXTENDED_64 = 127
    }
}
