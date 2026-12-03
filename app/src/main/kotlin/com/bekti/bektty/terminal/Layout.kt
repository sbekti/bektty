package com.bekti.bektty.terminal

/** A rectangle of character cells: its size, then its top-left cell. */
data class CellRect(val columns: Int, val rows: Int, val x: Int, val y: Int)

/** Panes placed in cells, as tmux lays them out: side by side ([Group.horizontal]) or stacked. */
sealed interface SplitTree {
    val rect: CellRect

    data class Leaf(override val rect: CellRect, val id: String) : SplitTree

    data class Group(override val rect: CellRect, val horizontal: Boolean, val children: List<SplitTree>) : SplitTree
}

fun SplitTree.leaves(): List<SplitTree.Leaf> = when (this) {
    is SplitTree.Leaf -> listOf(this)
    is SplitTree.Group -> children.flatMap { it.leaves() }
}

/** How panes of a plain SSH tab are split. Placed into cells like tmux, with one-cell dividers. */
sealed interface LocalLayout {
    data class Pane(val id: String) : LocalLayout

    data class Split(val horizontal: Boolean, val first: LocalLayout, val second: LocalLayout) : LocalLayout

    /** Lays this out in [rect]. Each split halves the space and keeps one cell between the halves. */
    fun place(rect: CellRect): SplitTree = when (this) {
        is Pane -> SplitTree.Leaf(rect, id)

        is Split -> {
            val total = if (horizontal) rect.columns else rect.rows
            val firstSize = ((total - 1) / 2).coerceAtLeast(1)
            val secondSize = (total - firstSize - 1).coerceAtLeast(1)
            val (a, b) = if (horizontal) {
                rect.copy(columns = firstSize) to rect.copy(columns = secondSize, x = rect.x + firstSize + 1)
            } else {
                rect.copy(rows = firstSize) to rect.copy(rows = secondSize, y = rect.y + firstSize + 1)
            }
            SplitTree.Group(rect, horizontal, listOf(first.place(a), second.place(b)))
        }
    }

    /** The id of the top-left pane. */
    fun firstPane(): String = when (this) {
        is Pane -> id
        is Split -> first.firstPane()
    }

    /** Replaces pane [id] with a split of it and [newId]. */
    fun split(id: String, newId: String, horizontal: Boolean): LocalLayout = when (this) {
        is Pane -> if (this.id == id) Split(horizontal, this, Pane(newId)) else this
        is Split -> copy(first = first.split(id, newId, horizontal), second = second.split(id, newId, horizontal))
    }

    /** This layout without pane [id], or null when it was the only pane. */
    fun remove(id: String): LocalLayout? = when (this) {
        is Pane -> if (this.id == id) null else this

        is Split -> {
            val a = first.remove(id)
            val b = second.remove(id)
            if (a == null || b == null) a ?: b else copy(first = a, second = b)
        }
    }
}
