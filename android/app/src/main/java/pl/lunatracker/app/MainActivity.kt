package pl.lunatracker.app

import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

private enum class UsbState(val title: Int, val hint: Int) {
    Unsupported(R.string.missing_host, R.string.missing_host_hint),
    Missing(R.string.disconnected, R.string.disconnected_hint),
    Single(R.string.detected, R.string.detected_hint),
    Multiple(R.string.ambiguous, R.string.ambiguous_hint),
}

class MainActivity : ComponentActivity() {
    private var state by mutableStateOf(UsbState.Missing)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { ReceiverScreen(state, ::refresh) }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val usb = getSystemService(UsbManager::class.java)
        state = if (usb == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            UsbState.Unsupported
        } else {
            when (usb.deviceList.values.count { it.vendorId == 0x2886 && it.productId == 0x0059 }) {
                0 -> UsbState.Missing
                1 -> UsbState.Single
                else -> UsbState.Multiple
            }
        }
    }
}

@Composable
private fun ReceiverScreen(state: UsbState, refresh: () -> Unit) {
    val pine = Color(0xFF0B3735)
    MaterialTheme(colorScheme = lightColorScheme(primary = pine, surface = Color(0xFFF6F8F3))) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(Modifier.widthIn(max = 520.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Surface(shape = MaterialTheme.shapes.large) {
                        Image(painterResource(R.drawable.ic_luna), null, Modifier.size(72.dp))
                    }
                    Text(stringResource(R.string.section), color = pine, style = MaterialTheme.typography.labelLarge)
                    Text(stringResource(R.string.title), color = pine, style = MaterialTheme.typography.displaySmall)
                    Surface(
                        shape = MaterialTheme.shapes.extraLarge,
                        color = if (state == UsbState.Single) Color(0xFFE0F6BA) else Color(0xFFE4ECE7),
                        contentColor = pine,
                    ) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(state.title), style = MaterialTheme.typography.headlineSmall)
                            Text(stringResource(state.hint), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Button(onClick = refresh, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.refresh), Modifier.padding(vertical = 8.dp))
                    }
                    Text(stringResource(R.string.scope), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.build, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                        style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
