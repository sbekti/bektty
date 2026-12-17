package com.bekti.bektty.ui.terminal

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.KeyEvent
import android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.bekti.bektty.MainActivity
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.session.InputIssue
import com.bekti.bektty.session.RemoteFile
import com.bekti.bektty.session.Status
import com.bekti.bektty.session.Tab
import com.bekti.bektty.session.Uploads
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.session.serverPort
import com.bekti.bektty.session.withPort
import com.bekti.bektty.terminal.Ghostty
import com.bekti.bektty.terminal.KeySequence
import com.bekti.bektty.terminal.StickyModifiers
import com.bekti.bektty.terminal.TerminalPane
import com.bekti.bektty.terminal.TerminalScheme
import com.bekti.bektty.terminal.TerminalView
import com.bekti.bektty.terminal.hasHardwareKeyboard
import com.bekti.bektty.terminal.neighbor
import com.bekti.bektty.terminal.openLink
import com.bekti.bektty.terminal.terminalTypeface
import com.bekti.bektty.ui.components.ConfirmDialog
import com.bekti.bektty.ui.components.DisconnectDialog
import com.bekti.bektty.ui.components.TooltipIconButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/** A confirmation for an action that stops programs. */
private sealed interface Confirm {
    data class CloseTab(val tab: Tab) : Confirm

    data class ClosePane(val tab: Tab, val paneId: String) : Confirm

    data object Disconnect : Confirm

    data class Paste(val pane: TerminalPane, val text: String) : Confirm
}

/**
 * A host's terminals. Back leaves them running. Disconnect, or Detach with tmux, ends the workspace,
 * after which the screen closes.
 */
@Composable
fun TerminalScreen(
    workspace: Workspace,
    settings: Settings,
    onSettings: ((Settings) -> Settings) -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    val scheme = remember(settings.colorScheme) { TerminalScheme.byId(settings.colorScheme) }
    CompositionLocalProvider(LocalTerminalScheme provides scheme) {
        TerminalContent(workspace, settings, onSettings, onOpenSettings, onBack)
    }
}

@Composable
private fun TerminalContent(
    workspace: Workspace,
    settings: Settings,
    onSettings: ((Settings) -> Settings) -> Unit,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit
) {
    val fontSize = settings.fontSize
    val onFontSize = { size: Int -> onSettings { it.copy(fontSize = size) } }
    val keyboard = LocalConfiguration.current.hasHardwareKeyboard()
    val showExtraKeys = !keyboard || settings.extraKeysWithKeyboard
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var finding by rememberSaveable { mutableStateOf(false) }
    var fullScreen by rememberSaveable { mutableStateOf(false) }
    var view by remember { mutableStateOf<TerminalView?>(null) }
    val modifiers = remember { StickyModifiers() }
    var panelOpen by rememberSaveable { mutableStateOf(false) }
    var panelTab by rememberSaveable { mutableStateOf(ShortcutTab.ClaudeCode) }
    val extraKeys = remember(settings.extraKeys, settings.customKeys) {
        ExtraKey.resolve(settings.extraKeys, settings.customKeys)
    }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }
    val hostName = workspace.host.displayName
    val copiedMessage = stringResource(R.string.remote_copied, hostName)
    val uploadingMessage = stringResource(R.string.upload_progress)
    var forwarding by rememberSaveable { mutableStateOf(false) }
    // The tab whose focused pane the next touch moves, after Move pane in the menu.
    var movingIn by remember { mutableStateOf<Tab?>(null) }
    val selected = workspace.selected
    val moving = selected != null && movingIn == selected && selected.canMovePanes
    val moveHint = stringResource(R.string.move_pane_hint)
    val cancelLabel = stringResource(R.string.cancel)
    val openLabel = stringResource(R.string.open)
    val typePathLabel = stringResource(R.string.type_path)
    DarkSystemBars(LocalTerminalScheme.current.dark)

    // Moving ends when another tab shows or no other pane is left, and the hint goes with it.
    LaunchedEffect(moving) {
        if (!moving) {
            movingIn = null
        } else if (snackbar.showSnackbar(moveHint, cancelLabel, duration = SnackbarDuration.Indefinite) ==
            SnackbarResult.ActionPerformed
        ) {
            movingIn = null
        }
    }

    fun send(sequence: KeySequence) {
        val input = view?.input ?: return
        scope.launch { input.play(sequence) }
    }

    /**
     * Runs [work] on the server while [progress] shows, then shows [failed] with the reason if it fails.
     * A [transfer] shows as a progress bar, with Cancel, which stops [work].
     */
    fun withProgress(
        progress: String,
        failed: (reason: String) -> String,
        transfer: TransferProgress? = null,
        work: suspend () -> Unit
    ) {
        scope.launch {
            val running = coroutineContext.job
            val showing = launch {
                val result = if (transfer == null) {
                    snackbar.showSnackbar(progress, duration = SnackbarDuration.Indefinite)
                } else {
                    snackbar.showSnackbar(TransferVisuals(progress, cancelLabel, transfer))
                }
                if (result == SnackbarResult.ActionPerformed) running.cancel()
            }
            val failure = try {
                work()
                null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                error
            } finally {
                showing.cancel()
            }
            failure?.let { snackbar.showSnackbar(failed(resources.toolFailure(it, hostName))) }
        }
    }

    // Uploads the file, then types its path, as dropping a file on a desktop terminal does.
    fun pasteFile(uri: Uri, done: () -> Unit = {}) {
        val pane = workspace.selected?.focused ?: return done()
        withProgress(uploadingMessage, { resources.getString(R.string.upload_failed, it) }) {
            val file = try {
                context.readFile(uri)
            } finally {
                done()
            }
            pane.paste(Uploads.quote(workspace.tools.upload(file.bytes, file.name, workspace.host.uploadFolder)) + " ")
        }
    }

    // Says that a transfer finished, with [actionLabel] doing [action]. A message with an action stays until
    // dismissed unless it has a duration, and would hold back the next one.
    fun finished(message: String, actionLabel: String, action: () -> Unit) {
        scope.launch {
            if (snackbar.showSnackbar(message, actionLabel, duration = SnackbarDuration.Long) ==
                SnackbarResult.ActionPerformed
            ) {
                action()
            }
        }
    }

    // Saves the server file at [path] where the user chose, then offers to open it, as browsers do.
    fun download(file: RemoteFile, uri: Uri) {
        val name = file.path.substringAfterLast('/')
        val progress = resources.getString(R.string.download_progress, name)
        val transfer = TransferProgress(file.size)
        withProgress(progress, { resources.getString(R.string.download_failed, name, it) }, transfer) {
            context.saveDownload(workspace.tools, file.path, uri) { transfer.done = it }
            finished(resources.getString(R.string.download_saved, name), openLabel) {
                if (!context.openDocument(uri)) {
                    scope.launch { snackbar.showSnackbar(resources.getString(R.string.download_no_app, name)) }
                }
            }
        }
    }

    // Sends the picked file to [path] on the server, then offers to type that path for a program to use.
    fun upload(file: PickedFile, path: String, replace: Boolean) {
        val progress = resources.getString(R.string.upload_progress_named, file.name)
        val transfer = TransferProgress(file.size)
        withProgress(progress, { resources.getString(R.string.upload_failed_named, file.name, it) }, transfer) {
            context.sendUpload(workspace.tools, file.uri.toUri(), path, replace) { transfer.done = it }
            finished(resources.getString(R.string.upload_done, file.name), typePathLabel) {
                workspace.selected?.focused?.paste(Uploads.quote(path) + " ")
            }
        }
    }

    // The file picked to upload, while the upload dialog shows.
    var uploading by rememberSaveable { mutableStateOf<PickedFile?>(null) }

    // Android's file picker, where Photos, Downloads, and Drive are all sources.
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch { uploading = context.pickedFile(uri) }
    }

    // Agents print the paths of files they make, so a path selected in the terminal is the likely one.
    fun selectedPath(): String = view?.selectedText()?.trim()?.trim('\'', '"', '`')?.takeUnless { '\n' in it }.orEmpty()

    // The download dialog's starting text while it shows, and then the server file being saved, while
    // Android's save picker shows.
    var downloadDialog by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by rememberSaveable { mutableStateOf<RemoteFile?>(null) }
    val saveFile = rememberLauncherForActivityResult(SaveDocument()) { uri ->
        val file = saving
        saving = null
        if (uri != null && file != null) download(file, uri)
    }

    fun paste() {
        val pane = workspace.selected?.focused ?: return
        val clip = clipboard.primaryClip?.takeIf { it.itemCount > 0 } ?: return
        // A copied file, such as an image or a PDF, comes as a link to its content. Text has none.
        clip.getItemAt(0).uri?.let { return pasteFile(it) }
        val text = clip.getItemAt(0).coerceToText(context)?.toString()
        if (text.isNullOrEmpty()) return
        val lines = text.contains('\n') || text.contains('\r')
        if (lines && settings.confirmPaste) confirm = Confirm.Paste(pane, text) else pane.paste(text)
    }

    fun copy(text: String, remote: Boolean) {
        if (remote && !settings.remoteCopy) return
        val clip = ClipData.newPlainText(hostName, text)
        // Programs on the server may copy secrets, such as tokens, which Android would show in its preview.
        if (remote && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        clipboard.setPrimaryClip(clip)
        // Android 13 and later show their own confirmation.
        if (remote && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            scope.launch { snackbar.showSnackbar(copiedMessage) }
        }
    }

    // A link to a port on the server, such as a dev server's, opens through a forward to this device.
    fun openLink(link: String) {
        val port = serverPort(link) ?: return run { context.openLink(link) }
        val progress = resources.getString(R.string.port_forwarding_progress, port)
        withProgress(progress, { resources.getString(R.string.port_failed, port.toString(), it) }) {
            context.openLink(withPort(link, workspace.forward(port)))
        }
    }

    fun closeFind() {
        finding = false
        view?.requestFocus()
    }

    fun run(shortcut: Shortcut) {
        val tab = workspace.selected
        when (shortcut) {
            Shortcut.NewTab -> workspace.newTab()

            Shortcut.Close -> tab?.let {
                confirm =
                    if (it.panes.size > 1 || it.zoomed) Confirm.ClosePane(it, it.focusedId) else Confirm.CloseTab(it)
            }

            Shortcut.NextTab -> workspace.selectRelative(1)

            Shortcut.PreviousTab -> workspace.selectRelative(-1)

            is Shortcut.GoToTab -> workspace.tabs.getOrNull(shortcut.index)?.let(workspace::select)

            Shortcut.LastTab -> workspace.tabs.lastOrNull()?.let(workspace::select)

            Shortcut.SplitRight -> workspace.split(horizontal = true)

            Shortcut.SplitDown -> workspace.split(horizontal = false)

            Shortcut.Zoom -> workspace.zoom()

            is Shortcut.SwapPane -> workspace.swapPane(shortcut.next)

            is Shortcut.FocusPane -> tab?.let { it.tree.neighbor(it.focusedId, shortcut.direction) }
                ?.let { workspace.focus(tab, it) }

            Shortcut.Copy -> view?.copySelection()

            Shortcut.Paste -> paste()

            Shortcut.Find -> finding = true

            Shortcut.Larger -> onFontSize((fontSize + 1).coerceAtMost(TerminalView.MAX_FONT_SP))

            Shortcut.Smaller -> onFontSize((fontSize - 1).coerceAtLeast(TerminalView.MIN_FONT_SP))

            Shortcut.DefaultSize -> onFontSize(Settings.DEFAULT_FONT_SIZE)

            Shortcut.Hosts -> onBack()

            Shortcut.MoveTabLeft -> tab?.let { workspace.move(it, workspace.tabs.indexOf(it) - 1) }

            Shortcut.MoveTabRight -> tab?.let { workspace.move(it, workspace.tabs.indexOf(it) + 1) }

            Shortcut.FullScreen -> fullScreen = !fullScreen
        }
    }

    // Held keys repeat, but each shortcut runs once.
    fun shortcutKey(event: KeyEvent): Boolean {
        val shortcut = Shortcut.of(event) ?: return false
        if (event.repeatCount == 0) run(shortcut)
        return true
    }

    KeyboardShortcuts()

    FullScreen(fullScreen) { fullScreen = false }
    BackHandler(enabled = moving) { movingIn = null }
    val fullScreenHint = stringResource(R.string.full_screen_hint)
    LaunchedEffect(fullScreen) { if (fullScreen) snackbar.showSnackbar(fullScreenHint) }
    workspace.inputIssue?.let { issue ->
        val message = when (issue) {
            InputIssue.Uncertain -> stringResource(R.string.input_lost, hostName)
            InputIssue.Disconnected -> stringResource(R.string.input_disconnected, hostName)
            InputIssue.Full -> stringResource(R.string.input_full)
        }
        LaunchedEffect(issue) {
            snackbar.showSnackbar(message)
            workspace.inputIssue = null
        }
    }
    KeepScreenOn(settings.keepScreenOn && workspace.status == Status.Connected)

    Column(Modifier.fillMaxSize().background(TerminalBackground)) {
        if (!fullScreen) {
            TerminalTopBar(
                workspace = workspace,
                onBack = onBack,
                onCloseTab = { confirm = Confirm.CloseTab(it) },
                menu = TerminalMenuActions(
                    closePane = { workspace.selected?.let { confirm = Confirm.ClosePane(it, it.focusedId) } },
                    movePane = { movingIn = workspace.selected },
                    find = { finding = true },
                    uploadFile = {
                        pickFile.launch(arrayOf("*/*"))
                    },
                    downloadFile = { downloadDialog = selectedPath() },
                    portForwarding = { forwarding = true },
                    fullScreen = { fullScreen = true },
                    settings = onOpenSettings,
                    disconnect = {
                        if (workspace.keepsRunning) workspace.disconnect() else confirm = Confirm.Disconnect
                    },
                    detachOthers = workspace::takeOver.takeIf { workspace.keepsRunning },
                    extraKeys = if (keyboard) {
                        MenuToggle(settings.extraKeysWithKeyboard) {
                            onSettings { it.copy(extraKeysWithKeyboard = !it.extraKeysWithKeyboard) }
                        }
                    } else {
                        null
                    },
                    keepScreenOn = MenuToggle(settings.keepScreenOn) {
                        onSettings { it.copy(keepScreenOn = !it.keepScreenOn) }
                    }
                )
            )
        }
        val status = workspace.status
        if (workspace.started) StatusBanner(workspace, status)
        if (finding && workspace.started) FindBar(workspace.selected?.focused, ::shortcutKey, ::closeFind)
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                )
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                TerminalArea(
                    workspace = workspace,
                    settings = settings,
                    modifiers = modifiers,
                    onView = { view = it },
                    onShortcut = ::shortcutKey,
                    onPaste = ::paste,
                    onImage = ::pasteFile,
                    onCopy = ::copy,
                    onOpenLink = ::openLink,
                    onFontSize = onFontSize,
                    moving = moving,
                    onMoveEnd = { movingIn = null }
                )
                if (workspace.started && workspace.selected?.zoomed == true) {
                    // Shows that a zoom hides other panes, as iTerm2 marks a maximized pane, and ends it.
                    // TooltipBox doesn't pass on Box alignment, so a Box of its own aligns it.
                    Box(Modifier.align(Alignment.TopEnd)) {
                        CompositionLocalProvider(
                            LocalContentColor provides TerminalForeground.copy(alpha = UNSELECTED_ALPHA)
                        ) {
                            TooltipIconButton(
                                R.drawable.ic_open_in_full,
                                stringResource(R.string.unzoom_pane),
                                workspace::zoom,
                                keys = Shortcut.keys(Shortcut.Zoom),
                                focusable = false
                            )
                        }
                    }
                }
                if (!workspace.started) StartingUp(workspace, status)
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter)) { TransferSnackbar(it) }
            }
            if (workspace.started && showExtraKeys) {
                // tmux's own keys aren't needed when its windows are tabs here.
                val tabs = ShortcutTab.entries.filter { it != ShortcutTab.Tmux || !workspace.keepsRunning }
                if (panelOpen) {
                    ShortcutPanel(
                        tabs = tabs,
                        selected = panelTab.takeIf { it in tabs } ?: tabs.first(),
                        onSelect = { panelTab = it },
                        tmuxPrefix = settings.tmuxPrefix,
                        custom = settings.customKeys,
                        onSend = {
                            panelOpen = false
                            send(it)
                        }
                    )
                }
                ExtraKeys(
                    keys = extraKeys,
                    modifiers = modifiers,
                    panelOpen = panelOpen,
                    onSend = ::send,
                    onPaste = ::paste,
                    onPanel = {
                        if (!panelOpen) ShortcutTab.detect(workspace.selected?.title)?.let { panelTab = it }
                        panelOpen = !panelOpen
                    }
                )
            }
        }
    }

    workspace.prompt?.let { PromptDialog(it) }
    if (forwarding) PortForwardingDialog(workspace, onCopy = { copy(it, remote = false) }) { forwarding = false }
    downloadDialog?.let { initial ->
        DownloadDialog(
            workspace = workspace,
            initial = initial,
            onFound = { file ->
                downloadDialog = null
                saving = file
                saveFile.launch(file.path.substringAfterLast('/'))
            },
            onDismiss = { downloadDialog = null }
        )
    }
    uploading?.let { file ->
        UploadDialog(
            workspace = workspace,
            fileName = file.name,
            onUpload = { path, replace ->
                uploading = null
                upload(file, path, replace)
            },
            onDismiss = { uploading = null }
        )
    }

    when (val pending = confirm) {
        null -> Unit

        is Confirm.CloseTab -> ConfirmDialog(
            title = stringResource(R.string.close_tab_title, pending.tab.title ?: stringResource(R.string.shell)),
            text = stringResource(R.string.programs_stop),
            confirmLabel = stringResource(R.string.close),
            onConfirm = { workspace.closeTab(pending.tab) },
            onDismiss = { confirm = null }
        )

        is Confirm.ClosePane -> ConfirmDialog(
            title = stringResource(R.string.close_pane_title),
            text = stringResource(R.string.programs_stop),
            confirmLabel = stringResource(R.string.close),
            onConfirm = { workspace.closePane(pending.tab, pending.paneId) },
            onDismiss = { confirm = null }
        )

        Confirm.Disconnect -> DisconnectDialog(workspace) { confirm = null }

        is Confirm.Paste -> PasteDialog(
            text = pending.text,
            onConfirm = { pending.pane.paste(pending.text) },
            onDismiss = { confirm = null }
        )
    }
}

/** Asks before pasting text with line breaks, which a shell might run line by line. */
@Composable
private fun PasteDialog(text: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.paste_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.paste_body))
                Text(
                    text.lines().take(PASTE_PREVIEW_LINES).joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = PASTE_PREVIEW_LINES,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onConfirm()
            }) { Text(stringResource(R.string.paste)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } }
    )
}

/** Lists the terminal shortcuts in the system's keyboard shortcut list while this screen shows. */
@Composable
private fun KeyboardShortcuts() {
    val activity = LocalActivity.current as? MainActivity ?: return
    DisposableEffect(activity) {
        activity.keyboardShortcuts = Shortcut.group(activity)
        onDispose { activity.keyboardShortcuts = null }
    }
}

private const val PASTE_PREVIEW_LINES = 6

/** The selected tab's panes. Shown before the first tab too, so the shell starts at the right size. */
@Composable
private fun TerminalArea(
    workspace: Workspace,
    settings: Settings,
    modifiers: StickyModifiers,
    onView: (TerminalView) -> Unit,
    onShortcut: (KeyEvent) -> Boolean,
    onPaste: () -> Unit,
    onImage: (Uri, () -> Unit) -> Unit,
    onCopy: (String, Boolean) -> Unit,
    onOpenLink: (String) -> Unit,
    onFontSize: (Int) -> Unit,
    moving: Boolean,
    onMoveEnd: () -> Unit
) {
    val tab = workspace.selected
    val scheme = LocalTerminalScheme.current
    val context = LocalContext.current
    val typeface = remember(settings.font) { terminalTypeface(context, settings.font) }
    AndroidView(
        factory = { context ->
            TerminalView(context).apply {
                onGrid = workspace::resize
                input.modifiers = modifiers
                post { requestFocus() }
                onView(this)
            }
        },
        update = { view ->
            view.typeface = typeface
            view.fontSize = settings.fontSize
            view.scheme = scheme
            view.dim = settings.dimInactive
            view.copyOnSelect = settings.copyOnSelect
            view.vibrateOnBell = settings.vibrateOnBell
            view.cursor = when (settings.cursorStyle) {
                Settings.CursorStyle.Block -> Ghostty.Cursor.Block
                Settings.CursorStyle.Bar -> Ghostty.Cursor.Bar
                Settings.CursorStyle.Underline -> Ghostty.Cursor.Underline
            }
            view.cursorBlink = settings.cursorBlink
            view.scrollbackLines = settings.scrollbackLines
            view.swipeTabs = settings.swipeTabs
            view.doubleTapPaste = settings.doubleTapPaste
            view.pinchToZoom = settings.pinchToZoom
            view.scrollHidesKeyboard = settings.scrollHidesKeyboard
            view.onSwipeTab = { next -> workspace.selectRelative(if (next) 1 else -1) }
            view.onShortcut = onShortcut
            view.onPaste = onPaste
            view.input.onImage = onImage
            view.onCopy = onCopy
            view.onOpenLink = onOpenLink
            view.onFontSize = onFontSize
            view.moving = moving
            view.onMoveEnd = onMoveEnd
            if (tab == null) return@AndroidView
            view.onFocusPane = { workspace.focus(tab, it) }
            view.onResizeSplit = { group, index, size -> workspace.resizeSplit(tab, group, index, size) }
            view.onMovePane = { paneId, target, side ->
                when (side) {
                    null -> workspace.swapPanes(tab, paneId, target)
                    else -> workspace.movePane(tab, paneId, target, side)
                }
            }
            view.show(tab.tree, tab.panes, tab.focusedId)
        },
        modifier = Modifier.fillMaxSize()
    )
}

/**
 * Hides the system bars while [on], which a swipe from the edge shows for a moment. Back leaves full
 * screen, so touch screens without F11 can.
 */
@Composable
private fun FullScreen(on: Boolean, onLeave: () -> Unit) {
    val window = LocalActivity.current?.window
    DisposableEffect(window, on) {
        val controller = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        if (on) {
            controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller?.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
    }
    BackHandler(enabled = on, onBack = onLeave)
}

/** Keeps the screen awake while [on], as for watching a long build. */
@Composable
private fun KeepScreenOn(on: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, on) {
        view.keepScreenOn = on
        onDispose { view.keepScreenOn = false }
    }
}

/** Status and navigation bar icons that show over the terminal's background, restored on leaving. */
@Composable
private fun DarkSystemBars(dark: Boolean) {
    val window = LocalActivity.current?.window
    DisposableEffect(window, dark) {
        val controller = window?.insetsController
        val light = APPEARANCE_LIGHT_STATUS_BARS or APPEARANCE_LIGHT_NAVIGATION_BARS
        val previous = controller?.systemBarsAppearance ?: 0
        controller?.setSystemBarsAppearance(if (dark) 0 else light, light)
        onDispose { controller?.setSystemBarsAppearance(previous and light, light) }
    }
}
