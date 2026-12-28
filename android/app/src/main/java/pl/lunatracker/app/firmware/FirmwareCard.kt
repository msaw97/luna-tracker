package pl.lunatracker.app.firmware

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.lunatracker.app.R
import pl.lunatracker.app.ui.EquipmentCard
import pl.lunatracker.app.ui.EquipmentSection
import pl.lunatracker.app.ui.VersionLine

private object LocalDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private val displayRoles = listOf(RadioRole.R, RadioRole.T)
private val RadioRole.label get() = if (this == RadioRole.T) R.string.ota_transmitter else R.string.ota_receiver

@Composable
internal fun VersionComparison(status: BuildStatus) {
    Text(stringResource(when (status) {
        BuildStatus.AVAILABLE -> R.string.firmware_available
        BuildStatus.CURRENT -> R.string.firmware_current
        BuildStatus.AHEAD -> R.string.firmware_ahead
    }), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
internal fun FirmwareCard(controller: FirmwareController, receiverActive: Boolean) {
    val context = LocalContext.current
    val usbSupported = remember(context) { context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST) }
    val state by controller.state.collectAsStateWithLifecycle()
    val readings by controller.readings.last.collectAsStateWithLifecycle()
    val bundled = state.bundle?.update?.build
    var wifi by rememberSaveable { mutableStateOf(!usbSupported || state.role != null ||
        (state.firmware !== state.bundle?.update) || state.message == R.string.ota_bad_file) }

    EquipmentCard(EquipmentSection.FIRMWARE) {
        VersionLine(R.string.package_in_app, bundled?.let(::firmwareVersion),
            if (state.busy && state.bundle == null && state.message == R.string.ota_reading)
                R.string.ota_reading else R.string.package_missing)
        if (state.message == R.string.bundle_invalid) Text(stringResource(R.string.bundle_invalid))
        HorizontalDivider()
        for (role in displayRoles) {
            DeviceVersion(role, readings[role], bundled)
        }
        Text(stringResource(R.string.firmware_actions), style = MaterialTheme.typography.titleMedium)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(selected = !wifi, onClick = { wifi = false }, enabled = !state.busy,
                shape = SegmentedButtonDefaults.itemShape(0, 2)) { Text(stringResource(R.string.firmware_usb)) }
            SegmentedButton(selected = wifi, onClick = { wifi = true }, enabled = !state.busy,
                shape = SegmentedButtonDefaults.itemShape(1, 2)) { Text(stringResource(R.string.firmware_wifi)) }
        }
        when {
            wifi -> WifiUpdate(controller, state)
            !usbSupported -> Text(stringResource(R.string.setup_no_host))
            else -> {
                if (receiverActive) {
                    Text(stringResource(R.string.setup_stops_tracking), style = MaterialTheme.typography.titleSmall)
                }
                Button(onClick = controller::openUsb, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.setup_open))
                }
            }
        }
    }
}

@Composable
private fun DeviceVersion(role: RadioRole, reading: RadioReading?, bundled: Int?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        VersionLine(role.label, reading?.build?.let(::firmwareVersion), R.string.version_unread)
        if (reading == null) return@Column
        val via = if (reading.via == ReadVia.USB) R.string.firmware_usb else R.string.firmware_wifi
        Text(stringResource(R.string.version_last_read, stringResource(via)),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val status = when (reading.comparison(bundled)) {
            BuildStatus.AVAILABLE -> R.string.bundle_newer
            BuildStatus.CURRENT -> R.string.firmware_current
            BuildStatus.AHEAD -> R.string.firmware_ahead
            null -> if (!reading.canUpdate) R.string.firmware_unsupported else null
        }
        if (status != null) Text(stringResource(status), style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun WifiUpdate(controller: FirmwareController, state: FirmwareState) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(LocalDocument) { uri -> uri?.let(controller::load) }
    val role = state.role
    val firmware = state.firmware
    var confirming by remember(state) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in displayRoles) {
                FilterChip(selected = role == option, enabled = !state.busy, modifier = Modifier.weight(1f),
                    onClick = { controller.select(option) }, label = { Text(stringResource(option.label)) })
            }
        }
        if (role != null) {
            Text(stringResource(R.string.ota_safety), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.ota_activate), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.ota_join, role.name), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(enabled = !state.busy, modifier = Modifier.fillMaxWidth(), onClick = {
                try {
                    context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                } catch (_: RuntimeException) {
                    controller.unavailable(R.string.ota_no_settings)
                }
            }) { Text(stringResource(R.string.ota_settings)) }
        }
        val embedded = firmware != null && firmware === state.bundle?.update
        if (firmware != null && !embedded) {
            Text(stringResource(R.string.ota_selected, firmwareVersion(firmware.build)),
                style = MaterialTheme.typography.titleMedium)
        }
        if (!embedded && state.bundle != null) {
            TextButton(enabled = !state.busy, onClick = controller::useBundle) { Text(stringResource(R.string.bundle_use)) }
        }
        TextButton(enabled = !state.busy, onClick = {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: RuntimeException) {
                controller.unavailable(R.string.ota_no_picker)
            }
        }) { Text(stringResource(if (embedded) R.string.bundle_manual else R.string.ota_choose)) }
        state.message?.takeUnless { it == R.string.bundle_invalid }?.let { message ->
            val build = state.checkedBuild ?: state.trialBuild
            val text = when {
                message == R.string.ota_uploading && role != null && firmware != null ->
                    stringResource(R.string.ota_uploading, stringResource(role.label), firmwareVersion(firmware.build))
                build != null -> stringResource(message, firmwareVersion(build))
                else -> stringResource(message)
            }
            Text(text, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (state.busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = controller::cancel) { Text(stringResource(android.R.string.cancel)) }
        } else if (role != null) {
            OutlinedButton(onClick = controller::check, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ota_check))
            }
            state.comparison?.let { VersionComparison(it) }
            if (state.canUpload) {
                Button(onClick = { confirming = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.ota_review))
                }
            }
        }
    }
    if (confirming && role != null && firmware != null && state.checkedBuild != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.ota_confirm, stringResource(role.label),
                firmwareVersion(state.checkedBuild), firmwareVersion(firmware.build))) },
            text = { Text(stringResource(R.string.ota_safety), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                Button(onClick = {
                    confirming = false
                    controller.upload(state)
                }) { Text(stringResource(R.string.ota_send)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
