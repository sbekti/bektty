package com.bekti.bektty.ui.terminal

import androidx.annotation.StringRes
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.CustomKey
import com.bekti.bektty.terminal.KeySequence

/** A button in the shortcut panel: what it shows, what it does, and the keys it sends. */
internal class AgentShortcut(val cap: String, @param:StringRes val description: Int?, val sequence: String)

/** The tabs of the shortcut panel. */
internal enum class ShortcutTab(@param:StringRes val title: Int) {
    ClaudeCode(R.string.panel_claude_code),
    Codex(R.string.panel_codex),
    Tmux(R.string.panel_tmux),
    Custom(R.string.panel_custom);

    companion object {
        /**
         * The agent a tab runs, from its title: the tmux window name, which tmux sets to the running
         * command, or the title a shell such as zsh with oh-my-zsh sets.
         */
        fun detect(title: String?): ShortcutTab? {
            val name = title?.lowercase() ?: return null
            return when {
                "claude" in name -> ClaudeCode
                "codex" in name -> Codex
                else -> null
            }
        }
    }
}

private fun command(name: String, description: Int) = AgentShortcut(name, description, "text:$name, Enter")

/** Claude Code's keys and common commands, from its documentation. */
private val CLAUDE_CODE = listOf(
    AgentShortcut("Esc", R.string.shortcut_interrupt, "Esc"),
    AgentShortcut("Esc Esc", R.string.shortcut_rewind, "Esc, Esc"),
    AgentShortcut("⇧Tab", R.string.shortcut_mode, "S-Tab"),
    AgentShortcut("^C", R.string.shortcut_stop, "C-c"),
    AgentShortcut("^O", R.string.shortcut_transcript, "C-o"),
    AgentShortcut("^T", R.string.shortcut_tasks, "C-t"),
    AgentShortcut("^R", R.string.shortcut_history, "C-r"),
    AgentShortcut("Alt+P", R.string.shortcut_model, "M-p"),
    command("/clear", R.string.shortcut_new_conversation),
    command("/compact", R.string.shortcut_compact),
    command("/resume", R.string.shortcut_resume),
    command("/model", R.string.shortcut_model),
    command("/context", R.string.shortcut_context),
    command("/usage", R.string.shortcut_usage),
    command("/diff", R.string.shortcut_diff),
    command("/memory", R.string.shortcut_memory),
    command("/help", R.string.shortcut_help)
)

/** Codex's keys and common commands, from its documentation. */
private val CODEX = listOf(
    AgentShortcut("Esc", R.string.shortcut_interrupt, "Esc"),
    AgentShortcut("Esc Esc", R.string.shortcut_edit_previous, "Esc, Esc"),
    AgentShortcut("^R", R.string.shortcut_history, "C-r"),
    AgentShortcut("^O", R.string.shortcut_copy_response, "C-o"),
    command("/new", R.string.shortcut_new_conversation),
    command("/compact", R.string.shortcut_compact),
    command("/resume", R.string.shortcut_resume),
    command("/model", R.string.shortcut_model),
    command("/permissions", R.string.shortcut_permissions),
    command("/plan", R.string.shortcut_plan),
    command("/status", R.string.shortcut_status),
    command("/diff", R.string.shortcut_diff),
    command("/review", R.string.shortcut_review)
)

/** tmux's default key bindings, each after the prefix. */
private fun tmux(prefix: String) = listOf(
    "c" to R.string.shortcut_tmux_new_window,
    "n" to R.string.shortcut_tmux_next_window,
    "p" to R.string.shortcut_tmux_previous_window,
    "w" to R.string.shortcut_tmux_windows,
    "%" to R.string.split_right,
    "\"" to R.string.split_down,
    "o" to R.string.shortcut_tmux_next_pane,
    "z" to R.string.shortcut_tmux_zoom,
    "[" to R.string.shortcut_tmux_scroll,
    "d" to R.string.detach
).map { (key, description) ->
    // Characters that mean something in a key sequence go as text.
    val step = if (key.length == 1 && key[0].isLetter()) key else "text:$key"
    AgentShortcut(key, description, "$prefix, $step")
}

/** The shortcuts on [tab]. */
internal fun shortcuts(tab: ShortcutTab, tmuxPrefix: String, custom: List<CustomKey>): List<AgentShortcut> =
    when (tab) {
        ShortcutTab.ClaudeCode -> CLAUDE_CODE
        ShortcutTab.Codex -> CODEX
        ShortcutTab.Tmux -> tmux(tmuxPrefix)
        ShortcutTab.Custom -> custom.map { AgentShortcut(it.label, null, it.sequence) }
    }

/**
 * Shortcuts for coding agents and tmux, above the extra keys, as in Moshi. Tapping one sends it
 * and closes the panel. [tabs] leaves out tmux when tmux already runs as native tabs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ShortcutPanel(
    tabs: List<ShortcutTab>,
    selected: ShortcutTab,
    onSelect: (ShortcutTab) -> Unit,
    tmuxPrefix: String,
    custom: List<CustomKey>,
    onSend: (KeySequence) -> Unit
) {
    val index = tabs.indexOf(selected).coerceAtLeast(0)
    Column(Modifier.fillMaxWidth()) {
        SecondaryScrollableTabRow(
            selectedTabIndex = index,
            containerColor = Color.Transparent,
            contentColor = TerminalForeground,
            edgePadding = 8.dp,
            indicator = {
                TabRowDefaults.SecondaryIndicator(Modifier.tabIndicatorOffset(index), color = TerminalForeground)
            },
            divider = {}
        ) {
            tabs.forEach { tab ->
                Tab(
                    selected = tab == selected,
                    onClick = { onSelect(tab) },
                    text = { Text(stringResource(tab.title)) },
                    selectedContentColor = TerminalForeground,
                    unselectedContentColor = TerminalForeground.copy(alpha = HINT_ALPHA)
                )
            }
        }
        val items = shortcuts(tabs[index], tmuxPrefix, custom)
        FlowRow(
            Modifier
                .fillMaxWidth()
                .heightIn(max = PANEL_MAX_HEIGHT)
                .verticalScroll(rememberScrollState())
                .padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (items.isEmpty()) {
                Text(
                    stringResource(R.string.panel_custom_empty),
                    color = TerminalForeground.copy(alpha = HINT_ALPHA),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(8.dp)
                )
            }
            items.forEach { shortcut ->
                val sequence = KeySequence.parseOrNull(shortcut.sequence) ?: return@forEach
                ShortcutButton(shortcut) { onSend(sequence) }
            }
        }
    }
}

@Composable
private fun ShortcutButton(shortcut: AgentShortcut, onClick: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(
        Modifier
            .widthIn(min = 72.dp, max = 200.dp)
            .border(1.dp, TerminalForeground.copy(alpha = BORDER_ALPHA), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            shortcut.cap,
            color = TerminalForeground,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        shortcut.description?.let {
            Text(
                stringResource(it),
                color = TerminalForeground.copy(alpha = HINT_ALPHA),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private val PANEL_MAX_HEIGHT = 168.dp
private const val HINT_ALPHA = 0.7f
private const val BORDER_ALPHA = 0.3f
