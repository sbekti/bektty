package com.bekti.bektty.session

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkTest {
    private val written = mutableListOf<String>()
    private var down = false
    private val stream = object : TerminalStream {
        override suspend fun read(): ByteArray? = null

        override suspend fun write(bytes: ByteArray) {
            if (down) throw ConnectFailure(ConnectFailure.Reason.Lost)
            written += bytes.decodeToString()
        }

        override suspend fun resize(columns: Int, rows: Int) = Unit

        override suspend fun close() = Unit
    }

    @Test fun sendsWritesThatQueuedUpTogetherInOrder() = runTest {
        val link = Link(stream, this, StandardTestDispatcher(testScheduler))
        link.send("a".toByteArray())
        link.send("b".toByteArray())
        link.send("c".toByteArray())
        advanceUntilIdle()
        link.send("d".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("abc", "d"), written)
        link.close()
    }

    @Test fun keepsSendingAfterAWriteFails() = runTest {
        val link = Link(stream, this, StandardTestDispatcher(testScheduler))
        down = true
        link.send("lost".toByteArray())
        advanceUntilIdle()
        down = false
        link.send("typed".toByteArray())
        advanceUntilIdle()
        assertEquals(listOf("typed"), written)
        link.close()
    }
}
