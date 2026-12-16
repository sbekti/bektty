package com.bekti.bektty.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Ctrl and Alt from the extra keys row. One tap applies a modifier to the next key, a second tap
 * locks it on, and a third turns it off.
 */
class StickyModifiers {
    enum class State { Off, Once, Locked }

    var ctrl by mutableStateOf(State.Off)
    var alt by mutableStateOf(State.Off)

    /** The modifiers that are on, as [Ghostty.Mods] flags. */
    val flags: Int
        get() = (if (ctrl != State.Off) Ghostty.Mods.CTRL else 0) or
            (if (alt != State.Off) Ghostty.Mods.ALT else 0)

    /** Called after a key used the modifiers. Those on for one key turn off. */
    fun used() {
        if (ctrl == State.Once) ctrl = State.Off
        if (alt == State.Once) alt = State.Off
    }

    companion object {
        fun State.next(): State = State.entries[(ordinal + 1) % State.entries.size]
    }
}
