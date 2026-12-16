package com.bekti.bektty.terminal

import com.bekti.bektty.terminal.Ghostty.Style
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GhosttyTest {
    private val events = mutableListOf<String>()
    private val recorder = object : Ghostty.Events {
        override fun reply(bytes: ByteArray) {
            events += "reply ${bytes.decodeToString()}"
        }

        override fun bell() {
            events += "bell"
        }

        override fun title(title: String) {
            events += "title $title"
        }

        override fun copy(text: String) {
            events += "copy $text"
        }

        override fun notify(title: String, body: String) {
            events += "notify $title|$body"
        }

        override fun hold(held: Boolean) {
            events += "hold $held"
        }
    }
    private val terminal = Ghostty.create(columns = 10, rows = 3, historyLimit = 1000, events = recorder)

    @After fun close() = terminal.close()

    private fun write(text: String) = terminal.write(text.toByteArray())

    @Test fun compressesHistoryWithoutChangingIt() {
        val line = "x".repeat(90)
        val wide = Ghostty.create(100, 24, historyLimit = 50_000, recorder)
        repeat(20_000) { wide.write("$it $line\r\n".toByteArray()) }
        val first = Selection(Cell(0, -wide.history), Cell(wide.columns - 1, -wide.history))
        val before = wide.residentBytes
        while (wide.compress()) Unit
        val after = wide.residentBytes
        assertTrue("$before bytes before, $after after", after < before / 4)
        assertEquals("0 $line", wide.text(first))
        wide.close()
    }

    @Test fun resolvesColorsAndBrightensBoldBasicColors() {
        val ansi = IntArray(16) { 0xFF000000.toInt() or it }
        terminal.setColors(foreground = 0xFFEEEEEE.toInt(), background = 0xFF111111.toInt(), cursor = 0, ansi = ansi)
        write("A\u001b[31mB\u001b[1mC\u001b[0;38;2;1;2;3mD")
        val frame = terminal.frame()
        assertEquals(0xFF111111.toInt(), frame.background)
        assertEquals(0, frame.foreground(0, 0))
        assertEquals(ansi[1], frame.foreground(1, 0))
        assertEquals(ansi[9], frame.foreground(2, 0))
        assertTrue(frame.attributes(2, 0) and Style.BOLD != 0)
        assertEquals(0xFF010203.toInt(), frame.foreground(3, 0))
    }

    @Test fun drawsCurlyColoredUnderlines() {
        write("\u001b[4:3;58;2;9;8;7mx")
        val attributes = terminal.frame().attributes(0, 0)
        assertEquals(Style.UNDERLINE_CURLY, Style.underline(attributes))
        assertTrue(attributes and Style.UNDERLINE_COLOR != 0)
        assertEquals(0xFF090807.toInt(), terminal.frame().underlineColor(0, 0))
    }

    @Test fun wideCharactersTakeTwoColumns() {
        write("中a")
        val frame = terminal.frame()
        assertEquals(Style.WIDE, Style.width(frame.attributes(0, 0)))
        assertEquals(Style.WIDE_TAIL, Style.width(frame.attributes(1, 0)))
        assertEquals('a'.code, frame.codepoint(2, 0))
        assertEquals(Ghostty.WIDE_TAIL, terminal.row(0)!!.codepoints[1])
    }

    @Test fun keepsCombiningMarksWithTheirCharacter() {
        write("éx")
        val frame = terminal.frame()
        assertEquals('e'.code, frame.codepoint(0, 0))
        assertArrayEquals(intArrayOf(0x301), frame.graphemes[0])
        assertEquals('x'.code, frame.codepoint(1, 0))
    }

    @Test fun countsTheRowsAWriteScrollsIntoHistory() {
        assertEquals(0, write("a\r\nb"))
        // c fills the third row, then d and e each push a row up.
        assertEquals(2, write("\r\nc\r\nd\r\ne"))
        assertEquals(2, terminal.history)
        assertEquals("a", terminal.text(Selection(Cell(0, -2), Cell(9, -2))))
        // Switching to the other screen and back moves none of this screen's rows.
        assertEquals(0, write("\u001b[?1049h"))
        assertEquals(0, write("\u001b[?1049l"))
    }

    @Test fun copiesWrappedLinesAsOne() {
        write("0123456789ab\r\nnext")
        assertEquals("0123456789ab\nnext", terminal.text(Selection(Cell(0, 0), Cell(3, 2))))
    }

    @Test fun findsEveryMatchFromTheOldestToTheNewest() {
        write("Ab\r\nxx\r\nab\r\nyy\r\naB")
        assertEquals(
            listOf(
                Selection(Cell(0, -2), Cell(1, -2)),
                Selection(Cell(0, 0), Cell(1, 0)),
                Selection(Cell(0, 2), Cell(1, 2))
            ),
            terminal.find("ab")
        )
    }

    @Test fun passesOnWhatProgramsAskFor() {
        write("\u001b]2;Title\u0007\u0007\u001b]9;Done\u0007\u001b]777;notify;Codex;Approve\u001b\\")
        write("\u001b]52;c;aGVsbG8=\u0007\u001b[6n")
        assertEquals(
            listOf("title Title", "bell", "notify |Done", "notify Codex|Approve", "copy hello", "reply \u001b[1;1R"),
            events
        )
    }

    @Test fun encodesTheMouseForProgramsThatTrackIt() {
        assertEquals("", terminal.mouse(Ghostty.Mouse.PRESS, Ghostty.Mouse.LEFT, 0, Cell(2, 1), true).decodeToString())
        write("\u001b[?1000h\u001b[?1006h")
        assertEquals(
            "\u001b[<0;3;2M",
            terminal.mouse(Ghostty.Mouse.PRESS, Ghostty.Mouse.LEFT, 0, Cell(2, 1), true).decodeToString()
        )
    }

    @Test fun aClosedTerminalShowsNothingAndIgnoresInput() {
        terminal.close()
        assertEquals(0, write("hi"))
        assertEquals(0, terminal.frame().columns)
        assertEquals(0, terminal.key(ARROW_UP, 0).size)
        terminal.close()
    }

    private companion object {
        // Ghostty's key codes (GhosttyKey).
        const val ARROW_UP = 78
    }
}
