package pl.lunatracker.app.updates

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R
import pl.lunatracker.app.ui.EquipmentCard
import pl.lunatracker.app.ui.EquipmentSection
import pl.lunatracker.app.ui.VersionLine

@Composable
internal fun UpdatesCard(controller: UpdateController) {
    val context = LocalContext.current
    val state by controller.state.collectAsStateWithLifecycle()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        controller.permissionResult(context.packageManager.canRequestPackageInstalls())
    }
    fun open(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            controller.installerError()
        }
    }

    LaunchedEffect(state, lifecycle) {
        if (state !is UpdateState.Verified || lifecycle != Lifecycle.State.RESUMED) return@LaunchedEffect
        try {
            if (!controller.apk.isFile) {
                controller.installerError()
            } else if (!context.packageManager.canRequestPackageInstalls()) {
                controller.requestPermission()
                permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            } else {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", controller.apk)
                controller.installerOpened()
                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        } catch (_: RuntimeException) {
            controller.installerError()
        }
    }

    EquipmentCard(EquipmentSection.SOFTWARE) {
        VersionLine(R.string.update_installed, BuildConfig.VERSION_NAME)
        when (val status = state) {
            UpdateState.Checking, is UpdateState.Downloading -> {
                if (status is UpdateState.Downloading) {
                    Text(stringResource(R.string.update_downloading, status.version, status.percent))
                    LinearProgressIndicator(progress = { status.percent / 100f }, modifier = Modifier.fillMaxWidth())
                } else {
                    Text(stringResource(R.string.update_checking))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                TextButton(onClick = controller::cancel) { Text(stringResource(android.R.string.cancel)) }
            }
            is UpdateState.Available -> {
                val update = status.update
                VersionLine(R.string.update_latest, update.version)
                Text(stringResource(R.string.update_available, Formatter.formatFileSize(context, update.bytes)),
                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                if (BuildConfig.DEBUG) {
                    OutlinedButton(onClick = { open(LATEST_APK) }) { Text(stringResource(R.string.update_browser)) }
                } else {
                    Text(stringResource(R.string.update_confirm), style = MaterialTheme.typography.bodySmall)
                    Button(onClick = controller::install, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.update_install))
                    }
                }
                TextButton(onClick = controller::cancel) { Text(stringResource(android.R.string.cancel)) }
            }
            is UpdateState.Verified -> Text(stringResource(R.string.update_verified, status.version))
            is UpdateState.NeedsPermission -> Text(stringResource(R.string.update_permission))
            else -> {
                when (status) {
                    is UpdateState.NoUpgrade -> {
                        VersionLine(R.string.update_latest, status.version)
                        Text(stringResource(R.string.update_current), style = MaterialTheme.typography.bodyMedium)
                    }
                    is UpdateState.Notice -> Text(stringResource(status.message))
                    is UpdateState.Installer -> Text(stringResource(R.string.update_opened, status.version))
                    else -> VersionLine(R.string.update_latest, null)
                }
                OutlinedButton(onClick = { controller.check() }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.update_check))
                }
                if (status is UpdateState.Notice && status.message == R.string.update_access_error) {
                    TextButton(onClick = { open(LATEST_APK) }) { Text(stringResource(R.string.update_browser)) }
                }
            }
        }
    }
}
