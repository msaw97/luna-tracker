package pl.lunatracker.app.firmware

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import pl.lunatracker.app.R
import pl.lunatracker.app.ui.CardBlock

@Composable
internal fun FirmwareCard(state: FirmwareState, apkBusy: Boolean) {
    val context = LocalContext.current
    var confirmation by remember { mutableStateOf<Board?>(null) }
    LaunchedEffect(Unit) { FirmwareUpdater.checkCache(context) }
    CardBlock(R.string.fw_title) {
        val board = state.board
        val role = stringResource(if (board?.receiver == true) R.string.fw_rx else R.string.fw_tx)
        if (board != null) {
            Text(stringResource(R.string.fw_readback, role, board.version), style = MaterialTheme.typography.titleMedium)
        }
        if (state.stage != null) {
            val label = when (state.stage) {
                Stage.OPEN -> R.string.fw_open
                Stage.READ -> R.string.fw_read
                Stage.LOADER -> R.string.fw_loader
                Stage.IDENTIFY -> R.string.fw_identify
                Stage.WRITE -> R.string.fw_write
                Stage.RESTART -> R.string.fw_restart
                Stage.VERIFY -> R.string.fw_verify
            }
            Text(stringResource(label))
            if (state.stage == Stage.WRITE) Progress(state.percent) else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(R.string.fw_hold), style = MaterialTheme.typography.bodyMedium)
            return@CardBlock
        }
        if (state.message != null) {
            val success = state.message == R.string.fw_tested || state.message == R.string.fw_done
            Text(stringResource(state.message), color = if (success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
        }
        if (state.canInstall && board != null) {
            Button(onClick = { confirmation = board }, enabled = !apkBusy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.fw_install, role))
            }
        }
        Text(stringResource(R.string.fw_help), style = MaterialTheme.typography.bodyMedium)
        OutlinedButton(onClick = { FirmwareUpdater.test(context) }, enabled = !state.busy && !apkBusy,
            modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.fw_test)) }
        HorizontalDivider()
        Text(stringResource(R.string.fw_target, TARGET_FW), style = MaterialTheme.typography.titleSmall)
        when {
            board?.version == TARGET_FW -> Text(stringResource(R.string.fw_current))
            state.download != null -> Progress(state.download)
            state.cached -> Text(stringResource(R.string.fw_cached))
            else -> OutlinedButton(onClick = { FirmwareUpdater.download(context) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.fw_download))
            }
        }
        if (confirmation != null && board === confirmation && state.canInstall && !apkBusy) {
            AlertDialog(onDismissRequest = { confirmation = null },
                title = { Text(stringResource(R.string.fw_question, role)) },
                text = { Text(stringResource(R.string.fw_warning, ORIGINAL_FW, TARGET_FW),
                    modifier = Modifier.verticalScroll(rememberScrollState())) },
                dismissButton = { TextButton(onClick = { confirmation = null }) { Text(stringResource(android.R.string.cancel)) } },
                confirmButton = {
                    Button(onClick = {
                        val confirmed = confirmation ?: return@Button
                        confirmation = null
                        FirmwareUpdater.install(context, confirmed)
                    }) { Text(stringResource(R.string.fw_confirm)) }
                })
        }
    }
}

@Composable
private fun Progress(percent: Int) {
    Text(stringResource(R.string.fw_progress, percent))
    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
}
