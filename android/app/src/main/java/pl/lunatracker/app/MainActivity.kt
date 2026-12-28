package pl.lunatracker.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import pl.lunatracker.app.transport.RadioLink
import pl.lunatracker.app.ui.LunaApp

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(base.localized())

    // Notification denial does not revoke the separate USB permission.
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        RadioLink.connect(this)
    }
    private val attached = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Ignore intent extras. RadioLink re-enumerates devices through UsbManager.
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect(automatic = true)
        }
    }

    private fun connect(automatic: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            RadioLink.connect(this, automatic) { notifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
        } else RadioLink.connect(this, automatic)
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(this, attached, IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        connect(automatic = true)
    }

    override fun onPause() {
        unregisterReceiver(attached)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by RadioLink.state.collectAsStateWithLifecycle()
            // At 200 ms LoRa, both warning thresholds fit inside one second.
            val tickMs = if (state.radio.settings?.cfg2 == true) 100L else 1000L
            val clock = remember(tickMs) { flow { while (true) { emit(SystemClock.elapsedRealtime()); delay(tickMs) } } }
            val now by clock.collectAsStateWithLifecycle(SystemClock.elapsedRealtime())
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF0B4740), onPrimary = Color.White,
                secondaryContainer = Color(0xFFD0F585), onSecondaryContainer = Color(0xFF0B3735),
                background = Color(0xFFF2F6F0), surface = Color.White,
                onSurface = Color(0xFF123834), surfaceContainer = Color.White,
                surfaceVariant = Color(0xFFE5EEE1), onSurfaceVariant = Color(0xFF38564D),
                outline = Color(0xFF54736B), outlineVariant = Color(0xFFCEDDD4),
            )) {
                LunaApp(this, state, now) { connect(automatic = false) }
            }
        }
    }
}
