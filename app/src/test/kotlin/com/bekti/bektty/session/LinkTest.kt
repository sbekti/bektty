package com.bekti.bektty.session

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LinkTest {
    private val written = mutableListOf<String>()
    private var failure: Exception? = null
    private var holding: CompletableDeferred<Unit>? = null
    private val issues = mutableListOf<InputIssue>()
    private val lost get() = issues.size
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

    private fun TestScope.link(recovered: Boolean = false) =
        Link(stream, this, issues::add, { _, _ -> recovered }, StandardTestDispatcher(testScheduler))

    @Test fun acceptsOnlyFreshInputAfterRecovery() = runTest {
        val link = link(recovered = true)
        holding = CompletableDeferred()
        link.send("first".toByteArray())
        advanceUntilIdle()
        link.send("\r".toByteArray())
        failure = ConnectFailure(ConnectFailure.Reason.Lost)
        holding!!.complete(Unit)
        advanceUntilIdle()
        failure = null
        link.send("second".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("second"), written)
        assertEquals(listOf(InputIssue.Uncertain), issues)
        link.close()
    }

    @Test fun budgetIncludesInflightBytesAndRejectsTheWholePaste() = runTest {
        val link = link()
        holding = CompletableDeferred()
        link.send("a".toByteArray())
        advanceUntilIdle()
        assertEquals(false, link.send(ByteArray(Link.MAX_PENDING_BYTES)))
        holding!!.complete(Unit)
        advanceUntilIdle()
        link.send("b".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("a", "b"), written)
        assertEquals(listOf(InputIssue.Full), issues)
        link.close()
    }

    @Test fun neverJoinsALargePasteOntoThePreviousBatch() = runTest {
        val link = link()
        link.send("a".toByteArray())
        val paste = "x".repeat(16 * 1024)
        link.send(paste.toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("a", paste), written)
        link.close()
    }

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
