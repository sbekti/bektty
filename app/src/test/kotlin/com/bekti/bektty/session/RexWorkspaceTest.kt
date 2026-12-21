package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.Settings
import com.bekti.bektty.rex.RexOutput
import com.bekti.bektty.rex.RexSocket
import com.bekti.bektty.rex.RexStream
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A Rex workspace against [FakeRex], on one thread as on the main thread. */
class RexWorkspaceTest {
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val server = CoroutineScope(main + SupervisorJob())
    private val rex = FakeRex(server)
    private val host = Host(name = "test", address = "rex.test", multiplexer = Host.Multiplexer.Rex)
    private var ended = 0

    @After fun close() {
        server.cancel()
        main.close()
    }

    private fun workspace(saved: SavedWorkspace) = RexWorkspace(
        host,
        MemoryStore(host),
        CoroutineScope(main + SupervisorJob()),
        MutableStateFlow(null),
        { Settings() },
        saved,
        version = "test",
        onEnd = { ended++ },
        dial = { _, _ -> rex.transport() }
    )

    private fun test(body: suspend () -> Unit) = runBlocking(main) { withTimeout(TIMEOUT_MS) { body() } }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(POLL_MS)
    }

    @Test fun refusesWhatIsTypedWhileDisconnectedAndSendsOnlyNewInputAfter() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        workspace.start()
        until { workspace.status == Status.Connected && workspace.tabs.isNotEmpty() }
        val pane = workspace.tabs.single().panes.getValue("b1")
        // A command goes out on the first connection, which then stops before Rex answers.
        rex.holdWrites = CompletableDeferred()
        pane.type("echo hi")
        until { "com.superlogical.terminal.write" in rex.methods }
        workspace.sleep()
        until { rex.closed == 1 }
        workspace.inputIssue = null
        // An Enter while disconnected would run the command if it reached the next connection.
        pane.type("\r")
        assertEquals(InputIssue.Disconnected, workspace.inputIssue)
        rex.holdWrites = null
        workspace.wake()
        until { workspace.status == Status.Connected && rex.connections == 2 }
        pane.type("pwd")
        until { rex.written.isNotEmpty() }
        assertEquals(listOf(2 to "pwd"), rex.written)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun readsTheFolderAProgramReportsEvenWhenItIsNotEscaped() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        workspace.start()
        until { workspace.status == Status.Connected && workspace.tabs.isNotEmpty() }
        val folders = listOf("/srv/a b", "file://host/srv/a%20b", "file://host/srv/a b").map {
            rex.pwd = it
            workspace.directory()
        }
        assertEquals(List(3) { "/srv/a b" }, folders)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun aRefusedWriteKeepsTheConnectionAndTakesTheNextKeys() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        workspace.start()
        until { workspace.status == Status.Connected }
        val pane = workspace.tabs.single().panes.getValue("b1")
        rex.rejectNextWrite = true
        pane.type("first")
        until { workspace.inputIssue == InputIssue.Uncertain }
        pane.type("second")
        until { rex.written.isNotEmpty() }
        assertEquals(listOf(1 to "second"), rex.written)
        assertEquals(1, rex.connections)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun aWriteThatLosesTheConnectionReconnectsAndSendsOnlyNewInput() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        workspace.start()
        until { workspace.status == Status.Connected }
        val pane = workspace.tabs.single().panes.getValue("b1")
        rex.dropOnNextWrite = true
        pane.type("first")
        until { workspace.status == Status.Connected && rex.connections == 2 }
        assertEquals(InputIssue.Uncertain, workspace.inputIssue)
        pane.type("second")
        until { rex.written.isNotEmpty() }
        assertEquals(listOf(2 to "second"), rex.written)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun interruptedSnapshotCannotCommitOrInvalidateTheNextStream() = test {
        val stream = RexStream()
        val transport = rex.transport()
        suspend fun open() = stream.open(
            connect = { RexSocket.open(transport.pipe(), "/api/data", RexStream.PROTOCOL, server) },
            ticket = { "AAAAAAAAAAAAAAAAAAAAAA" }
        )
        assertFalse(open())
        val decoding = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val reader = server.launch {
            while (!decoding.isCompleted) {
                val more = stream.read { outputs ->
                    if (outputs.any { it is RexOutput.Snapshot }) {
                        decoding.complete(Unit)
                        withContext(NonCancellable) { finish.await() }
                    }
                }
                check(more)
            }
        }
        decoding.await()
        reader.cancel()
        assertFalse(open())
        finish.complete(Unit)
        reader.join()
        open()
        assertEquals(listOf(false, false, true), rex.resumes)
        stream.drop()
        transport.close()
    }

    @Test fun sleepDuringAttachReleasesTheUnpublishedConnectionBeforeWaking() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        rex.holdAttach = CompletableDeferred()
        workspace.start()
        until { "session.attach" in rex.methods }
        workspace.sleep()
        rex.holdAttach = null
        workspace.wake()
        until { workspace.status == Status.Connected && rex.connections == 2 }
        assertEquals(1, rex.closed)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun oneCancelledPipeStillClosesTheControlAndTransport() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        rex.failFirstClose = true
        workspace.start()
        until { rex.resumes.isNotEmpty() }
        workspace.sleep()
        until { rex.closed == 1 }
        assertEquals(2, rex.pipeCloses)
        workspace.disconnect()
        until { ended == 1 }
    }

    @Test fun endsOnceWithoutMakingASessionWhenTheSavedOneIsGone() = test {
        rex.sessionExists = false
        workspace(SavedWorkspace(host.id, session = "session:gone")).start()
        until { ended == 1 }
        delay(SETTLE_MS)
        assertEquals(1, ended)
        assertFalse("session.create" in rex.methods)
        assertEquals(1, rex.closed)
    }

    @Test fun endsOnceWithoutMakingASessionWhenItsSessionIsKilled() = test {
        val workspace = workspace(SavedWorkspace(host.id, session = "session:1"))
        workspace.start()
        until { workspace.status == Status.Connected }
        rex.killSession(1)
        until { ended == 1 }
        delay(SETTLE_MS)
        assertEquals(1, ended)
        assertFalse("session.create" in rex.methods)
        assertEquals(1, rex.connections)
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 10L
        const val SETTLE_MS = 200L
    }
}
