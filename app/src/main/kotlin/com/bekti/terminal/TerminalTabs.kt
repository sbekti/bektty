package com.bekti.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@Composable
internal fun TerminalTabs(workspace: Workspace, selected: WorkspaceTab, modifier: Modifier) {
    val scroll = rememberScrollState()
    val positions = remember { mutableMapOf<String, LayoutCoordinates>() }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var dragging by remember { mutableStateOf<String?>(null) }
    var pointerX by remember { mutableFloatStateOf(0f) }
    var hovered by remember { mutableStateOf<String?>(null) }
    val edge = with(LocalDensity.current) { 36.dp.toPx() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl

    fun targetAt(sourceId: String): WorkspaceTab? {
        val source = workspace.tabs.firstOrNull { it.id == sourceId } ?: return null
        val target = workspace.tabs.minByOrNull { tab ->
            val coordinates = positions[tab.id]?.takeIf { it.isAttached } ?: return@minByOrNull Float.MAX_VALUE
            kotlin.math.abs(coordinates.positionInRoot().x + coordinates.size.width / 2f - pointerX)
        } ?: return null
        if (!workspace.canMoveTab(source, target)) return null
        if (source.tmux == null && target.tmux != null) {
            val group = workspace.tabs.filter { it.connection == target.connection }
            return if (workspace.tabs.indexOf(source) < workspace.tabs.indexOf(target)) group.last() else group.first()
        }
        return target
    }

    LaunchedEffect(dragging, rtl) {
        val source = dragging ?: return@LaunchedEffect
        while (dragging == source) {
            val bounds = viewport?.takeIf { it.isAttached }
            if (bounds != null) {
                val left = bounds.positionInRoot().x
                val right = left + bounds.size.width
                val delta = when {
                    pointerX < left + edge -> -10f
                    pointerX > right - edge -> 10f
                    else -> 0f
                }
                if (delta != 0f) scroll.dispatchRawDelta(if (rtl) -delta else delta)
                hovered = targetAt(source)?.id
            }
            delay(16)
        }
    }

    Box(modifier.onGloballyPositioned { viewport = it }) {
        Row(Modifier.horizontalScroll(scroll)) {
            workspace.tabs.forEachIndexed { index, entry ->
                key(entry.id) {
                    val bringIntoView = remember { BringIntoViewRequester() }
                    val active = entry.id == selected.id
                    LaunchedEffect(active) { if (active && dragging == null) bringIntoView.bringIntoView() }
                    DisposableEffect(Unit) { onDispose { positions.remove(entry.id) } }
                    val actions = listOf(-1 to "Move left", 1 to "Move right").mapNotNull { (offset, label) ->
                        val neighbor = workspace.tabs.getOrNull(index + if (rtl) -offset else offset) ?: return@mapNotNull null
                        if (!workspace.canMoveTab(entry, neighbor)) return@mapNotNull null
                        CustomAccessibilityAction(label) { workspace.moveTab(entry.id, neighbor.id) }
                    }
                    val drop = entry.id == hovered
                    val after = workspace.tabs.indexOfFirst { it.id == dragging } < index
                    val dropColor = MaterialTheme.colorScheme.primary
                    var labelBounds by remember { mutableStateOf<LayoutCoordinates?>(null) }
                    val title = entry.window?.label?.ifBlank { entry.host.label }
                        ?: entry.layout?.panes()?.firstOrNull()?.title ?: entry.host.label
                    val dragHandle = Modifier.onGloballyPositioned { labelBounds = it }.pointerInput(entry.id) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                            val pickup = if (down.type == PointerType.Mouse) {
                                awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                            } else {
                                awaitLongPressOrCancellation(down.id)
                            } ?: return@awaitEachGesture
                            fun update(local: Offset) {
                                val bounds = labelBounds ?: return
                                if (!bounds.isAttached) return
                                pointerX = bounds.localToRoot(local).x
                                hovered = targetAt(entry.id)?.id
                            }
                            dragging = entry.id
                            pickup.consume()
                            update(pickup.position)
                            try {
                                val completed = horizontalDrag(pickup.id) { change ->
                                    update(change.position)
                                    change.consume()
                                }
                                if (completed) targetAt(entry.id)?.let { workspace.moveTab(entry.id, it.id) }
                            } finally {
                                dragging = null
                                hovered = null
                            }
                        }
                    }
                    Box(
                        Modifier.widthIn(min = 120.dp, max = 192.dp).width(IntrinsicSize.Max)
                            .bringIntoViewRequester(bringIntoView)
                            .onGloballyPositioned { positions[entry.id] = it }
                            .background(if (dragging == entry.id) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Tab(
                                selected = active,
                                onClick = { workspace.select(entry.id) },
                                modifier = Modifier.weight(1f).height(48.dp).then(dragHandle)
                                    .semantics { customActions = actions },
                                text = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                            IconButton(onClick = { workspace.closeTab(entry) }, modifier = Modifier.size(48.dp)) {
                                Icon(painterResource(R.drawable.ic_close), contentDescription = "Close tab: $title",
                                    modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (active) Box(Modifier.align(Alignment.BottomCenter).matchParentSize()) {
                            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp).background(dropColor))
                        }
                        if (drop) Box(Modifier.align(if (after) Alignment.CenterEnd else Alignment.CenterStart)
                            .height(28.dp).width(2.dp).background(dropColor))
                    }
                }
            }
        }
    }
}
