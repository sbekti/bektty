package com.bekti.bektty.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectionTest {
    private val pane = TerminalPane("p", columns = 20, rows = 4) {}
    private val terminal get() = pane.terminal

    private fun show(text: String) = pane.receive(text.replace("\n", "\r\n").toByteArray())

    @Test fun selectsAWordThatWrapsOntoTheNextLine() {
        show("ls /usr/local/share/doc/x")
        val word = terminal.wordAt(Cell(19, 0))
        assertEquals("/usr/local/share/doc/x", word?.let(terminal::text))
    }

    @Test fun findsEveryMatchIgnoringCaseByRowAndColumn() {
        show("a Match and match\nnone\nmatch")
        assertEquals(listOf(2..6, 12..16), findInRow("match", terminal.row(0)!!.codepoints))
        assertEquals(emptyList<IntRange>(), findInRow("match", terminal.row(1)!!.codepoints))
        assertEquals(
            listOf(
                Selection(Cell(2, 0), Cell(6, 0)),
                Selection(Cell(12, 0), Cell(16, 0)),
                Selection(Cell(0, 2), Cell(4, 2))
            ),
            terminal.find("match")
        )
    }

    @Test fun findsMatchesOnAndAfterWideCharacters() {
        show("\u65e5\u672c match")
        assertEquals(listOf(5..9), findInRow("match", terminal.row(0)!!.codepoints))
        assertEquals(listOf(2..3), findInRow("\u672c", terminal.row(0)!!.codepoints))
    }

    @Test fun findsLinksWithoutTheSentenceAroundThem() {
        show("(https://a.io/x).\nhttps://w.org/A_(b)")
        assertEquals("https://a.io/x", terminal.linkAt(Cell(3, 0))?.url)
        assertEquals("https://w.org/A_(b)", terminal.linkAt(Cell(3, 1))?.url)
        assertNull(terminal.linkAt(Cell(0, 0)))
    }

    @Test fun opensTheHyperlinkAProgramPutOnText() {
        // A long link broken onto two lines by the program, as Claude Code does, then plain text.
        show("\u001b]8;;https://github.com/o/r/pull/1\u001b\\PR #1 is\nready\u001b]8;;\u001b\\ now")
        assertEquals("https://github.com/o/r/pull/1", terminal.linkAt(Cell(0, 0))?.url)
        assertEquals("https://github.com/o/r/pull/1", terminal.linkAt(Cell(2, 1))?.url)
        assertNull(terminal.linkAt(Cell(7, 1)))
    }

    @Test fun forgetsHyperlinksOnTextThatIsErasedOrOverwritten() {
        show("\u001b]8;;https://a.io\u001b\\abc\u001b]8;;\u001b\\")
        show("\rx")
        assertNull(terminal.linkAt(Cell(0, 0)))
        assertEquals("https://a.io", terminal.linkAt(Cell(1, 0))?.url)
        show("\u001b[2K")
        assertNull(terminal.linkAt(Cell(1, 0)))
    }

    @Test fun keepsHyperlinksWhenLinesReflow() {
        show("0123456789012345\u001b]8;;https://a.io\u001b\\link\u001b]8;;\u001b\\")
        pane.resize(10, 4)
        assertEquals("https://a.io", terminal.linkAt(Cell(7, 1))?.url)
    }

    @Test fun findsTheCellsOfALinkThatWraps() {
        // The link starts after "see (" and wraps at column 20. Its closing bracket and dot are not part of it.
        show("see (https://a.io/abcdefghijklm).")
        assertEquals(Selection(Cell(5, 0), Cell(10, 1)), terminal.linkAt(Cell(2, 1))?.cells)
    }

    @Test fun findsTheCellsOfAHyperlink() {
        show("go \u001b]8;;https://a.io\u001b\\here\u001b]8;;\u001b\\ now")
        assertEquals(Selection(Cell(3, 0), Cell(6, 0)), terminal.linkAt(Cell(4, 0))?.cells)
    }

    @Test fun opensOnlyWebHyperlinks() {
        show("\u001b]8;;intent://x#Intent;end\u001b\\tap\u001b]8;;\u001b\\")
        assertNull(terminal.linkAt(Cell(0, 0)))
    }

    @Test fun findsEveryMatchIgnoringCaseFromOldestToNewest() {
        show("Error one\nok\nerror two")
        val matches = terminal.find("error")
        assertEquals(listOf(Cell(0, 0), Cell(0, 2)), matches.map { it.start })
        assertEquals(Cell(4, 0), matches[0].end)
    }

    @Test fun selectionStaysOnItsTextAsLinesScrollIn() {
        show("a\nb\nc\nd")
        pane.select(Selection(Cell(0, 1), Cell(0, 1)))
        show("\ne\nf")
        assertEquals("b", pane.selection?.let(terminal::text))
    }

    @Test fun typingClearsTheSelection() {
        show("abc")
        pane.select(Selection(Cell(0, 0), Cell(2, 0)))
        pane.type("x")
        assertNull(pane.selection)
    }
}
