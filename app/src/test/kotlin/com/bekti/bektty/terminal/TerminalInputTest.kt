package com.bekti.bektty.terminal

import com.termux.terminal.KeyHandler
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalInputTest {
    @Test fun ctrlMakesControlCharacters() {
        assertEquals("\u0003", typed('c'.code, KeyHandler.KEYMOD_CTRL))
        assertEquals("\u0003", typed('C'.code, KeyHandler.KEYMOD_CTRL))
        assertEquals("\u0000", typed(' '.code, KeyHandler.KEYMOD_CTRL))
    }

    @Test fun altSendsEscapeFirst() {
        assertEquals("\u001bb", typed('b'.code, KeyHandler.KEYMOD_ALT))
        assertEquals("\u001b\u0018", typed('x'.code, KeyHandler.KEYMOD_ALT or KeyHandler.KEYMOD_CTRL))
    }

    @Test fun stickyCtrlAppliesToTheNextCharacterOnly() {
        val sent = mutableListOf<String>()
        val pane = TerminalPane("p", columns = 20, rows = 3) { sent += it.decodeToString() }
        val input = TerminalInput { pane }
        input.modifiers.ctrl = StickyModifiers.State.Once
        input.sendText("cd")
        input.sendText("x")
        assertEquals(listOf("\u0003d", "x"), sent)
    }

    @Test fun lockedCtrlStaysOn() {
        val sent = mutableListOf<String>()
        val pane = TerminalPane("p", columns = 20, rows = 3) { sent += it.decodeToString() }
        val input = TerminalInput { pane }
        input.modifiers.ctrl = StickyModifiers.State.Locked
        input.sendText("c")
        input.sendText("d")
        assertEquals(listOf("\u0003", "\u0004"), sent)
    }
}
