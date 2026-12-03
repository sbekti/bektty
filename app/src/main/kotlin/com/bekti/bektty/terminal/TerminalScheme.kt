package com.bekti.bektty.terminal

import androidx.core.graphics.ColorUtils
import com.termux.terminal.TerminalColors

/** Terminal colors: the 16 ANSI colors, and the default foreground, background, and cursor. */
class TerminalScheme(
    val id: String,
    val name: String,
    val foreground: Int,
    val background: Int,
    val cursor: Int,
    val ansi: IntArray
) {
    val dark: Boolean get() = ColorUtils.calculateLuminance(background) < HALF

    companion object {
        private const val HALF = 0.5

        /** BekTTY's own colors, with the xterm ANSI colors. */
        val DEFAULT = TerminalScheme(
            "bektty",
            "BekTTY",
            foreground = color("#e6e8eb"),
            background = color("#1b1f24"),
            cursor = color("#e6e8eb"),
            ansi = TerminalColors.COLOR_SCHEME.mDefaultColors.copyOfRange(0, 16)
        )

        /** Popular schemes, with values from iTerm2-Color-Schemes. */
        val ALL: List<TerminalScheme> = listOf(
            DEFAULT,
            scheme(
                "catppuccin_mocha",
                "Catppuccin Mocha",
                "#cdd6f4 #1e1e2e #f5e0dc",
                "#45475a #f38ba8 #a6e3a1 #f9e2af #89b4fa #f5c2e7 #94e2d5 #bac2de",
                "#585b70 #f7aec2 #c2ecbf #fcd682 #aeccfc #f398da #b1eae1 #a6adc8"
            ),
            scheme(
                "dracula",
                "Dracula",
                "#f8f8f2 #282a36 #f8f8f2",
                "#21222c #ff5555 #50fa7b #f1fa8c #bd93f9 #ff79c6 #8be9fd #f8f8f2",
                "#6272a4 #ff6e6e #69ff94 #ffffa5 #d6acff #ff92df #a4ffff #ffffff"
            ),
            scheme(
                "gruvbox_dark",
                "Gruvbox Dark",
                "#ebdbb2 #282828 #ebdbb2",
                "#282828 #cc241d #98971a #d79921 #458588 #b16286 #689d6a #a89984",
                "#928374 #fb4934 #b8bb26 #fabd2f #83a598 #d3869b #8ec07c #ebdbb2"
            ),
            scheme(
                "nord",
                "Nord",
                "#d8dee9 #2e3440 #eceff4",
                "#3b4252 #bf616a #a3be8c #ebcb8b #81a1c1 #b48ead #88c0d0 #e5e9f0",
                "#596377 #bf616a #a3be8c #ebcb8b #81a1c1 #b48ead #8fbcbb #eceff4"
            ),
            scheme(
                "tokyo_night",
                "Tokyo Night",
                "#c0caf5 #1a1b26 #c0caf5",
                "#15161e #f7768e #9ece6a #e0af68 #7aa2f7 #bb9af7 #7dcfff #a9b1d6",
                "#414868 #f7768e #9ece6a #e0af68 #7aa2f7 #bb9af7 #7dcfff #c0caf5"
            ),
            scheme(
                "solarized_dark",
                "Solarized Dark",
                "#839496 #002b36 #839496",
                "#073642 #dc322f #859900 #b58900 #268bd2 #d33682 #2aa198 #eee8d5",
                "#335e69 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3"
            ),
            scheme(
                "solarized_light",
                "Solarized Light",
                "#657b83 #fdf6e3 #657b83",
                "#073642 #dc322f #859900 #b58900 #268bd2 #d33682 #2aa198 #bbb5a2",
                "#002b36 #cb4b16 #586e75 #657b83 #839496 #6c71c4 #93a1a1 #fdf6e3"
            )
        )

        fun byId(id: String): TerminalScheme = ALL.firstOrNull { it.id == id } ?: DEFAULT

        /** A scheme from "foreground background cursor" and the normal and bright ANSI colors. */
        private fun scheme(id: String, name: String, defaults: String, normal: String, bright: String): TerminalScheme {
            val (foreground, background, cursor) = colors(defaults)
            return TerminalScheme(id, name, foreground, background, cursor, colors(normal) + colors(bright))
        }

        private fun colors(hex: String): IntArray = hex.split(' ').map(::color).toIntArray()

        private fun color(hex: String): Int = (OPAQUE or hex.removePrefix("#").toLong(HEX)).toInt()

        private const val OPAQUE = 0xFF000000
        private const val HEX = 16
    }
}
