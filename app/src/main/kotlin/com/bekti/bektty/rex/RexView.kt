package com.bekti.bektty.rex

import com.bekti.bektty.terminal.LocalLayout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A Rex session as `session.view` reports it. A larger [revision] is a newer view. */
internal data class RexView(val revision: Long, val windows: List<RexWindow>)

/**
 * A Rex window, which BekTTY shows as a tab: its tiled [layout] of blocks, which are panes, and each
 * block's [owners], the client whose size it takes. Floating layers aren't shown.
 */
internal data class RexWindow(
    val id: String,
    val label: String,
    val layout: LocalLayout,
    val focused: String?,
    val zoomed: String?,
    val owners: Map<String, String?>
)

/** Reads the result of `session.view`. Windows without a tiled layout, which hold no panes, are left out. */
internal fun parseView(view: JsonObject): RexView = RexView(
    revision = view["revision"]?.jsonPrimitive?.longOrNull ?: 0,
    windows = view.objects("windows").mapNotNull { window ->
        val tiled = window.objects("layers").firstOrNull { it.string("kind") == "tiled" }
        val layout = (tiled?.get("layout") as? JsonObject)?.let(::parseLayout) ?: return@mapNotNull null
        RexWindow(
            id = window.string("window_id") ?: return@mapNotNull null,
            label = window.string("label").orEmpty(),
            layout = layout,
            focused = window.string("focused_block_id"),
            zoomed = window.string("tiled_zoomed_block_id"),
            owners = tiled.objects("blocks").mapNotNull { block ->
                block.string("block_id")?.let { it to block.string("owner") }
            }.toMap()
        )
    }
)

/** A layout node: a block, or a split whose `before` side takes `ratio` of the space. */
private fun parseLayout(node: JsonObject): LocalLayout? {
    node.string("block_id")?.let { return LocalLayout.Pane(it) }
    val split = node["split"] as? JsonObject ?: return null
    return LocalLayout.Split(
        // Rex draws a direction it doesn't know as horizontal, and so does BekTTY.
        horizontal = split.string("direction") != "vertical",
        first = (split["before"] as? JsonObject)?.let(::parseLayout) ?: return null,
        second = (split["after"] as? JsonObject)?.let(::parseLayout) ?: return null,
        ratio = split["ratio"]?.jsonPrimitive?.floatOrNull ?: return null
    )
}

private fun JsonObject.objects(key: String): List<JsonObject> =
    (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
