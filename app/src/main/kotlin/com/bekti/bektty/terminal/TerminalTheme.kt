package com.bekti.bektty.terminal

/** Terminal colors, also used by the terminal screen's top bar so the two read as one surface. */
object TerminalTheme {
    const val FOREGROUND = 0xFFE6E8EB.toInt()
    const val BACKGROUND = 0xFF1B1F24.toInt()

    /** How much inactive panes are dimmed toward the background, from 0 to 1. */
    const val INACTIVE_DIM = 0.35f
}
