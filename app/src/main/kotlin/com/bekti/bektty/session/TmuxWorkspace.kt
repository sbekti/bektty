package com.bekti.bektty.session

import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.data.Settings
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.terminal.Alert
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.leaves
import com.bekti.bektty.tmux.ControlFraming
import com.bekti.bektty.tmux.HandOver
import com.bekti.bektty.tmux.TmuxClient
import com.bekti.bektty.tmux.TmuxWindow
import com.bekti.bektty.tmux.parseTmuxSessions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SshClient

/**
 * A tmux session in control mode: tmux windows are tabs and tmux panes are panes. Work keeps
 * running on the server when the connection drops, and reconnecting attaches to it again, even
 * after the app restarts. A host without a session name lists its sessions to choose from.
 */
internal class TmuxWorkspace(
    host: Host,
    vault: SessionStore,
    scope: CoroutineScope,
    network: StateFlow<Network?>,
    settings: () -> Settings,
    saved: SavedWorkspace?,
    onEnd: (Workspace) -> Unit
) : Workspace(host, vault, scope, network, settings, onEnd) {
    override val keepsRunning = true

    private var client: SshClient? = null
    private var link: Link? = null
    private var reader: Job? = null
    private var tmux: TmuxClient? = null
    private var framing: ControlFraming? = null
    private var watchdog: Job? = null

    // What the last client handed over, so a reconnect keeps showing the panes until they load again.
    private var handOver: HandOver? = null
    private val tmuxLog = Logger("${host.displayName} tmux")

    // The session to attach to, once known: the host's, the one chosen, or the name tmux gave a new one.
    private var session: String? = saved?.session ?: host.session.ifBlank { null }

    // The Eternal Terminal session tmux runs in, which reconnecting resumes. Saved one first, if any.
    private var eternal: EternalSession? = null
    private var restoring: String? = saved?.eternal?.get(SavedWorkspace.TMUX)

    override suspend fun open() {
        close()
        val name = session ?: choose()
        // -u: UTF-8 always, so replies keep their tab separators whatever the server's locale.
        val command = "tmux -u -CC new-session" + (name?.let { " -A -s ${shellQuote(it)}" } ?: "")
        val stream = if (host.eternalTerminal) {
            val resume = eternal ?: restoring?.let { id -> vault.eternalPasskey(id)?.let { EternalSession(id, it) } }
            EternalStream.open(
                connector,
                host.eternalTerminalPort,
                command,
                columns,
                rows,
                eternalTimeoutMinutes,
                resume,
                log
            ).also {
                eternal = it.session
                restoring = null
            }
        } else {
            SshStream.open(sshClient(), columns, rows, command)
        }
        val link = link(stream) { failed, _ ->
            if (this.link === failed) dropped(ConnectFailure(Reason.Lost, "tmux write failed"))
            false
        }
        val tmux = TmuxClient(
            scope,
            link::send,
            onFull = { reportInput(InputIssue.Full) },
            onWindows = ::show,
            onLimited = { limitedTo = it },
            onSession = { attachedTo ->
                session = attachedTo
                save()
            },
            // As a copy from a program in the focused pane, so the same settings apply.
            onCopy = { text -> selected?.focused?.copied(text) },
            log = tmuxLog,
            replacing = handOver,
            quiet = quiet,
            onBell = { window -> alert(tabs.firstOrNull { it.id == window }, Alert.Bell) }
        )
        // Until the terminal area is measured, the windows keep their size. A placeholder size would
        // shrink them for a moment, and tmux would push lines that rewrap into the panes' history.
        if (measured) tmux.resize(columns, rows)
        // A resumed Eternal Terminal session still runs the tmux client this one replaces.
        val resumed = (stream as? EternalStream)?.resumed == true
        if (resumed) tmux.resume()
        // What the shell prints before tmux starts, to explain a failure such as "tmux: not found".
        val shell = StringBuilder()
        var attached = resumed
        val framing = ControlFraming(
            shell = { if (!attached && shell.length < MAX_SHELL_CHARS) shell.append(it.decodeToString()) },
            enter = {
                attached = true
                tmuxLog.info("control mode started, ${shell.length} characters from the shell before it")
            },
            line = tmux::accept,
            leave = { tmuxLog.info("control mode ended") },
            inControlMode = resumed
        )
        this.link = link
        this.tmux = tmux
        this.framing = framing
        watchdog = scope.launch {
            while (true) {
                delay(STALL_CHECK_MS)
                // A stuck client reconnects, and the new one takes over in the same tmux session.
                tmux.checkStall()?.let {
                    tmuxLog.warn("stuck, reconnecting: ${controlMode()}, $it")
                    dropped(ConnectFailure(Reason.Lost, "tmux stopped answering"))
                }
            }
        }
        reader = scope.launch {
            try {
                while (true) framing.receive(stream.read() ?: break)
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

    override fun diagnose(): String =
        super.diagnose() + ", session=$session, ${controlMode()}" + (tmux?.let { ", ${it.snapshot()}" } ?: "")

    private fun controlMode() = "control mode ${if (framing?.active == true) "on" else "off"}"

    override suspend fun probe(): Boolean {
        val tmux = tmux ?: return true
        val answer = CompletableDeferred<Unit>()
        tmux.ping { answer.complete(Unit) }
        answer.await()
        return true
    }

    override suspend fun directory(): String? {
        val tmux = tmux ?: return null
        val pane = selected?.focusedId ?: return null
        val answer = CompletableDeferred<String?>()
        tmux.paneDirectory(pane) { answer.complete(it) }
        return withTimeoutOrNull(DIRECTORY_TIMEOUT_MS) { answer.await() }
    }

    override fun takeOver() {
        tmux?.takeOver()
    }

    override fun quietChanged() {
        tmux?.quiet = quiet
    }

    /** Shows tmux's windows as tabs, keeping each tab's identity, and selects new windows. */
    private fun show(windows: List<TmuxWindow>) {
        val tmux = tmux ?: return
        val existing = tabs.associateBy { it.id }
        val next = windows.map { window ->
            (existing[window.id] ?: Tab(window.id)).apply {
                name = window.name
                tree = window.tree
                zoomed = window.zoomed
                panes = window.tree.leaves().mapNotNull { tmux.panes[it.id] }.associateBy { it.id }
                panes.values.forEach(::adopt)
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

    /** Asks which of the host's tmux sessions to attach to. Returns null for a new session. */
    private suspend fun choose(): String? {
        val sessions = withContext(Dispatchers.IO) {
            val client = sshClient()
            parseTmuxSessions(client.exec("tmux list-sessions -F '$SESSION_FORMAT'").orEmpty())
        }
        // With ET, the listing connection isn't needed again.
        if (host.eternalTerminal) closeSshClient()
        if (sessions.isEmpty()) return null
        val answer = ask(Prompt.ChooseSession(host.displayName, sessions)) ?: throw ConnectFailure(Reason.Canceled)
        return answer.ifEmpty { null }
    }

    private suspend fun sshClient(): SshClient = client ?: connector.connect().also { client = it }

    private suspend fun closeSshClient() {
        connector.disconnect(client)
        client = null
    }

    override fun snapshot(): Pair<SavedWorkspace, Map<String, String>> {
        val eternal = eternal
        val saved = SavedWorkspace(
            hostId = host.id,
            session = session,
            eternal = eternal?.let { mapOf(SavedWorkspace.TMUX to it.id) }.orEmpty()
        )
        return saved to eternal?.let { mapOf(it.id to it.passkey) }.orEmpty()
    }

    // The Eternal Terminal session ends with the tmux client in it, but not when the connection is down.
    override suspend fun stopRemote() {
        eternal?.let { EternalStream.kill(connector, host.eternalTerminalPort, it) }
        eternal = null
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

    override fun closePane(tab: Tab, paneId: String) {
        if (tabs.any { paneId in it.panes }) tmux?.killPane(paneId)
    }

    override fun zoom() {
        val pane = selected?.focusedId ?: return
        tmux?.zoom(pane)
    }

    override fun swapPane(next: Boolean) {
        val pane = selected?.focusedId ?: return
        tmux?.swapPane(pane, next)
    }

    override fun movePane(tab: Tab, paneId: String, target: String, side: Direction) {
        tmux?.movePane(paneId, target, side)
    }

    override fun swapPanes(tab: Tab, paneId: String, other: String) {
        tmux?.swapPanes(paneId, other)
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

    // tmux reports the new name and order, which the tabs then show.
    override fun rename(tab: Tab, name: String) {
        tmux?.renameWindow(tab.id, name.trim())
    }

    // The tabs take the new order at once. tmux then moves the window past each tab in between.
    override fun move(tab: Tab, index: Int) {
        val from = tabs.indexOf(tab)
        if (from < 0 || index !in tabs.indices || index == from) return
        val passed = if (index > from) tabs.subList(from + 1, index + 1) else tabs.subList(index, from).asReversed()
        val others = passed.map { it.id }
        super.move(tab, index)
        tmux?.moveWindow(tab.id, others)
    }

    /** Detaches, leaving the session running. Ends without waiting if tmux doesn't answer. */
    override fun disconnect() {
        val tmux = tmux
        if (tmux == null || status != Status.Connected) {
            end(stopRemote = true)
            return
        }
        tmux.detach()
        scope.launch {
            delay(DETACH_TIMEOUT_MS)
            end(stopRemote = true)
        }
    }

    // The panes of the tmux client, and those of the one it replaced that it hasn't taken yet.
    override fun allPanes(): Collection<TerminalPane> =
        (tmux?.panes?.values.orEmpty() + handOver?.panes?.values.orEmpty()).distinct()

    override suspend fun close() = withContext(NonCancellable) {
        reader?.cancel()
        reader = null
        watchdog?.cancel()
        watchdog = null
        tmux?.handOver()?.let { handOver = it }
        tmux = null
        framing = null
        link?.close()
        link = null
        closeSshClient()
    }

    private companion object {
        const val MAX_SHELL_CHARS = 4_096
        const val DETACH_TIMEOUT_MS = 3_000L
        const val DIRECTORY_TIMEOUT_MS = 3_000L
        const val STALL_CHECK_MS = 5_000L
        const val SESSION_FORMAT = "#{session_name}\t#{session_windows}\t#{session_attached}"
    }
}
