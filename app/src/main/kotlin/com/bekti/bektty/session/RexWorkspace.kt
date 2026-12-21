package com.bekti.bektty.session

import android.net.Network
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.SessionStore
import com.bekti.bektty.data.Settings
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
import java.net.URISyntaxException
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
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

/**
 * A Rex session: Rex windows are tabs and blocks are panes. Work keeps running on the server when the
 * connection drops, and reconnecting attaches to it again, even after the app restarts. BekTTY
 * takes the panes of the tab it shows, so they take this screen's size, and gives way when another
 * client takes one. Which tab and pane it shows, and its zoom, are its own: the desk's view doesn't move.
 *
 * State lives with what it belongs to. The workspace holds the session, the tabs, and this Rex client.
 * Each [Block] holds what outlives a connection: its pane and its stream, which resumes. The current
 * [Connection] holds what ends with it: the SSH connection, the control connection, the input typed on it
 * and the work running on them. Work started on a connection stays bound to it, so nothing it does, input
 * included, lands on the one replacing it.
 */
internal class RexWorkspace(
    host: Host,
    vault: SessionStore,
    scope: CoroutineScope,
    network: StateFlow<Network?>,
    settings: () -> Settings,
    saved: SavedWorkspace?,
    /** BekTTY's version, which Rex shows for this client. */
    private val version: String,
    onEnd: (Workspace) -> Unit,
    private val dial: suspend (Connector, CoroutineScope) -> RexTransport = ::sshTransport
) : Workspace(host, vault, scope, network, settings, onEnd) {
    override val keepsRunning = true

    /** One connection to Rex: the transport, the control connection on it, and the work on them. */
    private inner class Connection(val transport: RexTransport, val control: RexControl) {
        // The coroutines that follow events and check that Rex answers, and each block's reader and input.
        val jobs = mutableListOf<Job>()
        val readers = mutableMapOf<String, Job>()
        val inputs = mutableMapOf<String, Link>()

        // The size asked for each block on this connection, so a layout asks only for sizes that changed.
        val requested = mutableMapOf<String, Pair<Int, Int>>()

        val current: Boolean get() = connection === this

        fun input(blockId: String): Link = inputs.getOrPut(blockId) {
            link(RexInput(this, blockId)) { failed, failure ->
                // Rex answered and refused, as for a block that just closed, so the connection still works.
                // The view refreshes on its own, so typing goes on meanwhile.
                if (failure is RexError) {
                    scope.launch { refreshView(this@Connection) }
                    return@link true
                }
                if (current && inputs[blockId] === failed) dropped(ConnectFailure(Reason.Lost, "Rex write failed"))
                false
            }
        }

        suspend fun pipe(): RexPipe = transport.pipe()
    }

    /** A Rex block, shown as a pane, with what outlives a connection: its stream, which resumes. */
    private inner class Block(leaf: SplitTree.Leaf) {
        val id = leaf.id
        val name = id.takeLast(SHORT_ID_CHARS)
        val stream = RexStream()
        val pane = TerminalPane(id, leaf.rect.columns, leaf.rect.rows, answersQueries = false) { bytes ->
            send(connection?.input(id), bytes)
        }.also(::adopt)

        // Whether BekTTY couldn't read its snapshot, so it is painted with Rex's format call once the size
        // that follows the snapshot arrives.
        var repainting = false

        /** Stops it for good, once its block has left the session. */
        fun close() {
            pane.close()
            scope.launch { stream.close() }
        }
    }

    private var connection: Connection? = null

    // This Rex client, which a connection within Rex's minute continues with the blocks it took, and the
    // id Rex knows it by. The token is never logged.
    private var reconnectToken: String? = null
    private var clientId: String? = null

    // The session to attach to, once known: the saved one, then the one with the host's session name.
    @Volatile private var sessionId: String? = saved?.session

    // What the latest view said: its revision, the windows by id, and the client that owns each block.
    private var revision = -1L
    private var windows: Map<String, RexWindow> = emptyMap()
    private var owners: Map<String, String?> = emptyMap()

    // Every block by id, so a block keeps its screen when it moves to another window.
    private val blocks = mutableMapOf<String, Block>()

    // The blocks this client took since the shown tab was selected, which another client may take back.
    // A new client starts over.
    private var claimed = mutableSetOf<String>()

    // The pane each tab zooms, if any.
    private val zoomed = mutableMapOf<String, String>()

    override suspend fun open() {
        close()
        val transport = dial(connector, scope)
        val control = try {
            RexControl.open(transport.pipe(), version, reconnectToken, scope)
        } catch (failure: Exception) {
            withContext(NonCancellable) { transport.close() }
            throw failure
        }
        val connection = Connection(transport, control)
        try {
            reconnectToken = control.welcome.reconnectToken
            clientId = control.welcome.clientId
            if (control.welcome.resumed) {
                log.info("Rex continued this client")
            } else {
                // A new client owns nothing, so it takes the shown tab again.
                claimed = mutableSetOf()
            }
            val view = attach(control) ?: run {
                // The session ended while away, so this one ends too rather than start a new one.
                log.info("the session is gone")
                stop(connection, ending = true)
                end()
                return
            }
            currentCoroutineContext().ensureActive()
            // The view attaching returns is the truth, even at a lower revision, as after Rex restarted or
            // for another session.
            revision = -1
            this.connection = connection
            show(connection, view)
            if (tabs.isEmpty()) newTab()
            connection.jobs += scope.launch { follow(connection) }
            connection.jobs += scope.launch { keepAlive(connection) }
        } catch (failure: Exception) {
            stop(connection, ending = false)
            throw failure
        }
    }

    override fun diagnose(): String =
        super.diagnose() + ", revision=$revision, streams=${connection?.readers?.size ?: 0}"

    override suspend fun probe(): Boolean = connection?.let { answers(it.control) } ?: true

    private suspend fun answers(control: RexControl): Boolean = try {
        control.call("server.version")
        true
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        false
    }

    // A connection that doesn't answer is replaced: reconnecting then resumes the terminal streams.
    private suspend fun keepAlive(connection: Connection) {
        while (true) {
            delay(KEEPALIVE_MS)
            if (withTimeoutOrNull(KEEPALIVE_TIMEOUT_MS) { answers(connection.control) } != true) {
                if (connection.current) dropped(ConnectFailure(Reason.Lost, "Rex stopped answering"))
                return
            }
        }
    }

    override suspend fun directory(): String? {
        val connection = connection ?: return null
        val pane = selected?.focusedId ?: return null
        val reported = perform(connection, "com.superlogical.terminal.pwd") {
            put("block_id", pane)
            putJsonObject("args") {}
        }?.string("pwd") ?: return null
        // Programs report it with OSC 7, as a file URL, which some don't escape.
        if (!reported.startsWith("file:")) return reported
        return try {
            URI(reported).path
        } catch (_: URISyntaxException) {
            "/" + reported.removePrefix("file://").substringAfter('/')
        }
    }

    /** Takes the shown tab's panes back from the client that took them. */
    override fun takeOver() {
        val tab = selected ?: return
        claimed = mutableSetOf()
        claim(tab)
    }

    override fun quietChanged() {
        if (quiet) sleep()
    }

    /** Ends the client, so Rex hands its panes to the other clients at once, and leaves the session running. */
    override fun disconnect() = end()

    override suspend fun close() {
        connection?.let { stop(it, ending = ended) }
    }

    override fun allPanes(): Collection<TerminalPane> = blocks.values.map { it.pane }

    /**
     * Stops [connection]. Ending closes the streams and the client for good. Otherwise Rex holds them for
     * a resume, as after a dropped connection, and each stream first shows what has arrived, so that its
     * resume counts every byte.
     */
    private suspend fun stop(connection: Connection, ending: Boolean): Unit = withContext(NonCancellable) {
        // Nothing more goes to this connection from here on. Typing has nowhere to go until the next one.
        val owned = if (connection.current) blocks.values.toList() else emptyList()
        if (connection.current) this@RexWorkspace.connection = null
        connection.inputs.values.forEach { it.close() }
        connection.jobs.forEach { it.cancel() }
        val readers = connection.readers.values.toList()
        connection.readers.clear()
        readers.forEach { it.cancel() }
        try {
            // One time limit for all of it, so the waits of many panes don't add up. A stream whose output
            // doesn't reach its pane in time starts afresh with a snapshot instead of resuming.
            withTimeoutOrNull(STOP_TIMEOUT_MS) {
                readers.joinAll()
                owned.map { block ->
                    async {
                        cleanup {
                            if (ending) block.stream.close() else block.stream.drain { apply(block, it) }
                        }
                    }
                }.awaitAll()
                if (ending) cleanup { connection.control.close() }
            }
        } finally {
            owned.forEach { cleanup { it.stream.drop() } }
            cleanup { connection.control.abandon() }
            cleanup { connection.transport.close() }
        }
    }

    private suspend fun cleanup(action: suspend () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            // A pipe may itself be cancelled. Only cancellation of this job stops the other closes.
            currentCoroutineContext().ensureActive()
            log.warn("Rex cleanup failed: ${failure.javaClass.simpleName}")
        }
    }

    /**
     * Attaches to the saved session, or null when it no longer exists. Without one, attaches to the host's
     * session, which is chosen or made if needed.
     */
    private suspend fun attach(control: RexControl): RexView? {
        val id = sessionId ?: return attachTo(control, findSession(control))
        return try {
            attachTo(control, id)
        } catch (gone: RexError) {
            if (gone.code != "session_not_found") throw gone
            null
        }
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

    /** Follows the session's events until [connection] ends. */
    private suspend fun follow(connection: Connection) {
        try {
            for (message in connection.control.events) {
                // An event in a session arrives inside a session_event, which names the session.
                val inSession = (message["payload"] as? JsonObject)?.takeIf {
                    message.string("type") == "session_event"
                }
                val event = inSession?.get("event") as? JsonObject ?: message
                val payload = event["payload"] as? JsonObject
                when (event.string("type")) {
                    "session_view_changed" -> {
                        val changed = payload?.get("revision")?.jsonPrimitive?.longOrNull ?: Long.MAX_VALUE
                        if (changed > revision) show(connection, view(connection.control))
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
            if (connection.current) dropped(ConnectFailure.from(failure))
        }
    }

    private suspend fun view(control: RexControl): RexView =
        parseView(control.call("session.view", buildJsonObject { put("session_id", sessionId) }))

    /**
     * Shows Rex's windows as tabs, keeping each tab and pane, and the selected tab while it's there. A view
     * read on a connection that has since been replaced is ignored.
     */
    private fun show(connection: Connection, view: RexView) {
        if (!connection.current || view.revision < revision) return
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
        // Streams for new blocks, and none for the blocks that left.
        val shown = next.flatMap { it.panes.keys }.toSet()
        (blocks.keys - shown).forEach(::forget)
        shown.filter { it !in connection.readers }.forEach { start(connection, blocks.getValue(it)) }
        val current = selected?.takeIf { it in next } ?: next.firstOrNull()
        if (current != null && current !== selected) select(current)
        selected?.let(::claim)
        limit()
    }

    /**
     * Lays out [tab] in the terminal area, making blocks for new ids. In the shown tab, asks Rex for each
     * pane's size, which applies when this client owns the pane, and resizes the panes it owns at once.
     */
    private fun place(tab: Tab) {
        val window = windows[tab.id] ?: return
        val area = CellRect(columns, rows, 0, 0)
        val full = window.layout.place(area)
        val zoom = zoomed[tab.id]?.takeIf { it in window.layout.panes() }
        tab.zoomed = zoom != null
        tab.tree = if (zoom != null) SplitTree.Leaf(area, zoom) else full
        val leaves = full.leaves().associateBy { it.id } + tab.tree.leaves().associateBy { it.id }
        tab.panes = leaves.mapValues { (id, leaf) -> blocks.getOrPut(id) { Block(leaf) }.pane }
        tab.focusedId = zoom ?: tab.focusedId.takeIf { it in tab.panes } ?: window.focused?.takeIf { it in tab.panes }
            ?: window.layout.firstPane()
        if (tab !== selected || !measured) return
        for (leaf in leaves.values) {
            val size = leaf.rect.columns to leaf.rect.rows
            val block = blocks[leaf.id] ?: continue
            if (owners[leaf.id].let { it == null || it == clientId }) block.pane.resize(size.first, size.second)
            val connection = connection ?: continue
            if (connection.requested.put(leaf.id, size) != size) {
                connection.input(leaf.id).resize(size.first, size.second)
            }
        }
    }

    /** Opens [block]'s stream on [connection], resuming it if it had one, and shows what it carries. */
    private fun start(connection: Connection, block: Block) {
        val reader = scope.launch {
            // A stream that fails while the rest of the connection works opens again on its own, up to twice in
            // a row. Its third failure redoes the whole connection, which also starts it afresh.
            var failures = 0
            while (true) {
                var opened: TimeMark? = null
                try {
                    val resumed = block.stream.open(
                        connect = { RexSocket.open(connection.pipe(), "/api/data", RexStream.PROTOCOL, scope) },
                        ticket = { ticket(connection.control, block.id) }
                    )
                    opened = TimeSource.Monotonic.markNow()
                    log.info("stream ${block.name} " + if (resumed) "resumed" else "started")
                    // A stream that started just before the last drop still needs its first paint.
                    if (resumed && block.repainting) repaint(connection.control, block)
                    show(connection, block)
                    // Rex ends a stream when its block closes. The view, read again, then takes the block away,
                    // and this reader with it. A block that is still there gets its stream again.
                    refreshView(connection)
                    ensureActive()
                    throw ConnectFailure(Reason.Lost, "Rex ended the stream")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    // Rex refuses a ticket for a block that has just closed: the same.
                    if (failure is RexError) refreshView(connection)
                    ensureActive()
                    log.warn("stream ${block.name} failed: ${failure.message}")
                    // A drop after a long while of output is a first failure again.
                    if (opened != null && opened.elapsedNow() >= STREAM_HEALTHY) failures = 0
                    if (++failures == STREAM_ATTEMPTS) {
                        if (connection.current) dropped(ConnectFailure.from(failure))
                        return@launch
                    }
                    delay(STREAM_RETRY_MS shl (failures - 1))
                }
            }
        }
        connection.readers[block.id] = reader
        // A reader that ends takes only itself away, so the next view starts the block's stream again.
        reader.invokeOnCompletion { if (connection.readers[block.id] === reader) connection.readers.remove(block.id) }
    }

    /** Reads the view again on [connection], as when a stream suggests that its block closed. */
    private suspend fun refreshView(connection: Connection) {
        try {
            show(connection, view(connection.control))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            // The next view event shows what changed.
            log.warn("session.view failed: ${(failure as? RexError)?.code ?: failure.javaClass.simpleName}")
        }
    }

    /**
     * Paints [block] with Rex's copy of its screen, for a snapshot BekTTY couldn't read. When Rex refuses,
     * the pane goes on with its output, and the next size or resume tries again.
     */
    private suspend fun repaint(control: RexControl, block: Block) {
        try {
            val bytes = screen(control, block.id)
            currentCoroutineContext().ensureActive()
            block.pane.restore(bytes)
            block.repainting = false
        } catch (refused: RexError) {
            log.warn("stream ${block.name} repaint refused: ${refused.code}")
        }
    }

    /**
     * Shows [block]'s output until its stream ends, or until the reader is canceled. A pane whose snapshot
     * BekTTY couldn't read is repainted once its size arrives, which the snapshot is drawn at.
     */
    private suspend fun show(connection: Connection, block: Block) {
        while (true) {
            val more = block.stream.read { outputs ->
                apply(block, outputs)
                if (block.repainting && outputs.any { it is RexOutput.Size }) repaint(connection.control, block)
            }
            if (!more) return
        }
    }

    private suspend fun apply(block: Block, outputs: List<RexOutput>) {
        for (output in outputs) {
            currentCoroutineContext().ensureActive()
            apply(block, output)
        }
    }

    private suspend fun apply(block: Block, output: RexOutput) {
        when (output) {
            is RexOutput.Bytes -> block.pane.receive(output.bytes)

            is RexOutput.Snapshot -> {
                val (loaded, time) = measureTimedValue { block.pane.load(output.bytes) }
                block.repainting = !loaded
                if (loaded) {
                    log.info(
                        "stream ${block.name} loaded ${output.bytes.size / KB} KB snapshot, " +
                            "${time.inWholeMilliseconds} ms"
                    )
                } else {
                    log.warn("stream ${block.name} sent a snapshot BekTTY can't read, repainting")
                }
            }

            is RexOutput.Size -> {
                block.pane.resize(output.columns, output.rows)
                limit()
            }
        }
    }

    /** The terminal's screen and history as escape sequences that draw them, read in parts if large. */
    private suspend fun screen(control: RexControl, blockId: String): ByteArray {
        val first = blockCall(control, blockId, "format") {
            put("format", "vt")
            put("max_bytes", MAX_REPLY_BYTES)
            listOf("cursor", "modes", "style", "scrolling_region", "tabstops", "charsets", "keyboard", "hyperlink")
                .forEach { put("extra_$it", true) }
        }
        val content = ByteArrayOutputStream()
        content.write(first.string("content").orEmpty().toByteArray())
        val id = first["id"]?.jsonPrimitive?.longOrNull ?: return content.toByteArray()
        while (true) {
            val part = blockCall(control, blockId, "blob_read") {
                put("id", id)
                put("offset", content.size())
                put("max_bytes", MAX_REPLY_BYTES)
            }
            val data = part.string("data").orEmpty().toByteArray()
            content.write(data)
            if (data.isEmpty() || part["eof"]?.jsonPrimitive?.booleanOrNull != false) return content.toByteArray()
        }
    }

    private suspend fun ticket(control: RexControl, blockId: String): String = control.call(
        "data.connect",
        buildJsonObject {
            put("session_id", sessionId)
            put("block_id", blockId)
            put("data_ref_id", "terminal")
            put("subprotocol", RexStream.PROTOCOL)
        }
    ).string("ticket") ?: throw ConnectFailure(Reason.Rex, "Rex didn't give a terminal ticket")

    /** Calls the terminal method [method] of block [blockId] on [control], with [args]. */
    private suspend fun blockCall(
        control: RexControl,
        blockId: String,
        method: String,
        args: JsonObjectBuilder.() -> Unit = {}
    ): JsonObject = control.call(
        "com.superlogical.terminal.$method",
        buildJsonObject {
            put("session_id", sessionId)
            put("block_id", blockId)
            putJsonObject("args", args)
        }
    )

    /** What is typed in a pane on [connection], and the size it asks for, sent to its block. */
    private inner class RexInput(private val connection: Connection, private val blockId: String) : TerminalInput {
        // Each write waits for Rex's answer: Rex runs block methods side by side, so writes must not overlap.
        override suspend fun write(bytes: ByteArray) {
            val text = bytes.decodeToString()
            val limit = connection.control.welcome.writeChars
            var start = 0
            while (start < text.length) {
                var end = minOf(start + limit, text.length)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                val part = text.substring(start, end)
                blockCall(connection.control, blockId, "write") { put("data", part) }
                start = end
            }
        }

        override suspend fun resize(columns: Int, rows: Int) {
            try {
                blockCall(connection.control, blockId, "resize") {
                    put("columns", columns)
                    put("rows", rows)
                }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                // Not resized, so the next layout asks again, even for the same size.
                if (connection.requested[blockId] == columns to rows) connection.requested -= blockId
                throw failure
            }
        }

        override suspend fun close() = Unit
    }

    /** Lets go of [blockId] for good, once its block has left the session. */
    private fun forget(blockId: String) {
        connection?.let { connection ->
            connection.readers.remove(blockId)?.cancel()
            connection.requested -= blockId
            connection.inputs.remove(blockId)?.let { input -> scope.launch { input.close() } }
        }
        blocks.remove(blockId)?.close()
        claimed -= blockId
        zoomed.values.remove(blockId)
    }

    /** Takes the panes of [tab] not taken yet, so they take this screen's size. */
    private fun claim(tab: Tab) {
        val connection = connection ?: return
        val ids = tab.panes.keys - claimed
        if (ids.isEmpty()) return
        val claims = claimed
        claims += ids
        scope.launch {
            val taken = perform(connection, "session.own_block") {
                putJsonArray("block_ids") { ids.forEach { add(JsonPrimitive(it)) } }
                put("mode", "take")
            }
            // Not taken, so the next time the tab shows tries again.
            if (taken == null && connection.current) claims -= ids
        }
    }

    /** Says when another client keeps a pane of the shown tab smaller than its space, as tmux mode does. */
    private fun limit() {
        val smaller = selected?.tree?.leaves()?.firstNotNullOfOrNull { leaf ->
            val owner = owners[leaf.id]
            blocks[leaf.id]?.pane?.terminal?.takeIf {
                owner != null && owner != clientId && (it.columns < leaf.rect.columns || it.rows < leaf.rect.rows)
            }
        }
        limitedTo = smaller?.let { it.columns to it.rows }
    }

    /** Calls [method] on the session with [args] on the current connection. The view shows what changed. */
    private fun act(method: String, args: JsonObjectBuilder.() -> Unit) {
        val connection = connection ?: return
        scope.launch { perform(connection, method, args) }
    }

    /** Calls [method] on the session with [args] on [connection], and logs a failure. */
    private suspend fun perform(
        connection: Connection,
        method: String,
        args: JsonObjectBuilder.() -> Unit
    ): JsonObject? = try {
        connection.control.call(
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
        val released = previous?.panes?.keys.orEmpty().filter { it in blocks && it !in tab.panes }
        claimed = mutableSetOf()
        if (released.isNotEmpty()) {
            act("session.disown_block") { putJsonArray("block_ids") { released.forEach { add(JsonPrimitive(it)) } } }
        }
        claim(tab)
        place(tab)
        limit()
    }

    override fun newTab() {
        val connection = connection ?: return
        scope.launch {
            val previous = selected
            val window = perform(connection, "session.new_window") {
                put("layout", SHELL)
                put("focus", false)
            }?.string("window_id") ?: return@launch
            refreshView(connection)
            if (connection.current && selected === previous) tabs.firstOrNull { it.id == window }?.let(::select)
        }
    }

    override fun closeTab(tab: Tab) = act("session.close_window") { put("window_id", tab.id) }

    override fun split(horizontal: Boolean) {
        val connection = connection ?: return
        val tab = selected ?: return
        val anchor = tab.focusedId
        scope.launch {
            val created = perform(connection, "session.new_split") {
                put("anchor_id", anchor)
                put("direction", if (horizontal) "horizontal" else "vertical")
                put("side", "after")
                put("layout", SHELL)
            }?.get("block_ids") as? JsonArray ?: return@launch
            refreshView(connection)
            if (!connection.current || selected !== tab || tab.focusedId != anchor) return@launch
            zoomed.remove(tab.id)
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
        val other = windows[tab.id]?.layout?.cycle(tab.focusedId, next) ?: return
        swapPanes(tab, tab.focusedId, other)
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

        /** A window or split with one new shell. */
        val SHELL = buildJsonObject { putJsonObject("block") { put("flavor", "com.superlogical.terminal.shell") } }
    }
}

/** A connection to a Rex server. Each [pipe] is a new byte stream to the server over it. */
internal interface RexTransport {
    suspend fun pipe(): RexPipe

    suspend fun close()
}

/** Rex over SSH, as Rex for iOS reaches it: each pipe is Rex's dial-stdio in a channel of one connection. */
internal suspend fun sshTransport(connector: Connector, scope: CoroutineScope): RexTransport {
    val client = connector.connect()
    return object : RexTransport {
        override suspend fun pipe() = RexPipe.ssh(client, scope)

        override suspend fun close() = connector.disconnect(client)
    }
}
