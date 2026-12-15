package com.bekti.bektty.rex

import com.bekti.bektty.terminal.LocalLayout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RexViewTest {
    private fun view(text: String) = parseView(Json.parseToJsonElement(text).jsonObject)

    @Test fun readsWindowsAsTabsOfPanesInTheirSplits() {
        val view = view(
            """
            {"revision": 42, "windows": [
              {"window_id": "window:1", "label": "build", "focused_block_id": "block:b",
               "tiled_zoomed_block_id": null, "layers": [
                {"kind": "tiled", "layout": {"split": {"split_id": "split:1", "direction": "horizontal",
                  "ratio": 0.25, "before": {"block_id": "block:a"},
                  "after": {"split": {"split_id": "split:2", "direction": "vertical", "ratio": 0.5,
                    "before": {"block_id": "block:b"}, "after": {"block_id": "block:c"}}}}},
                 "blocks": [{"block_id": "block:a", "owner": "client:me"}, {"block_id": "block:b"},
                            {"block_id": "block:c", "owner": "client:desk"}]},
                {"kind": "floating", "layout": {"block_id": "block:f"}, "blocks": [{"block_id": "block:f"}]}]},
              {"window_id": "window:2", "label": "empty", "layers": [{"kind": "tiled", "layout": null, "blocks": null}]}
            ]}
            """
        )
        assertEquals(42, view.revision)
        val window = view.windows.single()
        assertEquals("window:1", window.id)
        assertEquals("build", window.label)
        assertEquals("block:b", window.focused)
        assertEquals(null, window.zoomed)
        assertEquals(
            LocalLayout.Split(
                horizontal = true,
                first = LocalLayout.Pane("block:a"),
                second = LocalLayout.Split(false, LocalLayout.Pane("block:b"), LocalLayout.Pane("block:c"), 0.5f),
                ratio = 0.25f
            ),
            window.layout
        )
        assertEquals(mapOf("block:a" to "client:me", "block:b" to null, "block:c" to "client:desk"), window.owners)
    }
}
