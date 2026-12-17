package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readByteArray
import io.ktor.utils.io.readLineStrict
import io.ktor.utils.io.writeByteArray
import io.ktor.utils.io.writeStringUtf8
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The control connection against a fake Rex server on in-memory channels. */
@OptIn(ExperimentalCoroutinesApi::class)
class RexControlTest {
    private val toServer = ByteChannel()
    private val toClient = ByteChannel()
    private val pipe = RexPipe(toClient, toServer) {}

    /** Answers the WebSocket handshake with [status], and returns the request's lines. */
    private suspend fun answerHandshake(status: String = "101 Switching Protocols", body: String = ""): List<String> {
        val lines = mutableListOf<String>()
        while (true) {
            val line = toServer.readLineStrict(8192)!!
            if (line.isEmpty()) break
            lines += line
        }
        val key = lines.first { it.startsWith("Sec-WebSocket-Key:") }.substringAfter(':').trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        )
        toClient.writeStringUtf8(
            "HTTP/1.1 $status\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: rex.control.v1\r\n" +
                "Content-Length: ${body.length}\r\n\r\n$body"
        )
        toClient.flush()
        return lines
    }

    /** Reads one masked frame from the client, as RFC 6455 requires clients to send. */
    private suspend fun readFrame(): Pair<Int, ByteArray> {
        val opcode = toServer.readByte().toInt() and 0x0f
        val length = when (val short = toServer.readByte().toInt() and 0x7f) {
            126 -> toServer.readByteArray(2).let { (it[0].toInt() and 0xff shl 8) or (it[1].toInt() and 0xff) }
            else -> short
        }
        val mask = toServer.readByteArray(4)
        val payload = toServer.readByteArray(length)
        return opcode to ByteArray(length) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
    }

    private suspend fun readJson(): JsonObject {
        val (opcode, payload) = readFrame()
        assertEquals(1, opcode)
        return Json.parseToJsonElement(payload.decodeToString()).jsonObject
    }

    private suspend fun sendJson(json: String) {
        val payload = json.toByteArray()
        require(payload.size < 126)
        toClient.writeByteArray(byteArrayOf(0x81.toByte(), payload.size.toByte()) + payload)
        toClient.flush()
    }

    @Test fun saysHelloCallsMethodsAndPassesOnEvents() = runTest {
        val opening = async { RexControl.open(pipe, "1.0", reconnectToken = "old", scope = backgroundScope) }
        val request = answerHandshake()
        assertEquals("GET /api/control HTTP/1.1", request.first())
        val hello = readJson()
        assertEquals("hello", hello.string("type"))
        assertEquals("old", hello.string("reconnect_token"))
        sendJson(
            """{"type":"welcome","protocol":"rex.control.v1","client":{"id":"c","reconnect_token":"new","resumed":true}}"""
        )
        val control = opening.await()
        assertEquals(Welcome("c", "new", resumed = true, maxMessageBytes = 65_536), control.welcome)

        val calling = async { control.call("session.view", buildJsonObject { put("session_id", "s") }) }
        val call = readJson()
        assertEquals("session.view", call.string("method"))
        sendJson("""{"type":"event","seq":1,"payload":{"type":"session_view_changed"}}""")
        sendJson("""{"type":"response","id":"${call.string("id")}","seq":1,"payload":{"revision":7}}""")
        assertEquals("7", calling.await()["revision"]?.jsonPrimitive?.content)
        assertEquals("session_view_changed", control.events.receive().string("type"))

        val failing = async { runCatching { control.call("block.close") }.exceptionOrNull() }
        sendJson(
            """{"type":"response","id":"${readJson().string(
                "id"
            )}","error":{"code":"not_found","message":"no","status":404}}"""
        )
        assertEquals("not_found", (failing.await() as RexError).code)
    }

    @Test fun refusesALimitThatCannotCarryOneUnicodeCharacter() = runTest {
        val opening = async { runCatching { RexControl.open(pipe, "1.0", null, backgroundScope) }.exceptionOrNull() }
        answerHandshake()
        readJson()
        sendJson("""{"type":"welcome","limits":{"max_message_bytes":1030}}""")
        assertEquals(ConnectFailure.Reason.Rex, (opening.await() as ConnectFailure).reason)
    }

    @Test fun saysWhyRexRefusedTheConnection() = runTest {
        val opening =
            async { runCatching { RexControl.open(pipe, "1.0", null, backgroundScope) }.exceptionOrNull() }
        answerHandshake(status = "403 Forbidden", body = """{"error":"not allowed"}""")
        val failure = opening.await() as ConnectFailure
        assertEquals(ConnectFailure.Reason.Rex, failure.reason)
        assertEquals("not allowed", failure.detail)
    }

    @Test fun failsACallAsALostConnectionOnceAbandoned() = runTest {
        val opening = async { RexControl.open(pipe, "1.0", null, backgroundScope) }
        answerHandshake()
        readJson()
        sendJson("""{"type":"welcome","protocol":"rex.control.v1"}""")
        val control = opening.await()
        control.abandon()
        runCurrent()
        // Typing can still reach a connection that is being replaced. Its failure must not look like the
        // caller's own cancellation, which would stop the pane's typing for good.
        val failure = runCatching { control.call("block.write") }.exceptionOrNull()
        assertTrue("threw $failure", failure is ConnectFailure)
    }

    @Test fun givesUpOnAServerThatNeverSaysWelcome() = runTest {
        val opening =
            async { runCatching { RexControl.open(pipe, "1.0", null, backgroundScope) }.exceptionOrNull() }
        answerHandshake()
        readJson()
        val failure = opening.await()
        assertTrue("threw $failure", failure is ConnectFailure)
        assertEquals(10_000L, currentTime)
    }

    @Test fun failsACallAtOnceAfterTheConnectionEnded() = runTest {
        val opening = async { RexControl.open(pipe, "1.0", null, backgroundScope) }
        answerHandshake()
        readJson()
        sendJson("""{"type":"welcome","protocol":"rex.control.v1"}""")
        val control = opening.await()
        toClient.close()
        runCurrent()
        val failure = runCatching { control.call("server.version") }.exceptionOrNull()
        assertTrue("threw $failure", failure is ConnectFailure)
        // No wait for an answer that can't come.
        assertEquals(0L, currentTime)
    }

    @Test fun answersPings() = runTest {
        val opening = async { RexControl.open(pipe, "1.0", null, backgroundScope) }
        answerHandshake()
        readJson()
        sendJson("""{"type":"welcome","protocol":"rex.control.v1"}""")
        opening.await()
        toClient.writeByteArray(byteArrayOf(0x89.toByte(), 2, 'h'.code.toByte(), 'i'.code.toByte()))
        toClient.flush()
        val (opcode, payload) = readFrame()
        assertEquals(0x0a, opcode)
        assertTrue(payload.contentEquals("hi".toByteArray()))
    }
}
