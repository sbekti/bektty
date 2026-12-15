package com.bekti.bektty.tmux

import com.bekti.bektty.session.RemoteSession
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.SplitTree
import com.bekti.bektty.terminal.leaves
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TmuxProtocolTest {
    @Test fun parsesSessionList() {
        val sessions = parseTmuxSessions("main\t3\t1\nwork 0\t1\t0\n\n")
        assertEquals(
            listOf(
                RemoteSession("main", "main", 3, attached = true),
                RemoteSession("work 0", "work 0", 1, attached = false)
            ),
            sessions
        )
    }

    @Test fun framesSplitOneByteAtATime() {
        val events = mutableListOf<String>()
        val framing = ControlFraming(
            { events += "shell:${it.decodeToString()}" },
            { events += "entered" },
            { events += "tmux:${it.decodeToString()}" },
            { events += "left" }
        )
        "a\u001bP1000p%begin 1 2 0\r\n%end 1 2 0\n%exit\r\n\u001b\\b".encodeToByteArray()
            .forEach { framing.receive(byteArrayOf(it)) }
        assertEquals(
            listOf("shell:a", "entered", "tmux:%begin 1 2 0", "tmux:%end 1 2 0", "tmux:%exit", "left", "shell:b"),
            events
        )
    }

    @Test fun framesLinesSplitAcrossChunksAndGoesOnAfterAnExitThatDoesNotEnd() {
        val events = mutableListOf<String>()
        val framing = ControlFraming(
            { events += "shell:${it.decodeToString()}" },
            {},
            { events += it.decodeToString() },
            { events += "left" },
            inControlMode = true
        )
        // %exit ends control mode only when ESC \ follows it. Here a line follows, as a pane's history can.
        listOf("%output %1 a", "b\r", "\n%exit\r\n%out", "put %1 c\r\n%exit\r\n\u001b", "\\d")
            .forEach { framing.receive(it.encodeToByteArray()) }
        assertEquals(listOf("%output %1 ab", "%exit", "%output %1 c", "%exit", "left", "shell:d"), events)
    }

    @Test fun staysInControlModeThroughRepliesWithHyperlinks() {
        val events = mutableListOf<String>()
        val framing = ControlFraming({ events += "shell" }, {}, { events += it.decodeToString() }, { events += "left" })
        // capture-pane -e as tmux 3.5a sends it: OSC 8 hyperlinks end in ESC \, raw inside the reply.
        val link = "\u001b]8;;https://example.com\u001b\\link\u001b]8;;\u001b\\"
        framing.receive("\u001bP1000p%begin 1 2 1\r\n$link\r\n%end 1 2 1\r\n%output %1 x\r\n".encodeToByteArray())
        assertEquals(listOf("%begin 1 2 1", link, "%end 1 2 1", "%output %1 x"), events)
    }

    @Test fun preservesOtherTerminalEscapeSequences() {
        val data = mutableListOf<Byte>()
        val framing = ControlFraming({ data.addAll(it.asList()) }, { error("unexpected control mode") }, {}, {})
        val stream = "\u001b[31m\u001bP1\u001b[0m"
        stream.encodeToByteArray().forEach { framing.receive(byteArrayOf(it)) }
        assertArrayEquals(stream.encodeToByteArray(), data.toByteArray())
    }

    @Test fun decodesEscapedCapturesByteForByte() {
        // capture-pane -e -C: an OSC 8 link, the text \033 typed in the pane, a backslash, and UTF-8.
        val captured = "\\033]8;;https://x.org\\033\\\\L\\033]8;;\\033\\\\ \\\\033 a\\\\b é"
        val link = "\u001b]8;;https://x.org\u001b\\L\u001b]8;;\u001b\\"
        assertEquals("$link \\033 a\\b é", decodeCapture(captured))
    }

    @Test fun decodesOctalEscapesWithoutDecodingUtf8Chunks() {
        val bytes = byteArrayOf(0, 27, 92, -30, -126, -84)
        assertArrayEquals(bytes, decodeTmuxOutput("\\000\\033\\134€".encodeToByteArray(), 0))
        assertArrayEquals(byteArrayOf(-30), decodeTmuxOutput(byteArrayOf(-30), 0))
        // From an offset, with an escape at the very end and one cut short.
        assertArrayEquals("b\u001b\\03".encodeToByteArray(), decodeTmuxOutput("%a b\\033\\03".encodeToByteArray(), 3))
    }

    @Test fun encodesPasteAsOneTmuxArgument() {
        val value = "first\n\\" + '$' + "\" \u001b; kill-server"
        val expected = "\"" + "first" + "\\n" + "\\\\" + "\\" + '$' + "\\\"" + " ; kill-server\""
        assertEquals(expected, quoteTmuxBuffer(value))
    }

    @Test fun readsNestedPaneGeometryAndRejectsCorruptLayout() {
        val geometry = "100x41,0,0{49x41,0,0,0,50x41,50,0[50x20,50,0,2,50x20,50,21,3]}"
        val checksum = geometry.fold(0) { value, char ->
            (((value shr 1) or ((value and 1) shl 15)) + char.code) and 65535
        }
        val layout = "%04x,%s".format(checksum, geometry)
        val tree = parseTmuxLayout(layout) as SplitTree.Group
        assertEquals(listOf("%0", "%2", "%3"), tree.leaves().map { it.id })
        assertEquals(CellRect(50, 20, 50, 21), tree.leaves().last().rect)
        assertThrows(IllegalArgumentException::class.java) { parseTmuxLayout(layout.dropLast(1) + "9") }
    }
}
