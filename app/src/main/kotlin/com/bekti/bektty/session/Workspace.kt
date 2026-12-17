package com.bekti.bektty.session

import android.net.Network
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.PortForward
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.data.Settings
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.terminal.Alert
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import java.io.ByteArrayOutputStream
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** A tab: terminal panes laid out in a grid of character cells. */
class Tab internal constructor(val id: String) {
    var tree: SplitTree by mutableStateOf(SplitTree.Leaf(CellRect(1, 1, 0, 0), ""))
        internal set
    var panes: Map<String, TerminalPane> by mutableStateOf(emptyMap())
        internal set
    var focusedId by mutableStateOf("")
        internal set

    /** The focused pane fills the tab and hides the others, as tmux's zoom does. */
    var zoomed by mutableStateOf(false)
        internal set

    /** The tmux window name, or a name the user gave. Otherwise tabs take the title of their focused pane. */
    var name: String? by mutableStateOf(null)
        internal set

    /** What happened in this tab while it was in the background, until it is selected. */
    var activity by mutableStateOf(Activity.None)
        internal set

    val focused: TerminalPane? get() = panes[focusedId]

    /** Whether a pane can move elsewhere in this tab: another pane is there, and no zoom hides it. */
    val canMovePanes: Boolean get() = !zoomed && panes.size > 1
    val title: String? get() = name ?: focused?.title
}

enum class Activity {
    None,

    /** A program printed. */
    Output,

    /** A program rang the bell or sent a notification, as coding agents do when they need you. */
    Attention
}

sealed interface Status {
    data object Connecting : Status

    data object Connected : Status

    /** The connection dropped and BekTTY is trying again. */
    data object Reconnecting : Status

    /** Disconnected to save battery while the device is locked. Reconnects once it is unlocked. */
    data object Asleep : Status

    data class Failed(val failure: ConnectFailure) : Status
}

/**
 * Everything open on one host: its tabs and panes, and the connection behind them.
 * Lives in [Sessions], so it outlives the terminal screen. Runs on the main thread.
 */
abstract class Workspace internal constructor(
    val host: Host,
    protected val vault: SessionStore,
    protected val scope: CoroutineScope,
    private val network: StateFlow<Network?>,
    private val settings: () -> Settings,
    private val onEnd: (Workspace) -> Unit
) : Asker {
    var status: Status by mutableStateOf(Status.Connecting)
        private set
    var prompt: Prompt<*>? by mutableStateOf(null)
        private set

    /** True once the terminals have opened. Before that, the screen shows progress or why it failed. */
    var started by mutableStateOf(false)
        private set
    val tabs = mutableStateListOf<Tab>()
    var selected: Tab? by mutableStateOf(null)
        protected set

    /** Called when a program in a pane wants attention, with the pane's tab if it has one. */
    internal var onAlert: ((Workspace, Tab?, Alert) -> Unit)? = null

    /** True when typing didn't reach the server. The screen sets it back once it has said so. */
    var inputLost by mutableStateOf(false)

    /** Input for a terminal over one connection, which reports typing that may not have reached the server. */
    internal fun link(stream: TerminalInput) = Link(stream, scope, onLost = ::lostInput)

    /** Sends what was typed over [link], or reports it lost when there is no connection to send it over. */
    internal fun send(link: Link?, bytes: ByteArray) = link?.send(bytes) ?: lostInput()

    private fun lostInput() {
        inputLost = true
    }

    /** The columns and rows another tmux client holds the window to, while smaller than this screen. */
    var limitedTo: Pair<Int, Int>? by mutableStateOf(null)
        protected set

    /**
     * Forwards [port] at [target], as the server reaches it, to this device, now and on every connect,
     * and returns the port here.
     */
    suspend fun forward(port: Int, target: String = LOOPBACK, program: String? = null): Int {
        val local = tools.forward(port, target, program)
        vault.updatePortForwards(host.id) { saved ->
            val known = saved.any { it.port == port && sameHost(it.target, target) }
            if (known) saved else saved + PortForward(port, target)
        }
        return local
    }

    /** Stops [forward], and stops forwarding it on connect. */
    suspend fun stopForwarding(forward: Forward) {
        tools.stopForwarding(forward)
        val stopped = PortForward(forward.port, forward.target)
        vault.updatePortForwards(host.id) { saved -> saved - stopped }
    }

    private suspend fun forwardSavedPorts() {
        vault.host(host.id)?.portForwards.orEmpty().forEach { tools.remember(it.port, it.target) }
        tools.restoreForwards()
    }

    /** Detaches tmux's other clients, so the window takes this screen's size. */
    open fun takeOver() = Unit

    /** True when work keeps running on the server after disconnecting, as tmux does. */
    abstract val keepsRunning: Boolean

    internal val connector = Connector(host, vault, this)

    /** Writes this workspace's events to the diagnostics log. */
    protected val log = Logger(host.displayName)

    /** The connection's state, for the diagnostics log. Holds no terminal content. */
    open fun diagnose(): String = "status=$status, tabs=${tabs.size}"

    private var checking: Job? = null

    /**
     * Checks that the connection still answers, as after the device moves to another network, and
     * reconnects if it doesn't answer within [PROBE_TIMEOUT_MS]. A dead TCP connection would otherwise
     * go unnoticed for minutes.
     */
    internal fun checkConnection() {
        if (status != Status.Connected || checking?.isActive == true) return
        checking = scope.launch {
            val started = TimeSource.Monotonic.markNow()
            val answered = withTimeoutOrNull(PROBE_TIMEOUT_MS) { probe() } ?: false
            if (answered) {
                log.info("connection check answered in ${started.elapsedNow().inWholeMilliseconds} ms")
            } else {
                log.warn("connection check got no answer, reconnecting")
                reset()
            }
        }
    }

    /** Asks the server for an answer. False when the connection is broken. */
    protected open suspend fun probe(): Boolean = true

    /** Gives up a connection that stopped answering, so it reconnects. */
    protected open suspend fun reset() = dropped(ConnectFailure(Reason.Lost, "No answer after a network change"))

    /** Ports and file transfers, over a connection of their own. */
    val tools = RemoteTools(connector, scope)

    /** The folder the focused pane's program is in, when the server says. */
    open suspend fun directory(): String? = null

    /** The size of the terminal area in cells, shared by all tabs. */
    protected var columns = DEFAULT_COLUMNS
        private set
    protected var rows = DEFAULT_ROWS
        private set

    /** Whether [columns] and [rows] come from the terminal area, which is measured once it is on screen. */
    protected var measured = false
        private set

    private val prompts = Mutex()
    private val saving = Mutex()
    private var connecting: Job? = null
    private var sleeping: Job? = null
    private var ended = false

    /** Opens the terminals, or reopens those whose connection dropped. Panes keep their screens. */
    protected abstract suspend fun open()

    /** Closes every stream. */
    protected abstract suspend fun close()

    /** Lays out the tabs for a new terminal area size. */
    protected abstract fun layout()

    abstract fun newTab()

    abstract fun closeTab(tab: Tab)

    abstract fun split(horizontal: Boolean)

    /** Closes pane [paneId] of [tab], if it is still there. */
    abstract fun closePane(tab: Tab, paneId: String)

    /** Zooms the focused pane of the selected tab, or ends the zoom. */
    abstract fun zoom()

    /**
     * Swaps the focused pane with the [next] pane, or the previous one, in the order tmux numbers them,
     * going round at the ends. The pane keeps the focus in its new place.
     */
    abstract fun swapPane(next: Boolean)

    /** Moves pane [paneId] of [tab] to the [side] of pane [target], which shares its space with it. */
    abstract fun movePane(tab: Tab, paneId: String, target: String, side: Direction)

    /** Swaps panes [paneId] and [other] of [tab]. Focus stays with the pane it was on. */
    abstract fun swapPanes(tab: Tab, paneId: String, other: String)

    abstract fun focus(tab: Tab, paneId: String)

    /** Makes child [index] of [group], a split in [tab], [size] cells wide or tall. */
    abstract fun resizeSplit(tab: Tab, group: SplitTree.Group, index: Int, size: Int)

    open fun select(tab: Tab) {
        selected = tab
        tab.activity = Activity.None
    }

    /** Selects the tab [step] places from the selected one, wrapping around at either end. */
    fun selectRelative(step: Int) {
        if (tabs.size < 2) return
        select(tabs[(tabs.indexOf(selected) + step).mod(tabs.size)])
    }

    /** Names [tab], or gives it back its automatic name when [name] is blank. */
    open fun rename(tab: Tab, name: String) {
        tab.name = name.trim().ifEmpty { null }
    }

    /** Moves [tab] to [index] among the tabs. */
    open fun move(tab: Tab, index: Int) {
        val from = tabs.indexOf(tab)
        if (from < 0 || index !in tabs.indices || index == from) return
        tabs.add(index, tabs.removeAt(from))
    }

    /** Ends the workspace and stops its programs. With tmux, detaches and leaves the session running. */
    open fun disconnect() = end(stopRemote = true)

    /**
     * How long the server keeps a disconnected Eternal Terminal session, in minutes, or 0 for no limit.
     * Sessions resume when the app reconnects, even after it restarts.
     */
    protected val eternalTimeoutMinutes: Int get() = settings().eternalTimeoutHours * MINUTES_PER_HOUR

    /** What to save so the workspace reopens after the app restarts, with keys by Eternal Terminal session id. */
    protected abstract fun snapshot(): Pair<SavedWorkspace, Map<String, String>>?

    /** Saves the workspace, if it can reopen after the app restarts. Saves finish in the order made. */
    protected fun save() {
        if (ended) return
        val (saved, passkeys) = snapshot() ?: return
        scope.launch { saving.withLock { vault.saveWorkspace(saved, passkeys) } }
    }

    /** Stops programs on the server that would otherwise keep running, such as Eternal Terminal shells. */
    protected open suspend fun stopRemote() = Unit

    internal fun start() = reconnect(attempts = 1)

    /** Tries again now, after a failure. */
    fun retry() = reconnect(attempts = BACKOFF_SECONDS.size)

    /**
     * True while the device is locked and output is held back to save battery. The server keeps it
     * until quiet ends, apart from the little a plain SSH channel window lets through.
     */
    internal var quiet = false
        set(on) {
            if (field == on) return
            field = on
            log.info(if (on) "holding back output while the device is locked" else "taking output again")
            quietChanged()
        }

    /** Starts or stops holding back output, as [quiet] now says. */
    protected abstract fun quietChanged()

    /** Every pane this workspace holds, shown or not, to free when it ends. */
    protected open fun allPanes(): Collection<TerminalPane> = tabs.flatMap { it.panes.values }

    /**
     * Disconnects to save battery while the device is locked, keeping the tabs, and stops connecting
     * if it is. [wake] reconnects. Without tmux or Eternal Terminal, the shells end, and new ones start
     * on reconnecting.
     */
    internal fun sleep() {
        if (ended || status == Status.Asleep || status is Status.Failed) return
        log.info("disconnecting while the device is locked")
        checking?.cancel()
        connecting?.cancel()
        status = Status.Asleep
        sleeping = scope.launch {
            close()
            tools.pause()
            connector.release()
        }
    }

    /** Reconnects a workspace that [sleep] disconnected. */
    internal fun wake() {
        if (status == Status.Asleep && !ended) reconnect(attempts = Int.MAX_VALUE)
    }

    fun resize(columns: Int, rows: Int) {
        if (columns < 1 || rows < 1 || (measured && columns == this.columns && rows == this.rows)) return
        this.columns = columns
        this.rows = rows
        measured = true
        layout()
    }

    /**
     * Follows [pane]: passes on its alerts with the tab it is in, marks that tab when it prints in the
     * background, and compresses its history once its output pauses.
     */
    protected fun adopt(pane: TerminalPane) {
        fun tab() = tabs.firstOrNull { pane.id in it.panes }
        pane.onAlert = { alert -> alert(tab(), alert) }
        pane.onOutput = {
            val tab = tab()
            if (tab != null && tab !== selected && tab.activity == Activity.None) tab.activity = Activity.Output
            compressWhenIdle(pane)
        }
    }

    // The panes waiting for their output to pause, or compressing their history.
    private val compressing = mutableMapOf<TerminalPane, Job>()

    /**
     * Compresses [pane]'s history once nothing has changed it for [COMPRESS_IDLE_MS], a short step at a
     * time so drawing and input go on between steps. History scrolled back to is restored transparently.
     */
    private fun compressWhenIdle(pane: TerminalPane) {
        if (compressing[pane]?.isActive == true) return
        compressing[pane] = scope.launch {
            var activity = pane.terminal.activity
            while (true) {
                delay(COMPRESS_IDLE_MS)
                activity = pane.terminal.activity.takeIf { it != activity } ?: break
            }
            while (pane.terminal.compress()) yield()
            compressing -= pane
        }
    }

    /** Marks [tab] as wanting attention, unless it is selected, and passes on [alert]. */
    protected fun alert(tab: Tab?, alert: Alert) {
        if (tab != null && tab !== selected) tab.activity = Activity.Attention
        onAlert?.invoke(this, tab, alert)
    }

    /** Called when a stream reports [failure]. Reconnects unless retrying can't help. */
    protected fun dropped(failure: ConnectFailure) {
        log.warn("dropped: ${failure.reason} ${failure.detail.orEmpty()}", failure.cause)
        if (ended || status == Status.Asleep || connecting?.isActive == true) return
        if (failure.reason in FINAL) {
            status = Status.Failed(failure)
            return
        }
        // A session the user had open keeps trying, as long as the device has a network to try on.
        reconnect(attempts = Int.MAX_VALUE)
    }

    private fun reconnect(attempts: Int) {
        connecting?.cancel()
        connecting = scope.launch {
            // Disconnecting for sleep closes the streams that connecting replaces.
            sleeping?.join()
            val first = !started
            var failure: ConnectFailure? = null
            for (attempt in 0 until attempts) {
                status = if (first) Status.Connecting else Status.Reconnecting
                if (attempt > 0) awaitRetry(BACKOFF_SECONDS[attempt.coerceAtMost(BACKOFF_SECONDS.lastIndex)])
                try {
                    log.info(
                        "connecting, attempt ${attempt + 1}" + (if (attempts < Int.MAX_VALUE) " of $attempts" else "") +
                            ": " +
                            (if (host.eternalTerminal) "Eternal Terminal" else "SSH") +
                            (if (host.multiplexer != Host.Multiplexer.None) ", ${host.multiplexer}" else "")
                    )
                    open()
                    // Opening can find the workspace over, as when its session ended while away.
                    if (ended) return@launch
                    started = true
                    status = Status.Connected
                    log.info("connected")
                    // Not part of connecting, so a drop while ports come back still reconnects.
                    scope.launch { if (first) forwardSavedPorts() else tools.restoreForwards() }
                    return@launch
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    failure = ConnectFailure.from(error)
                    log.warn("connect failed: ${failure.reason} ${failure.detail.orEmpty()}", failure.cause)
                    if (failure.reason == Reason.Canceled && first) {
                        end()
                        return@launch
                    }
                    if (failure.reason in FINAL) break
                }
            }
            status = Status.Failed(failure ?: ConnectFailure(Reason.Other))
        }
    }

    /** Waits [backoffSeconds], or less if the device joins a network. Without a network, waits for one. */
    private suspend fun awaitRetry(backoffSeconds: Long) {
        if (network.value == null) {
            log.info("waiting for a network")
            network.first { it != null }
        } else {
            withTimeoutOrNull(backoffSeconds.seconds) { network.drop(1).first { it != null } }
        }
    }

    /**
     * Closes everything and removes the workspace, which then won't reopen when the app restarts.
     * With [stopRemote], also stops programs that would keep running on the server.
     */
    protected fun end(stopRemote: Boolean = false) {
        if (ended) return
        ended = true
        log.info(if (stopRemote) "ended, stopping remote programs" else "ended")
        prompt?.reply(null)
        scope.launch {
            withContext(NonCancellable) {
                close()
                allPanes().forEach(TerminalPane::close)
                tools.close()
                if (stopRemote) stopRemote()
                connector.release()
                saving.withLock { vault.forgetWorkspaces(host.id) }
            }
            onEnd(this@Workspace)
            scope.cancel()
        }
    }

    override suspend fun <T> ask(prompt: Prompt<T>): T? = withContext(Dispatchers.Main.immediate) {
        prompts.withLock {
            this@Workspace.prompt = prompt
            try {
                prompt.answer.await()
            } finally {
                this@Workspace.prompt = null
            }
        }
    }

    private companion object {
        const val DEFAULT_COLUMNS = 80
        const val DEFAULT_ROWS = 24
        const val PROBE_TIMEOUT_MS = 10_000L
        const val COMPRESS_IDLE_MS = 5_000L
        const val MINUTES_PER_HOUR = 60
        val BACKOFF_SECONDS = listOf(0L, 1, 2, 4, 8, 15, 30)

        // Failures that retrying won't fix.
        val FINAL = setOf(
            Reason.HostKeyChanged,
            Reason.KeyMissing,
            Reason.SignInRejected,
            Reason.Canceled,
            Reason.Tmux,
            Reason.TmuxTooOld,
            Reason.Rex,
            Reason.TailscaleSignIn
        )
    }
}

/**
 * One connection's input to a terminal, written in order off the main thread. Writes that queue up while
 * one goes out, as behind a slow link, go out together.
 *
 * Input belongs to the connection it was typed on and is never carried over to another. After a failed
 * write the link takes nothing more, and the workspace makes a new link once it has reconnected. Input
 * that may not have arrived, whether its write failed, was cut short or never went out, is reported
 * with [onLost]. Sent later it could run where the user no longer expects, as a repeated Enter would.
 */
internal class Link(
    private val stream: TerminalInput,
    private val scope: CoroutineScope,
    private val onLost: () -> Unit,
    writeContext: CoroutineContext = Dispatchers.IO
) {
    private val writes = Channel<ByteArray>(Channel.UNLIMITED)

    // Whether a write is on its way, which closing cuts short.
    @Volatile private var writing = false

    private val writer = scope.launch(writeContext) {
        for (first in writes) {
            writing = true
            try {
                stream.write(withQueued(first))
            } catch (failure: Exception) {
                // Only this writer's own cancellation ends it quietly, never a failure that looks like one.
                currentCoroutineContext().ensureActive()
                writes.close()
                scope.launch { onLost() }
                return@launch
            } finally {
                writing = false
            }
        }
    }

    /** [first] and what queued up behind it, up to [MAX_BATCH_BYTES], as one write. */
    private fun withQueued(first: ByteArray): ByteArray {
        var next = writes.tryReceive().getOrNull() ?: return first
        val batch = ByteArrayOutputStream().apply { write(first) }
        while (true) {
            batch.write(next)
            if (batch.size() >= MAX_BATCH_BYTES) return batch.toByteArray()
            next = writes.tryReceive().getOrNull() ?: return batch.toByteArray()
        }
    }

    private var resizing: Job? = null

    fun send(bytes: ByteArray) {
        if (writes.trySend(bytes).isFailure) onLost()
    }

    fun resize(columns: Int, rows: Int) {
        resizing?.cancel()
        resizing = scope.launch {
            delay(RESIZE_DELAY_MS)
            bestEffort { stream.resize(columns, rows) }
        }
    }

    /** Stops the link, and reports input it hadn't finished sending. */
    suspend fun close() {
        writer.cancel()
        resizing?.cancel()
        val unsent = writing || writes.tryReceive().isSuccess
        writes.cancel()
        if (unsent) onLost()
        withContext(NonCancellable) { bestEffort { stream.close() } }
    }

    private companion object {
        // Window drags resize many times a second. The server needs only the last size.
        const val RESIZE_DELAY_MS = 100L

        // Enough for typing that queued behind a slow write, without holding up the next keys for long.
        const val MAX_BATCH_BYTES = 16 * 1024
    }
}
