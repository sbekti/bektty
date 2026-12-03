package com.bekti.terminal

import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle.COLOR_INDEX_BACKGROUND
import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalColorsTest {
    @Test
    fun resetRestoresEachPanesOwnTheme() {
        val paper = terminalPalette("Paper")
        val midnight = terminalPalette("Midnight")
        val first = TerminalColors().apply { setTheme(paper.foreground, paper.background) }
        val second = TerminalColors().apply { setTheme(midnight.foreground, midnight.background) }

        first.mCurrentColors[COLOR_INDEX_BACKGROUND] = midnight.background
        first.reset(COLOR_INDEX_BACKGROUND)
        second.reset()

        assertEquals(paper.background, first.mCurrentColors[COLOR_INDEX_BACKGROUND])
        assertEquals(midnight.background, second.mCurrentColors[COLOR_INDEX_BACKGROUND])
    }
}
