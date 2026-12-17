package com.bekti.bektty.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

class SshStreamTest {
    @Test fun closesAnIoResourceWhenCancellationWinsTheHandoff() = runTest {
        val closed = mutableListOf<Int>()
        val job = launch {
            acquireOnIo({ value: Int -> closed += value }) {
                this@launch.cancel()
                42
            }
            fail("A cancelled caller received the resource")
        }
        job.join()
        assertEquals(listOf(42), closed)
    }

    @Test fun endsWhenTheProgramExits() = runTest {
        assertNull(SshStream(EndedSession(SessionExit.Status(0))).read())
    }

    @Test fun reportsALostConnectionWhenTheChannelClosesWithoutAnExit() = runTest {
        try {
            SshStream(EndedSession(exit = null)).read()
            fail("Expected a lost connection")
        } catch (failure: ConnectFailure) {
            assertEquals(ConnectFailure.Reason.Lost, failure.reason)
        }
    }

    /** A session whose output has ended, and whose exit sshlib reported as [exit]. */
    private class EndedSession(exit: SessionExit?) : SshSession {
        override val exitInfo = CompletableDeferred(exit)
        override suspend fun read(): ByteArray? = null

        override val localChannelNumber = 0
        override val remoteChannelNumber = 0
        override val isOpen = false
        override val stdout: ReceiveChannel<ByteArray> = Channel()
        override val stderr: ReceiveChannel<ByteArray> = Channel()
        override suspend fun requestPty(
            terminalType: String,
            widthChars: Int,
            heightRows: Int,
            widthPixels: Int,
            heightPixels: Int,
            terminalModes: ByteArray
        ) = false
        override suspend fun resizeTerminal(widthChars: Int, heightRows: Int, widthPixels: Int, heightPixels: Int) =
            false
        override suspend fun requestEnv(name: String, value: String) = false
        override suspend fun requestShell() = false
        override suspend fun requestExec(command: String) = false
        override suspend fun requestSubsystem(name: String) = false
        override suspend fun write(data: ByteArray) = Unit
        override suspend fun readExtended(): Pair<Int, ByteArray>? = null
        override suspend fun sendEof() = Unit
        override fun close() = Unit
    }
}
