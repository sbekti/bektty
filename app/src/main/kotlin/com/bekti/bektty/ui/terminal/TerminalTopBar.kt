package com.bekti.bektty.ui.terminal

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.session.Activity
import com.bekti.bektty.session.Tab
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.ui.components.MenuItem
import com.bekti.bektty.ui.components.TooltipIconButton
import com.bekti.bektty.ui.components.consumeUntilUp
import com.bekti.bektty.ui.components.isCompactWidth
import com.bekti.bektty.ui.components.onSecondaryClick
import kotlin.math.abs

/**
 * The terminal's top bar, in the terminal's colors. Wide windows show a tab strip, as a desktop
 * browser does. Phone-sized windows show the tab's title and a tab switcher with the tab count.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalTopBar(
    workspace: Workspace,
    onBack: () -> Unit,
    onCloseTab: (Tab) -> Unit,
    menu: TerminalMenuActions
) {
    val compact = isCompactWidth()
    val hostName = workspace.host.displayName
    val connection = connection(workspace.host)
    TopAppBar(
        navigationIcon = {
            TooltipIconButton(
                R.drawable.ic_arrow_back,
                stringResource(R.string.back),
                onBack,
                keys = Shortcut.keys(Shortcut.Hosts),
                focusable = false
            )
        },
        // The host is always named, with how it connects under it: as the title with the tab's title
        // beside the connection on phones, and before the tab strip elsewhere.
        title = {
            if (compact) {
                Text(hostName, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.padding(end = 8.dp).widthIn(max = 200.dp)) {
                        Text(hostName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            connection,
                            color = TerminalForeground.copy(alpha = UNSELECTED_ALPHA),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1
                        )
                    }
                    // A tab row with no tabs crashes, and tmux reports its windows just after connecting.
                    if (workspace.started && workspace.tabs.isNotEmpty()) TabStrip(workspace, onCloseTab)
                }
            }
        },
        subtitle = {
            if (compact) {
                val tab = workspace.selected
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(connection, maxLines = 1, modifier = Modifier.padding(end = 12.dp))
                    tab?.title?.let { tabTitle ->
                        ZoomMark(tab)
                        Text(tabTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        actions = {
            if (compact) {
                TabSwitcher(workspace, onCloseTab)
            } else {
                TooltipIconButton(
                    R.drawable.ic_add,
                    stringResource(R.string.new_tab),
                    workspace::newTab,
                    keys = Shortcut.keys(Shortcut.NewTab),
                    focusable = false
                )
            }
            TerminalMenu(workspace, menu)
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = TerminalBackground,
            titleContentColor = TerminalForeground,
            subtitleContentColor = TerminalForeground.copy(alpha = UNSELECTED_ALPHA),
            navigationIconContentColor = TerminalForeground,
            actionIconContentColor = TerminalForeground
        )
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabStrip(workspace: Workspace, onCloseTab: (Tab) -> Unit) {
    var renaming by remember { mutableStateOf<Tab?>(null) }
    val drag = remember(workspace) { TabDrag(workspace) }
    val tabs = drag.order ?: workspace.tabs
    val selected = tabs.indexOf(workspace.selected).coerceAtLeast(0)
    SecondaryScrollableTabRow(
        selectedTabIndex = selected,
        containerColor = Color.Transparent,
        contentColor = TerminalForeground,
        edgePadding = 0.dp,
        indicator = {
            TabRowDefaults.SecondaryIndicator(Modifier.tabIndicatorOffset(selected), color = TerminalForeground)
        },
        divider = {}
    ) {
        tabs.forEach { tab ->
            key(tab.id) {
                TabItem(workspace, tab, drag, onCloseTab, onRename = { renaming = tab })
            }
        }
    }
    renaming?.let { tab -> RenameTabDialog(tab, { workspace.rename(tab, it) }) { renaming = null } }
}

/**
 * A tab being dragged. While it is, the tabs show in [order], and the tab takes a neighbor's place
 * once dragged past half of the neighbor. The workspace takes the new order when the tab is let go.
 */
@Stable
private class TabDrag(private val workspace: Workspace) {
    var dragged by mutableStateOf<Tab?>(null)
        private set
    var order by mutableStateOf<List<Tab>?>(null)
        private set

    /** How far the dragged tab is from its place in [order], in pixels. */
    var offset by mutableFloatStateOf(0f)
        private set

    /** Each tab's width, by tab id. */
    val widths = mutableMapOf<String, Int>()

    fun start(tab: Tab) {
        dragged = tab
        order = workspace.tabs.toList()
        offset = 0f
    }

    fun by(amount: Float) {
        val tab = dragged ?: return
        offset += amount
        while (true) {
            val tabs = order ?: return
            val index = tabs.indexOf(tab)
            val next = index + if (offset > 0) 1 else -1
            val width = tabs.getOrNull(next)?.let { widths[it.id] } ?: return
            if (abs(offset) <= width / 2f) return
            order = tabs.toMutableList().apply { add(next, removeAt(index)) }
            offset -= if (next > index) width else -width
        }
    }

    fun end() {
        val tab = dragged
        val index = order?.indexOf(tab) ?: -1
        dragged = null
        order = null
        offset = 0f
        if (tab != null && index >= 0) workspace.move(tab, index)
    }
}

/**
 * One tab. Right-click, or long-press by touch, opens its menu without selecting it. Dragging it
 * sideways with a mouse, touchpad, or finger moves it at once, as tabs move in Chrome.
 */
@Composable
private fun TabItem(workspace: Workspace, tab: Tab, drag: TabDrag, onCloseTab: (Tab) -> Unit, onRename: () -> Unit) {
    val title = tab.title ?: stringResource(R.string.shell)
    var menu by remember { mutableStateOf(false) }
    val dragged = drag.dragged == tab
    // Gestures run before the tab's click handling, which takes the press. Once the pointer moves
    // past the touch slop, the drag takes the gesture, and the tab isn't clicked.
    val gestures = Modifier.pointerInput(tab) {
        // When and where the last mouse click ended. A second click soon after, in about the same place,
        // renames the tab, as a double-click does in iTerm2. A finger has the long-press menu for that.
        var lastClickTime = 0L
        var lastClickAt = Offset.Zero
        awaitEachGesture {
            // A right-click was taken by onSecondaryClick, before this.
            val down = awaitFirstDown(pass = PointerEventPass.Initial)
            val mouse = down.type == PointerType.Mouse
            if (mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            // A finger held still opens the menu. A mouse has its right button for that.
            var dragging = false
            var released: PointerInputChange? = null
            val decided = withTimeoutOrNull(if (mouse) Long.MAX_VALUE else viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                    if (change == null || !change.pressed) {
                        released = change
                        break
                    }
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        change.consume()
                        dragging = true
                        break
                    }
                }
            }
            when {
                decided == null -> {
                    menu = true
                    consumeUntilUp()
                }

                dragging -> try {
                    drag.start(tab)
                    drag.by(currentEvent.changes.first { it.id == down.id }.position.x - down.position.x)
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull {
                            it.id == down.id
                        }
                        if (change == null || !change.pressed) break
                        drag.by(change.position.x - change.previousPosition.x)
                        change.consume()
                    }
                } finally {
                    drag.end()
                }

                mouse -> released?.let { click ->
                    val double = down.uptimeMillis - lastClickTime <= viewConfiguration.doubleTapTimeoutMillis &&
                        (down.position - lastClickAt).getDistance() <= viewConfiguration.touchSlop
                    if (double) onRename()
                    // A third click starts over, rather than renaming again.
                    lastClickTime = if (double) 0L else click.uptimeMillis
                    lastClickAt = click.position
                }
            }
        }
    }
    Box {
        Tab(
            selected = tab == workspace.selected,
            onClick = { workspace.select(tab) },
            modifier = NotFocusable
                .onSizeChanged { drag.widths[tab.id] = it.width }
                .zIndex(if (dragged) 1f else 0f)
                .graphicsLayer { translationX = if (dragged) drag.offset else 0f }
                .onSecondaryClick { menu = true }
                .then(gestures),
            selectedContentColor = TerminalForeground,
            unselectedContentColor = TerminalForeground.copy(alpha = UNSELECTED_ALPHA)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.size(12.dp))
                ActivityDot(tab.activity)
                ZoomMark(tab)
                Text(
                    title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.widthIn(max = 200.dp)
                )
                TooltipIconButton(
                    R.drawable.ic_close,
                    stringResource(R.string.close_tab, title),
                    { onCloseTab(tab) },
                    focusable = false
                )
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            val close = { menu = false }
            val index = workspace.tabs.indexOf(tab)
            MenuItem(R.string.rename, R.drawable.ic_edit, close, onClick = onRename)
            if (index > 0) {
                MenuItem(
                    R.string.move_tab_left,
                    R.drawable.ic_chevron_left,
                    close,
                    Shortcut.keys(Shortcut.MoveTabLeft)
                ) {
                    workspace.move(tab, index - 1)
                }
            }
            if (index < workspace.tabs.lastIndex) {
                MenuItem(
                    R.string.move_tab_right,
                    R.drawable.ic_chevron_right,
                    close,
                    Shortcut.keys(Shortcut.MoveTabRight)
                ) { workspace.move(tab, index + 1) }
            }
            MenuItem(R.string.close_tab_short, R.drawable.ic_close, close) { onCloseTab(tab) }
        }
    }
}

/** How [host] connects, as in "et, tmux" or "ssh". */
@Composable
private fun connection(host: Host): String = listOfNotNull(
    stringResource(if (host.eternalTerminal) R.string.connection_et else R.string.connection_ssh),
    when (host.multiplexer) {
        Host.Multiplexer.None -> null
        Host.Multiplexer.Tmux -> stringResource(R.string.connection_tmux)
        Host.Multiplexer.Rex -> stringResource(R.string.connection_rex)
    }
).joinToString(", ")

/** A dot before a tab's title: faint for new output, amber when a program wants attention. */
@Composable
private fun ActivityDot(activity: Activity) {
    val color = when (activity) {
        Activity.None -> return
        Activity.Output -> TerminalForeground.copy(alpha = UNSELECTED_ALPHA)
        Activity.Attention -> ATTENTION
    }
    val label = stringResource(
        if (activity == Activity.Attention) R.string.tab_attention else R.string.tab_output
    )
    Box(
        Modifier
            .padding(end = 6.dp)
            .size(6.dp)
            .background(color, CircleShape)
            .semantics { contentDescription = label }
    )
}

/** An icon before a tab's title while one of its panes is zoomed and hides the others. */
@Composable
private fun ZoomMark(tab: Tab) {
    if (!tab.zoomed) return
    Icon(
        painterResource(R.drawable.ic_open_in_full),
        stringResource(R.string.tab_zoomed),
        Modifier.padding(end = 6.dp).size(14.dp)
    )
}

/** Names a tab. A blank name gives it back its automatic one: the tmux window name or the program's title. */
@Composable
private fun RenameTabDialog(tab: Tab, onRename: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember {
        mutableStateOf(TextFieldValue(tab.title.orEmpty(), TextRange(0, tab.title.orEmpty().length)))
    }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.rename_tab)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.tab_name)) },
                supportingText = { Text(stringResource(R.string.tab_name_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    onRename(name.text)
                    onDismiss()
                }),
                modifier = Modifier.focusRequester(focus)
            )
        },
        confirmButton = {
            TextButton(onClick = {
                onRename(name.text)
                onDismiss()
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** A button with the tab count, as in mobile browsers, that lists the tabs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabSwitcher(workspace: Workspace, onCloseTab: (Tab) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val count = workspace.tabs.size
    val label = pluralStringResource(R.plurals.tab_count, count, count)
    Box {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(stringResource(R.string.tabs)) } },
            state = rememberTooltipState()
        ) {
            IconButton(onClick = { open = true }, modifier = NotFocusable.semantics { contentDescription = label }) {
                Box(
                    Modifier
                        .size(22.dp)
                        .border(2.dp, TerminalForeground, RoundedCornerShape(5.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("$count", style = MaterialTheme.typography.labelMedium)
                }
                // A tab in the background wants attention.
                if (workspace.tabs.any { it.activity == Activity.Attention }) {
                    Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(8.dp).background(ATTENTION, CircleShape))
                }
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            workspace.tabs.forEach { tab ->
                val title = tab.title ?: stringResource(R.string.shell)
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ZoomMark(tab)
                            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    onClick = {
                        open = false
                        workspace.select(tab)
                    },
                    leadingIcon = {
                        if (tab == workspace.selected) {
                            Icon(painterResource(R.drawable.ic_check), contentDescription = null)
                        } else {
                            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) { ActivityDot(tab.activity) }
                        }
                    },
                    trailingIcon = {
                        IconButton(onClick = {
                            open = false
                            onCloseTab(tab)
                        }) {
                            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close_tab, title))
                        }
                    }
                )
            }
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.new_tab)) },
                onClick = {
                    open = false
                    workspace.newTab()
                },
                leadingIcon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) }
            )
        }
    }
}

/** What the terminal's menu does. [extraKeys] is there only while a hardware keyboard is attached. */
internal class TerminalMenuActions(
    val closePane: () -> Unit,
    /** Moves the focused pane to where the next touch lands. */
    val movePane: () -> Unit,
    val find: () -> Unit,
    val uploadFile: () -> Unit,
    val downloadFile: () -> Unit,
    val portForwarding: () -> Unit,
    val fullScreen: () -> Unit,
    val settings: () -> Unit,
    val disconnect: () -> Unit,
    /** Detaches tmux's other clients from the session, for workspaces with tmux. */
    val detachOthers: (() -> Unit)?,
    val extraKeys: MenuToggle?,
    val keepScreenOn: MenuToggle
)

/** A setting the menu turns on and off, with a check mark while [on]. */
internal class MenuToggle(val on: Boolean, val onToggle: () -> Unit)

@Composable
private fun TerminalMenu(workspace: Workspace, actions: TerminalMenuActions) {
    var open by remember { mutableStateOf(false) }
    Box {
        TooltipIconButton(
            R.drawable.ic_more_vert,
            stringResource(R.string.more_options),
            onClick = { open = true },
            focusable = false
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val close = { open = false }
            if (workspace.selected != null) {
                MenuItem(
                    R.string.split_right,
                    R.drawable.ic_splitscreen_right,
                    close,
                    Shortcut.keys(Shortcut.SplitRight)
                ) {
                    workspace.split(horizontal = true)
                }
                MenuItem(
                    R.string.split_down,
                    R.drawable.ic_splitscreen_bottom,
                    close,
                    Shortcut.keys(Shortcut.SplitDown)
                ) {
                    workspace.split(horizontal = false)
                }
                val zoomed = workspace.selected?.zoomed == true
                if ((workspace.selected?.panes?.size ?: 0) > 1 || zoomed) {
                    MenuItem(
                        if (zoomed) R.string.unzoom_pane else R.string.zoom_pane,
                        R.drawable.ic_open_in_full,
                        close,
                        Shortcut.keys(Shortcut.Zoom),
                        workspace::zoom
                    )
                    if (workspace.selected?.canMovePanes == true) {
                        MenuItem(
                            R.string.move_pane,
                            R.drawable.ic_open_with,
                            close,
                            onClick = actions.movePane
                        )
                    }
                    MenuItem(
                        R.string.close_pane,
                        R.drawable.ic_close,
                        close,
                        Shortcut.keys(Shortcut.Close),
                        actions.closePane
                    )
                }
                HorizontalDivider()
                MenuItem(R.string.find, R.drawable.ic_search, close, Shortcut.keys(Shortcut.Find), actions.find)
                MenuItem(R.string.upload_file, R.drawable.ic_upload_file, close, onClick = actions.uploadFile)
                MenuItem(R.string.download_file, R.drawable.ic_download, close, onClick = actions.downloadFile)
                MenuItem(
                    R.string.port_forwarding,
                    R.drawable.ic_settings_ethernet,
                    close,
                    onClick = actions.portForwarding
                )
                HorizontalDivider()
                MenuItem(
                    R.string.full_screen,
                    R.drawable.ic_fullscreen,
                    close,
                    Shortcut.keys(Shortcut.FullScreen),
                    actions.fullScreen
                )
                actions.extraKeys?.let { ToggleItem(R.string.extra_keys, R.drawable.ic_keyboard, it, close) }
                ToggleItem(R.string.keep_screen_on, R.drawable.ic_visibility, actions.keepScreenOn, close)
                HorizontalDivider()
            }
            MenuItem(R.string.settings, R.drawable.ic_settings, close, onClick = actions.settings)
            actions.detachOthers?.let {
                // Rex sizes each pane to the client that took it. tmux sizes windows to its clients.
                if (workspace.host.multiplexer == Host.Multiplexer.Rex) {
                    MenuItem(R.string.take_over, R.drawable.ic_open_in_full, close, onClick = it)
                } else {
                    MenuItem(R.string.detach_others, R.drawable.ic_person_remove, close, onClick = it)
                }
            }
            MenuItem(
                if (workspace.keepsRunning) R.string.detach else R.string.disconnect,
                R.drawable.ic_link_off,
                close,
                onClick = actions.disconnect
            )
        }
    }
}

/** A menu item for a [toggle], checked while it is on. */
@Composable
private fun ToggleItem(@StringRes label: Int, @DrawableRes icon: Int, toggle: MenuToggle, close: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null) },
        trailingIcon = { if (toggle.on) Icon(painterResource(R.drawable.ic_check), contentDescription = null) },
        modifier = Modifier.semantics { selected = toggle.on },
        onClick = {
            close()
            toggle.onToggle()
        }
    )
}

// Controls over the terminal leave keyboard focus with it, so typed keys always reach the shell.
private val NotFocusable = Modifier.focusProperties { canFocus = false }

// Amber, which reads on light and dark terminal backgrounds.
private val ATTENTION = Color(0xFFF9AB00)
