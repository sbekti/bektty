package com.bekti.bektty.tmux

import com.bekti.bektty.terminal.TerminalPane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val pane = TerminalPane("p", columns = 20, rows = 10) {}
        val state = PaneState.parse(
            listOf(
                "scroll_region_upper=2", "scroll_region_lower=7", "pane_tabs=4,12", "insert_flag=1",
                "wrap_flag=0", "cursor_flag=0", "mouse_sgr_flag=1", "mouse_button_flag=1",
                "keypad_cursor_flag=1", "cursor_x=3", "cursor_y=5"
            ).joinToString("\t")
        )
        pane.receive(state.restore(rows = 10).toByteArray())
        val emulator = pane.emulator
        assertEquals(3 to 5, emulator.cursorCol to emulator.cursorRow)
        assertTrue(emulator.isMouseTrackingActive)
        assertTrue(emulator.isCursorKeysApplicationMode)
        assertFalse(emulator.shouldCursorBeVisible())
        // A tab from column 0 stops at 4, then at 12.
        pane.receive("\r\t".toByteArray())
        assertEquals(4, emulator.cursorCol)
        pane.receive("\t".toByteArray())
        assertEquals(12, emulator.cursorCol)
    }
}
