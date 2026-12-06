package com.bekti.bektty.terminal

import kotlinx.serialization.json.Json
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

    @Test fun findsTheNeighborInEachDirection() {
        val tree = threePanes().place(area)
        assertEquals("b", tree.neighbor("a", Direction.Right))
        assertEquals("a", tree.neighbor("c", Direction.Left))
        assertEquals("c", tree.neighbor("b", Direction.Down))
        assertNull(tree.neighbor("a", Direction.Up))
    }

    @Test fun draggingADividerResizesThatSplitOnly() {
        val layout = threePanes()
        val right = layout.place(area).groups().single { !it.horizontal }
        val rects = layout.resize(area, right.rect, 5).place(area).leaves().associate { it.id to it.rect }
        assertEquals(CellRect(40, 24, 0, 0), rects["a"])
        assertEquals(CellRect(40, 5, 41, 0), rects["b"])
        assertEquals(CellRect(40, 18, 41, 6), rects["c"])
    }

    @Test fun savesAndRestoresALayout() {
        val layout = threePanes().resize(area, threePanes().place(area).rect, 30)
        val json = Json.encodeToString(LocalLayout.serializer(), layout)
        assertEquals(layout, Json.decodeFromString(LocalLayout.serializer(), json))
        assertEquals(listOf("a", "b", "c"), layout.panes())
    }

    @Test fun swappingPanesKeepsTheLayout() {
        val rects = threePanes().swap("a", "c").place(area).leaves().associate { it.id to it.rect }
        assertEquals(CellRect(40, 24, 0, 0), rects["c"])
        assertEquals(CellRect(40, 11, 41, 0), rects["b"])
        assertEquals(CellRect(40, 12, 41, 12), rects["a"])
    }

    @Test fun removingAPaneGivesItsSpaceBack() {
        val layout = LocalLayout.Pane("a").split("a", "b", horizontal = true)
        assertEquals(LocalLayout.Pane("b"), layout.remove("a"))
        assertNull(LocalLayout.Pane("a").remove("a"))
    }
}
