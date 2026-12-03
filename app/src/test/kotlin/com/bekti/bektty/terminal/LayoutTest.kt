package com.bekti.bektty.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LayoutTest {
    private val area = CellRect(81, 24, 0, 0)

    /** "a" on the left, "b" above "c" on the right. */
    private fun threePanes() =
        LocalLayout.Pane("a").split("a", "b", horizontal = true).split("b", "c", horizontal = false)

    @Test fun splitsLikeTmuxWithOneCellBetweenPanes() {
        val rects = threePanes().place(area).leaves().associate { it.id to it.rect }
        assertEquals(CellRect(40, 24, 0, 0), rects["a"])
        assertEquals(CellRect(40, 11, 41, 0), rects["b"])
        assertEquals(CellRect(40, 12, 41, 12), rects["c"])
    }

    @Test fun removingAPaneGivesItsSpaceBack() {
        val layout = LocalLayout.Pane("a").split("a", "b", horizontal = true)
        assertEquals(LocalLayout.Pane("b"), layout.remove("a"))
        assertNull(LocalLayout.Pane("a").remove("a"))
    }
}
