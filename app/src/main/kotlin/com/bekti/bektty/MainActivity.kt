package com.bekti.bektty

import android.graphics.Color
import android.os.Bundle
import android.view.KeyboardShortcutGroup
import android.view.Menu
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.BekttyApp
import com.bekti.bektty.ui.theme.BekttyTheme

class MainActivity : ComponentActivity() {
    /** Shortcuts of the screen showing, for the system's keyboard shortcut list. */
    var keyboardShortcuts: KeyboardShortcutGroup? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val vault = (application as BekttyApplication).vault
        setContent {
            val settings by vault.settings.collectAsStateWithLifecycle(Settings())
            val dark = when (settings.theme) {
                Settings.AppTheme.System -> isSystemInDarkTheme()
                Settings.AppTheme.Light -> false
                Settings.AppTheme.Dark -> true
            }
            // System bar icons follow the app's theme, which may differ from the system's.
            DisposableEffect(dark) {
                val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(style, style)
                onDispose {}
            }
            BekttyTheme(darkTheme = dark) {
                BekttyApp()
            }
        }
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        keyboardShortcuts?.let(data::add)
    }
}
