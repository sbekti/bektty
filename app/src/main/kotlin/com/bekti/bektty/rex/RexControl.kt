package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** A request Rex answered with an error. [code] is Rex's error code, such as `not_found`. */
internal class RexError(val code: String, message: String) : Exception(message)

/** What Rex said when the control connection opened. */
internal data class Welcome(
    /** Who Rex knows this connection as, such as the owner it names for blocks this client owns. */
    val clientId: String?,
    /** Continues this client on the next connection, as the same client with the same panes. Never logged. */
    val reconnectToken: String?,
    /** Whether this connection continued the client of the token it sent. */
    val resumed: Boolean,
    val maxMessageBytes: Int
) {
    init {
        // A chunk must always have room for a complete surrogate pair after JSON escaping.
        if (maxMessageBytes < REQUEST_OVERHEAD_BYTES + 2 * JSON_ESCAPE_BYTES) {
            throw ConnectFailure(Reason.Rex, "Rex advertised too small a message limit")
        }
    }

    val writeChars = (maxMessageBytes - REQUEST_OVERHEAD_BYTES) / JSON_ESCAPE_BYTES

    private companion object {
        const val JSON_ESCAPE_BYTES = 6
        const val REQUEST_OVERHEAD_BYTES = 1_024
    }
}

/**
 * Rex's control connection: JSON requests, their responses, and the server's events, as the
 * server's `/llms.txt` describes under "The Control Connection".
 */
internal class RexControl private constructor(
    private val socket: RexSocket,
    val welcome: Welcome,
    scope: CoroutineScope
) {
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    /** The server's events in order, each as `{"type": ..., "payload": ...}`. Closes when the connection ends. */
    val events = Channel<JsonObject>(Channel.UNLIMITED)

    // Why the connection ended, once it has. Set before the calls waiting then fail, so a call made after
    // fails at once instead of waiting for an answer that can't come.
    @Volatile private var ended: ConnectFailure? = null

    private val reader = scope.launch {
        var why = ConnectFailure(Reason.Lost)
        try {
            while (true) {
                val message = parse(socket.receive() ?: break) ?: continue
                when (message.string("type")) {
                    "response" -> pending.remove(message.string("id"))?.complete(message)
                    "event" -> message["payload"]?.let { events.send(it.jsonObject) }
                }
            }
            socket.closeReason?.message?.ifEmpty { null }?.let { why = ConnectFailure(Reason.Lost, it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            why = ConnectFailure.from(error)
        } finally {
            ended = why
            pending.values.forEach { it.completeExceptionally(why) }
            pending.clear()
            events.close(why)
        }
    }

    /**
     * Calls [method] and returns its result. Throws [RexError] when Rex refuses it, and [ConnectFailure]
     * when the connection ends or no answer comes in time, sending included.
     */
    suspend fun call(method: String, payload: JsonObject? = null): JsonObject {
        val id = ids.incrementAndGet().toString()
        val answer = CompletableDeferred<JsonObject>()
        pending[id] = answer
        try {
            ended?.let { throw it }
            val response = withTimeoutOrNull(CALL_TIMEOUT_MS) {
                socket.send(request(id, method, payload).toString())
                answer.await()
            } ?: throw ConnectFailure(Reason.Lost, "Rex didn't answer $method")
            response["error"]?.let { error ->
                val fields = error.jsonObject
                throw RexError(fields.string("code") ?: "internal", fields.string("message") ?: method)
            }
            return response["payload"]?.jsonObject ?: JsonObject(emptyMap())
        } finally {
            pending.remove(id)
        }
    }

    /** Ends the connection and, with it, the client: Rex lets go of its panes at once. */
    suspend fun close() {
        reader.cancel()
        socket.close()
    }

    /** Drops the connection without a close frame. Rex keeps the client for a minute, for [open] with its token. */
    suspend fun abandon() {
        reader.cancel()
        socket.abandon()
    }

    companion object {
        /** The API revision this client was written for. Rex translates older and newer ones. */
        const val API_REVISION = 31
        private const val CALL_TIMEOUT_MS = 20_000L
        private const val DEFAULT_MAX_MESSAGE_BYTES = 65_536

        /**
         * Opens the control connection on [pipe] and says hello. A [reconnectToken] from an earlier
         * [Welcome] continues that client.
         */
        suspend fun open(pipe: RexPipe, version: String, reconnectToken: String?, scope: CoroutineScope): RexControl {
            val socket = RexSocket.open(pipe, "/api/control", "rex.control.v1", scope)
            try {
                socket.send(hello(version, reconnectToken).toString())
                val welcome = parse(socket.answer() ?: throw closed(socket))
                    ?.takeIf { it.string("type") == "welcome" }
                    ?: throw ConnectFailure(Reason.Rex, "Rex didn't welcome BekTTY")
                val client = welcome["client"]?.jsonObject
                return RexControl(
                    socket,
                    Welcome(
                        clientId = client?.string("id"),
                        reconnectToken = client?.string("reconnect_token"),
                        resumed = client?.get("resumed")?.jsonPrimitive?.booleanOrNull == true,
                        maxMessageBytes =
                            welcome["limits"]?.jsonObject?.get("max_message_bytes")?.jsonPrimitive?.intOrNull
                                ?: DEFAULT_MAX_MESSAGE_BYTES
                    ),
                    scope
                )
            } catch (failure: Exception) {
                socket.abandon()
                throw failure
            }
        }

        /** Why the socket ended before the welcome: Rex closed it, as for an API revision it lacks, or it dropped. */
        private fun closed(socket: RexSocket) =
            socket.closeReason?.let { ConnectFailure(Reason.Rex, it.message) } ?: ConnectFailure(Reason.Lost)

        private fun hello(version: String, reconnectToken: String?) = buildJsonObject {
            put("type", "hello")
            put("api_revision", API_REVISION)
            reconnectToken?.let { put("reconnect_token", it) }
            putJsonObject("client") {
                put("kind", "app")
                put("platform", "other")
                put("name", "BekTTY")
                put("version", version)
            }
        }

        private fun request(id: String, method: String, payload: JsonObject?) = buildJsonObject {
            put("type", "request")
            put("id", id)
            put("method", method)
            payload?.let { put("payload", it) }
        }

        // A message that isn't a JSON object is skipped, as Rex asks of clients for anything they don't know.
        private fun parse(bytes: ByteArray): JsonObject? =
            runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
    }
}

/** The string at [key], or null when it's missing or not a string. */
internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
