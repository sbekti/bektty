package com.bekti.bektty

import android.os.Bundle
import android.view.KeyboardShortcutGroup
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.bekti.bektty.ui.BekttyApp
import com.bekti.bektty.ui.theme.BekttyTheme

class MainActivity : ComponentActivity() {
    /** Shortcuts of the screen showing, for the system's keyboard shortcut list. */
    var keyboardShortcuts: KeyboardShortcutGroup? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            BekttyTheme {
                BekttyApp()
            }
        }
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        keyboardShortcuts?.let(data::add)
    }
}
