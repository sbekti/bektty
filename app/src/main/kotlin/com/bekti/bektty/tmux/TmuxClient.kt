package com.bekti.bektty.tmux

import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.Link
import com.bekti.bektty.session.shellQuote
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.before
import com.bekti.bektty.terminal.horizontal
import com.bekti.bektty.terminal.leaves
import java.io.ByteArrayOutputStream
import kotlin.time.Duration.Companion.nanoseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A tmux window: one tab. [activePane] is the pane tmux has selected in it. While [zoomed], [tree] holds
 * only that pane.
 */
data class TmuxWindow(
    val id: String,
    val name: String,
    val tree: SplitTree,
    val activePane: String,
    val active: Boolean,
    val zoomed: Boolean = false
)

/** What a client hands over to the one that replaces it, as after reconnecting: its tmux server and panes. */
internal class HandOver(val server: String, val panes: Map<String, TerminalPane>)

/**
 * Drives a tmux control-mode client (`tmux -CC`). Reads its notifications line by line from [accept],
 * keeps a [TerminalPane] for each tmux pane, and reports windows through [onWindows].
 * Commands are written to [write] as they come and answered in order.
 */
internal class TmuxClient(
    private val scope: CoroutineScope,
    private val write: (ByteArray) -> Boolean,
    private val onWindows: (List<TmuxWindow>) -> Unit,
    private val onFull: () -> Unit = {},
    /** Reports the window's size while another client holds it smaller than this one, and null after. */
    private val onLimited: (size: Pair<Int, Int>?) -> Unit = {},
    private val onSession: (name: String) -> Unit = {},
    /** Text copied into a tmux buffer, as in copy mode. */
    private val onCopy: (text: String) -> Unit = {},
    private val log: Logger = Logger("tmux"),
    /** Milliseconds on a clock that only moves forward. */
    private val clock: () -> Long = { System.nanoTime().nanoseconds.inWholeMilliseconds },
    /** What the client this one replaces handed over. Its panes keep showing until they load again. */
    private val replacing: HandOver? = null,
    quiet: Boolean = false,
    /** A bell rang in window [id] while [quiet]. */
    private val onBell: (id: String) -> Unit = {}
) {
    /**
     * While true, tmux holds back every pane's output, and the panes load again once it is false.
     * tmux keeps reading the panes, so their programs keep running. Bells still reach [onBell].
     */
    var quiet = quiet
        set(on) {
            if (field == on) return
            field = on
            if (!ready) return
            if (on) hush() else unhush()
        }

    // Each window's bell count while quiet, as tmux last reported it.
    private val bells = mutableMapOf<String, String>()

    // The tmux server's process id and start time. A restarted server numbers its panes from %0 again.
    private var server: String? = null

    private var limited = false

    val panes = mutableMapOf<String, TerminalPane>()
    var windows = emptyList<TmuxWindow>()
        private set

    private var ready = false
    private val queued = ArrayDeque<List<Command>>()
    private val waiting = ArrayDeque<Command>()
    private var reply: MutableList<String>? = null
    private var replyIsOurs = true
    private var replyLimit = MAX_REPLY_LINES
    private var replyGuard: List<String>? = null
    private var refresh: Job? = null
    private var size: Pair<Int, Int>? = null
    private var session: String? = null
    private val paused = mutableSetOf<String>()
    private var claimedAt = 0L

    // After taking over a running client: the reply that marks where this client's commands start,
    // and whether its panes may have been paused while no one read them.
    private var syncMarker: String? = null
    private var resumed = false

    // Panes whose content is loading. Output that arrives before tmux starts answering is part of the
    // content, so it is skipped. Output that arrives after is held back and applied after the content.
    private val skipping = mutableSetOf<String>()

    // Panes resized since the last refresh, to repaint from tmux's copy of their screen.
    private val resized = mutableSetOf<String>()
    private val loading = mutableMapOf<String, Loading>()

    /** A pane load that started at [since], with the output that arrived during it held back. */
    private class Loading(val since: Long) {
        val held = ByteArrayOutputStream()
    }

    // For the diagnostics log: when this client started, when tmux last sent a line, output bytes by
    // pane, keys sent, and whether the current stall is already logged.
    private val createdAt = clock()
    private var lastLineAt = createdAt
    private val outputBytes = mutableMapOf<String, Long>()
    private var keyCommands = 0
    private var lastKeysAt: Long? = null
    private var stallLogged = false

    private class Command(
        val text: String,
        val begin: () -> Unit = {},
        /** The most lines the reply may have before the connection fails. */
        val maxLines: Int = MAX_REPLY_LINES,
        val done: (List<String>?) -> Unit = {}
    ) {
        var sentAt = 0L

        /** True for the first command of a line sent to tmux. */
        var startsLine = false
    }

    fun accept(line: ByteArray) {
        lastLineAt = clock()
        val inReply = reply
        // Most lines are pane output. Outside a reply, where a line is always reply content, they go
        // to their pane without being decoded to text.
        if (inReply == null && acceptOutput(line)) return
        val text = line.decodeToString()
        val token = text.substringBefore(' ')
        // Only the %end or %error that matches the %begin ends a reply. Other lines are its content,
        // even ones that look like guards or notifications, as in a pane's history about tmux itself.
        if (inReply != null && !(token in REPLY_ENDS && guardOf(text) == replyGuard)) {
            check(inReply.size < replyLimit) { "A tmux reply was too long" }
            inReply += text
            return
        }
        // Notifications, but not output, which is terminal content and comes too often to log.
        if (inReply == null && token.startsWith('%') && token !in UNLOGGED) log.info(text.take(MAX_LOGGED_CHARS))
        when {
            token == "%begin" -> {
                reply = mutableListOf()
                replyGuard = guardOf(text)
                // %begin time number flags. Bit 1 marks the answer to a command this client sent. Others,
                // such as the attach command's or a hook's, answer none of the waiting commands.
                replyIsOurs = text.split(' ').getOrNull(BEGIN_FLAGS_FIELD)?.toIntOrNull()?.let { it and 1 == 1 } ?: true
                replyLimit = waiting.firstOrNull()?.takeIf { ready && replyIsOurs }?.maxLines ?: MAX_REPLY_LINES
                if (ready && replyIsOurs) waiting.firstOrNull()?.begin?.invoke()
            }

            // A resumed client can start reading partway through a reply meant for the previous app.
            token in REPLY_ENDS && inReply == null -> if (ready) {
                log.warn(
                    "$token outside a reply: ${text.take(MAX_LOGGED_CHARS)}"
                )
            }

            token in REPLY_ENDS -> {
                val lines = inReply.orEmpty()
                reply = null
                if (!ready) {
                    // The first reply answers the command that attached this client. A resumed client
                    // attached long ago, so its first reply of ours is the one with the marker.
                    val marker = syncMarker
                    if (marker == null || marker in lines) {
                        log.info(if (marker == null) "attached" else "took over the running client")
                        syncMarker = null
                        ready = true
                        start()
                    }
                } else if (replyIsOurs) {
                    val command = waiting.removeFirstOrNull()
                    if (command == null) {
                        log.warn("$token with no command waiting: ${text.take(MAX_LOGGED_CHARS)}")
                    } else {
                        val ms = clock() - command.sentAt
                        if (token == "%error") {
                            log.warn("error from ${describeCommand(command.text)}: ${lines.firstOrNull().orEmpty()}")
                        } else if (ms >= SLOW_REPLY_MS) {
                            log.info("slow reply, $ms ms: ${describeCommand(command.text)}")
                        }
                        command.done(if (token == "%end") lines else null)
                        // tmux stops a line at its first error and doesn't answer the commands after it.
                        if (token == "%error") {
                            while (waiting.firstOrNull()?.startsLine == false) waiting.removeFirst().done(null)
                        }
                    }
                }
            }

            token == "%pause" -> {
                // tmux stopped sending this pane's output because this client fell behind, or asked
                // it to while quiet. Reload the pane, then let it continue, once not quiet. A pane not
                // listed yet loads and continues once it is.
                val id = text.substringAfter(' ')
                paused += id
                if (id in panes && !quiet) load(id)
            }

            token == "%subscription-changed" -> counted(text)

            token == "%layout-change" -> {
                // %layout-change @window layout visible-layout flags. The program in each pane redraws
                // for its new size right after, so resize the panes before reading on.
                val fields = text.split(' ')
                fields.getOrNull(VISIBLE_LAYOUT_FIELD)?.let(::resizePanes)
                    ?: fields.getOrNull(LAYOUT_FIELD)?.let(::resizePanes)
                queueRefresh()
            }

            token == "%paste-buffer-changed" -> copyBuffer(text.substringAfter(' '))

            token == "%session-changed" || token == "%session-renamed" -> {
                // %session-changed $id name: this client now shows that session. %session-renamed $id name:
                // a session has a new name, which matters only for this client's own.
                val (id, name) = text.split(' ', limit = 3).drop(1).takeIf { it.size == 2 } ?: return
                if (token == "%session-changed" || id == session) {
                    session = id
                    onSession(name)
                }
                if (token == "%session-changed") queueRefresh()
            }

            token in LAYOUT_EVENTS -> queueRefresh()
        }
    }

    /** Pauses every pane, and starts counting bells. */
    private fun hush() {
        if (panes.isNotEmpty()) pause(panes.keys)
        countBells()
    }

    /**
     * Asks tmux to pause [ids]. tmux announces each %pause inside its reply to this command, where it
     * reads as reply content, so the panes count as paused from here.
     */
    private fun pause(ids: Collection<String>) {
        paused += ids
        command("refresh-client " + ids.joinToString(" ") { "-A '$it:pause'" })
    }

    /** Loads the panes paused while quiet, which then continue, and stops counting bells. */
    private fun unhush() {
        stopCountingBells()
        paused.filter { it in panes }.forEach(::load)
    }

    /**
     * Counts bells in a window option, which tmux reports changes of to this client. tmux reports no
     * bells to a control client, and doesn't flag one in the window it shows, so a hook counts them.
     */
    private fun countBells() {
        command("set-hook '$BELL_HOOK' \"set-option -wF $BELL_OPTION '#{e|+:0#{$BELL_OPTION},1}'\"")
        command("refresh-client -B '$BELL_SUBSCRIPTION:@*:#{$BELL_OPTION}'")
    }

    private fun stopCountingBells() {
        bells.clear()
        command("set-hook -u '$BELL_HOOK'")
        command("refresh-client -B $BELL_SUBSCRIPTION")
    }

    /**
     * Reads a `%subscription-changed name $session @window index - : count` line. A window's first
     * count is where it starts. A new count means a bell rang.
     */
    private fun counted(text: String) {
        val fields = text.substringBefore(" : ").split(' ')
        if (fields.getOrNull(1) != BELL_SUBSCRIPTION) return
        val window = fields.getOrNull(WINDOW_FIELD) ?: return
        val count = text.substringAfter(" : ", "")
        val last = bells.put(window, count)
        if (quiet && last != null && last != count) onBell(window)
    }

    /** A %begin, %end, or %error line's time and command number, which tie a reply's ends together. */
    private fun guardOf(text: String) = text.split(' ', limit = GUARD_FIELDS + 1).take(GUARD_FIELDS).drop(1)

    /**
     * Passes on the data of a `%output %id data` line, or of a `%extended-output %id age ... : data`
     * line, which tmux sends instead while pause-after is on. Returns false for other lines.
     */
    private fun acceptOutput(line: ByteArray): Boolean {
        val prefix = when {
            line.startsWith(OUTPUT) -> OUTPUT
            line.startsWith(EXTENDED_OUTPUT) -> EXTENDED_OUTPUT
            else -> return false
        }
        val idEnd = line.indexOf(SPACE, prefix.size)
        if (idEnd < 0) return true
        val start = if (prefix === OUTPUT) {
            idEnd + 1
        } else {
            val marker = line.indexOf(EXTENDED_DATA, idEnd)
            if (marker < 0) return true
            marker + EXTENDED_DATA.size
        }
        output(line, String(line, prefix.size, idEnd - prefix.size, Charsets.US_ASCII), start)
        return true
    }

    private fun output(line: ByteArray, id: String, start: Int) {
        if (id in skipping) return
        val bytes = decodeTmuxOutput(line, start)
        outputBytes[id] = (outputBytes[id] ?: 0) + bytes.size
        val pending = loading[id]?.held
        if (pending != null) {
            check(pending.size() + bytes.size <= MAX_LOADING_BYTES) { "Too much tmux output while loading a pane" }
            pending.write(bytes)
        } else {
            panes[id]?.receive(bytes)
        }
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
        if (size < prefix.size) return false
        for (index in prefix.indices) if (this[index] != prefix[index]) return false
        return true
    }

    private fun ByteArray.indexOf(byte: Byte, from: Int): Int {
        for (index in from until size) if (this[index] == byte) return index
        return -1
    }

    private fun ByteArray.indexOf(bytes: ByteArray, from: Int): Int {
        search@ for (index in from..size - bytes.size) {
            for (offset in bytes.indices) if (this[index + offset] != bytes[offset]) continue@search
            return index
        }
        return -1
    }

    /**
     * Takes over a control-mode client that kept running in a resumed Eternal Terminal session, as
     * after the app restarts. Replies and output meant for the previous app are skipped until tmux
     * answers this marker.
     */
    fun resume() {
        val marker = "bektty-sync-${System.nanoTime()}"
        syncMarker = marker
        resumed = true
        log.info("taking over a running client")
        if (!write("display-message -p '$marker'\n".toByteArray())) throw ConnectFailure(ConnectFailure.Reason.Lost)
    }

    private fun start() {
        command("display-message -p '#{version} #{pid} #{start_time}'") { reply ->
            val line = reply?.firstOrNull().orEmpty()
            checkVersion(line.substringBefore(' '))
            server = line.substringAfter(' ', "").ifEmpty { null }
        }
        command("refresh-client -f pause-after=$PAUSE_AFTER_SECONDS")
        // The session's id, and its name, which a new session gets from tmux.
        command("display-message -p '#{session_id} #{session_name}'") { reply ->
            val line = reply?.firstOrNull() ?: return@command
            session = line.substringBefore(' ')
            onSession(line.substringAfter(' '))
        }
        size?.let { (columns, rows) -> command("refresh-client -C ${columns}x$rows") }
        // A client that stopped while quiet may have left the bell hook, and the subscription if it
        // still runs and this one takes it over.
        if (quiet) countBells() else stopCountingBells()
        checkLimit()
        refresh()
    }

    /**
     * Fails the connection on tmux older than 3.2, which lacks the pause-after flow control and extended
     * output this client relies on. Versions it can't read, such as builds from source, pass.
     */
    private fun checkVersion(version: String?) {
        val (major, minor) = VERSION.find(version.orEmpty())?.destructured ?: return
        if (major.toInt() * VERSION_MINOR_SCALE + minor.toInt() < MINIMUM_VERSION) {
            throw ConnectFailure(ConnectFailure.Reason.TmuxTooOld, version)
        }
    }

    /**
     * Asks tmux for the window's size, which this client has just claimed. When it is still smaller,
     * another client limits it: one that set a size for this window, as iTerm2 does for its tabs.
     */
    private fun checkLimit() {
        val (columns, rows) = size ?: return
        command("display-message -p '#{window_width} #{window_height}'") { reply ->
            val window = reply?.firstOrNull()?.split(' ')?.mapNotNull(String::toIntOrNull) ?: return@command
            if (window.size != 2) return@command
            limited = window[0] < columns || window[1] < rows
            onLimited(if (limited) window[0] to window[1] else null)
        }
    }

    /**
     * Detaches the other clients that show this session's windows, so the windows take this client's
     * size: those attached to this session, or to another session in its group. Clients of unrelated
     * sessions stay, unlike with `detach-client -a`, which detaches every client of the server.
     */
    fun takeOver() {
        command("display-message -p '$CLIENT_AND_GROUP'") { own ->
            val (name, group) = own?.firstOrNull()?.split(' ', limit = 2) ?: return@command
            command("list-clients -F '$CLIENT_AND_GROUP'") { clients ->
                for (client in clients.orEmpty().map { it.split(' ', limit = 2) }) {
                    if (client.size == 2 && client[1] == group && client[0] != name) {
                        command("detach-client -t ${shellQuote(client[0])}")
                    }
                }
                claimedAt = 0
                val (columns, rows) = size ?: return@command
                session?.let { command("switch-client -E -t '$it'") }
                command("refresh-client -C ${columns}x$rows")
                checkLimit()
            }
        }
    }

    /** Sets the size of the area the panes share. tmux lays the panes out in it. */
    fun resize(columns: Int, rows: Int) {
        if (size == columns to rows) return
        val first = size == null
        size = columns to rows
        if (!ready) return
        command("refresh-client -C ${columns}x$rows")
        if (first) checkLimit()
    }

    /**
     * Makes the window this client's size again after another client took it. With tmux's default
     * window-size of latest, a window follows the client used last, but tmux only counts keys typed
     * into a terminal, not keys sent by a control client. Switching to its own session counts. tmux
     * resizes windows on the next size change, so the size follows.
     */
    private fun claimSize() {
        val (columns, rows) = size ?: return
        val session = session ?: return
        val window = windows.firstOrNull { it.active }?.tree?.rect ?: return
        if (window.columns == columns && window.rows == rows) return
        val now = System.nanoTime()
        if (now - claimedAt < CLAIM_INTERVAL_NS) return
        claimedAt = now
        command("switch-client -E -t '$session'")
        command("refresh-client -C ${columns}x$rows")
        checkLimit()
    }

    private fun resizePanes(layout: String) {
        val tree = runCatching { parseTmuxLayout(layout) }.getOrNull() ?: return
        for (leaf in tree.leaves()) resizePane(leaf.id, leaf.rect.columns, leaf.rect.rows)
    }

    private fun resizePane(id: String, columns: Int, rows: Int) {
        val pane = panes[id] ?: return
        if (pane.terminal.columns == columns && pane.terminal.rows == rows) return
        pane.resize(columns, rows)
        resized += id
    }

    /**
     * Draws pane [id]'s screen as tmux has it, keeping the history here. After a resize, tmux and the
     * terminal here can differ: tmux brings back only history lines that scrolled off, not lines that
     * rewrapping pushed up. Output before the answer is already applied, and output after it follows.
     */
    private fun repaint(id: String) {
        var screen: List<String>? = null
        commands(
            Command("capture-pane -p -e -C -J -t $id") { screen = it?.map(::decodeCapture) },
            Command("display-message -p -t $id '#{pane_width} #{pane_height} #{cursor_x} #{cursor_y}'") { reply ->
                val pane = panes[id]
                val lines = screen
                val state = reply?.firstOrNull()?.split(' ')?.mapNotNull(String::toIntOrNull).orEmpty()
                if (pane == null || lines == null || state.size != REPAINT_STATE_FIELDS || id in loading) return@Command
                val (columns, rows, x, y) = state
                pane.resize(columns, rows)
                val content =
                    "\u001b[0m\u001b[H\u001b[2J" + lines.joinToString("\r\n") + "\u001b[0m\u001b[${y + 1};${x + 1}H"
                pane.repaint(content.toByteArray())
            }
        )
    }

    private fun queueRefresh() {
        if (refresh?.isActive == true) return
        refresh = scope.launch {
            // Layout events come in bursts. One refresh covers them.
            delay(REFRESH_DELAY_MS)
            refresh()
        }
    }

    private fun refresh() {
        command(
            "list-windows -F '#{window_id} #{window_active} #{window_zoomed_flag} #{pane_id} #{window_visible_layout} #{window_name}'"
        ) { lines ->
            if (lines == null) return@command
            val parsed = lines.mapNotNull(::parseWindow)
            // tmux answers in order, so the active window's panes, the tab on screen, load first.
            val leaves = parsed.sortedByDescending { it.active }.flatMap { it.tree.leaves() }.associateBy { it.id }
            (panes.keys - leaves.keys).forEach { panes.remove(it)?.close() }
            paused.retainAll(leaves.keys)
            loading.keys.retainAll(leaves.keys)
            outputBytes.keys.retainAll(leaves.keys)
            skipping.retainAll(leaves.keys)
            resized.retainAll(leaves.keys)
            for ((id, leaf) in leaves) {
                val existing = panes[id]
                // tmux may have paused a resumed client's panes while no one read them. Continuing a
                // pane that isn't paused does nothing.
                if (existing == null && resumed) paused += id
                if (existing == null) {
                    panes[id] = reused(id, leaf.rect.columns, leaf.rect.rows)
                        ?: TerminalPane(
                            id,
                            leaf.rect.columns,
                            leaf.rect.rows,
                            paste = { paste(id, it) },
                            answersQueries = false,
                            send = { sendKeys(id, it) }
                        )
                    // While quiet, a new pane loads once quiet ends, like the others.
                    if (quiet) pause(listOf(id)) else load(id)
                } else {
                    resizePane(id, leaf.rect.columns, leaf.rect.rows)
                }
            }
            // The replaced client's panes that this one didn't take are done.
            replacing?.panes?.values?.forEach { if (it !in panes.values) it.close() }
            resized.filterNot { it in loading }.forEach(::repaint)
            resized.clear()
            resumed = false
            windows = parsed
            val window = parsed.firstOrNull { it.active }?.tree?.rect
            if (limited && window != null && size == window.columns to window.rows) {
                limited = false
                onLimited(null)
            }
            onWindows(parsed)
        }
    }

    /** The replaced client's pane [id], if it was in this same tmux server, now sending through this client. */
    private fun reused(id: String, columns: Int, rows: Int): TerminalPane? {
        val pane = replacing?.takeIf { it.server == server }?.panes?.get(id) ?: return null
        pane.rebind({ paste(id, it) }) { sendKeys(id, it) }
        pane.resize(columns, rows)
        return pane
    }

    /** What to hand over to a client that replaces this one, once tmux has said which server it is. */
    fun handOver(): HandOver? = server?.let { HandOver(it, panes.toMap()) }

    private fun parseWindow(line: String): TmuxWindow? {
        val fields = line.split(' ', limit = 6)
        if (fields.size < 5 || !fields[0].matches(WINDOW_ID)) return null
        val tree = runCatching { parseTmuxLayout(fields[4]) }.getOrNull() ?: return null
        val name = fields.getOrElse(5) { "" }.filterNot(Char::isISOControl).take(MAX_NAME)
        return TmuxWindow(fields[0], name, tree, fields[3], fields[1] == "1", zoomed = fields[2] == "1")
    }

    /**
     * Loads pane [id]'s history, screen, and terminal modes into its terminal. The commands go on one
     * line, so tmux runs them with no output from the pane in between.
     *
     * While a program such as a full-screen editor uses the alternate screen, tmux's screen is the
     * alternate one, and `capture-pane -a` gives the normal screen it saved.
     *
     * A paused pane continues at the end of the same line, as iTerm2 does, so no output falls between
     * the capture and the continue. A pane that pauses during the load loads again after it.
     */
    private fun load(id: String) {
        if (id in loading) return
        val started = clock()
        loading[id] = Loading(started)
        skipping += id
        var history: List<String>? = null
        var screen: List<String>? = null
        var state = PaneState.parse(null)
        val captures = listOf(
            Command("capture-pane -p -e -C -J -S -$HISTORY_LINES -E -1 -t $id", begin = { skipping -= id }) {
                history = it?.map(::decodeCapture)
            },
            Command("capture-pane -p -e -C -J -t $id") { screen = it?.map(::decodeCapture) },
            Command("display-message -p -t $id '${PaneState.FORMAT}'") { state = PaneState.parse(it?.firstOrNull()) },
            Command("capture-pane -a -p -e -C -q -J -t $id") { saved ->
                val content = PaneContent(history, screen, saved?.map(::decodeCapture), state)
                val held = loading[id]?.held?.size() ?: 0
                val alternate = if (content.alternateScreen != null) ", alternate screen" else ""
                log.info(
                    "loaded $id: ${content.normal.size} lines$alternate, $held bytes held, ${clock() - started} ms"
                )
                show(id, content)
                if (id in paused && id in panes && !quiet) load(id)
            }
        )
        val resume = if (paused.remove(id)) listOf(Command("refresh-client -A '$id:continue'")) else emptyList()
        commands(*(captures + resume).toTypedArray())
    }

    /** What tmux sent for a pane: its history, current screen, saved normal screen, and [state]. */
    private class PaneContent(
        history: List<String>?,
        screen: List<String>?,
        saved: List<String>?,
        val state: PaneState
    ) {
        // With no history, tmux answers a history capture with the screen's first line instead. Blank lines at
        // the end of the history are left out, as iTerm2 does: tmux doesn't bring back lines like these, which
        // rewrapping pushed up, when the pane grows, and the terminal would.
        private val historyLines =
            if (state.historySize > 0) history.orEmpty().dropLastWhile(::isBlankLine) else emptyList()

        val normal: List<String> = historyLines + (if (state.alternate) saved else screen).orEmpty()
        val alternateScreen: List<String>? = if (state.alternate) screen.orEmpty() else null

        private fun isBlankLine(line: String) = line.replace(SGR, "").isBlank()
    }

    private fun show(id: String, content: PaneContent) {
        val held = loading.remove(id)?.held?.toByteArray()
        skipping -= id
        val pane = panes[id] ?: return
        val screen = StringBuilder("\u001b[?7h")
        screen.append(content.normal.joinToString("\r\n"))
        content.alternateScreen?.let { alternate ->
            // Entering the alternate screen saves the cursor, for leaving it to restore.
            content.state.alternateSavedCursor?.let { (x, y) -> screen.append(PaneState.moveTo(x, y)) }
            screen.append("\u001b[?1049h\u001b[H")
            screen.append(alternate.joinToString("\r\n"))
        }
        screen.append("\u001b[0m")
        screen.append(content.state.restore(pane.terminal.rows))
        pane.restore(screen.toString().toByteArray())
        held?.let { if (it.isNotEmpty()) pane.receive(it) }
    }

    fun sendKeys(id: String, bytes: ByteArray) {
        claimSize()
        keyCommands++
        lastKeysAt = clock()
        if (bytes.size > Link.MAX_PENDING_BYTES || bytes.size > (MAX_WAITING - waiting.size) * KEYS_PER_COMMAND) {
            return onFull()
        }
        val lines = bytes.indices.step(KEYS_PER_COMMAND).map { start ->
            val end = minOf(start + KEYS_PER_COMMAND, bytes.size)
            Command(
                buildString {
                    append("send-keys -H -t ").append(id)
                    for (i in start until end) {
                        val key = bytes[i].toInt() and BYTE_MASK
                        append(' ').append(HEX[key shr 4]).append(HEX[key and 15])
                    }
                }
            )
        }
        if (lines.isNotEmpty()) send(lines, separateLines = true)
    }

    /**
     * Passes on the text of buffer [name], which a copy in tmux made, as iTerm2 can mirror tmux's
     * buffers to the clipboard. BekTTY's own paste buffer and buffers too big for the clipboard stay.
     */
    private fun copyBuffer(name: String) {
        if (name == PASTE_BUFFER || !name.matches(BUFFER_NAME)) return
        command("list-buffers -F '#{buffer_size}' -f '#{==:#{buffer_name},$name}'") { sizes ->
            val bytes = sizes?.singleOrNull()?.toIntOrNull() ?: return@command
            if (bytes !in 1..MAX_COPY_BYTES) return@command
            // A buffer has at most one line more than it has bytes.
            commands(
                Command("show-buffer -b $name", maxLines = MAX_COPY_BYTES + 1) { lines ->
                    lines?.joinToString("\n")?.takeIf { it.isNotEmpty() }?.let(onCopy)
                }
            )
        }
    }

    /**
     * Pastes [text] into pane [id] through a tmux buffer, which tmux brackets when the program asked
     * for that. Sent in parts, as one command line has a size limit.
     */
    private fun paste(id: String, text: String) {
        if (text.isEmpty()) return
        if (text.length > Link.MAX_PENDING_BYTES) return onFull()
        claimSize()
        val name = PASTE_BUFFER
        val lines = text.replace("\r\n", "\n").chunkedByCodePoint(PASTE_CHUNK).mapIndexed { index, part ->
            Command("set-buffer ${if (index > 0) "-a " else ""}-b $name -- ${quoteTmuxBuffer(part)}")
        }
        // Admit the whole paste at once. A rejected suffix must never paste a partial buffer.
        send(lines + Command("paste-buffer -d -p -b $name -t $id"), separateLines = true)
    }

    private fun String.chunkedByCodePoint(size: Int): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        while (start < length) {
            var end = (start + size).coerceAtMost(length)
            if (end < length && Character.isHighSurrogate(this[end - 1])) end--
            parts += substring(start, end)
            start = end
        }
        return parts
    }

    /**
     * Makes child [index] of [group] [size] cells. tmux resizes the split nearest to a pane in the
     * direction asked, so this picks a pane of that child with no other split like it in between.
     */
    fun resize(group: SplitTree.Group, index: Int, size: Int) {
        val pane = directLeaf(group.children[index], group.horizontal) ?: return
        command("resize-pane -t $pane ${if (group.horizontal) "-x" else "-y"} $size")
    }

    private fun directLeaf(node: SplitTree, horizontal: Boolean): String? = when (node) {
        is SplitTree.Leaf -> node.id

        is SplitTree.Group -> if (node.horizontal == horizontal) {
            null
        } else {
            node.children.firstNotNullOfOrNull { directLeaf(it, horizontal) }
        }
    }

    fun newWindow() = command("new-window")

    fun selectWindow(id: String) = command("select-window -t $id")

    /** Names window [id], or turns tmux's automatic naming back on for a blank [name]. */
    fun renameWindow(id: String, name: String) = command(
        if (name.isBlank()) {
            "set-window-option -t $id automatic-rename on"
        } else {
            "rename-window -t $id ${shellQuote(name)}"
        }
    )

    /**
     * Moves window [id] past the windows [others], in order, by swapping it with each. A swap keeps the
     * current place, not the current window, so the current window is selected again after. tmux
     * doesn't announce swaps, so the windows are listed again too.
     */
    fun moveWindow(id: String, others: List<String>) {
        if (others.isEmpty()) return
        val swaps = others.map { Command("swap-window -d -s $id -t $it") }
        val current = windows.firstOrNull { it.active }?.id
        commands(*(swaps + listOfNotNull(current?.let { Command("select-window -t $it") })).toTypedArray())
        refresh()
    }

    fun killWindow(id: String) = command("kill-window -t $id")

    fun split(paneId: String, horizontal: Boolean) =
        command("split-window ${if (horizontal) "-h" else "-v"} -t $paneId")

    fun selectPane(id: String) = command("select-pane -t $id")

    fun killPane(id: String) = command("kill-pane -t $id")

    /** Zooms pane [id], or ends the zoom of its window. */
    fun zoom(id: String) = command("resize-pane -Z -t $id")

    /** Swaps pane [id] with the [next] pane or the previous one. tmux keeps it the active pane. */
    fun swapPane(id: String, next: Boolean) = command("swap-pane ${if (next) "-D" else "-U"} -t $id")

    /** Moves pane [id] to the [side] of pane [target], which shares its space with it. tmux makes [id] active. */
    fun movePane(id: String, target: String, side: Direction) = command(
        "move-pane -s $id -t $target ${if (side.horizontal) "-h" else "-v"}${if (side.before) " -b" else ""}"
    )

    /** Swaps panes [id] and [other]. With -d, the active pane stays active in its new place. */
    fun swapPanes(id: String, other: String) = command("swap-pane -d -s $id -t $other")

    fun detach() = command("detach-client")

    /** Calls [done] with the folder pane [id]'s program is in, or null if tmux doesn't know it. */
    fun paneDirectory(id: String, done: (String?) -> Unit) =
        command("display-message -p -t $id '#{pane_current_path}'") { done(it?.firstOrNull()?.ifBlank { null }) }

    /** Asks tmux for an answer, to check that the connection still works. Calls [answered] when it does. */
    fun ping(answered: () -> Unit) = command("display-message -p ping") { answered() }

    private fun command(text: String, done: (List<String>?) -> Unit = {}) = commands(Command(text, done = done))

    /** Sends [commands] on one line. tmux runs them together and answers each in turn. */
    private fun commands(vararg commands: Command) {
        val line = commands.toList()
        if (!ready) {
            queued += line
            return
        }
        while (queued.isNotEmpty()) send(queued.removeFirst())
        send(line)
    }

    private fun send(line: List<Command>, separateLines: Boolean = false) {
        if (waiting.size + line.size > MAX_WAITING) return onFull()
        val separator = if (separateLines) "\n" else " ; "
        val bytes = line.joinToString(separator, postfix = "\n") { it.text }.toByteArray()
        if (!write(bytes)) return
        val now = clock()
        line.forEach {
            it.sentAt = now
            it.startsLine = separateLines || it === line.first()
        }
        waiting += line
        if (line.any { !it.text.startsWith("send-keys ") }) {
            log.info("> " + line.joinToString(" ; ") { describeCommand(it.text) })
        }
    }

    /**
     * Returns a [snapshot] when this client looks stuck: tmux hasn't answered the attach or the oldest
     * command, or a pane has been loading, for [STALL_MS]. Returns null otherwise, and again until the
     * client recovers, so one stall gives one snapshot.
     */
    fun checkStall(): String? {
        val now = clock()
        val oldest = waiting.firstOrNull()?.sentAt
        val stalled = (!ready && now - createdAt > STALL_MS) ||
            (oldest != null && now - oldest > STALL_MS) ||
            loading.values.any { now - it.since > STALL_MS }
        if (!stalled) {
            stallLogged = false
            return null
        }
        if (stallLogged) return null
        stallLogged = true
        return snapshot()
    }

    /** This client's state, for the diagnostics log. Holds no terminal content. */
    fun snapshot(): String {
        val now = clock()
        fun ago(time: Long) = "%.1f s".format((now - time) / MILLIS_PER_SECOND)
        val oldest = waiting.firstOrNull()
        return buildString {
            append("ready=$ready, marker=${if (syncMarker != null) "waiting" else "none"}, queued=${queued.size}, ")
            append("waiting=${waiting.size}")
            oldest?.let { append(" (oldest ${ago(it.sentAt)}: ${describeCommand(it.text).take(MAX_LOGGED_CHARS)})") }
            append("\n  last line from tmux ${ago(lastLineAt)} ago, key commands $keyCommands")
            lastKeysAt?.let { append(", last ${ago(it)} ago") }
            append("\n  windows=${windows.size}, panes: ")
            append(
                panes.values.joinToString {
                    "${it.id} ${it.terminal.columns}x${it.terminal.rows} ${outputBytes[it.id] ?: 0} B"
                }
            )
            append("\n  loading: ")
            append(
                loading.entries.joinToString { (id, it) ->
                    "$id for ${ago(it.since)}, ${it.held.size()} B held"
                }.ifEmpty { "none" }
            )
            append(", paused: ${paused.ifEmpty { null } ?: "none"}, skipping: ${skipping.ifEmpty { null } ?: "none"}")
        }
    }

    private companion object {
        const val SPACE: Byte = 32
        const val BYTE_MASK = 0xFF
        const val HEX = "0123456789abcdef"
        const val KEYS_PER_COMMAND = 128
        const val PASTE_CHUNK = 8_192
        const val HISTORY_LINES = 5_000
        const val MAX_REPLY_LINES = HISTORY_LINES * 2

        /** The biggest tmux buffer passed to the clipboard. Android limits what one clip can hold. */
        const val MAX_COPY_BYTES = 256 * 1024
        const val PASTE_BUFFER = "bektty-paste"
        val BUFFER_NAME = Regex("[A-Za-z0-9_.-]+")
        const val MAX_LOADING_BYTES = 4 * 1024 * 1024
        const val MAX_WAITING = 4_096
        const val MAX_NAME = 100
        const val PAUSE_AFTER_SECONDS = 10
        const val MILLIS_PER_SECOND = 1_000.0
        const val STALL_MS = 15_000L
        const val SLOW_REPLY_MS = 1_000L
        const val MAX_LOGGED_CHARS = 200
        const val REFRESH_DELAY_MS = 50L

        // A client's name, then its session group, or its session when it isn't grouped.
        const val CLIENT_AND_GROUP = "#{client_name} #{?session_grouped,#{session_group},#{session_name}}"
        const val CLAIM_INTERVAL_NS = 2_000_000_000L
        const val LAYOUT_FIELD = 2
        const val VISIBLE_LAYOUT_FIELD = 3
        val WINDOW_ID = Regex("@[0-9]+")
        val LAYOUT_EVENTS = setOf(
            "%window-add",
            "%window-close",
            "%window-renamed",
            "%unlinked-window-add",
            "%unlinked-window-close",
            "%window-pane-changed",
            "%session-window-changed"
        )

        // An index of tmux's alert-bell hook array that leaves the user's own hooks alone.
        const val BELL_HOOK = "alert-bell[2026]"
        const val BELL_OPTION = "@bektty-bell"
        const val BELL_SUBSCRIPTION = "bektty-bell"
        const val WINDOW_FIELD = 3

        val REPLY_ENDS = setOf("%end", "%error")
        const val GUARD_FIELDS = 3
        val UNLOGGED = setOf("%begin", "%output", "%extended-output")
        val OUTPUT = "%output ".toByteArray()
        val EXTENDED_OUTPUT = "%extended-output ".toByteArray()
        val EXTENDED_DATA = " : ".toByteArray()
        const val BEGIN_FLAGS_FIELD = 3
        val VERSION = Regex("([0-9]+)\\.([0-9]+)")
        const val VERSION_MINOR_SCALE = 100
        const val MINIMUM_VERSION = 302
        val SGR = Regex("\u001b\\[[0-9;:]*m")
        const val REPAINT_STATE_FIELDS = 4
    }
}

/** [command] for the diagnostics log, with keys and pasted text replaced by their size. */
internal fun describeCommand(command: String): String = when {
    command.startsWith("send-keys ") -> {
        val fields = command.split(' ')
        val target = fields.indexOf("-t").takeIf { it >= 0 }?.let { fields.getOrNull(it + 1) }
        "send-keys -t $target <${fields.size - SEND_KEYS_FIXED_FIELDS} bytes>"
    }

    command.startsWith("set-buffer ") -> "set-buffer <${command.substringAfter(" -- ").length} chars>"

    else -> command
}

// "send-keys", "-H", "-t", and the pane, before the bytes.
private const val SEND_KEYS_FIXED_FIELDS = 4
