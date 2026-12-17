package com.bekti.bektty.terminal

import android.view.KeyEvent
import com.bekti.bektty.rex.RexStreamTest
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalPaneTest {
    private val sent = mutableListOf<String>()
    private var now = 0L
    private val pane = TerminalPane("p", columns = 20, rows = 3, clock = { now }) { sent += it.decodeToString() }

    @After fun close() = pane.close()

    private fun row(index: Int, of: TerminalPane = pane) =
        of.terminal.text(Selection(Cell(0, index), Cell(of.terminal.columns - 1, index)))

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun compressesRestoredHistoryAfterOutputPausesWithoutReportingNewActivity() = runTest {
        pane.compressionScope = this
        pane.applyHistoryLimit(30_000)
        pane.resize(100, 24)
        var outputs = 0
        pane.onOutput = { outputs++ }
        val history = "history\r\n".repeat(20_000).toByteArray()
        pane.restore(history)
        val before = pane.terminal.residentBytes
        testScheduler.advanceUntilIdle()
        assertTrue(pane.terminal.residentBytes < before / 2)
        pane.restore(history)
        testScheduler.advanceTimeBy(4_000)
        pane.receive("live".toByteArray())
        testScheduler.advanceTimeBy(2_000)
        assertEquals(before, pane.terminal.residentBytes)
        testScheduler.advanceUntilIdle()
        assertTrue(pane.terminal.residentBytes < before / 2)
        assertEquals(1, outputs)
        assertEquals("history", row(-pane.history))
    }

    @Test fun loadsTheScreenHistoryAndModesFromARexSnapshot() = runTest {
        pane.applyCursor(Ghostty.Cursor.Bar)
        pane.receive("old".toByteArray())
        assertTrue(pane.load(RexStreamTest.rexSnapshot()))
        assertEquals(80 to 24, pane.terminal.columns to pane.terminal.rows)
        assertEquals(7, pane.history)
        assertEquals("line 1 curly", row(-7))
        assertEquals("line 30 curly", row(22))
        assertEquals("fixture title", pane.title)
        // The program's bracketed paste mode comes with it, and the user's cursor still applies.
        pane.paste("x")
        assertEquals("\u001b[200~x\u001b[201~", sent.last())
        assertEquals(Ghostty.Cursor.Bar, pane.terminal.frame().cursor)
    }

    @Test fun keepsTheScreenWhenTheCallerOfALoadIsCanceled() = runTest {
        pane.receive("NEW".toByteArray())
        launch {
            // As a reader that a newer one replaced while it was decoding.
            cancel()
            pane.load(RexStreamTest.rexSnapshot())
        }.join()
        assertEquals("NEW", row(0))
    }

    @Test fun keepsTheScreenWhenASnapshotCantBeRead() = runTest {
        pane.receive("old".toByteArray())
        assertFalse(pane.load("GHOSTSNP not really".toByteArray()))
        assertEquals("old", row(0))
    }

    @Test fun answersQueriesUnlessTheServerAnswersThemItself() {
        pane.receive("ab\u001b[6n".toByteArray())
        assertEquals(listOf("\u001b[1;3R"), sent)
        // A tmux or Rex server runs its own terminal for the program, which already answered.
        val copy = mutableListOf<String>()
        val replica = TerminalPane("r", columns = 20, rows = 3, answersQueries = false) { copy += it.decodeToString() }
        replica.receive("ab\u001b[6n\u001b[c".toByteArray())
        replica.paste("x")
        assertEquals(listOf("x"), copy)
        replica.close()
    }

    @Test fun reportsKeysWithTheKittyProtocolOnceAProgramTurnsItOn() {
        fun press(keyCode: Int, mods: Int = 0, text: String? = null, unshifted: Int = 0): String? {
            sent.clear()
            return sent.takeIf { pane.kittyKey(keyCode, mods, Ghostty.PRESS, text, unshifted) }?.joinToString("")
        }
        assertFalse(pane.terminal.kittyKeyboard)
        // Disambiguate escape codes, as Neovim and Helix ask for.
        pane.receive("\u001b[>1u".toByteArray())
        assertTrue(pane.terminal.kittyKeyboard)
        assertEquals("\t", press(KeyEvent.KEYCODE_TAB, text = "\t"))
        assertEquals("\u001b[105;5u", press(KeyEvent.KEYCODE_I, Ghostty.Mods.CTRL, "i", 'i'.code))
        assertEquals("\u001b[27u", press(KeyEvent.KEYCODE_ESCAPE))
        assertEquals("\u001b[13;2u", press(KeyEvent.KEYCODE_ENTER, Ghostty.Mods.SHIFT, "\r"))
        assertEquals("a", press(KeyEvent.KEYCODE_A, text = "a", unshifted = 'a'.code))
        assertFalse(pane.kittyKey(KeyEvent.KEYCODE_A, 0, Ghostty.RELEASE, null, 'a'.code))
        // Report releases too.
        pane.receive("\u001b[=3u".toByteArray())
        assertTrue(pane.kittyKey(KeyEvent.KEYCODE_A, 0, Ghostty.RELEASE, null, 'a'.code))
        assertEquals("\u001b[97;1:3u", sent.last())
        // The program turns it off again on its way out.
        pane.receive("\u001b[<u".toByteArray())
        assertFalse(pane.terminal.kittyKeyboard)
    }

    @Test fun trimsHistoryToALowerLimitAtOnce() {
        pane.receive((1..20_000).joinToString("\r\n").toByteArray())
        assertTrue(pane.history > 19_000)
        pane.applyHistoryLimit(5_000)
        // Ghostty drops history a page at a time, so it keeps a little under the limit.
        assertTrue(pane.history in 4_000..5_000)
        pane.receive((1..20_000).joinToString("\r\n").toByteArray())
        assertTrue(pane.history in 4_000..5_000)
    }

    @Test fun ignoresTheScreenTitleStringThatShellsSendInsideTmux() {
        pane.receive("\u001bkseq\u001b\\1\r\n".toByteArray())
        assertEquals("1", row(0))
    }

    @Test fun keepsTheSameLinesInViewWhileScrolledBack() {
        pane.receive("a\r\nb\r\nc\r\nd\r\ne".toByteArray())
        pane.scrollBy(1)
        assertEquals("b", row(-pane.scrollback))
        pane.receive("\r\nf".toByteArray())
        assertEquals("b", row(-pane.scrollback))
        // Back on the live screen, the view follows new output again.
        pane.scrollBy(-pane.scrollback)
        pane.receive("\r\ng".toByteArray())
        assertEquals("g", row(2))
        assertEquals(0, pane.scrollback)
    }

    @Test fun passesOnNotificationsAndTheBell() {
        val alerts = mutableListOf<Alert>()
        pane.onAlert = { alerts += it }
        pane.receive("\u001b]9;Turn complete\u0007".toByteArray())
        pane.receive("\u001b]9;4;1;50\u0007".toByteArray()) // ConEmu progress, not a notification.
        pane.receive("\u001b]777;notify;Codex;Needs approval\u001b\\".toByteArray())
        pane.receive("\u0007".toByteArray())
        assertEquals(
            listOf(
                Alert.Notification(null, "Turn complete"),
                Alert.Notification("Codex", "Needs approval"),
                Alert.Bell
            ),
            alerts
        )
    }

    @Test fun reportsFocusOnlyToProgramsThatAsk() {
        pane.focus(false)
        assertEquals(emptyList<String>(), sent)
        pane.receive("\u001b[?1004h".toByteArray())
        pane.focus(false)
        pane.focus(true)
        assertEquals(listOf("\u001b[O", "\u001b[I"), sent)
    }

    @Test fun programsCanChangeTheCursorAndReturnToTheUsersStyle() {
        pane.applyCursor(Ghostty.Cursor.Bar)
        assertEquals(Ghostty.Cursor.Bar, pane.terminal.frame().cursor)
        pane.receive("\u001b[2 q".toByteArray())
        assertEquals(Ghostty.Cursor.Block, pane.terminal.frame().cursor)
        pane.receive("\u001b[0 q".toByteArray())
        assertEquals(Ghostty.Cursor.Bar, pane.terminal.frame().cursor)
        // tmux reloads start a new terminal, which keeps the user's style.
        pane.restore(ByteArray(0))
        assertEquals(Ghostty.Cursor.Bar, pane.terminal.frame().cursor)
    }

    @Test fun keepsRedrawingTheNewViewWhenTheOldOneLeavesLate() {
        val redraws = mutableListOf<String>()
        fun viewer(name: String) = object : TerminalPane.Viewer {
            override fun changed() {
                redraws += name
            }

            override fun copy(text: String) = Unit

            override fun bell() = Unit
        }
        val old = viewer("old")
        val new = viewer("new")
        pane.attach(old)
        // Switching screens: the new view attaches, the old one shows the pane once more, then leaves.
        pane.attach(new)
        pane.attach(old)
        pane.detach(old)
        pane.receive("x".toByteArray())
        assertEquals(listOf("new"), redraws)
    }

    @Test fun cropsTheAlternateScreenOnResizeAsTmuxDoes() {
        val wide = TerminalPane("w", columns = 10, rows = 4) {}
        wide.receive("\u001b[?1049h\u001b[H0123456789\r\nsecond\u001b[4;1H".toByteArray())
        assertTrue(wide.terminal.alternateScreen)
        wide.resize(5, 3)
        // Lines are cut, not rewrapped, and the row below the cursor goes first. Here there is none,
        // so the top row goes.
        assertEquals(listOf("secon", "", ""), (0..2).map { row(it, wide) })
        assertEquals(2, wide.terminal.frame().cursorRow)
        wide.close()
    }

    @Test fun typingReturnsToTheLiveScreen() {
        pane.receive("a\r\nb\r\nc\r\nd".toByteArray())
        pane.scrollBy(1)
        pane.type("x")
        assertEquals(0, pane.scrollback)
        assertEquals(listOf("x"), sent)
    }

    @Test fun showsTheLastFinishedFrameWhileTheProgramDrawsTheNext() {
        fun shown(of: TerminalPane = pane) =
            of.frame().let { frame -> String(IntArray(3) { frame.codepoint(it, 0) }, 0, 3) }
        // Frame A, then the start of frame B, split at every byte, with no draw in between.
        val bytes = "\u001b[?2026h\u001b[HAAA\u001b[?2026l\u001b[?2026h\u001b[HB".toByteArray()
        for (split in 0..bytes.size) {
            val other = TerminalPane("q", columns = 20, rows = 3, clock = { now }) {}
            other.receive(bytes.copyOfRange(0, split))
            other.receive(bytes.copyOfRange(split, bytes.size))
            assertEquals("split at $split", "AAA", shown(other))
            other.close()
        }
        // A frame that ends shows at once, here ended along with another mode. One that never ends shows
        // as it is after the time limit.
        pane.receive(bytes)
        assertEquals("AAA", shown())
        pane.receive("\u001b[?25;2026l".toByteArray())
        assertEquals("BAA", shown())
        pane.receive("\u001b[?2026h\u001b[HC".toByteArray())
        assertEquals("BAA", shown())
        now = 150
        assertEquals("CAA", shown())
    }

    @Test fun drawsTheCursorWhereItIsWhenNoTextChanged() {
        pane.receive("abc".toByteArray())
        assertEquals(3, pane.frame().cursorColumn)
        pane.receive("\u001b[1;2H\u001b[6 q".toByteArray())
        val frame = pane.frame()
        assertEquals(1, frame.cursorColumn)
        assertEquals(Ghostty.Cursor.Bar, frame.cursor)
    }

    @Test fun drawsALargeScreenWithAClusterInEveryCell() {
        val large = TerminalPane("l", columns = 300, rows = 80) {}
        large.receive("e\u0301".repeat(300 * 80 - 1).toByteArray())
        val frame = large.frame()
        assertEquals(300, frame.columns)
        assertEquals('e'.code, frame.codepoint(298, 79))
        assertEquals(listOf(0x301), frame.graphemes[79 * 300 + 298]?.toList())
        large.close()
    }

    @Test fun reportsSynchronizedOutputToProgramsThatAsk() {
        pane.receive("\u001b[?2026\$p".toByteArray())
        pane.receive("\u001b[?2026h\u001b[?2026\$p".toByteArray())
        assertEquals(listOf("\u001b[?2026;2\$y", "\u001b[?2026;1\$y"), sent)
    }

    @Test fun pastesNewLinesAsEnterUnlessTheProgramBracketsPastes() {
        pane.paste("one\ntwo")
        pane.receive("\u001b[?2004h".toByteArray())
        pane.paste("one\ntwo")
        // Inside the brackets the program reads the text as typed, so new lines stay as they are, as Ghostty sends them.
        assertEquals(listOf("one\rtwo", "\u001b[200~one\ntwo\u001b[201~"), sent)
    }

    @Test fun reloadingKeepsTheViewAsFarBackInHistory() {
        pane.receive((1..10).joinToString("\r\n").toByteArray())
        pane.scrollBy(2)
        pane.restore((1..12).joinToString("\r\n").toByteArray())
        assertEquals(2, pane.scrollback)
        // A shorter history keeps the view as far back as it goes.
        pane.restore("a\r\nb\r\nc\r\nd".toByteArray())
        assertEquals(1, pane.scrollback)
    }
}
