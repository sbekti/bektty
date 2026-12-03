package com.bekti.bektty.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bekti.bektty.R
import com.bekti.bektty.data.Settings
import com.bekti.bektty.terminal.TerminalScheme
import com.bekti.bektty.terminal.TerminalView
import kotlin.math.roundToInt

private val JetBrainsMono = FontFamily(Font(R.font.jetbrains_mono))

private fun Settings.TerminalFont.family(): FontFamily = when (this) {
    Settings.TerminalFont.JetBrainsMono -> JetBrainsMono
    Settings.TerminalFont.System -> FontFamily.Monospace
}

/** The app's theme, and how terminals look: colors, font, text size, and dimming. */
@Composable
fun AppearanceScreen(access: SettingsAccess, onBack: (() -> Unit)?) {
    val settings = access.settings
    SettingsPage(stringResource(R.string.appearance), onBack) {
        SectionTitle(stringResource(R.string.app_theme))
        val themes = Settings.AppTheme.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            themes.forEachIndexed { index, theme ->
                SegmentedButton(
                    selected = settings.theme == theme,
                    onClick = { access.update { it.copy(theme = theme) } },
                    shape = SegmentedButtonDefaults.itemShape(index, themes.size)
                ) {
                    Text(stringResource(theme.label()))
                }
            }
        }

        SectionTitle(stringResource(R.string.terminal_preview))
        Preview(settings, Modifier.padding(horizontal = 16.dp))

        SectionTitle(stringResource(R.string.color_scheme))
        FlowRow(
            Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            TerminalScheme.ALL.forEach { scheme ->
                SchemeCard(scheme, selected = scheme.id == settings.colorScheme) {
                    access.update { it.copy(colorScheme = scheme.id) }
                }
            }
        }

        SectionTitle(stringResource(R.string.font))
        Settings.TerminalFont.entries.forEach { font ->
            val selected = settings.font == font
            ListItem(
                leadingContent = { RadioButton(selected = selected, onClick = null) },
                supportingContent = { Text("~/src $ claude", fontFamily = font.family()) },
                modifier = Modifier.selectable(selected = selected, role = Role.RadioButton) {
                    access.update { it.copy(font = font) }
                }
            ) {
                Text(stringResource(font.label()))
            }
        }

        SectionTitle(stringResource(R.string.cursor))
        val styles = Settings.CursorStyle.entries
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            styles.forEachIndexed { index, style ->
                SegmentedButton(
                    selected = settings.cursorStyle == style,
                    onClick = { access.update { it.copy(cursorStyle = style) } },
                    shape = SegmentedButtonDefaults.itemShape(index, styles.size)
                ) {
                    Text(stringResource(style.label()))
                }
            }
        }
        SwitchRow(stringResource(R.string.cursor_blink), null, settings.cursorBlink) { on ->
            access.update { it.copy(cursorBlink = on) }
        }

        SectionTitle(stringResource(R.string.text_size))
        // Moving the slider previews the size, and letting go saves it.
        var size by remember(settings.fontSize) { mutableFloatStateOf(settings.fontSize.toFloat()) }
        LabeledSlider(
            value = size,
            range = TerminalView.MIN_FONT_SP.toFloat()..TerminalView.MAX_FONT_SP.toFloat(),
            steps = 0,
            label = stringResource(R.string.text_size_value, size.roundToInt()),
            onChange = { size = it },
            onDone = { access.update { it.copy(fontSize = size.roundToInt()) } }
        )

        SectionTitle(stringResource(R.string.dim_inactive))
        var dim by remember(settings.dimInactive) { mutableFloatStateOf(settings.dimInactive) }
        LabeledSlider(
            value = dim,
            range = 0f..MAX_DIM,
            steps = 0,
            label = stringResource(R.string.percent, (dim * PERCENT).roundToInt()),
            onChange = { dim = it },
            onDone = { access.update { it.copy(dimInactive = dim) } }
        )
    }
}

@Composable
private fun LabeledSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    label: String,
    onChange: (Float) -> Unit,
    onDone: () -> Unit
) {
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Slider(
            value = value,
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            steps = steps,
            modifier = Modifier.weight(1f)
        )
        Text(label, modifier = Modifier.width(64.dp).padding(start = 16.dp))
    }
}

/** A few lines of a terminal in the chosen colors, font, and size. */
@Composable
private fun Preview(settings: Settings, modifier: Modifier) {
    val scheme = TerminalScheme.byId(settings.colorScheme)
    val ansi = scheme.ansi.map(::Color)
    val text = buildAnnotatedString {
        withStyle(SpanStyle(color = ansi[GREEN])) { append("you@host") }
        append(":")
        withStyle(SpanStyle(color = ansi[BLUE])) { append("~/src") }
        append(" $ git status\n")
        withStyle(SpanStyle(color = ansi[GREEN])) { append("  modified: README.md\n") }
        withStyle(SpanStyle(color = ansi[RED])) { append("  deleted:  old.txt\n") }
        withStyle(SpanStyle(color = ansi[YELLOW])) { append("! ") }
        append("2 changes")
    }
    Text(
        text,
        color = Color(scheme.foreground),
        fontFamily = settings.font.family(),
        fontSize = settings.fontSize.sp,
        lineHeight = (settings.fontSize * LINE_HEIGHT).sp,
        modifier = modifier
            .fillMaxWidth()
            .background(Color(scheme.background), RoundedCornerShape(12.dp))
            .padding(16.dp)
    )
}

/** A scheme's name and colors, outlined when [selected]. */
@Composable
private fun SchemeCard(scheme: TerminalScheme, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier
            .width(160.dp)
            .border(
                if (selected) 3.dp else 1.dp,
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                shape
            )
            .background(Color(scheme.background), shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(scheme.name, color = Color(scheme.foreground), style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            scheme.ansi.take(SWATCHES).forEach { color ->
                Box(Modifier.size(12.dp).background(Color(color), RoundedCornerShape(2.dp)))
            }
        }
    }
}

private fun Settings.AppTheme.label(): Int = when (this) {
    Settings.AppTheme.System -> R.string.theme_system
    Settings.AppTheme.Light -> R.string.theme_light
    Settings.AppTheme.Dark -> R.string.theme_dark
}

private fun Settings.CursorStyle.label(): Int = when (this) {
    Settings.CursorStyle.Block -> R.string.cursor_block
    Settings.CursorStyle.Bar -> R.string.cursor_bar
    Settings.CursorStyle.Underline -> R.string.cursor_underline
}

private fun Settings.TerminalFont.label(): Int = when (this) {
    Settings.TerminalFont.JetBrainsMono -> R.string.font_jetbrains_mono
    Settings.TerminalFont.System -> R.string.font_system
}

private const val RED = 1
private const val GREEN = 2
private const val YELLOW = 3
private const val BLUE = 4
private const val SWATCHES = 8
private const val MAX_DIM = 0.7f
private const val PERCENT = 100
private const val LINE_HEIGHT = 1.3f
