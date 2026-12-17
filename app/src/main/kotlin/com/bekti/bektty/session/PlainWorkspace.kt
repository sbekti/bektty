package com.bekti.bektty.session

import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.data.Settings
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.LocalLayout
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.leaves
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.PingResult
import org.connectbot.sshlib.SshClient

/**
 * Shells without tmux. Each pane is its own shell: a channel on one shared SSH connection,
 * or its own Eternal Terminal session, which resumes after a drop or an app restart.
 * Tabs and splits are kept on this device.
 */
internal class PlainWorkspace(
    host: Host,
    vault: SessionStore,
    scope: CoroutineScope,
    network: StateFlow<Network?>,
    settings: () -> Settings,
    saved: SavedWorkspace?,
    onEnd: (Workspace) -> Unit
) : Workspace(host, vault, scope, network, settings, onEnd) {
    override val keepsRunning = false

    private var client: SshClient? = null
    private val clientLock = Mutex()
    private val links = mutableMapOf<String, Link>()
    private val attaching = mutableMapOf<String, Job>()
    private val readers = mutableMapOf<String, Job>()
    private val layouts = mutableMapOf<String, LocalLayout>()

    // Each pane's Eternal Terminal session, which its shell resumes from.
    private val eternal = mutableMapOf<String, EternalSession>()

    // Saved Eternal Terminal session ids by pane, to resume after the app restarts. Each stays saved until
    // its pane resumes or closes, so a restart while others are still connecting doesn't lose them.
    private val restoring = saved?.eternal.orEmpty().toMutableMap()

    // Panes whose connection dropped. Their new shell starts on a fresh line below the old screen.
    private val droppedPanes = mutableSetOf<String>()

    // While true, the panes' readers wait before reading on. SSH sends no more than a channel window
    // that no one reads, so the server stops sending, and a program that keeps printing waits.
    private val holding = MutableStateFlow(false)
    private var nextId = 0

    init {
        // Only Eternal Terminal shells outlive the app, so only their tabs come back.
        val restored = saved?.tabs.orEmpty().takeIf { host.eternalTerminal }.orEmpty()
        nextId =
            restored.flatMap { it.panes() }.maxOfOrNull { it.removePrefix(PREFIX).toIntOrNull() ?: 0 }?.plus(1) ?: 0
        restored.forEach(::addTab)
        tabs.firstOrNull()?.let(::select)
    }

    override suspend fun open() {
        if (tabs.isEmpty()) select(addTab(LocalLayout.Pane(id())))
        // Every pane without a stream: all of them the first time, the dropped ones after that.
        for (tab in tabs.toList()) {
            for (pane in tab.panes.values) {
                attaching[pane.id]?.join()
                if (pane.id !in links && !pane.terminal.closed) attach(pane)
            }
        }
        // An earlier pane may have dropped while a later one was opening.
        if (tabs.any { tab -> tab.panes.keys.any { it !in links && it !in attaching } }) {
            throw ConnectFailure(ConnectFailure.Reason.Lost)
        }
    }

    private fun addTab(layout: LocalLayout): Tab {
        val tab = Tab(id())
        layouts[tab.id] = layout
        tabs += tab
        place(tab, focus = layout.firstPane())
        return tab
    }

    /**
     * Lays out [tab] in the terminal area, making panes for new ids and resizing the others. A zoomed
     * tab shows only [focus] in the whole area. The hidden panes keep their sizes, as in tmux.
     */
    private fun place(tab: Tab, focus: String = tab.focusedId) {
        val area = CellRect(columns, rows, 0, 0)
        val full = layouts.getValue(tab.id).place(area)
        val tree = if (tab.zoomed) SplitTree.Leaf(area, focus) else full
        val leaves = full.leaves().associateBy { it.id } + tree.leaves().associateBy { it.id }
        val panes = leaves.values.associate { leaf ->
            val pane = tab.panes[leaf.id] ?: TerminalPane(leaf.id, leaf.rect.columns, leaf.rect.rows) { bytes ->
                // Typing before the pane's shell is ready can't go anywhere, and the screen says so.
                send(links[leaf.id], bytes)
            }.also(::adopt)
            pane.resize(leaf.rect.columns, leaf.rect.rows)
            leaf.id to pane
        }
        (tab.panes - panes.keys).values.forEach(TerminalPane::close)
        tab.tree = tree
        tab.panes = panes
        tab.focusedId = focus
    }

    private suspend fun attach(pane: TerminalPane) {
        val columns = pane.terminal.columns
        val rows = pane.terminal.rows
        val owner = if (host.eternalTerminal) null else sshClient()
        val stream = if (owner == null) {
            val resume = eternal[pane.id] ?: savedSession(pane.id)
            EternalStream.open(
                connector,
                host.eternalTerminalPort,
                null,
                columns,
                rows,
                eternalTimeoutMinutes,
                resume,
                log
            )
        } else {
            SshStream.open(owner, columns, rows, null)
        }
        // The pane may have closed, or another attach have finished first, while the stream opened.
        if (!currentCoroutineContext().isActive || ended || pane.terminal.closed || pane.id in links) {
            stream.close()
            if (stream is EternalStream && !stream.resumed) {
                EternalStream.kill(connector, host.eternalTerminalPort, stream.session)
            }
            currentCoroutineContext().ensureActive()
            return
        }
        if (stream is EternalStream) {
            eternal[pane.id] = stream.session
            restoring -= pane.id
            save()
        }
        val link = link(stream) { failed, _ ->
            // A live SSH session may still be running a program. Never replace it on a write error alone.
            val connected = owner != null && client === owner && answersProbe()
            if (links[pane.id] !== failed) return@link false
            if (connected && client === owner && stream is SshStream && stream.isOpen) return@link true
            if (!connected && owner != null && client === owner) reset()
            if (links[pane.id] === failed) {
                lost(pane.id, ConnectFailure(ConnectFailure.Reason.Lost, "Terminal write failed"))
            }
            false
        }
        links[pane.id] = link
        if (droppedPanes.remove(pane.id)) pane.receive("\r\n".toByteArray())
        pane.onResize = link::resize
        // The view may have resized the pane while the stream opened.
        if (pane.terminal.columns != columns || pane.terminal.rows != rows) {
            link.resize(pane.terminal.columns, pane.terminal.rows)
        }
        readers[pane.id] = scope.launch {
            try {
                while (true) {
                    if (holding.value) holding.first { !it }
                    val bytes = stream.read() ?: break
                    ensureActive()
                    pane.receive(bytes)
                }
                ensureActive()
                exited(pane.id)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                if (links[pane.id] === link) lost(pane.id, ConnectFailure.from(error), byReader = true)
            }
        }
    }

    private suspend fun lost(paneId: String, failure: ConnectFailure, byReader: Boolean = false) {
        droppedPanes += paneId
        detach(paneId, byReader)
        dropped(failure)
    }

    private suspend fun savedSession(paneId: String): EternalSession? {
        val id = restoring[paneId] ?: return null
        return vault.eternalPasskey(id)?.let { EternalSession(id, it) }
    }

    // One connection for every pane, even when several open at once.
    private suspend fun sshClient(): SshClient = clientLock.withLock {
        client?.takeIf { it.isAuthenticated }?.let { return it }
        reset()
        connector.connect().also { client = it }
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
        eternal -= paneId
        val tab = tabs.firstOrNull { paneId in it.panes } ?: return
        removePane(tab, paneId)
    }

    /** Closes pane [paneId] and stops its shell, which an Eternal Terminal session would otherwise keep. */
    private suspend fun stop(paneId: String) {
        attaching[paneId]?.cancel()
        detach(paneId)
        eternal.remove(paneId)?.let { EternalStream.kill(connector, host.eternalTerminalPort, it) }
    }

    private fun removePane(tab: Tab, paneId: String) {
        droppedPanes -= paneId
        tab.zoomed = false
        val layout = layouts.getValue(tab.id).remove(paneId)
        if (layout == null) {
            removeTab(tab)
            return
        }
        layouts[tab.id] = layout
        place(tab, focus = tab.focusedId.takeIf { it != paneId } ?: layout.firstPane())
        save()
    }

    private fun removeTab(tab: Tab) {
        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        layouts.remove(tab.id)
        tab.panes.values.forEach(TerminalPane::close)
        if (tabs.isEmpty()) {
            end()
        } else {
            if (selected == tab) select(tabs[index.coerceAtMost(tabs.lastIndex)])
            save()
        }
    }

    override fun layout() = tabs.forEach { place(it) }

    override fun newTab() {
        val tab = addTab(LocalLayout.Pane(id()))
        select(tab)
        attachLater(tab.focusedId)
    }

    override fun split(horizontal: Boolean) {
        val tab = selected ?: return
        tab.zoomed = false
        val paneId = id()
        layouts[tab.id] = layouts.getValue(tab.id).split(tab.focusedId, paneId, horizontal)
        place(tab, focus = paneId)
        attachLater(paneId)
    }

    private fun attachLater(paneId: String) {
        if (ended || status == Status.Asleep) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val pane = tabs.firstNotNullOfOrNull { it.panes[paneId] } ?: return@launch
                attach(pane)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                dropped(ConnectFailure.from(error))
            } finally {
                attaching.remove(paneId)
            }
        }
        attaching[paneId] = job
        job.start()
    }

    override fun closeTab(tab: Tab) {
        scope.launch {
            tab.panes.keys.forEach { stop(it) }
            removeTab(tab)
        }
    }

    override fun closePane(tab: Tab, paneId: String) {
        if (tab !in tabs || paneId !in tab.panes) return
        scope.launch {
            stop(paneId)
            removePane(tab, paneId)
        }
    }

    override fun zoom() {
        val tab = selected ?: return
        if (!tab.zoomed && tab.panes.size < 2) return
        tab.zoomed = !tab.zoomed
        place(tab)
    }

    override fun swapPane(next: Boolean) {
        val tab = selected ?: return
        val other = layouts.getValue(tab.id).cycle(tab.focusedId, next) ?: return
        swapPanes(tab, tab.focusedId, other)
    }

    override fun movePane(tab: Tab, paneId: String, target: String, side: Direction) =
        changeLayout(tab) { it.move(paneId, target, side) }

    override fun swapPanes(tab: Tab, paneId: String, other: String) = changeLayout(tab) { it.swap(paneId, other) }

    private fun changeLayout(tab: Tab, change: (LocalLayout) -> LocalLayout) {
        tab.zoomed = false
        layouts[tab.id] = change(layouts.getValue(tab.id))
        place(tab)
        save()
    }

    override fun focus(tab: Tab, paneId: String) {
        if (paneId in tab.panes) tab.focusedId = paneId
    }

    override fun resizeSplit(tab: Tab, group: SplitTree.Group, index: Int, size: Int) =
        changeLayout(tab) { it.resize(CellRect(columns, rows, 0, 0), group.rect, size) }

    override fun snapshot(): Pair<SavedWorkspace, Map<String, String>>? {
        if (!host.eternalTerminal) return null
        val panes = layouts.values.flatMap { it.panes() }.toSet()
        val saved = SavedWorkspace(
            hostId = host.id,
            tabs = tabs.mapNotNull { layouts[it.id] },
            eternal = restoring.filterKeys { it in panes } + eternal.mapValues { it.value.id }
        )
        return saved to eternal.values.associate { it.id to it.passkey }
    }

    // Eternal Terminal checks its own connection and reconnects by itself.
    override suspend fun probe(): Boolean {
        if (host.eternalTerminal) return true
        val client = client ?: return true
        return when (withContext(Dispatchers.IO) { client.ping() }) {
            is PingResult.Success -> true
            PingResult.NotSupported -> client.isAuthenticated
            PingResult.NotAuthenticated, is PingResult.Failure -> false
        }
    }

    // Closing the connection ends each pane's stream, which then reconnects as after any drop.
    override suspend fun reset() {
        val previous = client
        client = null
        connector.disconnect(previous)
    }

    override suspend fun stopRemote() {
        eternal.values.toList().forEach { EternalStream.kill(connector, host.eternalTerminalPort, it) }
        eternal.clear()
    }

    // An Eternal Terminal session keeps running on the server and resumes. A shell ends with its connection.
    override fun quietChanged() {
        if (host.eternalTerminal) {
            if (quiet) sleep()
        } else {
            holding.value = quiet
        }
    }

    override suspend fun close() = withContext(NonCancellable) {
        val pending = attaching.values.toList()
        pending.forEach { it.cancel() }
        pending.joinAll()
        // Shells end with the connection, so each pane gets a new one, below the old one's screen.
        if (!host.eternalTerminal) droppedPanes += links.keys
        links.keys.toList().forEach { detach(it) }
        reset()
    }

    private fun id() = "$PREFIX${nextId++}"

    private companion object {
        const val PREFIX = "p"
    }
}
