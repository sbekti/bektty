package com.bekti.bektty.tmux

import com.bekti.bektty.terminal.SplitTree
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxClientTest {
    private val sent = mutableListOf<String>()
    private var windows = emptyList<TmuxWindow>()
    private val client = TmuxClient(CoroutineScope(Dispatchers.Unconfined), { sent += it.decodeToString().trim() }) {
        windows = it
    }
    private var number = 0

    private fun line(text: String) = client.accept(text.toByteArray())

    /** Answers the oldest unanswered command with [lines]. */
    private fun reply(vararg lines: String) {
        number++
        line("%begin 1 $number 1")
        lines.forEach(::line)
        line("%end 1 $number 1")
    }

    private fun layout(geometry: String): String {
        val checksum = geometry.fold(0) { sum, char ->
            (((sum shr 1) or ((sum and 1) shl 15)) + char.code) and 0xFFFF
        }
        return "%04x,%s".format(checksum, geometry)
    }

    private fun attach() {
        client.resize(100, 30)
        reply() // The reply to the attach itself.
    }

    @Test fun holdsCommandsUntilAttachedThenSizesAndListsWindows() {
        client.newWindow()
        assertTrue(sent.isEmpty())
        attach()
        assertEquals("new-window", sent[0])
        assertTrue(sent.any { it == "refresh-client -C 100x30" })
        assertTrue(sent.last().startsWith("list-windows"))
    }

    @Test fun showsWindowsAsTabsAndLoadsPaneContentBeforeLiveOutput() {
        attach()
        reply() // pause-after
        reply() // size
        reply("@1 1 %3 ${layout("100x30,0,0,3")} claude code")
        assertEquals(listOf("@1"), windows.map { it.id })
        assertEquals("claude code", windows[0].name)
        val pane = client.panes.getValue("%3")
        assertEquals(100, pane.emulator.mColumns)

        // Output that arrives while the pane loads waits until the snapshot is in.
        line("%output %3 live")
        reply("history")
        reply("0 1 0 0 0 0 0 0 0")
        val screen = pane.emulator.screen.transcriptText
        assertTrue(screen, screen.startsWith("history"))
        assertTrue(screen, screen.contains("live"))
    }

    @Test fun pastesThroughABufferSoTmuxCanBracketIt() {
        attach()
        reply()
        reply()
        reply("@1 1 %3 ${layout("100x30,0,0,3")} zsh")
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
        // %1 on the left. On the right, %2 above %3.
        reply()
        reply()
        reply("@1 1 %1 ${layout("100x30,0,0{50x30,0,0,1,49x30,51,0[49x15,51,0,2,49x14,51,16,3]}")} zsh")
        val group = windows[0].tree as SplitTree.Group
        client.resize(group, 1, 40)
        assertEquals("resize-pane -t %2 -x 40", sent.last())
    }

    @Test fun sendsKeysAsHex() {
        attach()
        client.sendKeys("%3", "a\r".toByteArray())
        assertEquals("send-keys -H -t %3 61 0d", sent.last())
    }
}
