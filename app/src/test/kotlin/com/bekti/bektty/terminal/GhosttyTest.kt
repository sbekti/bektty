package com.bekti.bektty.terminal

import com.bekti.bektty.terminal.Ghostty.Style
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GhosttyTest {
    private val events = mutableListOf<String>()
    private val terminal = Ghostty.create(
        columns = 10,
        rows = 3,
        historyLimit = 1000,
        events = object : Ghostty.Events {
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
    )

    private fun write(text: String) = terminal.write(text.toByteArray())

    /** The text of [row] as the frame shows it. */
    private fun shown(row: Int): String {
        val frame = terminal.frame()
        return (0 until frame.columns).map { frame.codepoint(it, row) }
            .joinToString("") { if (it > 0) String(Character.toChars(it)) else " " }.trimEnd()
    }

    @Test fun drawsWhatProgramsPrint() {
        write("hi\r\nthere")
        assertEquals("hi", shown(0))
        assertEquals("there", shown(1))
        assertEquals(5, terminal.frame().cursorColumn)
        assertEquals(1, terminal.frame().cursorRow)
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
    }

    @Test fun countsNoRowsScrolledWhenSwitchingScreens() {
        write("1\r\n2\r\n3\r\n4\r\n5")
        assertEquals(0, write("\u001b[?1049h"))
        assertEquals(0, write("\u001b[?1049l"))
    }

    @Test fun keepsTheSameLinesInViewWhileScrolledBack() {
        write("a\r\nb\r\nc\r\nd\r\ne")
        terminal.scrollBack(1)
        assertEquals("b", shown(0))
        write("\r\nf")
        assertEquals("b", shown(0))
        assertEquals(2, terminal.scrollback)
        terminal.scrollBack(0)
        assertEquals("d", shown(0))
        // Back on the live screen, the view follows new output again.
        write("\r\ng")
        assertEquals("g", shown(2))
    }

    @Test fun readsRowsAndWhetherTheyWrap() {
        write("0123456789ab")
        assertTrue(terminal.row(0)!!.wrapped)
        assertEquals('a'.code, terminal.row(1)!!.codepoints[0])
        assertFalse(terminal.row(1)!!.wrapped)
        assertNull(terminal.row(-1))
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

    @Test fun readsTheHyperlinksProgramsPutOnText() {
        write("\u001b]8;;https://example.com\u001b\\link\u001b]8;;\u001b\\ no")
        assertEquals("https://example.com", terminal.link(Cell(2, 0)))
        assertNull(terminal.link(Cell(6, 0)))
    }

    @Test fun passesOnWhatProgramsAskFor() {
        write("\u001b]2;Title\u0007\u0007\u001b]9;Done\u0007\u001b]777;notify;Codex;Approve\u001b\\")
        write("\u001b]52;c;aGVsbG8=\u0007\u001b[6n")
        assertEquals(
            listOf("title Title", "bell", "notify |Done", "notify Codex|Approve", "copy hello", "reply \u001b[1;1R"),
            events
        )
    }

    @Test fun reportsTheModesProgramsSet() {
        assertFalse(terminal.mouseTracking || terminal.alternateScreen)
        write("\u001b[?1000h\u001b[?1049h\u001b[?2026h\u001b[?1004h\u001b[>1u")
        assertTrue(terminal.mouseTracking)
        assertTrue(terminal.alternateScreen)
        assertTrue(terminal.focusEvents)
        assertTrue(terminal.kittyKeyboard)
    }

    @Test fun encodesKeysForTheProgramsModes() {
        assertEquals("\u001b[A", terminal.key(ARROW_UP, 0).decodeToString())
        write("\u001b[?1h")
        assertEquals("\u001bOA", terminal.key(ARROW_UP, 0).decodeToString())
        write("\u001b[>1u")
        assertEquals(
            "\u001b[105;5u",
            terminal.key(KEY_I, Ghostty.Mods.CTRL, text = "i", unshifted = 'i'.code).decodeToString()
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

    @Test fun bracketsPastesForProgramsThatAsk() {
        assertEquals("a\rb", terminal.paste("a\nb").decodeToString())
        write("\u001b[?2004h")
        assertEquals("\u001b[200~a\nb\u001b[201~", terminal.paste("a\nb").decodeToString())
    }

    @Test fun aClosedTerminalShowsNothingAndIgnoresInput() {
        terminal.close()
        assertEquals(0, write("hi"))
        assertEquals(0, terminal.frame().columns)
        assertEquals(0, terminal.key(ARROW_UP, 0).size)
        terminal.close()
    }

    @Test fun readsNoTerminalFromBytesThatArentASnapshot() {
        val garbage = "GHOSTSNP not really".toByteArray()
        assertNull(
            Ghostty.decode(
                garbage,
                garbage.size,
                1000,
                object : Ghostty.Events {
                    override fun reply(bytes: ByteArray) = Unit
                    override fun bell() = Unit
                    override fun title(title: String) = Unit
                    override fun copy(text: String) = Unit
                    override fun notify(title: String, body: String) = Unit
                    override fun hold(held: Boolean) = Unit
                }
            )
        )
    }

    private companion object {
        // Ghostty's key codes (GhosttyKey).
        const val ARROW_UP = 78
        const val KEY_I = 28
    }
}
