package com.bekti.bektty.terminal

import com.termux.terminal.KeyHandler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalInputTest {
    private fun bytes(sequence: String): List<String> {
        val sent = mutableListOf<String>()
        val pane = TerminalPane("p", columns = 20, rows = 3) { sent += it.decodeToString() }
        runBlocking { TerminalInput { pane }.play(KeySequence.parse(sequence)) }
        return sent
    }

    @Test fun playsKeySequences() {
        assertEquals(listOf("\u0002", "c"), bytes("C-b, c"))
        assertEquals(listOf("\u001b[Z"), bytes("S-Tab"))
        assertEquals(listOf("/compact", "\r"), bytes("text:/compact, Enter"))
        assertEquals(listOf("\u001b", "\u001b"), bytes("Esc, Esc"))
        assertEquals(listOf("\u001bp"), bytes("M-p"))
        assertEquals(listOf("a,b"), bytes("text:a\\,b"))
    }

    @Test(expected = KeySequence.Invalid::class)
    fun rejectsUnknownKeys() {
        KeySequence.parse("C-b, banana")
    }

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
        runBlocking {
            input.play(KeySequence.parse("text:cd"))
            input.play(KeySequence.parse("x"))
        }
        assertEquals(listOf("\u0003d", "x"), sent)
    }

    @Test fun lockedCtrlStaysOn() {
        val sent = mutableListOf<String>()
        val pane = TerminalPane("p", columns = 20, rows = 3) { sent += it.decodeToString() }
        val input = TerminalInput { pane }
        input.modifiers.ctrl = StickyModifiers.State.Locked
        runBlocking { input.play(KeySequence.parse("c, d")) }
        assertEquals(listOf("\u0003", "\u0004"), sent)
    }
}
