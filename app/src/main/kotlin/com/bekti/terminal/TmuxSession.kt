package com.bekti.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

internal data class TmuxWindow(val id: String, val label: String, val tree: SplitTree, val activePane: String)

internal class TmuxSession(
    private val host: Host,
    private val scope: CoroutineScope,
    private val send: (ByteArray) -> Unit,
    private val change: (TmuxSession) -> Unit,
    private val report: (String) -> Unit,
) {
    private data class Command(val text: String, val callback: (List<String>?) -> Unit)

    val panes = mutableMapOf<String, TerminalPane>()
    var windows = emptyList<TmuxWindow>()
        private set
    var name: String? = null
        private set
    var created: String? = null
        private set
    private var sessionId: String? = null
    private var movingWindow = false
    private var ready = false
    private var resizing: Pair<Int, Int>? = null
    private var ignoresSize = false
    private var refresh: Job? = null
    private var inFlight: Command? = null
    private var commandNumber: String? = null
    private val commands = ArrayDeque<Command>()
    private val result = mutableListOf<String>()
    private val pending = mutableMapOf<String, ByteArrayOutputStream>()

    fun accept(raw: ByteArray) {
        val text = raw.toString(Charsets.UTF_8)
        val token = text.substringBefore(' ')
        if (token == "%begin") {
            commandNumber = text.split(' ').getOrNull(2)
            result.clear()
        } else if ((token == "%end" || token == "%error") &&
            commandNumber != null && text.split(' ').getOrNull(2) == commandNumber) {
            commandNumber = null
            if (!ready) {
                ready = true
                if (token == "%end") initialize() else report("tmux could not open the workspace.")
            } else {
                val completed = inFlight
                inFlight = null
                completed?.callback?.invoke(if (token == "%end") result.toList() else null)
                sendNext()
            }
        } else if (commandNumber != null) {
            check(result.size < 12_000) { "A tmux response exceeded the history limit." }
            result += text
        } else when (token) {
            "%output", "%extended-output" -> {
                val id = text.substringAfter(' ').substringBefore(' ')
                val prefixEnd = raw.indexOf(32, raw.indexOf(32) + 1)
                val payload = if (token == "%output") prefixEnd + 1 else raw.findMarker()
                if (payload > 0) {
                    val bytes = decodeTmuxOutput(raw, payload)
                    val queue = pending[id]
                    if (queue != null) {
                        check(queue.size() + bytes.size <= 2 * 1024 * 1024) { "Too much tmux output while loading history." }
                        queue.write(bytes)
                    } else panes[id]?.receive(bytes)
                }
            }
            "%pause" -> {
                val id = text.substringAfter(' ')
                if (!id.matches(Regex("%[0-9]+"))) return
                val pane = panes[id] ?: return
                snapshot(id, pane, pane.emulator.mColumns, pane.emulator.mRows) {
                    command("refresh-client -A '$id:continue'")
                }
            }
            "%session-changed", "%session-renamed" -> {
                loadIdentity()
                queueRefresh()
            }
            "%layout-change", "%window-add", "%window-close", "%window-renamed",
            "%unlinked-window-add", "%unlinked-window-close", "%window-pane-changed",
            "%session-window-changed" -> queueRefresh()
        }
    }

    private fun ByteArray.indexOf(value: Int, after: Int): Int =
        (after until size).firstOrNull { this[it].toInt() == value } ?: -1

    private fun ByteArray.findMarker(): Int =
        (0 until size - 2).firstOrNull { this[it] == 32.toByte() && this[it + 1] == 58.toByte() &&
            this[it + 2] == 32.toByte() }?.plus(3) ?: -1

    private fun initialize() {
        command("refresh-client -f active-pane,pause-after=10")
        loadIdentity()
        refresh()
    }

    private fun loadIdentity() {
        command("display-message -p '#{session_id} #{session_created} #{session_name}'") { lines ->
            val identity = lines?.firstOrNull() ?: return@command
            val fields = identity.split(' ', limit = 3)
            sessionId = fields.getOrNull(0)?.takeIf { it.startsWith('$') && it.drop(1).all(Char::isDigit) }
            created = fields.getOrNull(1)
            name = fields.getOrNull(2)?.ifBlank { null }
            change(this)
        }
    }

    private fun queueRefresh() {
        if (refresh?.isActive == true) return
        refresh = scope.launch {
            delay(60)
            refresh()
        }
    }

    private fun refresh(onComplete: () -> Unit = {}) {
        command("list-windows -F '#{window_id} #{window_layout} #{pane_id} #{window_name}'") { lines ->
            onComplete()
            if (lines == null) return@command
            val parsed = lines.map { line ->
                val fields = line.split(' ', limit = 4)
                check(fields.size == 4 && fields[0].matches(Regex("@[0-9]+")))
                TmuxWindow(fields[0], fields[3].filterNot(Char::isISOControl).take(100),
                    parseTmuxLayout(fields[1]), fields[2])
            }
            val leaves = parsed.flatMap { it.tree.leaves() }.associateBy { it.id }
            panes.keys.retainAll(leaves.keys)
            leaves.forEach { (id, leaf) ->
                val existing = panes[id]
                val (columns, rows) = leaf.rect
                if (existing == null) {
                    val pane = TerminalPane(host, send = { key(id, it) })
                    pane.remotePaste = { text -> paste(id, text) }
                    pane.remoteKey = { named -> command("send-keys -t $id $named") }
                    panes[id] = pane
                    snapshot(id, pane, columns, rows)
                } else if (existing.emulator.mColumns != columns || existing.emulator.mRows != rows) {
                    existing.emulator.resize(columns.coerceAtLeast(2), rows.coerceAtLeast(2), 8, 16)
                    existing.scrollTo(existing.scroll)
                }
            }
            windows = parsed
            change(this)
        }
    }

    fun moveWindow(source: String, target: String): Boolean {
        val session = sessionId ?: return false
        if (movingWindow || source == target || windows.none { it.id == source } || windows.none { it.id == target })
            return false
        movingWindow = true
        fun finish(success: Boolean) {
            if (!success) report("Could not reorder the tmux tabs. Showing the current server order.")
            refresh { movingWindow = false }
        }
        fun swapThrough(remaining: List<String>) {
            val neighbor = remaining.firstOrNull()
            if (neighbor == null) {
                finish(true)
                return
            }
            command("swap-window -d -s $session:$source -t $session:$neighbor") { lines ->
                if (lines == null) finish(false) else swapThrough(remaining.drop(1))
            }
        }
        command("list-windows -t $session -F '#{window_id}'") { lines ->
            val order = lines.orEmpty()
            val from = order.indexOf(source)
            val to = order.indexOf(target)
            if (from < 0 || to < 0 || order.any { it.firstOrNull() != '@' || it.length < 2 || !it.drop(1).all(Char::isDigit) }) {
                finish(false)
            } else {
                val crossed = if (from < to) (from + 1..to).map(order::get) else (from - 1 downTo to).map(order::get)
                swapThrough(crossed)
            }
        }
        return true
    }

    private fun snapshot(id: String, pane: TerminalPane, columns: Int, rows: Int, after: () -> Unit = {}) {
        if (pending.containsKey(id)) return
        pending[id] = ByteArrayOutputStream()
        pane.status = "Loading pane"
        command("capture-pane -p -e -J -S -5000 -t $id") { active ->
            pending[id]?.reset()
            command("display-message -p -t $id '#{cursor_x} #{cursor_y} #{alternate_on} #{mouse_standard_flag} #{mouse_button_flag} #{mouse_any_flag} #{mouse_sgr_flag} #{keypad_cursor_flag} #{keypad_flag} #{bracket_paste_flag} #{pane_key_mode}'") { state ->
                val fields = state?.firstOrNull()?.split(' ').orEmpty()
                if (fields.getOrNull(2) == "1") {
                    command("capture-pane -a -p -e -q -J -t $id") { alt ->
                        loadScreen(id, pane, columns, rows, alt, active, fields, after)
                    }
                } else loadScreen(id, pane, columns, rows, active, null, fields, after)
            }
        }
    }

    private fun loadScreen(id: String, pane: TerminalPane, columns: Int, rows: Int,
        primary: List<String>?, alternate: List<String>?, fields: List<String>, after: () -> Unit,
    ) {
        pane.reset(columns, rows)
        fun write(value: String) = pane.receive(value.toByteArray())
        write("\u001b[?7h")
        if (alternate != null) {
            write(primary.orEmpty().joinToString("\r\n"))
            write("\u001b[?1049h")
            write(alternate.takeLast(rows).joinToString("\r\n"))
        } else write(primary.orEmpty().joinToString("\r\n"))
        write("\u001b[?7h\u001b[0m")
        val x = fields.getOrNull(0)?.toIntOrNull() ?: 0
        val y = fields.getOrNull(1)?.toIntOrNull() ?: 0
        write("\u001b[${y + 1};${x + 1}H")
        listOf(1000, 1002, 1003, 1006, 1).forEachIndexed { index, code ->
            if (fields.getOrNull(index + 3) == "1") write("\u001b[?${code}h")
        }
        if (fields.getOrNull(8) == "1") write("\u001b=")
        if (fields.getOrNull(9) == "1") write("\u001b[?2004h")
        pane.applicationKeyMode = fields.getOrNull(10)?.toIntOrNull() ?: 0
        val deferred = pending.remove(id)?.toByteArray()
        pane.status = if (primary == null) "Pane unavailable" else "Connected"
        if (deferred != null) pane.receive(deferred)
        after()
    }

    private fun key(id: String, bytes: ByteArray) {
        bytes.asIterable().chunked(128).forEach { chunk ->
            val hex = chunk.joinToString(" ") { "%02x".format(it.toInt() and 255) }
            command("send-keys -H -t $id $hex")
        }
    }

    private fun paste(id: String, text: String) {
        if (text.toByteArray().size > 32_768) {
            report("Paste is limited to 32 KB. Copy a smaller selection.")
            return
        }
        val encoded = quoteTmuxBuffer(text)
        val name = "android-" + java.util.UUID.randomUUID()
        command("set-buffer -b $name -- $encoded") { result ->
            if (result != null) command("paste-buffer -d -p -b $name -t $id") { pasted ->
                if (pasted == null) {
                    command("delete-buffer -b $name") {}
                    report("The pane closed before it could receive the paste.")
                }
            } else report("tmux could not prepare the paste.")
        }
    }

    fun command(text: String, callback: (List<String>?) -> Unit = { if (it == null) report("tmux could not complete that action.") }) {
        check(commands.size < 1024) { "tmux is receiving input too slowly." }
        commands.addLast(Command(text, callback))
        sendNext()
    }

    private fun sendNext() {
        if (!ready || inFlight != null) return
        val command = commands.removeFirstOrNull() ?: return
        inFlight = command
        send((command.text + "\n").toByteArray())
    }

    fun size(cols: Int, rows: Int, compact: Boolean) {
        if (ignoresSize != compact) {
            ignoresSize = compact
            command("refresh-client -f " + if (compact) "ignore-size" else "!ignore-size")
        }
        if (!compact && resizing != (cols to rows)) {
            resizing = cols to rows
            command("refresh-client -C ${cols}x$rows")
        }
    }
}
