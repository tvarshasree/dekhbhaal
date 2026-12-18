package com.dekhbhaal.app

import android.os.Bundle
import android.graphics.Color
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import com.dekhbhaal.app.ui.DekhBhaalNavHost
import com.dekhbhaal.app.ui.theme.DekhBhaalTheme

/** AppCompatActivity (not plain ComponentActivity) so per-app language changes apply on every Android version. */
class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app is light-only (beige background), so always use dark status/navigation bar icons.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        val container = (application as DekhBhaalApp).container
        setContent {
            DekhBhaalTheme {
                DekhBhaalNavHost(settingsStore = container.settingsStore, chargingMonitor = container.chargingMonitor)
            }
        }
    }
}
