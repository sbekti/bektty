package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.Vault
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.LocalLayout
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.leaves
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SshClient

/**
 * Shells without tmux. Each pane is its own shell: a channel on one shared SSH connection,
 * or its own Eternal Terminal session. Tabs and splits are kept on this device.
 */
internal class PlainWorkspace(
    host: Host,
    vault: Vault,
    scope: CoroutineScope,
    network: Flow<Unit>,
    onEnd: (Workspace) -> Unit
) : Workspace(host, vault, scope, network, onEnd) {
    override val keepsRunning = false

    private var client: SshClient? = null
    private val clientLock = Mutex()
    private val links = mutableMapOf<String, Link>()
    private val readers = mutableMapOf<String, Job>()
    private val layouts = mutableMapOf<String, LocalLayout>()

    // Panes whose connection dropped. Their new shell starts on a fresh line below the old screen.
    private val droppedPanes = mutableSetOf<String>()
    private var nextId = 0

    override suspend fun open() {
        if (tabs.isEmpty()) select(addTab())
        // Every pane without a stream: all of them the first time, the dropped ones after that.
        for (tab in tabs.toList()) {
            for (pane in tab.panes.values) if (pane.id !in links) attach(pane)
        }
    }

    private fun addTab(): Tab {
        val paneId = id()
        val tab = Tab(id())
        layouts[tab.id] = LocalLayout.Pane(paneId)
        tabs += tab
        place(tab, focus = paneId)
        return tab
    }

    /** Lays out [tab] in the terminal area, making panes for new ids and resizing the others. */
    private fun place(tab: Tab, focus: String = tab.focusedId) {
        val tree = layouts.getValue(tab.id).place(CellRect(columns, rows, 0, 0))
        val panes = tree.leaves().associate { leaf ->
            val pane = tab.panes[leaf.id] ?: TerminalPane(leaf.id, leaf.rect.columns, leaf.rect.rows) { bytes ->
                links[leaf.id]?.send(bytes)
            }.also(::alertsFrom)
            pane.resize(leaf.rect.columns, leaf.rect.rows)
            leaf.id to pane
        }
        tab.tree = tree
        tab.panes = panes
        tab.focusedId = focus
    }

    private suspend fun attach(pane: TerminalPane) {
        val columns = pane.emulator.mColumns
        val rows = pane.emulator.mRows
        val stream = if (host.eternalTerminal) {
            EternalStream.open(connector, host.address, host.eternalTerminalPort, null, columns, rows)
        } else {
            SshStream.open(sshClient(), columns, rows, null)
        }
        val link = Link(stream, scope)
        links[pane.id] = link
        if (droppedPanes.remove(pane.id)) pane.receive("\r\n".toByteArray())
        pane.onResize = link::resize
        readers[pane.id] = scope.launch {
            try {
                while (true) pane.receive(link.read() ?: break)
                exited(pane.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                detach(pane.id, byReader = true)
                droppedPanes += pane.id
                if (!host.eternalTerminal) client = null
                dropped(ConnectFailure.from(error))
            }
        }
    }

    // One connection for every pane, even when several open at once.
    private suspend fun sshClient(): SshClient = clientLock.withLock {
        client ?: connector.connect().also { client = it }
    }

    /** Closes pane [paneId]'s stream. Its own reader passes [byReader] so it isn't canceled midway. */
    private suspend fun detach(paneId: String, byReader: Boolean = false) {
        val reader = readers.remove(paneId)
        if (!byReader) reader?.cancel()
        links.remove(paneId)?.close()
    }

    /** The shell in pane [paneId] ended: close the pane, its tab when empty, and the workspace when nothing is left. */
    private suspend fun exited(paneId: String) {
        detach(paneId, byReader = true)
        val tab = tabs.firstOrNull { paneId in it.panes } ?: return
        removePane(tab, paneId)
    }

    private fun removePane(tab: Tab, paneId: String) {
        droppedPanes -= paneId
        val layout = layouts.getValue(tab.id).remove(paneId)
        if (layout == null) {
            removeTab(tab)
            return
        }
        layouts[tab.id] = layout
        place(tab, focus = tab.focusedId.takeIf { it != paneId } ?: layout.firstPane())
    }

    private fun removeTab(tab: Tab) {
        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        layouts.remove(tab.id)
        if (tabs.isEmpty()) {
            end()
        } else if (selected == tab) {
            select(tabs[index.coerceAtMost(tabs.lastIndex)])
        }
    }

    override fun layout() = tabs.forEach { place(it) }

    override fun newTab() {
        val tab = addTab()
        select(tab)
        attachLater(tab.focusedId)
    }

    override fun split(horizontal: Boolean) {
        val tab = selected ?: return
        val paneId = id()
        layouts[tab.id] = layouts.getValue(tab.id).split(tab.focusedId, paneId, horizontal)
        place(tab, focus = paneId)
        attachLater(paneId)
    }

    private fun attachLater(paneId: String) {
        scope.launch {
            val pane = tabs.firstNotNullOfOrNull { it.panes[paneId] } ?: return@launch
            try {
                attach(pane)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                dropped(ConnectFailure.from(error))
            }
        }
    }

    override fun closeTab(tab: Tab) {
        scope.launch {
            tab.panes.keys.forEach { detach(it) }
            removeTab(tab)
        }
    }

    override fun closePane() {
        val tab = selected ?: return
        val paneId = tab.focusedId
        scope.launch {
            detach(paneId)
            removePane(tab, paneId)
        }
    }

    override fun focus(tab: Tab, paneId: String) {
        if (paneId in tab.panes) tab.focusedId = paneId
    }

    override fun resizeSplit(tab: Tab, group: SplitTree.Group, index: Int, size: Int) {
        val area = CellRect(columns, rows, 0, 0)
        layouts[tab.id] = layouts.getValue(tab.id).resize(area, group.rect, size)
        place(tab)
    }

    override suspend fun close() = withContext(NonCancellable) {
        links.keys.toList().forEach { detach(it) }
        disconnect(client)
        client = null
    }

    private fun id() = "p${nextId++}"
}
