package com.bekti.bektty.ui.terminal

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.bekti.bektty.R
import com.bekti.bektty.data.CustomKey
import com.bekti.bektty.terminal.KeySequence

/** A key that can go on the extra keys row. Settings stores the [id]s of those on the row, in order. */
internal sealed interface ExtraKey {
    val id: String

    /** What the key shows: a short [cap], or an [icon]. */
    val cap: String?

    @get:DrawableRes val icon: Int?

    /** Sends [sequence]. Arrow keys and others that move [repeats] while held. */
    data class Send(
        override val id: String,
        override val cap: String?,
        override val icon: Int? = null,
        @param:StringRes val name: Int? = null,
        val label: String? = null,
        val sequence: KeySequence,
        val repeats: Boolean = false
    ) : ExtraKey

    /** Ctrl or Alt, which apply to the next key. */
    data class Modifier(override val id: String, override val cap: String, @param:StringRes val name: Int) : ExtraKey {
        override val icon: Int? = null
    }

    /** Pastes the clipboard, or opens the shortcut panel. */
    data class Action(override val id: String, override val icon: Int, @param:StringRes val name: Int) : ExtraKey {
        override val cap: String? = null
    }

    companion object {
        const val SHORTCUTS = "shortcuts"
        const val PASTE = "paste"
        const val CTRL = "ctrl"
        const val ALT = "alt"

        private fun send(id: String, cap: String, sequence: String, name: Int? = null, repeats: Boolean = false) = Send(
            id,
            cap,
            name = name,
            label = cap.takeIf {
                name == null
            },
            sequence = KeySequence.parse(sequence),
            repeats = repeats
        )

        private fun icon(id: String, icon: Int, name: Int, sequence: String) =
            Send(id, null, icon, name, sequence = KeySequence.parse(sequence), repeats = true)

        /** Every built-in key, in the order Settings offers them. */
        val BUILT_IN: List<ExtraKey> = listOf(
            Action(SHORTCUTS, R.drawable.ic_bolt, R.string.key_shortcuts),
            send("esc", "Esc", "Esc", R.string.key_esc),
            send("tab", "Tab", "Tab", R.string.key_tab),
            send("shift_tab", "⇧Tab", "S-Tab", R.string.key_shift_tab),
            Modifier(CTRL, "Ctrl", R.string.key_ctrl),
            Modifier(ALT, "Alt", R.string.key_alt),
            send("ctrl_c", "^C", "C-c", R.string.key_interrupt),
            icon("left", R.drawable.ic_chevron_left, R.string.key_left, "Left"),
            icon("up", R.drawable.ic_expand_less, R.string.key_up, "Up"),
            icon("down", R.drawable.ic_expand_more, R.string.key_down, "Down"),
            icon("right", R.drawable.ic_chevron_right, R.string.key_right, "Right"),
            send("home", "Home", "Home", R.string.key_home),
            send("end", "End", "End", R.string.key_end),
            send("page_up", "PgUp", "PgUp", R.string.key_page_up, repeats = true),
            send("page_down", "PgDn", "PgDn", R.string.key_page_down, repeats = true),
            Send(
                "enter",
                null,
                R.drawable.ic_keyboard_return,
                R.string.key_enter,
                sequence = KeySequence.parse("Enter")
            ),
            send("slash", "/", "text:/", R.string.key_slash),
            send("tilde", "~", "text:~", R.string.key_tilde),
            send("dash", "-", "text:-", R.string.key_dash),
            send("pipe", "|", "text:|", R.string.key_pipe),
            send("underscore", "_", "text:_", R.string.key_underscore),
            send("backslash", "\\", "text:\\", R.string.key_backslash),
            Action(PASTE, R.drawable.ic_content_paste, R.string.paste)
        )

        /** The keys for [ids], built in or [custom], skipping ids that no longer exist. */
        fun resolve(ids: List<String>, custom: List<CustomKey>): List<ExtraKey> {
            val all = BUILT_IN + custom.mapNotNull(::of)
            return ids.mapNotNull { id -> all.firstOrNull { it.id == id } }
        }

        /** A custom key, or null when its sequence no longer parses. */
        fun of(key: CustomKey): ExtraKey? = KeySequence.parseOrNull(key.sequence)?.let {
            Send(key.id, key.label, label = key.label, sequence = it)
        }
    }
}

/** The key's name, for TalkBack and Settings. */
@Composable
internal fun ExtraKey.name(): String = when (this) {
    is ExtraKey.Send -> name?.let { stringResource(it) } ?: label.orEmpty()
    is ExtraKey.Modifier -> stringResource(name)
    is ExtraKey.Action -> stringResource(name)
}
