package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.Vault
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.leaves
import com.bekti.bektty.tmux.ControlFraming
import com.bekti.bektty.tmux.TmuxClient
import com.bekti.bektty.tmux.TmuxWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.SshClient

/**
 * A tmux session in control mode: tmux windows are tabs and tmux panes are panes. Work keeps
 * running on the server when the connection drops, and reconnecting attaches to it again.
 */
internal class TmuxWorkspace(
    host: Host,
    vault: Vault,
    scope: CoroutineScope,
    network: Flow<Unit>,
    onEnd: (Workspace) -> Unit
) : Workspace(host, vault, scope, network, onEnd) {
    override val keepsRunning = true

    private var client: SshClient? = null
    private var link: Link? = null
    private var reader: Job? = null
    private var tmux: TmuxClient? = null

    override suspend fun open() {
        close()
        val command = "tmux -CC new-session -A -s ${shellQuote(host.tmuxSession)}"
        val stream = if (host.eternalTerminal) {
            EternalStream.open(connector, host.address, host.eternalTerminalPort, command, columns, rows)
        } else {
            SshStream.open(connector.connect().also { client = it }, columns, rows, command)
        }
        val link = Link(stream, scope)
        val tmux = TmuxClient(scope, link::send, ::show)
        tmux.resize(columns, rows)
        // What the shell prints before tmux starts, to explain a failure such as "tmux: not found".
        val shell = StringBuilder()
        var attached = false
        val framing = ControlFraming(
            shell = { if (!attached && shell.length < MAX_SHELL_CHARS) shell.append(it.decodeToString()) },
            enter = { attached = true },
            line = tmux::accept,
            leave = {}
        )
        this.link = link
        this.tmux = tmux
        reader = scope.launch {
            try {
                while (true) framing.receive(link.read() ?: break)
                if (attached) {
                    end()
                } else {
                    dropped(ConnectFailure(Reason.Tmux, shell.lines().lastOrNull { it.isNotBlank() }?.trim()))
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                dropped(ConnectFailure.from(error))
            }
        }
    }

    /** Shows tmux's windows as tabs, keeping each tab's identity, and selects new windows. */
    private fun show(windows: List<TmuxWindow>) {
        val tmux = tmux ?: return
        val existing = tabs.associateBy { it.id }
        val next = windows.map { window ->
            (existing[window.id] ?: Tab(window.id)).apply {
                name = window.name
                tree = window.tree
                panes = window.tree.leaves().mapNotNull { tmux.panes[it.id] }.associateBy { it.id }
                panes.values.forEach(::alertsFrom)
                focusedId = window.activePane
            }
        }
        tabs.clear()
        tabs.addAll(next)
        val added = windows.firstOrNull { it.active && it.id !in existing }
        val current = selected?.takeIf { it in next }
        selected = next.firstOrNull { it.id == added?.id }
            ?: current
            ?: next.firstOrNull { tab -> windows.any { it.id == tab.id && it.active } }
            ?: next.firstOrNull()
    }

    override fun layout() {
        tmux?.resize(columns, rows)
    }

    override fun newTab() {
        tmux?.newWindow()
    }

    override fun closeTab(tab: Tab) {
        tmux?.killWindow(tab.id)
    }

    override fun split(horizontal: Boolean) {
        val pane = selected?.focusedId ?: return
        tmux?.split(pane, horizontal)
    }

    override fun closePane() {
        val pane = selected?.focusedId ?: return
        tmux?.killPane(pane)
    }

    override fun focus(tab: Tab, paneId: String) {
        if (paneId !in tab.panes || paneId == tab.focusedId) return
        tab.focusedId = paneId
        tmux?.selectPane(paneId)
    }

    override fun resizeSplit(tab: Tab, group: SplitTree.Group, index: Int, size: Int) {
        tmux?.resize(group, index, size)
    }

    override fun select(tab: Tab) {
        super.select(tab)
        tmux?.selectWindow(tab.id)
    }

    /** Detaches, leaving the session running. Ends without waiting if tmux doesn't answer. */
    override fun disconnect() {
        val tmux = tmux
        if (tmux == null || status != Status.Connected) {
            end()
            return
        }
        tmux.detach()
        scope.launch {
            delay(DETACH_TIMEOUT_MS)
            end()
        }
    }

    override suspend fun close() = withContext(NonCancellable) {
        reader?.cancel()
        reader = null
        tmux = null
        link?.close()
        link = null
        disconnect(client)
        client = null
    }

    private companion object {
        const val MAX_SHELL_CHARS = 4_096
        const val DETACH_TIMEOUT_MS = 3_000L
    }
}
