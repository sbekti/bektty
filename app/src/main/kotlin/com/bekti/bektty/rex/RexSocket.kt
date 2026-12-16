package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.session.bestEffort
import io.ktor.utils.io.readFully
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeStringUtf8
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.RawWebSocket
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readReason
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A WebSocket client on a [RexPipe]: the RFC 6455 opening handshake, then messages. Ping, pong,
 * close and fragmented messages are handled here, so callers see whole messages only. One coroutine
 * reads at a time.
 */
internal class RexSocket private constructor(private val session: WebSocketSession, private val pipe: RexPipe) {
    /** Why the server closed the socket, once [receive] has returned null after a close frame. */
    var closeReason: CloseReason? = null
        private set

    /**
     * Returns the next message, text or binary, or null when the socket ended. [closeReason] is set when
     * the server closed it, and null when the connection dropped.
     */
    suspend fun receive(): ByteArray? {
        val message = ByteArrayOutputStream()
        while (true) {
            val frame = session.incoming.receiveCatching().getOrNull() ?: return null
            when (frame) {
                is Frame.Ping -> bestEffort { send(Frame.Pong(frame.data)) }

                is Frame.Pong -> Unit

                is Frame.Close -> {
                    closeReason = frame.readReason()
                    // RFC 6455, section 5.5.1: a close is answered with a close.
                    bestEffort { send(Frame.Close(closeReason ?: CloseReason(CloseReason.Codes.NORMAL, ""))) }
                    return null
                }

                else -> {
                    message.write(frame.data)
                    if (frame.fin) return message.toByteArray()
                }
            }
        }
    }

    /** The answer to a handshake message: the next message, which must come within the handshake time. */
    suspend fun answer(): ByteArray? = try {
        withTimeout(HANDSHAKE_TIMEOUT_MS) { receive() }
    } catch (silent: TimeoutCancellationException) {
        throw ConnectFailure(Reason.Lost, "Rex didn't answer")
    }

    suspend fun send(text: String) = send(Frame.Text(text))

    suspend fun send(bytes: ByteArray) = send(Frame.Binary(true, bytes))

    private suspend fun send(frame: Frame) = queued { session.outgoing.send(frame) }

    /**
     * Runs [block], which queues frames, and reports a socket that has ended as a lost connection. Ktor
     * refuses frames for such a socket with a CancellationException, which would otherwise look like the
     * caller's own cancellation and quietly end it. The caller's own cancellation still goes on as one.
     */
    private suspend fun <T> queued(block: suspend () -> T): T = try {
        block()
    } catch (closed: ClosedSendChannelException) {
        throw ConnectFailure(Reason.Lost, cause = closed)
    } catch (ended: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw ConnectFailure(Reason.Lost, cause = ended)
    }

    /** Closes normally, which tells Rex that the client or stream on this socket is done. */
    suspend fun close() = withContext(NonCancellable) {
        try {
            withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                bestEffort {
                    send(Frame.Close(CloseReason(CloseReason.Codes.NORMAL, "")))
                    queued { session.flush() }
                }
            }
        } finally {
            abandon()
        }
    }

    /** Drops the connection without a close frame, so Rex keeps a data stream on it for a resume. */
    suspend fun abandon() {
        session.cancel()
        pipe.close()
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 10_000L
        private const val CLOSE_TIMEOUT_MS = 1_000L
        private const val MAX_LINE = 8_192L
        private const val MAX_ERROR_BYTES = 4_096

        // RFC 6455, section 1.3.
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Opens a WebSocket at [path] on [pipe] with [protocol]. */
        suspend fun open(pipe: RexPipe, path: String, protocol: String, scope: CoroutineScope): RexSocket {
            try {
                withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { handshake(pipe, path, protocol) }
                    ?: throw ConnectFailure(Reason.Lost, "Rex didn't answer")
            } catch (failure: Exception) {
                pipe.close()
                throw failure
            }
            val session =
                RawWebSocket(pipe.input, pipe.output, masking = true, coroutineContext = scope.coroutineContext)
            return RexSocket(session, pipe)
        }

        private suspend fun handshake(pipe: RexPipe, path: String, protocol: String) {
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
            pipe.output.writeStringUtf8(
                "GET $path HTTP/1.1\r\n" +
                    // Rex's local socket takes any host name.
                    "Host: localhost\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Protocol: $protocol\r\n\r\n"
            )
            pipe.output.flush()
            val status = pipe.input.readLineStrict(MAX_LINE)
                ?: throw ConnectFailure(Reason.Rex, pipe.problem() ?: "Rex closed the connection")
            val headers = buildMap {
                while (true) {
                    val line = pipe.input.readLineStrict(MAX_LINE)
                    if (line.isNullOrEmpty()) break
                    put(line.substringBefore(':').trim().lowercase(), line.substringAfter(':').trim())
                }
            }
            if (status.split(' ').getOrNull(1) !=
                "101"
            ) {
                throw ConnectFailure(Reason.Rex, refusal(pipe, status, headers))
            }
            val accept = Base64.getEncoder()
                .encodeToString(MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray()))
            if (headers["sec-websocket-accept"] != accept || headers["sec-websocket-protocol"] != protocol) {
                throw ConnectFailure(Reason.Rex, "Rex answered the WebSocket handshake wrongly")
            }
        }

        /** What a refusal says: the `error` of Rex's JSON body, such as why a caller isn't let in, or the status. */
        private suspend fun refusal(pipe: RexPipe, status: String, headers: Map<String, String>): String {
            val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_ERROR_BYTES) ?: 0
            val body = ByteArray(length)
            pipe.input.readFully(body, 0, length)
            return runCatching {
                Json.parseToJsonElement(body.decodeToString()).jsonObject["error"]?.jsonPrimitive?.content
            }
                .getOrNull() ?: status.substringAfter(' ')
        }
    }
}
