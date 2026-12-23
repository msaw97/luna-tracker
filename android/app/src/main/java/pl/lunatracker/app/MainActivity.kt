package pl.lunatracker.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import pl.lunatracker.app.transport.RadioLink
import pl.lunatracker.app.ui.LunaApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by RadioLink.state.collectAsStateWithLifecycle()
            val clock = remember { flow { while (true) { emit(SystemClock.elapsedRealtime()); delay(1000) } } }
            val now by clock.collectAsStateWithLifecycle(SystemClock.elapsedRealtime())
            // Notification denial does not revoke the separate USB permission.
            val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                RadioLink.connect(this)
            }
            MaterialTheme(colorScheme = lightColorScheme(
                primary = Color(0xFF0B4740), onPrimary = Color.White,
                secondaryContainer = Color(0xFFD0F585), onSecondaryContainer = Color(0xFF0B3735),
                background = Color(0xFFF2F6F0), surface = Color.White,
                onSurface = Color(0xFF123834), surfaceContainer = Color.White,
            )) {
                LunaApp(this, state, now) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS) else RadioLink.connect(this)
                }
            }
        }
    }
}
