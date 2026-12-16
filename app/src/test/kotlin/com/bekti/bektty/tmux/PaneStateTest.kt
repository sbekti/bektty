package com.bekti.bektty.tmux

import android.view.KeyEvent
import com.bekti.bektty.terminal.TerminalPane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneStateTest {
    @Test fun readsNamedFieldsInAnyOrder() {
        val state = PaneState.parse(
            "cursor_y=4\talternate_on=1\tcursor_x=2\talternate_saved_x=4294967295\thistory_size=7"
        )
        assertTrue(state.alternate)
        assertEquals(2 to 4, state.cursorX to state.cursorY)
        assertEquals(7, state.historySize)
        // tmux reports an unset position as the largest unsigned number.
        assertNull(state.alternateSavedCursor)
    }

    @Test fun restoresTheScrollRegionTabStopsModesAndCursor() {
        val sent = mutableListOf<String>()
        val pane = TerminalPane("p", columns = 20, rows = 10) { sent += it.decodeToString() }
        val state = PaneState.parse(
            listOf(
                "scroll_region_upper=2", "scroll_region_lower=7", "pane_tabs=4,12", "insert_flag=1",
                "wrap_flag=0", "cursor_flag=0", "mouse_sgr_flag=1", "mouse_button_flag=1",
                "keypad_cursor_flag=1", "cursor_x=3", "cursor_y=5"
            ).joinToString("\t")
        )
        pane.receive(state.restore(rows = 10).toByteArray())
        val terminal = pane.terminal
        // A hidden cursor has no place on screen, so show it to read where it is.
        assertEquals(-1, terminal.frame().cursorColumn)
        pane.receive("\u001b[?25h".toByteArray())
        assertEquals(3 to 5, terminal.frame().let { it.cursorColumn to it.cursorRow })
        assertTrue(terminal.mouseTracking)
        // Cursor keys in application mode send SS3 sequences.
        assertTrue(pane.key(KeyEvent.KEYCODE_DPAD_UP, 0))
        assertEquals("\u001bOA", sent.single())
        // A tab from column 0 stops at 4, then at 12.
        pane.receive("\r\t".toByteArray())
        assertEquals(4, terminal.frame().cursorColumn)
        pane.receive("\t".toByteArray())
        assertEquals(12, terminal.frame().cursorColumn)
    }
}
