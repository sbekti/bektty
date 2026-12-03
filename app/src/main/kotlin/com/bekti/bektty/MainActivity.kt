package com.bekti.bektty

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.bekti.bektty.ui.BekttyApp
import com.bekti.bektty.ui.theme.BekttyTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            BekttyTheme {
                BekttyApp()
            }
        }
    }
}
