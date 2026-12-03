package com.bekti.bektty.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionTest {
    private val pane = TerminalPane("p", columns = 20, rows = 4) {}
    private val emulator get() = pane.emulator

    private fun show(text: String) = pane.receive(text.replace("\n", "\r\n").toByteArray())

    @Test fun selectsAWordThatWrapsOntoTheNextLine() {
        show("ls /usr/local/share/doc/x")
        val word = emulator.wordAt(Cell(19, 0))
        assertEquals("/usr/local/share/doc/x", word?.let(emulator::text))
    }

    @Test fun findsLinksWithoutTheSentenceAroundThem() {
        show("(https://a.io/x).\nhttps://w.org/A_(b)")
        assertEquals("https://a.io/x", emulator.linkAt(Cell(3, 0)))
        assertEquals("https://w.org/A_(b)", emulator.linkAt(Cell(3, 1)))
        assertNull(emulator.linkAt(Cell(0, 0)))
    }

    @Test fun findsEveryMatchIgnoringCaseFromOldestToNewest() {
        show("Error one\nok\nerror two")
        val matches = emulator.find("error")
        assertEquals(listOf(Cell(0, 0), Cell(0, 2)), matches.map { it.start })
        assertEquals(Cell(4, 0), matches[0].end)
    }

    @Test fun selectionStaysOnItsTextAsLinesScrollIn() {
        show("a\nb\nc\nd")
        pane.select(Selection(Cell(0, 1), Cell(0, 1)))
        show("\ne\nf")
        assertEquals("b", pane.selection?.let(emulator::text))
    }

    @Test fun typingClearsTheSelection() {
        show("abc")
        pane.select(Selection(Cell(0, 0), Cell(2, 0)))
        pane.type("x")
        assertNull(pane.selection)
    }
}
