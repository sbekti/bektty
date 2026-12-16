package com.bekti.bektty.session

import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.Settings
import com.bekti.bektty.data.Vault
import com.bekti.bektty.rex.RexControl
import com.bekti.bektty.rex.RexError
import com.bekti.bektty.rex.RexOutput
import com.bekti.bektty.rex.RexPipe
import com.bekti.bektty.rex.RexSocket
import com.bekti.bektty.rex.RexStream
import com.bekti.bektty.rex.RexView
import com.bekti.bektty.rex.RexWindow
import com.bekti.bektty.rex.parseView
import com.bekti.bektty.rex.string
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.before
import com.bekti.bektty.terminal.horizontal
import com.bekti.bektty.terminal.leaves
import com.bekti.bektty.terminal.splitRatio
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.connectbot.sshlib.SshClient

/**
 * A Rex session: Rex windows are tabs and blocks are panes. Work keeps running on the server when the
 * connection drops, and reconnecting attaches to it again, even after the app restarts. BekTTY
 * takes the panes of the tab it shows, so they take this screen's size, and gives way when another
 * client takes one. Which tab and pane it shows, and its zoom, are its own: the desk's view doesn't move.
 */
internal class RexWorkspace(
    host: Host,
    vault: Vault,
    scope: CoroutineScope,
    network: StateFlow<Network?>,
    settings: () -> Settings,
    saved: SavedWorkspace?,
    /** BekTTY's version, which Rex shows for this client. */
    private val version: String,
    onEnd: (Workspace) -> Unit
) : Workspace(host, vault, scope, network, settings, onEnd) {
    override val keepsRunning = true

    private var client: SshClient? = null

    @Volatile private var control: RexControl? = null
    private var events: Job? = null
    private var keepalive: Job? = null

    // Continues this client when connecting again within Rex's minute, with the panes it owned. Never logged.
    private var reconnectToken: String? = null

    // The session to attach to, once known: the saved one, then the one with the host's session name.
    @Volatile private var sessionId: String? = saved?.session

    // What the latest view said: its revision, the windows by id, and the client that owns each block.
    private var revision = -1L
    private var windows: Map<String, RexWindow> = emptyMap()
    private var owners: Map<String, String?> = emptyMap()

    // Every pane by id, so a block keeps its screen when it moves to another window.
    private val panes = mutableMapOf<String, TerminalPane>()

    // Each pane's terminal stream, its input, and the coroutine that shows its output. Streams outlive a
    // dropped connection, so connecting again resumes them.
    private val streams = mutableMapOf<String, RexStream>()
    private val links = mutableMapOf<String, Link>()
    private val readers = mutableMapOf<String, Job>()

    // The blocks taken since the shown tab was selected, which another client may take back, and the size
    // asked for each. Both start over with each connection.
    private val claimed = mutableSetOf<String>()
    private val requested = mutableMapOf<String, Pair<Int, Int>>()

    // The pane each tab zooms, if any.
    private val zoomed = mutableMapOf<String, String>()

    // Panes whose snapshot BekTTY couldn't read, to paint with Rex's format call once the size that follows it arrives.
    private val repainting = mutableSetOf<String>()

    override suspend fun open() {
        close()
        val control = RexControl.open(pipe(), version, reconnectToken, scope)
        this.control = control
        reconnectToken = control.welcome.reconnectToken
        if (control.welcome.resumed) {
            log.info("Rex continued this client")
        } else {
            // A new client owns nothing and has asked for no sizes, so it takes the shown tab again.
            claimed.clear()
            requested.clear()
        }
        // The view attaching returns is the truth, even at a lower revision, as after Rex restarted or for
        // another session.
        revision = -1
        show(attach(control))
        if (tabs.isEmpty()) newTab()
        events = scope.launch { follow(control) }
        keepalive = scope.launch {
            while (true) {
                delay(KEEPALIVE_MS)
                if (withTimeoutOrNull(KEEPALIVE_TIMEOUT_MS) { probe() } != true) {
                    dropped(ConnectFailure(Reason.Lost, "Rex stopped answering"))
                    return@launch
                }
            }
        }
    }

    override fun diagnose(): String = super.diagnose() + ", revision=$revision, streams=${readers.size}"

    // A connection that doesn't answer is replaced: reconnecting then resumes the terminal streams.
    override suspend fun probe(): Boolean = try {
        control?.call("server.version")
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        false
    }

    override suspend fun directory(): String? {
        val pane = selected?.focusedId ?: return null
        val reported = perform("com.superlogical.terminal.pwd") {
            put("block_id", pane)
            putJsonObject("args") {}
        }?.string("pwd") ?: return null
        // Programs report it with OSC 7, as a file URL.
        return if (reported.startsWith("file:")) URI(reported).path else reported
    }

    /** Takes the shown tab's panes back from the client that took them. */
    override fun takeOver() {
        val tab = selected ?: return
        claimed.clear()
        claim(tab)
    }

    override fun quietChanged() {
        if (quiet) sleep()
    }

    /** Ends the client, so Rex hands its panes to the other clients at once, and leaves the session running. */
    override fun disconnect() {
        scope.launch {
            stop(ending = true)
            end()
        }
    }

    override suspend fun close() = stop(ending = false)

    override fun allPanes(): Collection<TerminalPane> = panes.values

    /**
     * Stops showing the session. Ending closes the streams and the client for good. Otherwise Rex holds
     * them for a resume, as after a dropped connection, and each stream first shows what has arrived, so
     * that its resume counts every byte.
     */
    private suspend fun stop(ending: Boolean): Unit = withContext(NonCancellable) {
        // Nothing more goes to this connection, typing included, from here on.
        val control = control
        this@RexWorkspace.control = null
        events?.cancel()
        events = null
        keepalive?.cancel()
        keepalive = null
        val stopping = readers.values.toList()
        readers.clear()
        stopping.forEach { it.cancelAndJoin() }
        try {
            // One time limit for all of it, so the waits of many panes don't add up.
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                if (ending) {
                    streams.values.map { async { it.close() } }.awaitAll()
                    control?.close()
                } else {
                    val drained = streams.mapValues { (_, stream) -> async { stream.drain() } }
                    // A repaint waits for the next connection: this one is going away.
                    drained.forEach { (paneId, outputs) ->
                        panes[paneId]?.let { apply(it, outputs.await(), repaint = false) }
                    }
                }
            }
        } finally {
            // Whatever didn't close is dropped, so the SSH connection always goes.
            streams.values.forEach { it.drop() }
            control?.abandon()
            if (ending) reconnectToken = null
            connector.disconnect(client)
            client = null
        }
    }

    // Each connection to Rex is a channel of one SSH connection.
    private suspend fun pipe(): RexPipe = RexPipe.ssh(client ?: connector.connect().also { client = it }, scope)

    private fun control() = control ?: throw ConnectFailure(Reason.Lost)

    /** Attaches to the saved session, or else to the host's session, which is chosen or made if needed. */
    private suspend fun attach(control: RexControl): RexView {
        sessionId?.let { id ->
            try {
                return attachTo(control, id)
            } catch (gone: RexError) {
                if (gone.code != "session_not_found") throw gone
            }
        }
        return attachTo(control, findSession(control))
    }

    private suspend fun attachTo(control: RexControl, id: String): RexView {
        val view = control.call("session.attach", buildJsonObject { put("session_id", id) })["view"] as? JsonObject
        if (sessionId != id) {
            sessionId = id
            save()
        }
        return parseView(view ?: JsonObject(emptyMap()))
    }

    /** The session named as the host says, made if missing. Without a name, asks which, listing them. */
    private suspend fun findSession(control: RexControl): String {
        val sessions = (control.call("session.list")["sessions"] as? JsonArray).orEmpty()
            .filterIsInstance<JsonObject>()
            .mapNotNull { session ->
                session.string("session_id")?.let { RemoteSession(it, session.string("label") ?: it) }
            }
        val name = host.session.trim()
        val chosen = when {
            name.isNotEmpty() -> sessions.firstOrNull { it.name == name }?.id

            sessions.isEmpty() -> null

            else -> {
                val answer =
                    ask(Prompt.ChooseSession(host.displayName, sessions)) ?: throw ConnectFailure(Reason.Canceled)
                answer.ifEmpty { null }
            }
        }
        return chosen ?: control.call(
            "session.create",
            buildJsonObject {
                if (name.isNotEmpty()) put("label", name)
                putJsonArray("initial_windows") { add(buildJsonObject { put("layout", SHELL) }) }
            }
        ).string("session_id") ?: throw ConnectFailure(Reason.Rex, "Rex didn't make a session")
    }

    /** Follows the session's events until the connection ends. */
    private suspend fun follow(control: RexControl) {
        try {
            for (message in control.events) {
                // An event in a session arrives inside a session_event, which names the session.
                val inSession = (message["payload"] as? JsonObject)?.takeIf {
                    message.string("type") == "session_event"
                }
                val event = inSession?.get("event") as? JsonObject ?: message
                val payload = event["payload"] as? JsonObject
                when (event.string("type")) {
                    "session_view_changed" -> {
                        val changed = payload?.get("revision")?.jsonPrimitive?.longOrNull ?: Long.MAX_VALUE
                        if (changed > revision) show(view(control))
                    }

                    "session_destroyed" -> if (payload?.string("session_id") == sessionId) {
                        end()
                        return
                    }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            dropped(ConnectFailure.from(failure))
        }
    }

    private suspend fun view(control: RexControl): RexView =
        parseView(control.call("session.view", buildJsonObject { put("session_id", sessionId) }))

    /** Shows Rex's windows as tabs, keeping each tab and pane, and the selected tab while it's there. */
    private fun show(view: RexView) {
        if (view.revision < revision) return
        revision = view.revision
        windows = view.windows.associateBy { it.id }
        owners = view.windows.flatMap { it.owners.entries }.associate { it.key to it.value }
        val existing = tabs.associateBy { it.id }
        val next = view.windows.map { window ->
            (existing[window.id] ?: Tab(window.id)).also { tab ->
                // A label Rex made from the window's id says nothing, so the tab shows its pane's title instead.
                tab.name = window.label.takeUnless { it == "Window " + window.id.takeLast(DEFAULT_LABEL_ID_CHARS) }
            }
        }
        tabs.clear()
        tabs.addAll(next)
        next.forEach(::place)
        // Streams for new panes, and none for the panes that left.
        val shown = next.flatMap { it.panes.keys }.toSet()
        (panes.keys - shown).forEach(::forget)
        shown.filter { it !in readers }.forEach { start(panes.getValue(it)) }
        val current = selected?.takeIf { it in next } ?: next.firstOrNull()
        if (current != null && current !== selected) select(current)
        selected?.let(::claim)
        limit()
    }

    /**
     * Lays out [tab] in the terminal area, making panes for new blocks. In the shown tab, asks Rex for each
     * pane's size, which applies when BekTTY owns the pane, and resizes the panes it owns at once.
     */
    private fun place(tab: Tab) {
        val window = windows[tab.id] ?: return
        val area = CellRect(columns, rows, 0, 0)
        val full = window.layout.place(area)
        val zoom = zoomed[tab.id]?.takeIf { it in window.layout.panes() }
        tab.zoomed = zoom != null
        tab.tree = if (zoom != null) SplitTree.Leaf(area, zoom) else full
        val leaves = full.leaves().associateBy { it.id } + tab.tree.leaves().associateBy { it.id }
        tab.panes = leaves.mapValues { (id, leaf) -> panes[id] ?: newPane(leaf) }
        tab.focusedId = zoom ?: tab.focusedId.takeIf { it in tab.panes } ?: window.focused?.takeIf { it in tab.panes }
            ?: window.layout.firstPane()
        if (tab !== selected || !measured) return
        for (leaf in leaves.values) {
            val size = leaf.rect.columns to leaf.rect.rows
            if (owners[leaf.id].let { it == null || it == control?.welcome?.clientId }) {
                panes[leaf.id]?.resize(size.first, size.second)
            }
            if (requested.put(leaf.id, size) != size) links[leaf.id]?.resize(size.first, size.second)
        }
    }

    private fun newPane(leaf: SplitTree.Leaf): TerminalPane {
        val link = link(RexInput(leaf.id))
        links[leaf.id] = link
        return TerminalPane(leaf.id, leaf.rect.columns, leaf.rect.rows) { bytes -> link.send(bytes) }.also {
            alertsFrom(it)
            panes[leaf.id] = it
        }
    }

    /** Opens [pane]'s terminal stream, resuming it if it had one, and shows what it carries. */
    private fun start(pane: TerminalPane) {
        val stream = streams.getOrPut(pane.id) {
            RexStream(
                connect = { RexSocket.open(pipe(), "/api/data", RexStream.PROTOCOL, scope) },
                ticket = { ticket(pane.id) }
            )
        }
        val name = pane.id.takeLast(SHORT_ID_CHARS)
        val reader = scope.launch {
            // A stream that fails while the rest of the connection works opens again on its own, up to twice in
            // a row. Its third failure redoes the whole connection, which also starts it afresh.
            var failures = 0
            while (true) {
                var opened: TimeMark? = null
                try {
                    val resumed = stream.open()
                    opened = TimeSource.Monotonic.markNow()
                    log.info("stream $name " + if (resumed) "resumed" else "started")
                    // A stream that started just before the last drop still needs its first paint.
                    if (resumed && pane.id in repainting) repaint(pane)
                    show(pane, stream)
                    // Rex ends a stream when its block closes. The view, read again, then takes the pane away,
                    // and this reader with it. A block that is still there gets its stream again.
                    refreshView()
                    ensureActive()
                    throw ConnectFailure(Reason.Lost, "Rex ended the stream")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    // Rex refuses a ticket for a block that has just closed: the same.
                    if (failure is RexError) refreshView()
                    ensureActive()
                    log.warn("stream $name failed: ${failure.message}")
                    // A drop after a long while of output is a first failure again.
                    if (opened != null && opened.elapsedNow() >= STREAM_HEALTHY) failures = 0
                    if (++failures == STREAM_ATTEMPTS) {
                        dropped(ConnectFailure.from(failure))
                        return@launch
                    }
                    delay(STREAM_RETRY_MS shl (failures - 1))
                }
            }
        }
        readers[pane.id] = reader
        // A reader that ends takes only itself away, so the next view starts the pane's stream again.
        reader.invokeOnCompletion { if (readers[pane.id] === reader) readers.remove(pane.id) }
    }

    /** Reads the view again, as when a pane's stream suggests that its block closed. */
    private suspend fun refreshView() {
        try {
            control?.let { show(view(it)) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            // The next view event shows what changed.
            log.warn("session.view failed: ${(failure as? RexError)?.code ?: failure.javaClass.simpleName}")
        }
    }

    /**
     * Paints [pane] with Rex's copy of its screen, for a snapshot BekTTY couldn't read. When Rex refuses,
     * the pane goes on with its output, and the next size or resume tries again.
     */
    private suspend fun repaint(pane: TerminalPane) {
        try {
            pane.restore(screen(pane.id))
            repainting -= pane.id
        } catch (refused: RexError) {
            log.warn("stream ${pane.id.takeLast(SHORT_ID_CHARS)} repaint refused: ${refused.code}")
        }
    }

    /**
     * Shows the stream's output in [pane] until the pane closes. The view then takes it away. What a read
     * returns is shown in full, even when the reader is canceled meanwhile, as the stream counts it as
     * read when it resumes.
     */
    private suspend fun show(pane: TerminalPane, stream: RexStream) {
        while (true) {
            val outputs = stream.read() ?: return
            withContext(NonCancellable) { apply(pane, outputs) }
        }
    }

    private suspend fun apply(pane: TerminalPane, outputs: List<RexOutput>, repaint: Boolean = true) {
        for (output in outputs) {
            when (output) {
                is RexOutput.Bytes -> pane.receive(output.bytes)

                is RexOutput.Snapshot -> {
                    val name = pane.id.takeLast(SHORT_ID_CHARS)
                    val (loaded, time) = measureTimedValue { pane.load(output.bytes) }
                    if (loaded) {
                        log.info(
                            "stream $name loaded ${output.bytes.size / KB} KB snapshot, ${time.inWholeMilliseconds} ms"
                        )
                    } else {
                        log.warn("stream $name sent a snapshot BekTTY can't read, repainting")
                        repainting += pane.id
                    }
                }

                // The size comes right after a new stream's snapshot, so a repaint draws at that size.
                is RexOutput.Size -> {
                    pane.resize(output.columns, output.rows)
                    if (repaint && pane.id in repainting) repaint(pane)
                    limit()
                }
            }
        }
    }

    /** The terminal's screen and history as escape sequences that draw them, read in parts if large. */
    private suspend fun screen(paneId: String): ByteArray {
        val first = blockCall(paneId, "format") {
            put("format", "vt")
            put("max_bytes", MAX_REPLY_BYTES)
            listOf("cursor", "modes", "style", "scrolling_region", "tabstops", "charsets", "keyboard", "hyperlink")
                .forEach { put("extra_$it", true) }
        }
        val content = ByteArrayOutputStream()
        content.write(first.string("content").orEmpty().toByteArray())
        val id = first["id"]?.jsonPrimitive?.longOrNull ?: return content.toByteArray()
        while (true) {
            val part = blockCall(paneId, "blob_read") {
                put("id", id)
                put("offset", content.size())
                put("max_bytes", MAX_REPLY_BYTES)
            }
            val data = part.string("data").orEmpty().toByteArray()
            content.write(data)
            if (data.isEmpty() || part["eof"]?.jsonPrimitive?.booleanOrNull != false) return content.toByteArray()
        }
    }

    private suspend fun ticket(paneId: String): String = control().call(
        "data.connect",
        buildJsonObject {
            put("session_id", sessionId)
            put("block_id", paneId)
            put("data_ref_id", "terminal")
            put("subprotocol", RexStream.PROTOCOL)
        }
    ).string("ticket") ?: throw ConnectFailure(Reason.Rex, "Rex didn't give a terminal ticket")

    /** Calls the terminal method [method] of block [paneId], with [args], on [control]. */
    private suspend fun blockCall(
        paneId: String,
        method: String,
        control: RexControl = control(),
        args: JsonObjectBuilder.() -> Unit = {}
    ): JsonObject = control.call(
        "com.superlogical.terminal.$method",
        buildJsonObject {
            put("session_id", sessionId)
            put("block_id", paneId)
            putJsonObject("args", args)
        }
    )

    /** What is typed in a pane, and the size it asks for, sent to its block. */
    private inner class RexInput(private val paneId: String) : TerminalInput {
        // Each write waits for Rex's answer: Rex runs block methods side by side, so writes must not overlap.
        // All of a paste goes to one connection: the rest of it fails rather than go to the one replacing it.
        override suspend fun write(bytes: ByteArray) {
            val control = control()
            for (part in writeParts(bytes.decodeToString())) blockCall(paneId, "write", control) { put("data", part) }
        }

        override suspend fun resize(columns: Int, rows: Int) {
            try {
                blockCall(paneId, "resize") {
                    put("columns", columns)
                    put("rows", rows)
                }
            } catch (failure: Exception) {
                // Not resized, so the next layout asks again, even for the same size.
                if (requested[paneId] == columns to rows) requested -= paneId
                throw failure
            }
        }

        override suspend fun close() = Unit
    }

    /** Stops [paneId]'s stream for good, once its block has left the session. */
    private fun forget(paneId: String) {
        readers.remove(paneId)?.cancel()
        links.remove(paneId)?.let { scope.launch { it.close() } }
        streams.remove(paneId)?.let { scope.launch { it.close() } }
        panes.remove(paneId)?.close()
        claimed -= paneId
        requested -= paneId
        repainting -= paneId
        zoomed.values.remove(paneId)
    }

    /** Takes the panes of [tab] not taken yet, so they take this screen's size. */
    private fun claim(tab: Tab) {
        val ids = tab.panes.keys - claimed
        if (ids.isEmpty() || control == null) return
        claimed += ids
        scope.launch {
            val taken = perform("session.own_block") {
                putJsonArray("block_ids") { ids.forEach { add(JsonPrimitive(it)) } }
                put("mode", "take")
            }
            // Not taken, so the next time the tab shows tries again.
            if (taken == null) claimed -= ids
        }
    }

    /** Says when another client keeps a pane of the shown tab smaller than its space, as tmux mode does. */
    private fun limit() {
        val me = control?.welcome?.clientId
        val smaller = selected?.tree?.leaves()?.firstNotNullOfOrNull { leaf ->
            val owner = owners[leaf.id]
            panes[leaf.id]?.terminal?.takeIf {
                owner != null && owner != me && (it.columns < leaf.rect.columns || it.rows < leaf.rect.rows)
            }
        }
        limitedTo = smaller?.let { it.columns to it.rows }
    }

    /** Calls [method] on the session with [args], and logs a refusal. The view shows what changed. */
    private fun act(method: String, args: JsonObjectBuilder.() -> Unit) {
        scope.launch { perform(method, args) }
    }

    private suspend fun perform(method: String, args: JsonObjectBuilder.() -> Unit): JsonObject? = try {
        control().call(
            method,
            buildJsonObject {
                put("session_id", sessionId)
                args()
            }
        )
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        log.warn("$method failed: ${(failure as? RexError)?.code ?: failure.javaClass.simpleName}")
        null
    }

    override fun layout() {
        tabs.forEach(::place)
        limit()
    }

    override fun select(tab: Tab) {
        val previous = selected
        super.select(tab)
        if (previous === tab) return
        // The panes the desk may want back, as BekTTY holds only those it shows.
        val released = previous?.panes?.keys.orEmpty().filter { it in panes && it !in tab.panes }
        claimed.clear()
        if (released.isNotEmpty() && control != null) {
            act("session.disown_block") { putJsonArray("block_ids") { released.forEach { add(JsonPrimitive(it)) } } }
        }
        claim(tab)
        place(tab)
        limit()
    }

    override fun newTab() {
        scope.launch {
            val window = perform("session.new_window") {
                put("layout", SHELL)
                put("focus", false)
            }?.string("window_id") ?: return@launch
            refreshView()
            tabs.firstOrNull { it.id == window }?.let(::select)
        }
    }

    override fun closeTab(tab: Tab) = act("session.close_window") { put("window_id", tab.id) }

    override fun split(horizontal: Boolean) {
        val tab = selected ?: return
        val anchor = tab.focusedId
        scope.launch {
            val created = perform("session.new_split") {
                put("anchor_id", anchor)
                put("direction", if (horizontal) "horizontal" else "vertical")
                put("side", "after")
                put("layout", SHELL)
            }?.get("block_ids") as? JsonArray ?: return@launch
            zoomed.remove(tab.id)
            refreshView()
            created.firstOrNull()?.jsonPrimitive?.content?.let { focus(tab, it) }
        }
    }

    override fun closePane(tab: Tab, paneId: String) {
        if (paneId in tab.panes) act("block.close") { put("block_id", paneId) }
    }

    override fun zoom() {
        val tab = selected ?: return
        if (zoomed.remove(tab.id) == null) {
            if (tab.panes.size < 2) return
            zoomed[tab.id] = tab.focusedId
        }
        place(tab)
    }

    override fun swapPane(next: Boolean) {
        val tab = selected ?: return
        val ids = windows[tab.id]?.layout?.panes().orEmpty()
        if (ids.size < 2) return
        swapPanes(tab, tab.focusedId, ids[(ids.indexOf(tab.focusedId) + if (next) 1 else -1).mod(ids.size)])
    }

    override fun movePane(tab: Tab, paneId: String, target: String, side: Direction) = act("session.move_block") {
        put("block_id", paneId)
        put("anchor_block_id", target)
        put("direction", if (side.horizontal) "horizontal" else "vertical")
        put("side", if (side.before) "before" else "after")
    }

    override fun swapPanes(tab: Tab, paneId: String, other: String) = act("session.swap_blocks") {
        put("block_id", paneId)
        put("other_block_id", other)
    }

    override fun focus(tab: Tab, paneId: String) {
        if (paneId in tab.panes) tab.focusedId = paneId
    }

    // The blocks either side of the divider: the last one before it and the first one after it.
    override fun resizeSplit(tab: Tab, group: SplitTree.Group, index: Int, size: Int) = act("session.resize_pane") {
        put("direction", if (group.horizontal) "horizontal" else "vertical")
        put("before_block_id", group.children.first().leaves().last().id)
        put("after_block_id", group.children.last().leaves().first().id)
        put("ratio", splitRatio(group.rect, group.horizontal, size))
    }

    override fun rename(tab: Tab, name: String) = act("session.set_window_label") {
        put("window_id", tab.id)
        put("label", name.trim())
    }

    // The tabs take the new order at once. Rex then places the window before the one that follows it.
    override fun move(tab: Tab, index: Int) {
        if (tab !in tabs || index !in tabs.indices) return
        super.move(tab, index)
        val following = tabs.getOrNull(tabs.indexOf(tab) + 1)
        act("session.move_window") {
            put("window_id", tab.id)
            following?.let { put("before_window_id", it.id) }
        }
    }

    override fun snapshot(): Pair<SavedWorkspace, Map<String, String>> =
        SavedWorkspace(hostId = host.id, session = sessionId) to emptyMap()

    private companion object {
        const val DEFAULT_LABEL_ID_CHARS = 8
        const val SHORT_ID_CHARS = 6

        // How often to check that Rex still answers, so a connection that died quietly is replaced and its
        // streams resume.
        const val KEEPALIVE_MS = 30_000L
        const val KEEPALIVE_TIMEOUT_MS = 10_000L

        // How long stopping may wait for streams to drain or close, all of them together.
        const val STOP_TIMEOUT_MS = 3_000L

        // How many failures in a row of a pane stream redo the connection, the first wait between, and how long
        // a stream runs before its next failure counts as a first one again.
        const val STREAM_ATTEMPTS = 3
        const val STREAM_RETRY_MS = 500L
        val STREAM_HEALTHY = 1.minutes
        const val KB = 1024

        // Under Rex's limit on one reply, which is at least 64 KiB.
        const val MAX_REPLY_BYTES = 49_152

        // Each character takes at most six bytes once escaped in JSON, so this many fit in Rex's smallest
        // message limit, 64 KiB, with room for the rest of the request.
        const val MAX_WRITE_CHARS = 8_192

        /** A window or split with one new shell. */
        val SHELL = buildJsonObject { putJsonObject("block") { put("flavor", "com.superlogical.terminal.shell") } }

        /** [text] in parts small enough for one write, without splitting a surrogate pair. */
        fun writeParts(text: String): List<String> {
            val parts = mutableListOf<String>()
            var start = 0
            while (start < text.length) {
                var end = minOf(start + MAX_WRITE_CHARS, text.length)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                parts += text.substring(start, end)
                start = end
            }
            return parts
        }
    }
}
