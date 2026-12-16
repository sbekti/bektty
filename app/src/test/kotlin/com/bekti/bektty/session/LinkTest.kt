package com.bekti.bektty.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkTest {
    private val written = mutableListOf<String>()
    private var failure: Exception? = null
    private var holding: CompletableDeferred<Unit>? = null
    private var lost = 0
    private var connection = "A"
    private val stream = object : TerminalStream {
        override suspend fun read(): ByteArray? = null

        override suspend fun write(bytes: ByteArray) {
            holding?.await()
            // Fails once, as the connection that drops fails its write.
            failure?.let {
                failure = null
                throw it
            }
            written += bytes.decodeToString()
        }

        override suspend fun resize(columns: Int, rows: Int) = Unit

        override suspend fun close() = Unit
    }

    private fun TestScope.link() =
        Link(stream, this, onLost = { lost++ }, route = { connection }, StandardTestDispatcher(testScheduler))

    @Test fun sendsWritesThatQueuedUpTogetherInOrder() = runTest {
        val link = link()
        link.send("a".toByteArray())
        link.send("b".toByteArray())
        link.send("c".toByteArray())
        advanceUntilIdle()
        link.send("d".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("abc", "d"), written)
        link.close()
    }

    @Test fun writesForAStreamThatOneConnectionOwns() = runTest {
        // As for tmux and plain SSH, which make a new link for each connection.
        val link = Link(stream, this, onLost = { lost++ }, writeContext = StandardTestDispatcher(testScheduler))
        link.send("a".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("a"), written)
        link.close()
    }

    @Test fun dropsWhatWasTypedBehindAFailedWriteAndSaysSo() = runTest {
        val link = link()
        holding = CompletableDeferred()
        link.send("ls".toByteArray())
        advanceUntilIdle()
        // Typed while the first write is on its way, over a connection that then drops.
        link.send("\r".toByteArray())
        failure = ConnectFailure(ConnectFailure.Reason.Lost)
        holding!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, lost)
        failure = null
        link.send("typed".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("typed"), written)
        link.close()
    }

    @Test fun keepsWhatWasTypedForTheConnectionThatReplacedTheOneThatFailed() = runTest {
        val link = link()
        holding = CompletableDeferred()
        link.send("ls".toByteArray())
        advanceUntilIdle()
        link.send("\r".toByteArray())
        // A new connection is up while the old one's write still hangs, and the user types on.
        connection = "B"
        link.send("pwd".toByteArray())
        failure = ConnectFailure(ConnectFailure.Reason.Lost)
        holding!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, lost)
        link.send("\r".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("pwd", "\r"), written)
        link.close()
    }

    @Test fun keepsWritingAfterAFailureThatLooksLikeACancellation() = runTest {
        val link = link()
        failure = CancellationException("the socket's queue closed")
        link.send("lost".toByteArray())
        advanceUntilIdle()
        failure = null
        link.send("typed".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("typed"), written)
        assertEquals(1, lost)
        link.close()
    }
}
