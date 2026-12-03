package com.bekti.terminal

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal data class Prompt(
    val title: String,
    val detail: String,
    val action: String,
    val text: Boolean,
    val secret: Boolean,
    val canRemember: Boolean = false,
    var rememberPassword: Boolean = false,
    val answer: CompletableDeferred<String?> = CompletableDeferred(),
)

internal sealed interface LocalLayout {
    data class Pane(val pane: TerminalPane) : LocalLayout
    data class Split(val horizontal: Boolean, val first: LocalLayout, val second: LocalLayout,
        var ratio: Float = 0.5f) : LocalLayout
}

internal fun LocalLayout.panes(): List<TerminalPane> = when (this) {
    is LocalLayout.Pane -> listOf(pane)
    is LocalLayout.Split -> first.panes() + second.panes()
}

internal fun LocalLayout.replace(pane: TerminalPane, replacement: LocalLayout?): LocalLayout? = when (this) {
    is LocalLayout.Pane -> if (this.pane === pane) replacement else this
    is LocalLayout.Split -> {
        val first = first.replace(pane, replacement)
        val second = second.replace(pane, replacement)
        if (first == null || second == null) first ?: second else copy(first = first, second = second)
    }
}

internal data class WorkspaceTab(
    val id: String,
    val host: Host,
    val connection: String,
    val layout: LocalLayout? = null,
    val tmux: TmuxSession? = null,
    val window: TmuxWindow? = null,
    val requestedSession: String? = null,
)

private const val CTRL_SHIFT = KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON

internal data class Shortcut(val key: Int, val modifiers: Int) {
    fun label(): String = buildString {
        if (modifiers and KeyEvent.META_CTRL_ON != 0) append("Ctrl+")
        if (modifiers and KeyEvent.META_ALT_ON != 0) append("Alt+")
        if (modifiers and KeyEvent.META_SHIFT_ON != 0) append("Shift+")
        append(KeyEvent.keyCodeToString(key).removePrefix("KEYCODE_").replace('_', ' '))
    }

    companion object {
        fun from(event: KeyEvent): Shortcut? {
            if (event.isMetaPressed) return null
            return Shortcut(event.keyCode, event.modifiers and
                (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON))
        }

        fun restore(value: String): Shortcut? {
            val key = value.substringBefore(':').toIntOrNull()?.takeIf { it > 0 } ?: return null
            val modifiers = value.substringAfter(':', "").toIntOrNull() ?: return null
            if (modifiers and KeyEvent.META_META_MASK != 0) return null
            return Shortcut(key, modifiers)
        }
    }
}

internal enum class Action(val label: String, key: Int, val tabNumber: Int = 0) {
    NewTab("New tab", KeyEvent.KEYCODE_T),
    SplitRight("Split right", KeyEvent.KEYCODE_D),
    SplitDown("Split down", KeyEvent.KEYCODE_E),
    Find("Find", KeyEvent.KEYCODE_F),
    Copy("Copy", KeyEvent.KEYCODE_C),
    Paste("Paste", KeyEvent.KEYCODE_V),
    PreviousTab("Previous tab", KeyEvent.KEYCODE_PAGE_UP),
    NextTab("Next tab", KeyEvent.KEYCODE_PAGE_DOWN),
    Left("Focus left", KeyEvent.KEYCODE_DPAD_LEFT),
    Right("Focus right", KeyEvent.KEYCODE_DPAD_RIGHT),
    Up("Focus up", KeyEvent.KEYCODE_DPAD_UP),
    Down("Focus down", KeyEvent.KEYCODE_DPAD_DOWN),
    Tab1("Select tab 1", KeyEvent.KEYCODE_1, 1),
    Tab2("Select tab 2", KeyEvent.KEYCODE_2, 2),
    Tab3("Select tab 3", KeyEvent.KEYCODE_3, 3),
    Tab4("Select tab 4", KeyEvent.KEYCODE_4, 4),
    Tab5("Select tab 5", KeyEvent.KEYCODE_5, 5),
    Tab6("Select tab 6", KeyEvent.KEYCODE_6, 6),
    Tab7("Select tab 7", KeyEvent.KEYCODE_7, 7),
    Tab8("Select tab 8", KeyEvent.KEYCODE_8, 8),
    Tab9("Select tab 9", KeyEvent.KEYCODE_9, 9);

    val defaultShortcut = Shortcut(key, CTRL_SHIFT)
}

internal class Workspace(application: Application) : AndroidViewModel(application), ConnectionPrompts {
    val store = HostStore(application)
    val hosts = mutableStateListOf<Host>().apply { addAll(store.hosts()) }
    val credentials = mutableStateListOf<SshCredential>().apply { addAll(store.credentials()) }
    val tabs = mutableStateListOf<WorkspaceTab>()
    var tabId by mutableStateOf<String?>(null)
        private set
    var focused by mutableStateOf<TerminalPane?>(null)
        private set
    var prompt by mutableStateOf<Prompt?>(null)
        private set
    var notice by mutableStateOf<String?>(null)
    var fontSize by mutableIntStateOf(store.getValue("fontSize")?.toIntOrNull() ?: 14)
        private set
    var palette by mutableStateOf(store.getValue("palette") ?: "Slate")
        private set
    var previewMultiline by mutableStateOf(store.getValue("previewMultiline") != "false")
        private set
    var inactivePaneDim by mutableIntStateOf(store.getValue("inactivePaneDim")?.toIntOrNull()?.coerceIn(0, 60) ?: 30)
        private set
    val bindings = mutableStateMapOf<Action, Shortcut?>().apply {
        Action.entries.forEach { action ->
            val stored = store.getValue("shortcut:${action.name}")
            put(action, if (stored == null) action.defaultShortcut else Shortcut.restore(stored))
        }
    }
    private val promptLock = Mutex()
    private val jobs = mutableMapOf<String, Job>()
    private val streams = mutableMapOf<String, TerminalStream>()
    private val paneIds = mutableMapOf<TerminalPane, String>()
    private val closed = mutableSetOf<String>()
    private val tmuxFocus = mutableMapOf<String, String>()

    val activeTab get() = tabs.firstOrNull { it.id == tabId }
    val activePanes get() = activeTab?.let { tab ->
        tab.layout?.panes() ?: tab.window?.tree?.leaves()?.mapNotNull { tab.tmux?.panes?.get(it.id) }
    }.orEmpty()

    fun openHost(host: Host) {
        val matching = tabs.filter { tab -> tab.panes.any { it.host.id == host.id && it.status != "Disconnected" &&
            it.status != "Workspace closed" && it.status != "Workspace ended" } }
        val existing = matching.firstOrNull { it.id == tabId } ?: matching.firstOrNull()
        if (existing != null) {
            select(existing.id)
            if (focused?.host?.id != host.id) focus(existing.panes.firstOrNull { it.host.id == host.id })
            return
        }
        disconnectHostNow(host)
        open(host)
    }

    fun hostStatus(host: Host): String? {
        val panes = tabs.flatMap { it.panes }.filter { it.host.id == host.id }
        return when {
            panes.any { it.status == "Connected" } -> "Connected"
            panes.any { it.status == "Connecting" || it.status == "Loading pane" } -> "Connecting"
            panes.isNotEmpty() -> "Disconnected"
            else -> null
        }
    }

    private val WorkspaceTab.panes: List<TerminalPane> get() = layout?.panes()
        ?: window?.tree?.leaves()?.mapNotNull { tmux?.panes?.get(it.id) }.orEmpty()

    fun changeFont(delta: Int) {
        fontSize = (fontSize + delta).coerceIn(9, 30)
        store.putValue("fontSize", fontSize.toString())
    }

    fun changePalette(value: String) {
        palette = value
        store.putValue("palette", value)
    }

    fun changePastePreview(enabled: Boolean) {
        previewMultiline = enabled
        store.putValue("previewMultiline", enabled.toString())
    }

    fun changeInactivePaneDim(value: Int) {
        inactivePaneDim = value.coerceIn(0, 60)
        store.putValue("inactivePaneDim", inactivePaneDim.toString())
    }

    fun bind(action: Action, shortcut: Shortcut?): Boolean {
        if (shortcut != null && bindings.any { (other, binding) -> other != action && shortcut == binding }) {
            notice = "That shortcut is already assigned."
            return false
        }
        bindings[action] = shortcut
        store.putValue("shortcut:${action.name}", shortcut?.let { "${it.key}:${it.modifiers}" } ?: "0")
        return true
    }

    fun resetShortcuts() {
        store.clearShortcuts()
        Action.entries.forEach { bindings[it] = it.defaultShortcut }
    }

    fun save(host: Host, password: String? = null): Boolean {
        val updated = hosts.toMutableList()
        val index = updated.indexOfFirst { it.id == host.id }
        if (index < 0) updated.add(host) else updated[index] = host
        try {
            store.save(updated, host, password)
        } catch (_: java.security.GeneralSecurityException) {
            notice = "Could not save the password on this device."
            return false
        }
        if (index < 0) hosts.add(host) else hosts[index] = host
        return true
    }

    fun removeHost(host: Host) {
        disconnectHostNow(host)
        hosts.removeAll { it.id == host.id }
        store.save(hosts)
        if (store.getValue("resumeHost") == host.id) store.putValue("resumeHost", null)
    }

    suspend fun importCredential(replacement: SshCredential?, uri: Uri): SshCredential =
        storeCredential {
            val resolver = getApplication<Application>().contentResolver
            val credential = replacement ?: SshCredential(label = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?.filterNot(Char::isISOControl)?.trim()?.take(80)?.takeIf(String::isNotBlank) ?: "SSH key")
            val buffer = ByteArray(65_537)
            try {
                val count = checkNotNull(resolver.openInputStream(uri)) { "Could not open that file." }.use { stream ->
                    var size = 0
                    while (size < buffer.size) {
                        val read = stream.read(buffer, size, buffer.size - size)
                        if (read < 0) break
                        size += read
                    }
                    size
                }
                require(count < buffer.size) { "The private key is too large." }
                val bytes = buffer.copyOf(count)
                try { store.importKey(credential, bytes, replacing = replacement != null) } finally { bytes.fill(0) }
            } finally { buffer.fill(0) }
            credential
        }

    suspend fun importPastedCredential(label: String, replacement: SshCredential?, text: CharSequence): SshCredential =
        storeCredential {
            require(text.length <= 65_536) { "The private key is too large." }
            val credential = replacement ?: SshCredential(label = label.trim())
            val bytes = text.toString().trim().toByteArray()
            try {
                require(bytes.size <= 65_536) { "The private key is too large." }
                store.importKey(credential, bytes, replacing = replacement != null)
            } finally { bytes.fill(0) }
            credential
        }

    private suspend fun storeCredential(write: () -> SshCredential): SshCredential {
        try {
            return withContext(Dispatchers.IO) { write() }
        } finally {
            withContext(NonCancellable + Dispatchers.Main.immediate) { updateCredentials() }
        }
    }

    fun renameCredential(credential: SshCredential) {
        store.renameCredential(credential)
        updateCredentials()
    }

    fun removeCredential(credential: SshCredential) {
        val updatedHosts = hosts.map { if (it.credentialId == credential.id) it.copy(credentialId = null) else it }
        store.removeCredential(credential.id, updatedHosts)
        hosts.clear()
        hosts.addAll(updatedHosts)
        updateCredentials()
    }

    private fun updateCredentials() {
        credentials.clear()
        credentials.addAll(store.credentials())
    }

    fun trustedFingerprint(host: Host) = store.getValue("fingerprint:${host.address.lowercase()}:${host.port}")

    fun forgetFingerprint(host: Host) = store.putValue("fingerprint:${host.address.lowercase()}:${host.port}", null)

    override suspend fun confirm(title: String, detail: String, action: String): Boolean =
        show(Prompt(title, detail, action, text = false, secret = false)) != null

    override suspend fun ask(title: String, detail: String, secret: Boolean): String? =
        show(Prompt(title, detail, "Continue", text = true, secret = secret))

    override suspend fun askPassword(host: Host): PasswordResponse? {
        val request = Prompt("SSH password", "${host.user}@${host.address}", "Connect",
            text = true, secret = true, canRemember = true)
        return show(request)?.let { PasswordResponse(it, request.rememberPassword) }
    }

    override fun passwordSaveFailed() {
        viewModelScope.launch { notice = "Connected, but the password could not be saved." }
    }

    private suspend fun show(request: Prompt): String? = withContext(Dispatchers.Main) {
        promptLock.withLock {
            prompt = request
            try { request.answer.await() } finally { prompt = null }
        }
    }

    fun open(host: Host, session: String? = host.workspace.takeIf { host.tmuxIntegration },
        resume: Boolean = false, savedCreation: String? = null, activate: Boolean = true) {
        val id = UUID.randomUUID().toString()
        val pane = TerminalPane(host)
        tabs.add(WorkspaceTab(id, host, id, LocalLayout.Pane(pane), requestedSession = session))
        if (activate) select(id)
        connect(id, pane, session, resume, savedCreation)
    }

    private fun connect(id: String, pane: TerminalPane, session: String?, resume: Boolean, savedCreation: String?) {
        paneIds[pane] = id
        jobs[id] = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            var stream: TerminalStream? = null
            var tmux: TmuxSession? = null
            // Use one serialized sender for terminal input and tmux commands.
            val writes = Channel<ByteArray>(256)
            fun send(data: ByteArray) {
                if (!writes.trySend(data).isSuccess) notice = "The connection is busy. Try the input again."
            }
            pane.send = ::send
            try {
                val savedHost = hosts.firstOrNull { it.id == pane.host.id }
                val sameServer = savedHost != null && savedHost.address == pane.host.address &&
                    savedHost.port == pane.host.port && savedHost.user == pane.host.user
                val authHost = if (sameServer) pane.host.copy(credentialId = savedHost.credentialId) else pane.host
                val client = sshConnect(authHost, store, this@Workspace)
                var plain = session == null
                val target = session?.let { shellQuote("=$it") }
                val targetPane = session?.let { shellQuote("=$it:") }
                val tmuxCommand = if (session == null) null else if (!resume) {
                    "tmux -CC new-session -A -s ${shellQuote(session)}"
                } else if (savedCreation?.all(Char::isDigit) == true) {
                    "if [ \"\$(tmux display-message -p -t $targetPane '#{session_created}' 2>/dev/null)\" = ${shellQuote(savedCreation)} ]; then exec tmux -CC attach-session -t $target; else printf '\\033]777;workspace-missing\\007'; fi"
                } else "tmux -CC attach-session -t $target"
                // Use the terminal's own command channel so the startup check also works on servers
                // that allow only one session per SSH connection.
                val command = tmuxCommand?.let {
                    val fallback = """printf '\033]777;tmux-unavailable\007'; exec "${'$'}{SHELL:-/bin/sh}" -l"""
                    shellQuote("if command -v tmux >/dev/null 2>&1; then $it; else $fallback; fi").let { script ->
                        "sh -c $script"
                    }
                }
                var missing = false
                try {
                    val columns = pane.emulator.mColumns
                    val rows = pane.emulator.mRows
                    withContext(Dispatchers.IO) {
                        stream = if (pane.host.eternal) {
                            EternalStream.open(client, pane.host, command, columns, rows)
                        } else {
                            val channel = checkNotNull(client.openSession()) { "Could not allocate an SSH session." }
                            check(channel.requestPty("xterm-256color", columns, rows)) { "The server refused a terminal." }
                            check(if (command == null) channel.requestShell() else channel.requestExec(command)) { "The server refused the shell command." }
                            SshStream(client, channel)
                        }
                    }
                } catch (failure: Throwable) {
                    withContext(NonCancellable) { client.disconnect() }
                    throw failure
                }
                val terminal = checkNotNull(stream)
                streams[id] = terminal
                pane.status = "Connected"
                var startup = ""
                val writer = launch {
                    try { for (data in writes) terminal.write(data) }
                    catch (failure: CancellationException) { throw failure }
                    catch (failure: Exception) { terminal.close() }
                }
                var sizeJob: Job? = null
                pane.resizeRemote = { columns, rows ->
                    sizeJob?.cancel()
                    sizeJob = launch { terminal.resize(columns, rows) }
                }
                val framing = ControlFraming(
                    shell = { bytes ->
                        if (!plain && tmux == null) {
                            val output = startup + bytes.toString(Charsets.UTF_8)
                            startup = output.takeLast(64)
                            if ("\u001b]777;tmux-unavailable\u0007" in output) {
                                plain = true
                                notice = "tmux is unavailable. Opened a plain shell."
                                val index = tabs.indexOfFirst { it.id == id }
                                if (index >= 0) tabs[index] = tabs[index].copy(requestedSession = null)
                            } else if (resume && "\u001b]777;workspace-missing\u0007" in output) {
                                missing = true
                            }
                        }
                        pane.receive(bytes)
                    },
                    enter = { tmux = TmuxSession(pane.host, this, ::send, { updateRemote(id, pane, it) }, { notice = it }) },
                    line = { tmux?.accept(it) },
                    leave = {
                        val old = tmux
                        tmux = null
                        if (old != null && plain && id !in closed) {
                            closeRemoteTabs(id)
                            tabs.add(WorkspaceTab(id, pane.host, id, LocalLayout.Pane(pane)))
                            select(id)
                        }
                    },
                )
                try {
                    while (true) framing.receive(terminal.read() ?: break)
                } finally {
                    writer.cancel()
                    sizeJob?.cancel()
                }
                val remote = tmux
                val remoteName = remote?.name
                val remoteCreation = remote?.created
                if (remote != null) {
                    remote.panes.values.forEach { it.status = "Disconnected" }
                    if (id !in closed && remoteName != null && hosts.any { it.id == pane.host.id }) {
                        notice = "Connection lost. Reconnecting to $remoteName…"
                        val activate = activeTab?.connection == id
                        closeRemoteTabs(id)
                        open(pane.host, remoteName, resume = true, savedCreation = remoteCreation, activate = activate)
                    }
                } else if (resume && missing) {
                    pane.status = "Workspace ended"
                    if (confirm("Workspace ended", "The previous tmux workspace is no longer running.", "Create workspace")) {
                        removeConnection(id)
                        open(pane.host, session)
                    }
                } else pane.status = if (plain) "Disconnected" else "Workspace closed"
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                pane.status = "Disconnected"
                val remote = tmux
                remote?.panes?.values?.forEach { it.status = "Disconnected" }
                pane.connectionError = failure.message ?: "Connection failed."
                notice = pane.connectionError
                val name = remote?.name
                if (name != null && id !in closed && hosts.any { it.id == pane.host.id }) {
                    val activate = activeTab?.connection == id
                    closeRemoteTabs(id)
                    open(pane.host, name, resume = true, savedCreation = remote.created, activate = activate)
                }
            } finally {
                pane.resizeRemote = { _, _ -> }
                writes.close()
                withContext(NonCancellable) { stream?.close() }
                streams.remove(id)
                jobs.remove(id)
                paneIds.remove(pane)
                closed.remove(id)
            }
        }
        jobs.getValue(id).start()
    }

    private fun updateRemote(id: String, origin: TerminalPane, remote: TmuxSession) {
        if (id in closed || remote.windows.isEmpty()) return
        val index = tabs.indexOfFirst { it.connection == id }.let { if (it < 0) tabs.size else it }
        val prior = tabs.filter { it.connection == id }.map { it.id }
        val active = tabId in prior
        val selected = tabId
        tabs.removeAll { it.connection == id }
        val newTabs = remote.windows.map { WorkspaceTab("$id:${it.id}", origin.host, id, tmux = remote, window = it) }
        tabs.addAll(index.coerceAtMost(tabs.size), newTabs)
        if (active || tabId == null) {
            val savedWindow = store.getValue("resumeWindow").takeIf { store.getValue("resumeHost") == origin.host.id &&
                store.getValue("resumeCreated") == remote.created }
            val preferred = newTabs.firstOrNull { it.id == selected } ?: newTabs.firstOrNull { it.window?.id == savedWindow }
            select((preferred ?: newTabs.first()).id)
        }
    }

    private fun closeRemoteTabs(connection: String) {
        val activeIndex = tabs.indexOfFirst { it.connection == connection }
        val active = activeTab?.connection == connection
        tabs.removeAll { it.connection == connection }
        if (active) select(tabs.getOrNull(activeIndex)?.id ?: tabs.lastOrNull()?.id)
    }

    fun select(id: String?) {
        tabId = id
        val tab = activeTab
        if (tab?.window != null && tab.tmux != null) {
            val remembered = tmuxFocus[tab.id] ?: store.getValue("resumePane").takeIf {
                store.getValue("resumeHost") == tab.host.id && store.getValue("resumeCreated") == tab.tmux.created &&
                    store.getValue("resumeWindow") == tab.window.id
            }
            val leaves = tab.window.tree.leaves()
            val pane = leaves.firstOrNull { it.id == remembered } ?: leaves.firstOrNull { it.id == tab.window.activePane }
                ?: leaves.first()
            focus(tab.tmux.panes[pane.id])
            tab.tmux.name?.takeIf { hosts.any { host -> host.id == tab.host.id } }?.let {
                store.putValue("resumeHost", tab.host.id)
                store.putValue("resumeSession", it)
                store.putValue("resumeCreated", tab.tmux.created)
                store.putValue("resumeWindow", tab.window.id)
            }
        } else focus(focused.takeIf { it in activePanes } ?: activePanes.firstOrNull())
    }

    fun focus(pane: TerminalPane?) {
        if (pane === focused || (pane != null && pane !in activePanes)) return
        focused?.focused = false
        focused = pane
        pane?.focused = true
        val tab = activeTab
        if (tab?.tmux != null && pane != null) {
            val identifier = tab.tmux.panes.entries.firstOrNull { it.value === pane }?.key ?: return
            tmuxFocus[tab.id] = identifier
            store.putValue("resumePane", identifier)
        }
    }

    fun canMoveTab(from: WorkspaceTab, to: WorkspaceTab): Boolean = when {
        from.id == to.id -> false
        from.tmux != null -> from.connection == to.connection && to.tmux != null
        from.requestedSession != null -> false
        else -> true
    }

    fun moveTab(fromId: String, toId: String): Boolean {
        val from = tabs.indexOfFirst { it.id == fromId }
        val to = tabs.indexOfFirst { it.id == toId }
        val source = tabs.getOrNull(from) ?: return false
        val target = tabs.getOrNull(to) ?: return false
        if (!canMoveTab(source, target)) return false
        val remote = source.tmux
        if (remote != null) {
            return remote.moveWindow(checkNotNull(source.window).id, checkNotNull(target.window).id)
        }
        val end = if (target.tmux == null) to else if (from < to) {
            tabs.indexOfLast { it.connection == target.connection }
        } else tabs.indexOfFirst { it.connection == target.connection }
        tabs.removeAt(from)
        tabs.add(end, source)
        return true
    }

    fun nextTab(delta: Int) {
        if (tabs.isEmpty()) return
        val current = tabs.indexOfFirst { it.id == tabId }
        select(tabs[(current + delta).mod(tabs.size)].id)
    }

    fun movePane(direction: Direction) {
        val tab = activeTab ?: return
        val pane = focused ?: return
        val leaf = tab.window?.tree?.leaves()?.firstOrNull { tab.tmux?.panes?.get(it.id) === pane }
        if (leaf == null) {
            val list = activePanes
            val index = list.indexOf(pane)
            if (list.isNotEmpty()) focus(list[(index + if (direction == Direction.Left || direction == Direction.Up) -1 else 1).mod(list.size)])
            return
        }
        val centerX = leaf.rect.x + leaf.rect.columns / 2f
        val centerY = leaf.rect.y + leaf.rect.rows / 2f
        val candidate = tab.window.tree.leaves().filter { other ->
            when (direction) {
                Direction.Left -> other.rect.x + other.rect.columns <= leaf.rect.x
                Direction.Right -> other.rect.x >= leaf.rect.x + leaf.rect.columns
                Direction.Up -> other.rect.y + other.rect.rows <= leaf.rect.y
                Direction.Down -> other.rect.y >= leaf.rect.y + leaf.rect.rows
            }
        }.minByOrNull { other ->
            kotlin.math.abs(other.rect.x + other.rect.columns / 2f - centerX) +
                kotlin.math.abs(other.rect.y + other.rect.rows / 2f - centerY)
        }
        candidate?.let { focus(tab.tmux?.panes?.get(it.id)) }
    }

    fun newTab() {
        val tab = activeTab ?: return
        val remote = tab.tmux
        if (remote == null) open(tab.host, null)
        else remote.command("new-window -P -F '#{window_id}'") { lines ->
            val id = lines?.firstOrNull() ?: return@command
            viewModelScope.launch {
                repeat(25) {
                    val next = tabs.firstOrNull { it.id == "${tab.connection}:$id" }
                    if (next != null) { select(next.id); return@launch }
                    kotlinx.coroutines.delay(40)
                }
            }
        }
    }

    fun split(horizontal: Boolean, host: Host? = null) {
        val tab = activeTab ?: return
        val pane = focused ?: return
        val remote = tab.tmux
        if (remote != null) {
            val id = remote.panes.entries.firstOrNull { it.value === pane }?.key ?: return
            remote.command("split-window ${if (horizontal) "-h" else "-v"} -t $id")
        } else {
            val replacement = TerminalPane(host ?: pane.host)
            val split = LocalLayout.Split(horizontal, LocalLayout.Pane(pane), LocalLayout.Pane(replacement))
            val current = tab.layout?.replace(pane, split) ?: return
            tabs[tabs.indexOf(tab)] = tab.copy(layout = current)
            focus(replacement)
            connect(UUID.randomUUID().toString(), replacement, null, false, null)
        }
    }

    fun closeTab(tab: WorkspaceTab) {
        viewModelScope.launch {
            if (tab.tmux != null && tab.window != null) {
                if (confirm("End tmux window?", "Processes in ${tab.window.label} will stop.", "End window") &&
                    tabs.any { it.id == tab.id }) tab.tmux.command("kill-window -t ${tab.window.id}")
            } else if (confirm("Disconnect this tab?", "Closing these shells may stop their running work.", "Disconnect")) {
                val current = tabs.firstOrNull { it.id == tab.id } ?: return@launch
                if (current.tmux != null) return@launch
                current.panes.forEach(::stopPane)
                val index = tabs.indexOf(current)
                tabs.remove(current)
                if (tabId == current.id) select(tabs.getOrNull(index)?.id ?: tabs.lastOrNull()?.id)
            }
        }
    }

    fun closeFocusedPane() {
        val tab = activeTab ?: return
        val pane = focused ?: return
        if (tab.panes.size < 2) return
        viewModelScope.launch {
            if (!confirm("Close this pane?", "Work running in this pane may stop.", "Close pane")) return@launch
            val current = tabs.firstOrNull { it.id == tab.id } ?: return@launch
            if (pane !in current.panes || current.panes.size < 2) return@launch
            val remote = current.tmux
            if (remote != null) {
                val id = remote.panes.entries.firstOrNull { it.value === pane }?.key ?: return@launch
                remote.command("kill-pane -t $id")
            } else {
                val updated = current.layout?.replace(pane, null) ?: return@launch
                stopPane(pane)
                tabs[tabs.indexOf(current)] = current.copy(host = updated.panes().first().host, layout = updated)
                if (tabId == current.id && focused === pane) focus(updated.panes().first())
            }
        }
    }

    fun disconnectTab(tab: WorkspaceTab) {
        if (tab.tmux != null) detach(tab) else closeTab(tab)
    }

    fun detach(tab: WorkspaceTab? = activeTab) {
        if (tab == null) return
        val remote = tab.tmux ?: return
        if (tab.connection in closed) return
        closed.add(tab.connection)
        remote.command("detach-client") {
            streams[tab.connection]?.abort()
            jobs[tab.connection]?.cancel()
        }
        closeRemoteTabs(tab.connection)
    }

    fun disconnectHost(host: Host) {
        viewModelScope.launch {
            if (tabs.any { it.tmux == null && it.panes.any { pane -> pane.host.id == host.id } } &&
                !confirm("Disconnect ${host.label}?", "Closing its plain shells may stop their running work.", "Disconnect")) return@launch
            disconnectHostNow(host)
        }
    }

    private fun disconnectHostNow(host: Host) {
        tabs.filter { it.tmux != null && it.host.id == host.id }.distinctBy { it.connection }.forEach(::detach)
        tabs.filter { it.tmux == null }.forEach { tab ->
            val removed = tab.panes.filter { it.host.id == host.id }
            if (removed.isEmpty()) return@forEach
            var layout = tab.layout
            removed.forEach { pane -> stopPane(pane); layout = layout?.replace(pane, null) }
            val index = tabs.indexOf(tab)
            val first = layout
            if (first == null) tabs.removeAt(index)
            else tabs[index] = tab.copy(host = first.panes().first().host, layout = first)
            if (tabId == tab.id) select(if (first != null) tab.id else tabs.getOrNull(index)?.id ?: tabs.lastOrNull()?.id)
        }
    }

    private fun stopPane(pane: TerminalPane) {
        paneIds[pane]?.let { id ->
            closed.add(id)
            streams[id]?.abort()
            jobs[id]?.cancel()
        }
    }

    fun reconnect() {
        val tab = activeTab ?: return
        val session = tab.tmux?.name ?: tab.requestedSession
        val saved = store.getValue("resumeHost") == tab.host.id && store.getValue("resumeSession") == session
        val created = tab.tmux?.created ?: if (saved) store.getValue("resumeCreated") else null
        removeConnection(tab.connection)
        open(tab.host, session, resume = created != null, savedCreation = created)
    }

    override fun onCleared() {
        streams.values.forEach { it.abort() }
        super.onCleared()
    }

    private fun removeConnection(id: String) {
        closeRemoteTabs(id)
        closed.add(id)
        streams[id]?.abort()
        jobs[id]?.cancel()
    }
}
