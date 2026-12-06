package com.bekti.bektty.ui.terminal

import android.view.KeyEvent
import com.bekti.bektty.data.CustomKey
import com.bekti.bektty.data.Settings
import com.bekti.bektty.terminal.KeySequence
import com.termux.terminal.KeyHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ShortcutTest {
    @Test fun everyPanelShortcutParses() {
        for (tab in ShortcutTab.entries) {
            for (shortcut in shortcuts(tab, Settings.DEFAULT_TMUX_PREFIX, emptyList())) {
                assertNotNull("${tab.name} ${shortcut.cap}", KeySequence.parseOrNull(shortcut.sequence))
            }
        }
    }

    @Test fun tmuxSymbolsGoAsTextAfterThePrefix() {
        val split = shortcuts(ShortcutTab.Tmux, "C-a", emptyList()).first { it.cap == "%" }
        assertEquals(
            listOf(
                KeySequence.Step.Char('a'.code, KeyHandler.KEYMOD_CTRL),
                KeySequence.Step.Text("%")
            ),
            KeySequence.parse(split.sequence).steps
        )
    }

    @Test fun detectsTheAgentFromTheTabTitle() {
        assertEquals(ShortcutTab.ClaudeCode, ShortcutTab.detect("claude"))
        assertEquals(ShortcutTab.Codex, ShortcutTab.detect("codex --full-auto"))
        assertEquals(null, ShortcutTab.detect("zsh"))
        assertEquals(null, ShortcutTab.detect(null))
    }

    @Test fun defaultRowHasEveryKeyAndSkipsMissingOnes() {
        assertEquals(
            Settings.DEFAULT_EXTRA_KEYS,
            ExtraKey.resolve(Settings.DEFAULT_EXTRA_KEYS, emptyList()).map {
                it.id
            }
        )
        val custom = CustomKey(id = "custom:1", label = "gs", sequence = "text:git status, Enter")
        assertEquals(
            listOf("esc", "custom:1"),
            ExtraKey.resolve(listOf("esc", "gone", "custom:1"), listOf(custom)).map {
                it.id
            }
        )
    }

    @Test fun followsChromeForTabsAndKeepsShellKeys() {
        assertEquals(Shortcut.GoToTab(0), Shortcut.of(KeyEvent.KEYCODE_1, ctrl = true, shift = false))
        assertEquals(Shortcut.LastTab, Shortcut.of(KeyEvent.KEYCODE_9, ctrl = true, shift = false))
        assertEquals(Shortcut.NextTab, Shortcut.of(KeyEvent.KEYCODE_PAGE_DOWN, ctrl = true, shift = false))
        assertEquals(Shortcut.NewTab, Shortcut.of(KeyEvent.KEYCODE_T, ctrl = true, shift = true))
        // Ctrl+W deletes a word in the shell, so it stays there.
        assertEquals(null, Shortcut.of(KeyEvent.KEYCODE_W, ctrl = true, shift = false))
        assertEquals(null, Shortcut.of(KeyEvent.KEYCODE_1, ctrl = true, shift = true))
        assertEquals("Ctrl+Shift+T", Shortcut.keys(Shortcut.NewTab))
        assertEquals("Ctrl+3", Shortcut.keys(Shortcut.GoToTab(2)))
        assertEquals(Shortcut.MoveTabLeft, Shortcut.of(KeyEvent.KEYCODE_PAGE_UP, ctrl = true, shift = true))
        assertEquals(Shortcut.FullScreen, Shortcut.of(KeyEvent.KEYCODE_F11, ctrl = false, shift = false))
    }

    @Test fun swapsPanesWithTheBracketsAsTmuxDoesWithBraces() {
        assertEquals(
            Shortcut.SwapPane(next = true),
            Shortcut.of(KeyEvent.KEYCODE_RIGHT_BRACKET, ctrl = true, shift = true)
        )
        assertEquals("Ctrl+Shift+[", Shortcut.keys(Shortcut.SwapPane(next = false)))
    }
}
