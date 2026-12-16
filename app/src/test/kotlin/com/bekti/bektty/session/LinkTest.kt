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
    private val stream = object : TerminalStream {
        override suspend fun read(): ByteArray? = null

        override suspend fun write(bytes: ByteArray) {
            holding?.await()
            failure?.let { throw it }
            written += bytes.decodeToString()
        }

        override suspend fun resize(columns: Int, rows: Int) = Unit

        override suspend fun close() = Unit
    }

    private fun TestScope.link() = Link(stream, this, onLost = { lost++ }, StandardTestDispatcher(testScheduler))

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
        assertEquals(0, lost)
    }

    @Test fun takesNothingMoreAfterAFailedWriteAndSaysSo() = runTest {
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
        // Typed before the workspace has replaced the link: refused, not kept for the next connection.
        link.send("pwd".toByteArray())
        advanceUntilIdle()
        assertEquals(emptyList<String>(), written)
        assertEquals(2, lost)
    }

    @Test fun endsOnAFailureThatLooksLikeACancellation() = runTest {
        val link = link()
        failure = CancellationException("the socket's queue closed")
        link.send("lost".toByteArray())
        advanceUntilIdle()
        assertEquals(1, lost)
        failure = null
        link.send("typed".toByteArray())
        advanceUntilIdle()
        assertEquals(emptyList<String>(), written)
    }

    @Test fun reportsInputCutShortByClosing() = runTest {
        val link = link()
        holding = CompletableDeferred()
        link.send("ls".toByteArray())
        advanceUntilIdle()
        link.close()
        holding!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), written)
        assertEquals(1, lost)
    }
}
