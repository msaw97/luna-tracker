package pl.lunatracker.app.firmware

import android.app.Application
import android.content.ContentResolver
import android.net.ConnectivityManager
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.lunatracker.app.R

internal data class FirmwareState(
    val role: RadioRole? = null,
    val firmware: FirmwarePackage? = null,
    val busy: Boolean = false,
    val message: Int? = null,
    val reportedBuild: Int? = null,
)

internal class FirmwareController(app: Application) : AndroidViewModel(app) {
    private val mutable = MutableStateFlow(FirmwareState())
    val state = mutable.asStateFlow()
    private var task: Job? = null

    fun select(role: RadioRole) {
        val current = mutable.value
        if (!current.busy && role != current.role) mutable.value = FirmwareState(role, current.firmware)
    }

    fun unavailable(message: Int) {
        if (!mutable.value.busy) mutable.value = mutable.value.copy(message = message, reportedBuild = null)
    }

    fun cancel() { task?.cancel() }

    // Serialize taps on main; keep the selection across rotation and trips to Wi-Fi settings only in memory.
    private fun start(
        initial: FirmwareState, progress: Int, failure: Int, action: suspend () -> FirmwareState,
    ) {
        if (mutable.value.busy) return
        mutable.value = initial.copy(busy = true, message = progress)
        task = viewModelScope.launch {
            try {
                mutable.value = withContext(Dispatchers.IO) { action() }
            } catch (error: Exception) {
                // Provider and socket exceptions can include private details. Never surface or log them.
                mutable.value = initial.copy(message = if (error is NoOtaWifi) R.string.ota_no_wifi else failure)
                if (error is CancellationException) throw error
            }
        }
    }

    fun load(uri: Uri) {
        val initial = FirmwareState(mutable.value.role)
        start(initial, R.string.ota_reading, R.string.ota_bad_file) {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrEmpty())
            val resolver = getApplication<Application>().contentResolver
            // Use the display name for the suffix only, never as a path or a source of build information.
            val name = arrayOf(OpenableColumns.DISPLAY_NAME)
            require(resolver.query(uri, name, null, null, null)?.use { cursor ->
                cursor.moveToFirst() && cursor.getString(0)?.endsWith(".luna", ignoreCase = true) == true
            } == true)
            val input = resolver.openInputStream(uri) ?: throw IOException()
            initial.copy(firmware = input.useWithDeadline(30_000L) { FirmwarePackage.read(it) })
        }
    }

    fun check() = connect(null)

    fun upload(role: RadioRole, firmware: FirmwarePackage) {
        val selected = mutable.value
        if (selected.role == role && selected.firmware === firmware) connect(firmware)
    }

    private fun connect(firmware: FirmwarePackage?) {
        val role = mutable.value.role ?: return
        val initial = FirmwareState(role, mutable.value.firmware)
        val progress = if (firmware == null) R.string.ota_checking else R.string.ota_uploading
        val failure = if (firmware == null) R.string.ota_check_failed else R.string.ota_unknown
        start(initial, progress, failure) {
            val manager = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
                ?: throw NoOtaWifi()
            when (val result = transfer(manager, role, firmware)) {
                OtaResult.WrongRole -> initial.copy(message = R.string.ota_wrong_role)
                is OtaResult.NotNewer -> initial.copy(message = R.string.ota_not_newer, reportedBuild = result.current)
                is OtaResult.Current -> initial.copy(message = R.string.ota_current, reportedBuild = result.build)
                is OtaResult.Trial -> initial.copy(message = R.string.ota_trial, reportedBuild = result.build)
            }
        }
    }
}
