package com.bekti.bektty.tmux

import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.terminal.Cell
import com.bekti.bektty.terminal.Direction
import com.bekti.bektty.terminal.Selection
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.TerminalPane
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxClientTest {
    private val sent = mutableListOf<String>()
    private var accept = true
    private var windows = emptyList<TmuxWindow>()
    private var sessionName: String? = null
    private var limitedTo: Pair<Int, Int>? = null
    private val copied = mutableListOf<String>()
    private val bells = mutableListOf<String>()

    // Runs the client's delayed work, such as the refresh after layout events, when the test advances it.
    private val scope = TestScope()
    private val client = TmuxClient(
        scope,
        write = { accept && sent.addAll(it.decodeToString().trim().lines()) },
        onWindows = { windows = it },
        onLimited = { limitedTo = it },
        onSession = { sessionName = it },
        onCopy = { copied += it },
        clock = { now },
        onBell = { bells += it }
    )
    private var now = 0L
    private var number = 0

    private fun line(text: String, to: TmuxClient = client) = to.accept(text.toByteArray())

    /** Answers the oldest unanswered command of [to] with [lines]. */
    private fun reply(vararg lines: String, to: TmuxClient = client) {
        number++
        line("%begin 1 $number 1", to)
        lines.forEach { line(it, to) }
        line("%end 1 $number 1", to)
    }

    private fun layout(geometry: String): String {
        val checksum = geometry.fold(0) { sum, char ->
            (((sum shr 1) or ((sum and 1) shl 15)) + char.code) and 0xFFFF
        }
        return "%04x,%s".format(checksum, geometry)
    }

    private fun attach(to: TmuxClient = client) {
        to.resize(100, 30)
        reply(to = to) // The reply to the attach itself.
    }

    /**
     * Answers the commands sent after attaching: the version, pause-after, the session id, the size, the
     * two that start or stop counting bells, and the window's size.
     */
    private fun started(window: String = "100 30", version: String = "3.5a 42 1700000000", to: TmuxClient = client) {
        reply(version, to = to)
        reply(to = to)
        reply("\$1 work 0", to = to)
        reply(to = to)
        repeat(2) { reply(to = to) }
        reply(window, to = to)
    }

    /**
     * Answers a pane load for a pane with no history and no alternate screen: the history capture,
     * which tmux answers with the screen's first line, the screen, the cursor, and the saved screen.
     */
    private fun answerLoad(screen: String, x: Int = 0, y: Int = 1, continued: Boolean = false) {
        reply(screen.lineSequence().first())
        reply(*screen.lines().toTypedArray())
        reply("cursor_x=$x\tcursor_y=$y\thistory_size=0\talternate_on=0")
        reply()
        if (continued) reply()
    }

    /** Attaches to one window with pane %3 of [geometry], and loads the pane. */
    private fun oneWindow(geometry: String = "100x30,0,0,3") {
        attach()
        started()
        reply("@1 1 0 %3 ${layout(geometry)} zsh")
        answerLoad("screen")
    }

    @Test fun holdsCommandsUntilAttachedThenSizesAndListsWindows() {
        client.newWindow()
        assertTrue(sent.isEmpty())
        attach()
        assertEquals("new-window", sent[0])
        assertTrue(sent.any { it == "refresh-client -C 100x30" })
        assertTrue(sent.last().startsWith("list-windows"))
    }

    @Test fun leavesTheWindowSizeAloneUntilItHasASizeOfItsOwn() {
        reply() // The reply to the attach itself.
        assertTrue(sent.none { it.startsWith("refresh-client -C") })
        sent.clear()
        client.resize(100, 30)
        assertEquals(listOf("refresh-client -C 100x30", "display-message -p '#{window_width} #{window_height}'"), sent)
    }

    @Test fun takesOverARunningClientAfterItsMarkerAndContinuesItsPanes() {
        client.resize(100, 30)
        client.resume()
        val marker = sent.single().substringAfter("'").substringBefore("'")
        // A reply and output meant for the previous app, then the marker.
        reply("@1 1 0 %3 old 0")
        line("%output %3 old")
        assertEquals(1, sent.size)
        reply(marker)
        assertTrue(sent[1].startsWith("display-message -p '#{version} "))
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        // tmux may have paused the panes while no one read them. The load continues them in its own line.
        assertTrue(
            sent.last(),
            sent.last().endsWith(" ; capture-pane -a -p -e -C -q -J -t %3 ; refresh-client -A '%3:continue'")
        )
    }

    @Test fun renamesAndMovesWindows() {
        attach()
        started()
        reply("@3 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        answerLoad("screen")
        sent.clear()
        client.renameWindow("@1", "build it")
        client.renameWindow("@1", "")
        client.moveWindow("@1", listOf("@2", "@3"))
        assertEquals(
            listOf(
                "rename-window -t @1 'build it'",
                "set-window-option -t @1 automatic-rename on",
                "swap-window -d -s @1 -t @2 ; swap-window -d -s @1 -t @3 ; select-window -t @3"
            ),
            sent.take(3)
        )
        // tmux doesn't announce a swap, so the windows are listed again.
        assertTrue(sent[3].startsWith("list-windows"))
    }

    @Test fun reportsAnotherClientHoldingTheWindowSmaller() {
        attach()
        started(window = "80 38")
        assertEquals(80 to 38, limitedTo)
        // Once the window takes this client's size, the limit is gone.
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        assertEquals(null, limitedTo)
    }

    @Test fun takingOverDetachesOnlyClientsSharingTheSessionWindows() {
        attach()
        started(window = "80 38")
        reply() // No windows listed.
        sent.clear()
        client.takeOver()
        reply("/dev/pts/9 work")
        reply("/dev/pts/9 work", "/dev/pts/2 work", "/dev/pts/0 other", "/dev/pts/4 work")
        assertEquals(
            listOf(
                "detach-client -t '/dev/pts/2'",
                "detach-client -t '/dev/pts/4'",
                "switch-client -E -t '\$1'",
                "refresh-client -C 100x30"
            ),
            sent.drop(2).take(4)
        )
    }

    @Test fun reportsTheSessionNameForReconnecting() {
        attach()
        started()
        assertEquals("work 0", sessionName)
    }

    @Test fun showsWindowsAsTabsAndLoadsPaneContentBeforeLiveOutput() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} claude code")
        assertEquals(listOf("@1"), windows.map { it.id })
        assertEquals("claude code", windows[0].name)
        val pane = client.panes.getValue("%3")
        assertEquals(100, pane.terminal.columns)

        // tmux captured the output that came before its answer, so it shows once. Output after shows too.
        line("%output %3 early")
        answerLoad("screen early", x = 12, y = 0)
        line("%output %3  live")
        val screen = pane.transcript()
        assertEquals("screen early live", screen.trim())
    }

    @Test fun loadsAPaneWithOneLineOfCommandsSoNoOutputFallsBetweenThem() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        val load = sent.last()
        assertTrue(
            load,
            load.startsWith("capture-pane -p -e -C -J -S -5000 -E -1 -t %3 ; capture-pane -p -e -C -J -t %3")
        )
        assertTrue(load, load.contains(" ; display-message -p -t %3 "))
        assertTrue(load, load.endsWith(" ; capture-pane -a -p -e -C -q -J -t %3"))
    }

    @Test fun keepsShowingThePanesOfTheSameServerAfterReconnecting() {
        oneWindow()
        val pane = client.panes.getValue("%3")
        val handOver = client.handOver()

        fun reconnect(version: String): Pair<TmuxClient, List<String>> {
            val written = mutableListOf<String>()
            val next =
                TmuxClient(scope, {
                    written.add(it.decodeToString().trim())
                }, {}, clock = { now }, replacing = handOver)
            attach(next)
            started(version = version, to = next)
            reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh", to = next)
            return next to written
        }

        val (same, written) = reconnect("3.5a 42 1700000000")
        assertTrue(same.panes.getValue("%3") === pane)
        pane.type("x")
        assertTrue(written.last(), written.last().startsWith("send-keys -H -t %3 78"))
        // A restarted server numbers its panes from %0 again, so its %3 is another pane.
        val (restarted, _) = reconnect("3.5a 77 1700009999")
        assertTrue(restarted.panes.getValue("%3") !== pane)
    }

    @Test fun loadsTheActiveWindowsPanesFirst() {
        attach()
        started()
        reply("@1 0 0 %3 ${layout("100x30,0,0,3")} zsh", "@2 1 0 %4 ${layout("100x30,0,0,4")} vim")
        val loads = sent.filter { it.startsWith("capture-pane") }.map { it.substringAfter("-t ").substringBefore(' ') }
        assertEquals(listOf("%4", "%3"), loads)
    }

    @Test fun loadingAPaneIsNotNewOutput() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        var outputs = 0
        client.panes.getValue("%3").onOutput = { outputs++ }
        answerLoad("history", x = 7, y = 0)
        assertEquals(0, outputs)
        line("%output %3 live")
        assertEquals(1, outputs)
    }

    @Test fun showsExtendedOutputAndTreatsOutputInsideAReplyAsContent() {
        oneWindow()
        val pane = client.panes.getValue("%3")
        // tmux sends this form instead of %output while pause-after is on.
        line("%extended-output %3 12 : \\033[2J\\033[Hone : two")
        line("%extended-output %3 12")
        assertEquals("one : two", pane.transcript().trim())
        client.ping {}
        reply("%output %3 not output")
        assertEquals("one : two", pane.transcript().trim())
    }

    @Test fun showsAFullScreenProgramOverTheShellItSaved() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} vim")
        // While the alternate screen is on, tmux's screen is the program's, and -a gives the saved one.
        reply("history")
        reply("vim screen")
        reply("alternate_on=1\thistory_size=1\tcursor_x=0\tcursor_y=0")
        reply("\$ vim")
        val pane = client.panes.getValue("%3")
        assertEquals("vim screen", pane.transcript().trim())
        line("%output %3 \\033[?1049l")
        assertEquals("history\n\$ vim", pane.transcript().trim())
    }

    @Test fun rejectedPasteLeavesNoPendingReplies() {
        oneWindow()
        val pane = client.panes.getValue("%3")
        sent.clear()
        accept = false
        pane.paste("x".repeat(20_000))
        assertTrue(sent.isEmpty())
        accept = true
        var answered = false
        client.ping { answered = true }
        reply()
        assertTrue(answered)
    }

    @Test fun pastesThroughABufferSoTmuxCanBracketIt() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        sent.clear()
        client.panes.getValue("%3").paste("echo \"hi\"\r\nls")
        assertEquals(
            listOf(
                "set-buffer -b bektty-paste -- \"echo \\\"hi\\\"\\nls\"",
                "paste-buffer -d -p -b bektty-paste -t %3"
            ),
            sent
        )
    }

    @Test fun resizesASplitThroughAPaneDirectlyInIt() {
        attach()
        started()
        // %1 on the left. On the right, %2 above %3.
        reply("@1 1 0 %1 ${layout("100x30,0,0{50x30,0,0,1,49x30,51,0[49x15,51,0,2,49x14,51,16,3]}")} zsh")
        val group = windows[0].tree as SplitTree.Group
        client.resize(group, 1, 40)
        assertEquals("resize-pane -t %2 -x 40", sent.last())
    }

    @Test fun movesAPaneBesideAnotherOrSwapsThemKeepingItActive() {
        oneWindow()
        sent.clear()
        client.movePane("%3", "%4", Direction.Left)
        client.movePane("%3", "%4", Direction.Down)
        client.swapPanes("%3", "%4")
        assertEquals(
            listOf("move-pane -s %3 -t %4 -h -b", "move-pane -s %3 -t %4 -v", "swap-pane -d -s %3 -t %4"),
            sent
        )
    }

    @Test fun continuesAPanePausedWhileItLoadedOnlyAfterLoadingItAgain() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        line("%pause %3")
        answerLoad("old")
        // The capture may predate the pause, so the pane loads again, and continues in that line.
        assertTrue(sent.last(), sent.last().startsWith("capture-pane"))
        assertTrue(sent.last(), sent.last().endsWith(" ; refresh-client -A '%3:continue'"))
        answerLoad("new", continued = true)
        assertEquals("new", row(client.panes.getValue("%3"), 0))
    }

    @Test fun continuesAPanePausedBeforeItWasListed() {
        attach()
        started()
        line("%pause %3")
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        assertTrue(sent.last(), sent.last().endsWith(" ; refresh-client -A '%3:continue'"))
    }

    @Test fun whileQuietHoldsBackEveryPaneAndLoadsThemOnceQuietEnds() {
        oneWindow()
        sent.clear()
        client.quiet = true
        assertEquals(
            listOf(
                "refresh-client -A '%3:pause'",
                "set-hook 'alert-bell[2026]' \"set-option -wF @bektty-bell '#{e|+:0#{@bektty-bell},1}'\"",
                "refresh-client -B 'bektty-bell:@*:#{@bektty-bell}'"
            ),
            sent
        )
        // tmux announces the pause inside its reply, as reply content.
        reply("%pause %3")
        repeat(2) { reply() }
        // The pane keeps its screen while paused.
        assertTrue(sent.none { it.startsWith("capture-pane") })
        sent.clear()
        client.quiet = false
        assertEquals(listOf("set-hook -u 'alert-bell[2026]'", "refresh-client -B bektty-bell"), sent.take(2))
        assertTrue(sent.last(), sent.last().startsWith("capture-pane"))
        assertTrue(sent.last(), sent.last().endsWith(" ; refresh-client -A '%3:continue'"))
    }

    @Test fun whileQuietPassesOnBellsCountedInTheirWindow() {
        oneWindow()
        client.quiet = true
        repeat(3) { reply() }
        // A window's first count is where it starts.
        line("%subscription-changed bektty-bell \$1 @1 0 - :")
        line("%subscription-changed other \$1 @1 0 - : 5")
        assertTrue(bells.isEmpty())
        line("%subscription-changed bektty-bell \$1 @1 0 - : 1")
        line("%subscription-changed bektty-bell \$1 @1 0 - : 2")
        assertEquals(listOf("@1", "@1"), bells)
    }

    @Test fun whileQuietPausesNewPanesInsteadOfLoadingThem() {
        oneWindow()
        client.quiet = true
        repeat(3) { reply() }
        sent.clear()
        line("%window-add @2")
        scope.testScheduler.advanceUntilIdle()
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh", "@2 0 0 %4 ${layout("100x30,0,0,4")} vim")
        assertEquals("refresh-client -A '%4:pause'", sent.last())
        assertTrue(sent.none { it.startsWith("capture-pane") })
        reply()
        sent.clear()
        client.quiet = false
        assertTrue(sent.last(), sent.last().endsWith("-t %4 ; refresh-client -A '%4:continue'"))
    }

    @Test fun aClientStartedQuietStaysQuiet() {
        val written = mutableListOf<String>()
        val next = TmuxClient(scope, { written.add(it.decodeToString().trim()) }, {}, clock = { now }, quiet = true)
        attach(next)
        started(to = next)
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh", to = next)
        assertTrue(written.any { it.startsWith("set-hook 'alert-bell[2026]' ") })
        assertEquals("refresh-client -A '%3:pause'", written.last())
        assertTrue(written.none { it.startsWith("capture-pane") })
    }

    @Test fun stopsCountingBellsThatAClientStoppedWhileQuietLeftRunning() {
        attach()
        started()
        assertTrue(sent.contains("set-hook -u 'alert-bell[2026]'"))
        assertTrue(sent.contains("refresh-client -B bektty-bell"))
    }

    @Test fun typingTakesTheWindowSizeBackFromAnotherClient() {
        // Another client made the window 80x24, smaller than this client's 100x30.
        oneWindow("80x24,0,0,3")
        sent.clear()
        client.sendKeys("%3", "a".toByteArray())
        assertEquals(
            listOf(
                "switch-client -E -t '\$1'",
                "refresh-client -C 100x30",
                "display-message -p '#{window_width} #{window_height}'",
                "send-keys -H -t %3 61"
            ),
            sent
        )
        // Once is enough while tmux resizes.
        sent.clear()
        client.sendKeys("%3", "b".toByteArray())
        assertEquals(listOf("send-keys -H -t %3 62"), sent)
    }

    @Test fun typingInAWindowOfThisSizeSendsOnlyTheKeys() {
        oneWindow()
        sent.clear()
        client.sendKeys("%3", "a".toByteArray())
        assertEquals(listOf("send-keys -H -t %3 61"), sent)
    }

    @Test fun resizesPanesBeforeTheOutputThatFollowsALayoutChange() {
        oneWindow()
        val pane = client.panes.getValue("%3")
        line("%layout-change @1 ${layout("60x20,0,0,3")} ${layout("60x20,0,0,3")} *")
        // The program's redraw for 60 columns arrives at once, before any refresh.
        assertEquals(60, pane.terminal.columns)
        assertEquals(20, pane.terminal.rows)
    }

    @Test fun zoomsAPaneAndReadsWhichWindowsAreZoomed() {
        oneWindow()
        sent.clear()
        client.zoom("%3")
        assertEquals("resize-pane -Z -t %3", sent.single())
        reply()
        line("%layout-change @1 ${layout("100x30,0,0,3")} ${layout("100x30,0,0,3")} *Z")
        scope.testScheduler.advanceUntilIdle()
        assertTrue(sent.last().startsWith("list-windows"))
        reply(
            "@1 1 1 %3 ${layout("100x30,0,0,3")} zsh",
            "@2 0 0 %4 ${layout("100x30,0,0,4")} zsh"
        )
        assertEquals(listOf(true, false), windows.map { it.zoomed })
    }

    @Test fun passesOnTextCopiedInTmuxButNotItsOwnPasteOrTooMuch() {
        oneWindow()
        sent.clear()
        line("%paste-buffer-changed buffer0")
        assertEquals("list-buffers -F '#{buffer_size}' -f '#{==:#{buffer_name},buffer0}'", sent.single())
        reply("17")
        assertEquals("show-buffer -b buffer0", sent.last())
        reply("line one", "line two")
        assertEquals(listOf("line one\nline two"), copied)

        sent.clear()
        line("%paste-buffer-changed bektty-paste")
        line("%paste-buffer-changed 'a b'")
        assertTrue(sent.isEmpty())
        line("%paste-buffer-changed buffer1")
        reply("${1024 * 1024}")
        assertEquals(1, sent.size)
        assertEquals(1, copied.size)
    }

    @Test fun repaintsAResizedPaneFromTmuxsScreenKeepingTheOrderOfOutput() {
        oneWindow("100x3,0,0,3")
        val pane = client.panes.getValue("%3")
        line("%output %3 \\033[H\\033[2Jone\\015\\012two\\015\\012three\\015\\012four")
        // Growing, the terminal brings "one" back from its history. tmux may not, as for lines that
        // rewrapping pushed up, so the pane's screen is drawn again from tmux's copy.
        line("%layout-change @1 ${layout("100x5,0,0,3")} ${layout("100x5,0,0,3")} *")
        assertEquals("one", row(pane, 0))
        sent.clear()
        scope.testScheduler.advanceUntilIdle()
        reply("@1 1 0 %3 ${layout("100x5,0,0,3")} zsh")
        assertEquals(
            "capture-pane -p -e -C -J -t %3 ; display-message -p -t %3 '#{pane_width} #{pane_height} #{cursor_x} #{cursor_y}'",
            sent.last()
        )
        reply("two", "three", "four", "", "")
        reply("100 5 4 2")
        // Output after the answer goes on from tmux's cursor.
        line("%output %3 !")
        assertEquals(listOf("two", "three", "four!"), (0..2).map { row(pane, it) })
        assertEquals("", row(pane, 3))
    }

    private fun row(pane: TerminalPane, index: Int) =
        pane.terminal.text(Selection(Cell(0, index), Cell(pane.terminal.columns - 1, index)))

    /** The pane's history and screen, as text. */
    private fun TerminalPane.transcript() =
        terminal.text(Selection(Cell(0, -history), Cell(terminal.columns - 1, terminal.rows - 1)))

    @Test fun leavesRepliesToCommandsItDidNotSendToOthers() {
        attach()
        started()
        // A hook's command runs as the server's, flagged 0, between tmux's answers to ours.
        line("%begin 1 900 0")
        line("hooked")
        line("%end 1 900 0")
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh")
        assertEquals(listOf("@1"), windows.map { it.id })
    }

    @Test fun failsOnTmuxOlderThan32() {
        attach()
        val failure = assertThrows(ConnectFailure::class.java) { reply("3.1c") }
        assertEquals(ConnectFailure.Reason.TmuxTooOld, failure.reason)
        assertEquals("3.1c", failure.detail)
    }

    @Test fun leavesOutBlankLinesAtTheEndOfTheHistory() {
        attach()
        started()
        reply("@1 1 0 %3 ${layout("100x3,0,0,3")} zsh")
        // Like the line a shell's partial-line mark leaves, which tmux doesn't bring back on growing.
        reply("old", "\u001b[49m   ", "")
        reply("prompt", "", "")
        reply("cursor_x=6\tcursor_y=0\thistory_size=3\talternate_on=0")
        reply()
        val pane = client.panes.getValue("%3")
        assertEquals(1, pane.history)
    }

    @Test fun sendsKeysAsHex() {
        attach()
        client.sendKeys("%3", "a\r".toByteArray())
        assertEquals("send-keys -H -t %3 61 0d", sent.last())
    }

    @Test fun logsCommandsWithoutTypedKeysOrPastedText() {
        assertEquals("send-keys -t %3 <2 bytes>", describeCommand("send-keys -H -t %3 61 0d"))
        assertEquals("set-buffer <8 chars>", describeCommand("set-buffer -a -b bektty-paste -- \"secret\""))
        assertEquals("list-windows -F x", describeCommand("list-windows -F x"))
    }

    @Test fun reportsEachStallOnceUntilTmuxAnswersAgain() {
        oneWindow()
        assertEquals(null, client.checkStall())
        client.newWindow()
        now += 16_000
        val snapshot = client.checkStall()
        assertTrue(snapshot.orEmpty(), snapshot.orEmpty().contains("waiting=1 (oldest 16.0 s: new-window)"))
        assertEquals(null, client.checkStall())
        reply()
        assertEquals(null, client.checkStall())
        client.newWindow()
        now += 16_000
        assertTrue(client.checkStall() != null)
    }

    @Test fun keepsLinesThatLookLikeGuardsInsideAReply() {
        attach()
        started()
        // A pane's history can hold control-mode text, as after a session about tmux itself.
        reply(
            "@1 1 0 %3 ${layout("100x30,0,0,3")} zsh",
            "%end 1 999 1",
            "%error 1 998 1",
            "%begin 1 997 0",
            "@2 0 0 %4 ${layout("100x30,0,0,4")} zsh"
        )
        assertEquals(listOf("@1", "@2"), windows.map { it.id })
        answerLoad("three")
        answerLoad("four")
        assertEquals("three", row(client.panes.getValue("%3"), 0))
        assertEquals("four", row(client.panes.getValue("%4"), 0))
    }

    @Test fun failsTheRestOfALineAfterAnError() {
        oneWindow()
        client.moveWindow("@1", listOf("@2", "@3"))
        // tmux stops the line at the failed swap and never answers the swap and select after it.
        number++
        line("%begin 1 $number 1")
        line("can't find window: @2")
        line("%error 1 $number 1")
        // So the next answer is the window list that moveWindow asked for after its line.
        reply("@1 1 0 %3 ${layout("100x30,0,0,3")} zsh", "@2 0 0 %4 ${layout("100x30,0,0,4")} zsh")
        assertEquals(listOf("@1", "@2"), windows.map { it.id })
    }

    @Test fun followsItsSessionWhenRenamed() {
        oneWindow()
        assertEquals("work 0", sessionName)
        line("%session-renamed \$2 other")
        assertEquals("work 0", sessionName)
        line("%session-renamed \$1 play time")
        assertEquals("play time", sessionName)
    }
}
