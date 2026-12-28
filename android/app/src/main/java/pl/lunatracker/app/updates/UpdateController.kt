package pl.lunatracker.app.updates

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class NoUpgrade(val version: String) : UpdateState
    data class Available(val update: Update) : UpdateState
    data class Downloading(val version: String, val percent: Int) : UpdateState
    data class Verified(val version: String) : UpdateState
    data class NeedsPermission(val version: String) : UpdateState
    data class Installer(val version: String) : UpdateState
    data class Notice(val message: Int) : UpdateState
}

// Neither an API response nor its checksum is an authority for the installed app's identity.
internal fun <T> matchesInstalledRelease(
    update: Update, packageName: String?, versionName: String?, code: Long, installed: Long,
    debuggable: Boolean, signers: Set<T>, installedSigners: Set<T>,
) = packageName == "pl.lunatracker.app" && !debuggable && versionName == update.version &&
    code == update.code.toLong() && code > installed && signers.isNotEmpty() && signers == installedSigners

@Suppress("DEPRECATION") // GET_SIGNATURES for Android 8; integer flag overloads through Android 12.
private fun PackageManager.verify(file: File, update: Update) {
    if (BuildConfig.DEBUG || BuildConfig.APPLICATION_ID != "pl.lunatracker.app") throw InvalidRelease()
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
        .orEmpty().toSet()
    val installed = getPackageInfo(BuildConfig.APPLICATION_ID, flags)
    val candidate = getPackageArchiveInfo(file.path, flags) ?: throw InvalidRelease()
    val info = candidate.applicationInfo ?: throw InvalidRelease()
    if (!matchesInstalledRelease(update, candidate.packageName, candidate.versionName,
        PackageInfoCompat.getLongVersionCode(candidate), PackageInfoCompat.getLongVersionCode(installed),
        info.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, candidate.signers(), installed.signers())) {
        throw InvalidRelease()
    }
}

/** Retain a user-initiated check across activity recreation, not across process death. */
internal class UpdateController(app: Application) : AndroidViewModel(app) {
    private val source = ReleaseSource()
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = mutable.asStateFlow()
    private var task: Job? = null
    val apk = File(app.cacheDir, "updates/luna.apk")

    private fun run(action: suspend () -> Unit) {
        if (task?.isCompleted == false) return
        task = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutable.value = when (error) {
                    is NoRelease -> UpdateState.Notice(R.string.update_missing)
                    is LowSpace -> UpdateState.Notice(R.string.update_space)
                    is UpdateHttpError -> UpdateState.Notice(R.string.update_access_error)
                    is InvalidRelease -> UpdateState.Notice(R.string.update_invalid)
                    is IOException -> UpdateState.Notice(R.string.update_network)
                    else -> UpdateState.Notice(R.string.update_invalid)
                }
            } finally {
                if (mutable.value is UpdateState.Downloading || mutable.value == UpdateState.Checking) {
                    mutable.value = UpdateState.Idle
                }
            }
        }
    }

    fun check() = run {
        mutable.value = UpdateState.Checking
        apk.delete()
        val result = source.latest()
        kotlin.coroutines.coroutineContext.ensureActive()
        mutable.value = if (result.code > BuildConfig.VERSION_CODE) UpdateState.Available(result)
            else UpdateState.NoUpgrade(result.version)
    }

    fun install() {
        val update = (mutable.value as? UpdateState.Available)?.update ?: return
        if (BuildConfig.DEBUG) return
        run {
            mutable.value = UpdateState.Downloading(update.version, 0)
            try {
                source.download(update, apk) { mutable.value = UpdateState.Downloading(update.version, it) }
                getApplication<Application>().packageManager.verify(apk, update)
                kotlin.coroutines.coroutineContext.ensureActive()
                mutable.value = UpdateState.Verified(update.version)
            } catch (failure: Exception) {
                apk.delete()
                throw failure
            }
        }
    }

    fun cancel() {
        task?.cancel()
        mutable.value = UpdateState.Idle
    }

    fun requestPermission() {
        val verified = mutable.value as? UpdateState.Verified ?: return
        mutable.value = UpdateState.NeedsPermission(verified.version)
    }
    fun permissionResult(granted: Boolean) {
        val pending = mutable.value as? UpdateState.NeedsPermission ?: return
        mutable.value = if (granted) UpdateState.Verified(pending.version) else UpdateState.Notice(R.string.update_permission)
    }
    fun installerOpened() {
        val verified = mutable.value as? UpdateState.Verified ?: return
        mutable.value = UpdateState.Installer(verified.version)
    }
    fun installerError() { mutable.value = UpdateState.Notice(R.string.update_install_failed) }
}
