package com.bekti.bektty.terminal

import androidx.core.graphics.ColorUtils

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
            ansi = colors(
                "#000000 #cd0000 #00cd00 #cdcd00 #6495ed #cd00cd #00cdcd #e5e5e5 " +
                    "#7f7f7f #ff0000 #00ff00 #ffff00 #5c5cff #ff00ff #00ffff #ffffff"
            )
        )

        /** BekTTY's colors, then popular schemes by name, with values from iTerm2-Color-Schemes. */
        val ALL: List<TerminalScheme> = listOf(
            DEFAULT,
            scheme(
                "catppuccin_latte",
                "Catppuccin Latte",
                "#4c4f69 #eff1f5 #dc8a78",
                "#bcc0cc #d20f39 #40a02b #df8e1d #1e66f5 #ea76cb #179299 #5c5f77",
                "#acb0be #e7103f #46b02f #e49931 #3878f6 #ef95d7 #19a1a8 #6c6f85"
            ),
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
                "github_dark",
                "GitHub Dark",
                "#e6edf3 #0d1117 #2f81f7",
                "#484f58 #ff7b72 #3fb950 #d29922 #58a6ff #bc8cff #39c5cf #b1bac4",
                "#6e7681 #ffa198 #56d364 #e3b341 #79c0ff #d2a8ff #56d4dd #ffffff"
            ),
            scheme(
                "github_light",
                "GitHub Light",
                "#1f2328 #ffffff #0969da",
                "#24292f #cf222e #116329 #4d2d00 #0969da #8250df #1b7c83 #6e7781",
                "#57606a #a40e26 #1a7f37 #633c01 #218bff #a475f9 #3192aa #8c959f"
            ),
            scheme(
                "gruvbox_dark",
                "Gruvbox Dark",
                "#ebdbb2 #282828 #ebdbb2",
                "#282828 #cc241d #98971a #d79921 #458588 #b16286 #689d6a #a89984",
                "#928374 #fb4934 #b8bb26 #fabd2f #83a598 #d3869b #8ec07c #ebdbb2"
            ),
            scheme(
                "gruvbox_light",
                "Gruvbox Light",
                "#3c3836 #fbf1c7 #3c3836",
                "#fbf1c7 #cc241d #98971a #d79921 #458588 #b16286 #689d6a #7c6f64",
                "#928374 #9d0006 #79740e #b57614 #076678 #8f3f71 #427b58 #3c3836"
            ),
            scheme(
                "kanagawa",
                "Kanagawa",
                "#dcd7ba #1f1f28 #dcd7ba",
                "#090618 #c34043 #76946a #c0a36e #7e9cd8 #957fb8 #6a9589 #c8c093",
                "#727169 #e82424 #98bb6c #e6c384 #7fb4ca #938aa9 #7aa89f #dcd7ba"
            ),
            scheme(
                "nord",
                "Nord",
                "#d8dee9 #2e3440 #eceff4",
                "#3b4252 #bf616a #a3be8c #ebcb8b #81a1c1 #b48ead #88c0d0 #e5e9f0",
                "#596377 #bf616a #a3be8c #ebcb8b #81a1c1 #b48ead #8fbcbb #eceff4"
            ),
            scheme(
                "one_dark",
                "One Dark",
                "#abb2bf #21252b #528bff",
                "#21252b #e06c75 #98c379 #e5c07b #61afef #c678dd #56b6c2 #abb2bf",
                "#767676 #e06c75 #98c379 #e5c07b #61afef #c678dd #56b6c2 #abb2bf"
            ),
            scheme(
                "rose_pine",
                "Rosé Pine",
                "#e0def4 #191724 #e0def4",
                "#26233a #eb6f92 #31748f #f6c177 #9ccfd8 #c4a7e7 #ebbcba #e0def4",
                "#6e6a86 #eb6f92 #31748f #f6c177 #9ccfd8 #c4a7e7 #ebbcba #e0def4"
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
            ),
            scheme(
                "tokyo_night",
                "Tokyo Night",
                "#c0caf5 #1a1b26 #c0caf5",
                "#15161e #f7768e #9ece6a #e0af68 #7aa2f7 #bb9af7 #7dcfff #a9b1d6",
                "#414868 #f7768e #9ece6a #e0af68 #7aa2f7 #bb9af7 #7dcfff #c0caf5"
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
