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
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R

internal data class FirmwareState(
    val role: RadioRole? = null,
    val bundle: RadioBundle? = null,
    val firmware: FirmwarePackage? = bundle?.update,
    val busy: Boolean = false,
    val message: Int? = null,
    val checkedBuild: Int? = null,
    val trialBuild: Int? = null,
) {
    // Trial selection is NOT a readback. A changed role, package or failed check clears approval.
    val comparison get() = checkedBuild?.let { installed -> firmware?.let { compareBuilds(installed, it.build) } }
    val canUpload get() = !busy && role != null && comparison == BuildStatus.AVAILABLE
}

internal class FirmwareController(app: Application) : AndroidViewModel(app) {
    private val mutable = MutableStateFlow(FirmwareState())
    val state = mutable.asStateFlow()
    val readings = RadioReadings()
    private var task: Job? = null

    init {
        if (BuildConfig.FACTORY_SHA256.isNotEmpty()) {
            start(FirmwareState(), R.string.ota_reading, R.string.bundle_invalid) {
                val bundle = app.assets.open("radio/ll1.lunafactory").use {
                    RadioBundle.read(it, BuildConfig.FACTORY_SHA256, BuildConfig.OTA_HEADER)
                }
                FirmwareState(bundle = bundle)
            }
        }
    }

    fun select(role: RadioRole) {
        val current = mutable.value
        if (!current.busy && role != current.role) mutable.value = FirmwareState(role, current.bundle, current.firmware)
    }

    fun useBundle() {
        val current = mutable.value
        if (!current.busy && current.bundle != null) mutable.value = FirmwareState(current.role, current.bundle)
    }

    fun openUsb() {
        val current = mutable.value
        if (current.busy) return
        mutable.value = FirmwareState(current.role, current.bundle, current.firmware)
        PhoneSetup.enter(getApplication(), current.bundle, readings)
    }

    fun unavailable(message: Int) {
        if (!mutable.value.busy) mutable.value = mutable.value.copy(message = message, checkedBuild = null, trialBuild = null)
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
                val result = withContext(Dispatchers.IO) { action() }
                if (result.role != null && result.checkedBuild != null) readings.wifi(result.role, result.checkedBuild)
                mutable.value = result
            } catch (error: Exception) {
                // Provider and socket exceptions can include private details. Never surface or log them.
                mutable.value = initial.copy(message = if (error is NoOtaWifi) R.string.ota_no_wifi else failure)
                if (error is CancellationException) throw error
            }
        }
    }

    fun load(uri: Uri) {
        val initial = FirmwareState(mutable.value.role, mutable.value.bundle, firmware = null)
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

    fun upload(shown: FirmwareState) {
        if (mutable.value === shown && shown.canUpload) connect(checkNotNull(shown.firmware))
    }

    private fun connect(firmware: FirmwarePackage?) {
        val selected = mutable.value
        val role = selected.role ?: return
        if (selected.busy) return
        // Neither a failed check nor a trial boot establishes a running version.
        readings.wifi(role, null)
        val initial = FirmwareState(role, selected.bundle, selected.firmware)
        val progress = if (firmware == null) R.string.ota_checking else R.string.ota_uploading
        val failure = if (firmware == null) R.string.ota_check_failed else R.string.ota_unknown
        start(initial, progress, failure) {
            val manager = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
                ?: throw NoOtaWifi()
            when (val result = transfer(manager, role, firmware, selected.checkedBuild)) {
                OtaResult.WrongRole -> initial.copy(message = R.string.ota_wrong_role)
                OtaResult.Changed -> initial.copy(message = R.string.ota_changed)
                is OtaResult.NotNewer -> initial.copy(message = R.string.ota_not_newer, checkedBuild = result.current)
                is OtaResult.Current -> initial.copy(message = R.string.ota_current, checkedBuild = result.build)
                is OtaResult.Trial -> initial.copy(message = R.string.ota_trial, trialBuild = result.build)
            }
        }
    }
}
