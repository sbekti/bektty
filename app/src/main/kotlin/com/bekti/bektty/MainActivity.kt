package com.bekti.bektty

import android.content.Context
import android.content.Intent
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ComposeUiFlags
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bekti.bektty.data.Settings
import com.bekti.bektty.ui.BekttyApp
import com.bekti.bektty.ui.theme.BekttyTheme

class MainActivity : ComponentActivity() {
    /** Shortcuts of the screen showing, for the system's keyboard shortcut list. */
    var keyboardShortcuts: KeyboardShortcutGroup? = null

    /** The host a notification asked to open. The app opens it, then clears this. */
    private var hostToOpen by mutableStateOf<String?>(null)

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        // With a keyboard attached, Compose focuses the first control of each new screen and scrolls
        // to it, and takes focus from the terminal when a control appears. Focus moves on Tab instead.
        ComposeUiFlags.isInitialFocusOnFocusableAvailable = false
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val vault = (application as BekttyApplication).vault
        if (savedInstanceState == null) hostToOpen = intent.getStringExtra(EXTRA_HOST)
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
                BekttyApp(hostToOpen = hostToOpen, onHostOpened = { hostToOpen = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_HOST)?.let { hostToOpen = it }
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        keyboardShortcuts?.let(data::add)
    }

    companion object {
        private const val EXTRA_HOST = "com.bekti.bektty.HOST"

        /** Opens the app on [hostId]'s terminal, or brings it forward if it is open. */
        fun openHost(context: Context, hostId: String): Intent = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_HOST, hostId)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
    }
}
