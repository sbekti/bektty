package com.bekti.bektty.terminal

import kotlin.math.abs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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

/** Every group in the tree, outermost first. */
fun SplitTree.groups(): List<SplitTree.Group> = when (this) {
    is SplitTree.Leaf -> emptyList()
    is SplitTree.Group -> listOf(this) + children.flatMap { it.groups() }
}

/** The ratio that gives the first side of a split of [rect] [size] cells, keeping one cell for the divider. */
fun splitRatio(rect: CellRect, horizontal: Boolean, size: Int): Float {
    val space = (if (horizontal) rect.columns else rect.rows) - 1
    return size.coerceIn(1, space - 1).toFloat() / space
}

enum class Direction { Left, Right, Up, Down }

/** Whether a split toward this side puts panes side by side, rather than stacked. */
val Direction.horizontal get() = this == Direction.Left || this == Direction.Right

/** Whether a split toward this side puts the new pane first. */
val Direction.before get() = this == Direction.Left || this == Direction.Up

/**
 * Where a pane dropped on another pane goes, from where it was dropped in fractions of that pane's
 * width ([x]) and height ([y]). The middle third trades the two panes and returns null. Elsewhere the
 * pane goes beside the other, on the nearest side.
 */
fun dropSide(x: Float, y: Float): Direction? {
    val middle = 1f / 3..2f / 3
    if (x in middle && y in middle) return null
    return listOf(Direction.Left to x, Direction.Right to 1 - x, Direction.Up to y, Direction.Down to 1 - y)
        .minBy { it.second }.first
}

/** The pane next to pane [id] in [direction], or null at the edge. */
fun SplitTree.neighbor(id: String, direction: Direction): String? {
    val leaves = leaves()
    val from = leaves.firstOrNull { it.id == id }?.rect ?: return null
    fun overlapsRows(r: CellRect) = r.y < from.y + from.rows && from.y < r.y + r.rows
    fun overlapsColumns(r: CellRect) = r.x < from.x + from.columns && from.x < r.x + r.columns
    val candidates = leaves.filter { leaf ->
        val r = leaf.rect
        when (direction) {
            Direction.Left -> r.x + r.columns <= from.x && overlapsRows(r)
            Direction.Right -> r.x >= from.x + from.columns && overlapsRows(r)
            Direction.Up -> r.y + r.rows <= from.y && overlapsColumns(r)
            Direction.Down -> r.y >= from.y + from.rows && overlapsColumns(r)
        }
    }
    // The closest pane in that direction, then the one best lined up with this one.
    return candidates.minWithOrNull(
        compareBy<SplitTree.Leaf> { leaf ->
            val r = leaf.rect
            when (direction) {
                Direction.Left -> from.x - r.x - r.columns
                Direction.Right -> r.x - from.x - from.columns
                Direction.Up -> from.y - r.y - r.rows
                Direction.Down -> r.y - from.y - from.rows
            }
        }.thenBy { leaf ->
            if (direction == Direction.Left || direction == Direction.Right) {
                abs(leaf.rect.y - from.y)
            } else {
                abs(leaf.rect.x - from.x)
            }
        }
    )?.id
}

/** How panes of a plain SSH tab are split. Placed into cells like tmux, with one-cell dividers. */
@Serializable
sealed interface LocalLayout {
    @Serializable
    @SerialName("pane")
    data class Pane(val id: String) : LocalLayout

    /** [first] takes [ratio] of the space that isn't the divider. */
    @Serializable
    @SerialName("split")
    data class Split(
        val horizontal: Boolean,
        val first: LocalLayout,
        val second: LocalLayout,
        val ratio: Float = HALF
    ) : LocalLayout

    /** Lays this out in [rect], keeping one cell between the two sides of each split. */
    fun place(rect: CellRect): SplitTree = when (this) {
        is Pane -> SplitTree.Leaf(rect, id)

        is Split -> {
            val (a, b) = halves(rect)
            SplitTree.Group(rect, horizontal, listOf(first.place(a), second.place(b)))
        }
    }

    /** Every pane's id, top-left first. */
    fun panes(): List<String> = when (this) {
        is Pane -> listOf(id)
        is Split -> first.panes() + second.panes()
    }

    /** The id of the top-left pane. */
    fun firstPane(): String = when (this) {
        is Pane -> id
        is Split -> first.firstPane()
    }

    /** The pane after [id] in [panes] order, or before it, going round at either end. Null for a lone pane. */
    fun cycle(id: String, next: Boolean): String? {
        val ids = panes()
        if (ids.size < 2) return null
        return ids[(ids.indexOf(id) + if (next) 1 else -1).mod(ids.size)]
    }

    fun split(id: String, newId: String, horizontal: Boolean): LocalLayout = when (this) {
        is Pane -> if (this.id == id) Split(horizontal, this, Pane(newId)) else this
        is Split -> copy(first = first.split(id, newId, horizontal), second = second.split(id, newId, horizontal))
    }

    /** Panes [a] and [b] trade places. */
    fun swap(a: String, b: String): LocalLayout = when (this) {
        is Pane -> when (id) {
            a -> Pane(b)
            b -> Pane(a)
            else -> this
        }

        is Split -> copy(first = first.swap(a, b), second = second.swap(a, b))
    }

    /** Moves pane [id] to the [side] of pane [target], splitting the space [target] had in half. */
    fun move(id: String, target: String, side: Direction): LocalLayout {
        val ids = panes()
        if (id == target || id !in ids || target !in ids) return this
        return remove(id)?.besides(target, id, side) ?: this
    }

    private fun besides(target: String, id: String, side: Direction): LocalLayout = when (this) {
        is Pane -> when {
            this.id != target -> this
            side.before -> Split(side.horizontal, Pane(id), this)
            else -> Split(side.horizontal, this, Pane(id))
        }

        is Split -> copy(first = first.besides(target, id, side), second = second.besides(target, id, side))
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

    /** Gives the first side of the split placed at [target] [size] cells, when this is placed in [rect]. */
    fun resize(rect: CellRect, target: CellRect, size: Int): LocalLayout = when (this) {
        is Pane -> this

        is Split -> if (rect == target) {
            copy(ratio = splitRatio(rect, horizontal, size))
        } else {
            val (a, b) = halves(rect)
            copy(first = first.resize(a, target, size), second = second.resize(b, target, size))
        }
    }

    companion object {
        private const val HALF = 0.5f

        private fun Split.halves(rect: CellRect): Pair<CellRect, CellRect> {
            val total = if (horizontal) rect.columns else rect.rows
            val firstSize = ((total - 1) * ratio).toInt().coerceIn(1, (total - 2).coerceAtLeast(1))
            val secondSize = (total - firstSize - 1).coerceAtLeast(1)
            return if (horizontal) {
                rect.copy(columns = firstSize) to rect.copy(columns = secondSize, x = rect.x + firstSize + 1)
            } else {
                rect.copy(rows = firstSize) to rect.copy(rows = secondSize, y = rect.y + firstSize + 1)
            }
        }
    }
}
