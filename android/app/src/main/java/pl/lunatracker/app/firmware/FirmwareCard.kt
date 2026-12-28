package pl.lunatracker.app.firmware

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import pl.lunatracker.app.ui.CardBlock

private object LocalDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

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
internal fun FirmwareCard(controller: FirmwareController) {
    val context = LocalContext.current
    val state by controller.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(LocalDocument) { uri -> uri?.let(controller::load) }
    val role = state.role
    val firmware = state.firmware
    var confirming by remember(state) { mutableStateOf(false) }

    CardBlock(R.string.ota_title) {
        val embedded = firmware != null && firmware === state.bundle?.update
        if (embedded) {
            Text(stringResource(R.string.bundle_build, firmware.build), style = MaterialTheme.typography.titleMedium)
        } else {
            Text(stringResource(R.string.ota_intro), style = MaterialTheme.typography.bodyMedium)
            if (state.bundle != null) {
                TextButton(enabled = !state.busy, onClick = controller::useBundle) { Text(stringResource(R.string.bundle_use)) }
            }
        }
        TextButton(enabled = !state.busy, onClick = {
            try {
                picker.launch(arrayOf("*/*"))
            } catch (_: RuntimeException) {
                controller.unavailable(R.string.ota_no_picker)
            }
        }) { Text(stringResource(if (embedded) R.string.bundle_manual else R.string.ota_choose)) }
        if (firmware != null && !embedded) Text(stringResource(R.string.ota_selected, firmware.build))
        Text(stringResource(R.string.ota_target), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in RadioRole.entries) {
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
        state.message?.let { message ->
            val build = state.checkedBuild ?: state.trialBuild
            val text = when {
                message == R.string.ota_uploading && role != null && firmware != null ->
                    stringResource(R.string.ota_uploading, stringResource(role.label), firmware.build)
                build != null -> stringResource(message, build)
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
    if (confirming && role != null && firmware != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.ota_confirm, stringResource(role.label), firmware.build)) },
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
