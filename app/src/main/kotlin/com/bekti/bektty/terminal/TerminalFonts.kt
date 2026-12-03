package com.bekti.bektty.terminal

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings

/**
 * The typeface for [font]. JetBrains Mono falls back to Noto Sans Symbols 2, then to the system's
 * monospace fonts. Android has no font with some symbols agents print, such as Claude Code's ⏵.
 */
fun terminalTypeface(context: Context, font: Settings.TerminalFont): Typeface = when (font) {
    Settings.TerminalFont.System -> Typeface.MONOSPACE

    Settings.TerminalFont.JetBrainsMono -> {
        val resources = context.resources
        fun family(id: Int) = FontFamily.Builder(Font.Builder(resources, id).build()).build()
        Typeface.CustomFallbackBuilder(family(R.font.jetbrains_mono))
            .addCustomFallback(family(R.font.noto_sans_symbols2))
            .setSystemFallback("monospace")
            .build()
    }
}
