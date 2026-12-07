package com.bekti.bektty.ui.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.bekti.bektty.terminal.TerminalScheme

/** The terminal's color scheme, which the bars and keys around the terminal take on. */
internal val LocalTerminalScheme = staticCompositionLocalOf { TerminalScheme.DEFAULT }

internal val TerminalBackground: Color
    @Composable @ReadOnlyComposable
    get() = Color(LocalTerminalScheme.current.background)

internal val TerminalForeground: Color
    @Composable @ReadOnlyComposable
    get() = Color(LocalTerminalScheme.current.foreground)

/** How faint controls and text that aren't selected are, over the terminal and in its bars. */
internal const val UNSELECTED_ALPHA = 0.7f
