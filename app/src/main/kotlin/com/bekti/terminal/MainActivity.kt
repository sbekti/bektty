package com.bekti.terminal

import android.content.ClipboardManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.KeyboardShortcutInfo
import android.view.Menu
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.roundToInt

private val FocusBlue = Color(0xff83b5f2)
private val DarkScheme = darkColorScheme(primary = FocusBlue, surface = Color(0xff171b22),
    background = Color(0xff13171d), surfaceContainerLow = Color(0xff1b2028), surfaceContainer = Color(0xff20252d),
    surfaceContainerHigh = Color(0xff252b34), surfaceContainerHighest = Color(0xff313943),
    outlineVariant = Color(0xff343c48))
private val LightScheme = lightColorScheme(primary = Color(0xff245792), surface = Color(0xfff7f8fb),
    background = Color(0xfffafbfc), surfaceContainerLow = Color(0xffeff2f7), surfaceContainer = Color(0xffe9edf3),
    surfaceContainerHigh = Color(0xffe5eaf1), surfaceContainerHighest = Color(0xffdbe3ee),
    outlineVariant = Color(0xffc7d0dc))

class MainActivity : ComponentActivity() {
    private val workspace by viewModels<Workspace>()
    private var keyboardHandler: ((KeyEvent) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val callback = window.callback
        window.callback = object : Window.Callback by callback {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                keyboardHandler?.invoke(event) == true || callback.dispatchKeyEvent(event)
        }
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkScheme else LightScheme) {
                TerminalApp(workspace) { keyboardHandler = it }
            }
        }
    }

    override fun onProvideKeyboardShortcuts(groups: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        val entries = Action.entries.mapNotNull { action ->
            workspace.bindings[action]?.let { KeyboardShortcutInfo(action.label, it.key, it.modifiers) }
        }
        groups.add(KeyboardShortcutGroup("Terminal", entries))
    }
}

@Composable
private fun TerminalApp(workspace: Workspace, setKeyboardHandler: (((KeyEvent) -> Boolean)?) -> Unit) {
    val context = LocalContext.current
    var showTerminal by rememberSaveable { mutableStateOf(false) }
    var settingsPage by rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    var menu by remember { mutableStateOf(false) }
    var panesOpen by remember { mutableStateOf(false) }
    var binding by remember { mutableStateOf<Action?>(null) }
    var search by remember { mutableStateOf(false) }
    var pastePreview by remember { mutableStateOf<Pair<TerminalPane, String>?>(null) }
    var alternateSplit by remember { mutableStateOf(false) }
    var terminalView by remember { mutableStateOf<TerminalView?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val tab = workspace.activeTab
    val focused = workspace.focused

    fun requestPaste(pane: TerminalPane, value: String) {
        if (value.isEmpty()) return
        if (workspace.previewMultiline && value.any { it == '\n' || it == '\r' }) pastePreview = pane to value
        else pane.paste(value)
    }

    fun paste(pane: TerminalPane? = focused) {
        val target = pane ?: return
        val value = context.getSystemService(ClipboardManager::class.java).primaryClip
            ?.let { if (it.itemCount > 0) it.getItemAt(0).text?.toString() else null } ?: return
        requestPaste(target, value)
    }

    fun showSettings() {
        menu = false
        settingsPage = SettingsPage.Home
    }

    fun backToHosts() {
        menu = false
        search = false
        showTerminal = false
    }

    fun action(value: Action) {
        when (value) {
            Action.NewTab -> workspace.newTab()
            Action.SplitRight -> workspace.split(true)
            Action.SplitDown -> workspace.split(false)
            Action.Find -> if (focused != null) {
                if (focused.emulator.isAlternateBufferActive) focused.historyMode = true
                search = true
            }
            Action.Copy -> terminalView?.takeIf { focused != null && it.isBoundTo(focused) }?.copySelection()
            Action.Paste -> paste()
            Action.PreviousTab -> workspace.nextTab(-1)
            Action.NextTab -> workspace.nextTab(1)
            Action.Left -> workspace.movePane(Direction.Left)
            Action.Right -> workspace.movePane(Direction.Right)
            Action.Up -> workspace.movePane(Direction.Up)
            Action.Down -> workspace.movePane(Direction.Down)
            else -> workspace.tabs.getOrNull(value.tabNumber - 1)?.let { workspace.select(it.id) }
        }
    }

    val keyHandler: (KeyEvent) -> Boolean = handle@{ event ->
        if (event.action != KeyEvent.ACTION_DOWN) return@handle false
        val requestedBinding = binding
        if (requestedBinding != null && event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.hasNoModifiers()) {
            binding = null
            return@handle true
        }
        val shortcut = Shortcut.from(event) ?: return@handle false
        if (requestedBinding != null && !KeyEvent.isModifierKey(event.keyCode) &&
            shortcut.modifiers and (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON) != 0) {
            if (workspace.bind(requestedBinding, shortcut)) binding = null
            return@handle true
        }
        if (!showTerminal || tab == null || workspace.prompt != null || settingsPage != null ||
            search || pastePreview != null || menu || panesOpen || alternateSplit) return@handle false
        val matching = Action.entries.firstOrNull { shortcut == workspace.bindings[it] }
            ?: return@handle false
        if (matching.tabNumber > workspace.tabs.size) return@handle false
        if (event.repeatCount == 0) action(matching)
        true
    }
    SideEffect { setKeyboardHandler(keyHandler) }
    DisposableEffect(Unit) { onDispose { setKeyboardHandler(null) } }
    LaunchedEffect(tab?.id) { if (tab == null && showTerminal) backToHosts() }
    LaunchedEffect(workspace.notice) {
        workspace.notice?.let { message ->
            snackbar.showSnackbar(message)
            if (workspace.notice == message) workspace.notice = null
        }
    }

    val page = settingsPage
    if (page != null) {
        SettingsScreen(workspace, page, binding, snackbar,
            onPage = { settingsPage = it }, onBinding = { binding = it }) {
            when {
                binding != null -> binding = null
                page != SettingsPage.Home -> settingsPage = SettingsPage.Home
                else -> settingsPage = null
            }
        }
        workspace.prompt?.let { ConnectionDialog(it) }
        return
    }

    if (!showTerminal || tab == null) {
        HostsScreen(workspace, snackbar, onConnect = { host ->
            workspace.openHost(host)
            showTerminal = true
        }, onSettings = ::showSettings)
        workspace.prompt?.let { ConnectionDialog(it) }
        return
    }

    BackHandler {
        if (search) search = false else backToHosts()
    }

    Scaffold(contentWindowInsets = WindowInsets.safeDrawing, snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                TerminalTabs(workspace, tab, Modifier.weight(1f))
                ToolbarButton(R.drawable.ic_add, "New tab") { action(Action.NewTab) }
                Box {
                    ToolbarButton(R.drawable.ic_more, "Terminal actions") { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        listOf(Action.SplitRight, Action.SplitDown, Action.Find, Action.Copy, Action.Paste).forEach { item ->
                            DropdownMenuItem(text = { Text(item.label) }, enabled = focused != null,
                                trailingIcon = { workspace.bindings[item]?.let { Text(it.label(), fontSize = 11.sp) } },
                                onClick = { menu = false; action(item) })
                        }
                        DropdownMenuItem(text = { Text("Split with another host") }, enabled = tab.layout != null,
                            onClick = { menu = false; alternateSplit = true })
                        DropdownMenuItem(text = { Text("History") }, enabled = focused != null, onClick = {
                            menu = false
                            focused?.apply { historyMode = true; scrollTo(if (scroll == 0) -1 else scroll) }
                        })
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text("Settings") }, onClick = { showSettings() })
                        DropdownMenuItem(text = { Text("Back to hosts") }, onClick = ::backToHosts)
                        if (focused?.status in listOf("Disconnected", "Workspace closed", "Workspace ended"))
                            DropdownMenuItem(text = { Text("Reconnect") },
                            onClick = { menu = false; workspace.reconnect() })
                        if (workspace.activePanes.size > 1) DropdownMenuItem(text = { Text("Close pane") },
                            onClick = { menu = false; workspace.closeFocusedPane() })
                    }
                }
                ToolbarButton(R.drawable.ic_close, if (tab.tmux != null) "Detach workspace" else "Disconnect tab") {
                    workspace.disconnectTab(tab)
                }
            }
            HorizontalDivider()
            if (search && focused != null) {
                SearchBar(focused) { search = false }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().background(Color(terminalPalette(workspace.palette).background))) {
                val panes = workspace.activePanes
                val density = LocalDensity.current
                val cellWidth = with(density) { (workspace.fontSize.sp.toPx() * .61f).coerceAtLeast(1f) }
                val rowHeight = with(density) { (workspace.fontSize.sp.toPx() * 1.25f).coerceAtLeast(1f) }
                val cols = (constraints.maxWidth / cellWidth).toInt().coerceIn(2, 1000)
                val rows = (constraints.maxHeight / rowHeight).toInt().coerceIn(2, 1000)
                val tree = tab.window?.tree
                val compact = panes.size > 1 && if (tree != null) tree.leaves().any {
                    it.rect.columns.toDouble() * cols / tree.rect.columns < 34 ||
                        it.rect.rows.toDouble() * rows / tree.rect.rows < 7
                } else maxWidth < 600.dp || maxHeight < 250.dp
                LaunchedEffect(tab.tmux, cols, rows, compact) { tab.tmux?.size(cols, rows, compact) }
                val paintPane: @Composable (TerminalPane, Modifier, Boolean) -> Unit = { pane, modifier, resize ->
                    PaneSurface(pane, modifier, workspace.fontSize, workspace.palette, resize, if (panes.size > 1) workspace.inactivePaneDim else 0,
                        allowFocus = !search && workspace.prompt == null && !menu && !panesOpen && !alternateSplit && pastePreview == null,
                        onFocus = { workspace.focus(pane) },
                        onActiveView = { terminalView = it },
                        onPaste = { paste(pane) }, onPasteText = { requestPaste(pane, it) }, onZoom = workspace::changeFont)
                }
                when {
                    compact && focused != null -> Column(Modifier.fillMaxSize()) {
                        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { panesOpen = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                                Text("Panes (${panes.size})")
                            }
                        }
                        paintPane(focused, Modifier.weight(1f).fillMaxWidth(), tab.tmux == null)
                    }
                    tree != null && tab.tmux != null -> RemoteSplit(tree, tab.tmux, Modifier.fillMaxSize(), paintPane)
                    tab.layout != null -> LocalSplit(tab.layout, Modifier.fillMaxSize(), paintPane)
                }
            }
            val configuration = LocalConfiguration.current
            val keyRow = configuration.keyboard == android.content.res.Configuration.KEYBOARD_NOKEYS ||
                configuration.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_YES
            if (keyRow && focused != null) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                    TextButton(onClick = { paste(focused) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Paste") }
                    listOf("Esc" to "\u001b", "Ctrl" to "", "Tab" to "\t", "←" to "\u001b[D", "↑" to "\u001b[A",
                        "↓" to "\u001b[B", "→" to "\u001b[C").forEach { (label, text) ->
                        if (label == "Ctrl") FilterChip(selected = focused.softCtrl, onClick = {
                            focused.softCtrl = !focused.softCtrl
                        }, label = { Text(label) }, modifier = Modifier.heightIn(min = 48.dp))
                        else TextButton(onClick = { focused.sendText(text) },
                            modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
                    }
                }
            }
        }
    }

    if (alternateSplit) {
        AlertDialog(onDismissRequest = { alternateSplit = false }, title = { Text("Split with another host") }, text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                workspace.hosts.forEach { host ->
                    ListItem(supportingContent = { Text("${host.user}@${host.address}") },
                        modifier = Modifier.clickable {
                            workspace.split(true, host)
                            alternateSplit = false
                        }) { Text(host.label) }
                }
            }
        }, confirmButton = { TextButton(onClick = { alternateSplit = false }) { Text("Cancel") } })
    }
    workspace.prompt?.let { prompt -> ConnectionDialog(prompt) }

    if (panesOpen) {
        AlertDialog(onDismissRequest = { panesOpen = false }, title = { Text("Panes") },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                    workspace.activePanes.forEachIndexed { index, pane ->
                        ListItem(supportingContent = { Text("Pane ${index + 1}") },
                            trailingContent = { RadioButton(selected = pane === focused, onClick = null) },
                            modifier = Modifier.selectable(selected = pane === focused, role = Role.RadioButton,
                                onClick = { workspace.focus(pane); panesOpen = false })) { Text(pane.title) }
                    }
                }
            }, confirmButton = { TextButton(onClick = { panesOpen = false }) { Text("Done") } })
    }

    pastePreview?.let { (pane, content) ->
        AlertDialog(onDismissRequest = { pastePreview = null }, title = { Text("Paste multiple lines?") },
            text = {
                Text(content.take(600) + if (content.length > 600) "…" else "",
                    Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = {
                if (pane in workspace.activePanes) pane.paste(content)
                pastePreview = null
            }) { Text("Paste") } },
            dismissButton = { TextButton(onClick = { pastePreview = null }) { Text("Cancel") } })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ToolbarButton(icon: Int, label: String, onClick: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState()) {
        IconButton(onClick = onClick) {
            Icon(painterResource(icon), contentDescription = label)
        }
    }
}

@Composable
private fun SearchBar(pane: TerminalPane, close: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var result by remember(pane) { mutableStateOf<Int?>(null) }
    var searched by remember(pane) { mutableStateOf(false) }
    val requester = remember { FocusRequester() }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(query, { query = it; result = null; searched = false },
                modifier = Modifier.weight(1f).focusRequester(requester),
                label = { Text(if (searched && result == null) "No more matches" else "Find in pane") },
                singleLine = true)
            TextButton(enabled = query.isNotBlank(), onClick = {
                val match = result
                result = if (match == null) pane.search(query) else pane.search(query, match - 1)
                searched = true
            }) { Text("Previous") }
            TextButton(onClick = close) { Text("Done") }
        }
    }
    LaunchedEffect(Unit) { requester.requestFocus() }
}

@Composable
private fun PaneSurface(
    pane: TerminalPane, modifier: Modifier, fontSize: Int, palette: String, resize: Boolean, inactiveDim: Int,
    allowFocus: Boolean, onFocus: () -> Unit, onActiveView: (TerminalView) -> Unit, onPaste: () -> Unit,
    onPasteText: (String) -> Unit, onZoom: (Int) -> Unit,
) {
    val focusAllowed by rememberUpdatedState(allowFocus)
    Box(modifier.background(Color(terminalPalette(palette).background))) {
        AndroidView(factory = { TerminalView(it) }, update = { view ->
            view.onFocusPane = {
                if (focusAllowed && view.isBoundTo(pane)) {
                    onFocus()
                    if (pane.focused) onActiveView(view)
                }
            }
            view.onPaste = onPaste
            view.onPasteText = onPasteText
            view.onZoom = onZoom
            view.bind(pane, fontSize, resize)
            if (pane.colorScheme != palette) pane.applyScheme(palette)
            view.invalidate()
            if (pane.focused) {
                onActiveView(view)
                if (allowFocus && !view.hasFocus()) view.post {
                    if (focusAllowed && pane.focused && view.isAttachedToWindow && view.isBoundTo(pane)) view.requestFocus()
                }
            }
        }, modifier = Modifier.fillMaxSize())
        if (inactiveDim > 0 && !pane.focused) {
            Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = inactiveDim / 100f)))
        }
        if (pane.status != "Connected") Surface(Modifier.align(Alignment.BottomStart).padding(10.dp),
            color = Color(0xff202a38), contentColor = Color(0xffe4ecf6),
            shape = MaterialTheme.shapes.small) {
            Text(pane.connectionError ?: pane.status, Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        if (pane.scroll < 0 || pane.historyMode) {
            TextButton(onClick = { pane.jumpToLive() },
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                colors = ButtonDefaults.textButtonColors(containerColor = Color(0xff202a38), contentColor = FocusBlue)) {
                Text("Jump to live")
            }
        }
    }
}

@Composable
private fun LocalSplit(layout: LocalLayout, modifier: Modifier, pane: @Composable (TerminalPane, Modifier, Boolean) -> Unit) {
    when (layout) {
        is LocalLayout.Pane -> pane(layout.pane, modifier, true)
        is LocalLayout.Split -> BoxWithConstraints(modifier) {
            var ratio by remember(layout) { mutableFloatStateOf(layout.ratio) }
            val axis = if (layout.horizontal) constraints.maxWidth else constraints.maxHeight
            val resize: (Float) -> Unit = { delta -> ratio = (ratio + delta / axis.coerceAtLeast(1)).coerceIn(.12f, .88f); layout.ratio = ratio }
            if (layout.horizontal) Row(Modifier.fillMaxSize()) {
                LocalSplit(layout.first, Modifier.weight(ratio).fillMaxHeight(), pane)
                DividerHandle(true, resize)
                LocalSplit(layout.second, Modifier.weight(1 - ratio).fillMaxHeight(), pane)
            } else Column(Modifier.fillMaxSize()) {
                LocalSplit(layout.first, Modifier.weight(ratio).fillMaxWidth(), pane)
                DividerHandle(false, resize)
                LocalSplit(layout.second, Modifier.weight(1 - ratio).fillMaxWidth(), pane)
            }
        }
    }
}

@Composable
private fun RemoteSplit(node: SplitTree, remote: TmuxSession, modifier: Modifier,
    pane: @Composable (TerminalPane, Modifier, Boolean) -> Unit) {
    when (node) {
        is SplitTree.Leaf -> remote.panes[node.id]?.let { pane(it, modifier, false) }
        is SplitTree.Group -> BoxWithConstraints(modifier) {
            val pixels = if (node.horizontal) constraints.maxWidth else constraints.maxHeight
            val cells = if (node.horizontal) node.rect.columns else node.rect.rows
            val pixelPerCell = (pixels.toFloat() / cells).coerceAtLeast(1f)
            @Composable fun handle(child: SplitTree) {
                DividerHandle(node.horizontal, {}, onFinish = { delta ->
                    val steps = (delta / pixelPerCell).roundToInt()
                    if (steps != 0) {
                        val leaf = child.leaves().last()
                        val edge = if (node.horizontal) { if (steps > 0) "-R" else "-L" }
                            else if (steps > 0) "-D" else "-U"
                        remote.command("resize-pane -t ${leaf.id} $edge ${kotlin.math.abs(steps)}")
                    }
                })
            }
            if (node.horizontal) Row(Modifier.fillMaxSize()) {
                node.children.forEachIndexed { index, child ->
                    RemoteSplit(child, remote, Modifier.weight(child.rect.columns.toFloat()).fillMaxHeight(), pane)
                    if (index < node.children.lastIndex) handle(child)
                }
            } else Column(Modifier.fillMaxSize()) {
                node.children.forEachIndexed { index, child ->
                    RemoteSplit(child, remote, Modifier.weight(child.rect.rows.toFloat()).fillMaxWidth(), pane)
                    if (index < node.children.lastIndex) handle(child)
                }
            }
        }
    }
}

@Composable
private fun DividerHandle(horizontal: Boolean, onDelta: (Float) -> Unit, onFinish: (Float) -> Unit = {}) {
    val movement by rememberUpdatedState(onDelta)
    val finish by rememberUpdatedState(onFinish)
    val size = if (horizontal) Modifier.fillMaxHeight().width(5.dp) else Modifier.fillMaxWidth().height(5.dp)
    Box(size.background(Color(0xff232a34)).pointerInput(horizontal) {
        var total = 0f
        detectDragGestures(onDragStart = { total = 0f }, onDragEnd = { finish(total) }) { change, amount ->
            change.consume()
            val delta = if (horizontal) amount.x else amount.y
            total += delta
            movement(delta)
        }
    })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionDialog(prompt: Prompt) {
    var value by remember(prompt) { mutableStateOf("") }
    val secret = remember(prompt) { TextFieldState() }
    var rememberPassword by remember(prompt) { mutableStateOf(false) }
    fun submit() {
        prompt.rememberPassword = rememberPassword
        prompt.answer.complete(if (prompt.secret) secret.text.toString() else value)
    }
    val requester = remember(prompt) { FocusRequester() }
    val fieldLabel = when (prompt.title) {
        "SSH password" -> "Password"
        "Key passphrase" -> "Passphrase"
        else -> "Response"
    }
    AlertDialog(onDismissRequest = { prompt.answer.complete(null) }, title = { Text(prompt.title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (prompt.detail.isNotEmpty()) Text(prompt.detail)
            if (prompt.text) {
                val focusManager = LocalFocusManager.current
                val keyboard = LocalSoftwareKeyboardController.current
                fun onGo() {
                    focusManager.clearFocus()
                    keyboard?.hide()
                    submit()
                }
                val field = Modifier.fillMaxWidth().focusRequester(requester)
                if (prompt.secret) {
                    OutlinedSecureTextField(secret, field, label = { Text(fieldLabel) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                        onKeyboardAction = { onGo() })
                } else {
                    OutlinedTextField(value, { value = it }, field, label = { Text(fieldLabel) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { onGo() }))
                }
                if (prompt.canRemember) {
                    ListItem(modifier = Modifier.toggleable(rememberPassword, role = Role.Checkbox,
                        onValueChange = { rememberPassword = it }),
                        leadingContent = { Checkbox(rememberPassword, onCheckedChange = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent)) { Text("Remember password") }
                }
                LaunchedEffect(prompt) { requester.requestFocus() }
            }
        }
    }, confirmButton = {
        val focusManager = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        TextButton(onClick = {
            if (prompt.text) {
                focusManager.clearFocus()
                keyboard?.hide()
            }
            submit()
        }) { Text(prompt.action) }
    }, dismissButton = { TextButton(onClick = { prompt.answer.complete(null) }) { Text("Cancel") } })
}

