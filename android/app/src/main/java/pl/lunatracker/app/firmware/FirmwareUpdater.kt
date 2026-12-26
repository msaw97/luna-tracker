package pl.lunatracker.app.firmware

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.lunatracker.app.MainActivity
import pl.lunatracker.app.R
import pl.lunatracker.app.transport.RadioLink
import pl.lunatracker.app.transport.ReceiverService

internal data class FirmwareState(
    val board: Board? = null,
    val cached: Boolean = false,
    val download: Int? = null,
    val stage: Stage? = null,
    val percent: Int = 0,
    val message: Int? = null,
) {
    val busy get() = stage != null || download != null
    val canInstall get() = !busy && cached && board?.version == ORIGINAL_FW
}

/** A one-shot, in-memory capability. An intent alone can neither request nor resume a write. */
internal class FirmwareJob(val usb: FirmwareUsb, val device: UsbDevice, val tested: Board?, val image: ByteArray?) {
    val token = UUID.randomUUID().toString()
}

internal object FirmwareUpdater {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(FirmwareState())
    val state = mutable.asStateFlow()
    private var pending: FirmwareJob? = null

    // No network access on startup. A second board can reuse the same pinned bytes offline.
    fun checkCache(context: Context) {
        val file = FirmwarePackage(context.applicationContext.filesDir)
        scope.launch {
            val ok = withContext(Dispatchers.IO) { runCatching { file.load() }.isSuccess }
            if (!mutable.value.busy && ok) mutable.value = mutable.value.copy(cached = true)
        }
    }

    fun download(context: Context) {
        if (state.value.busy) return
        val file = FirmwarePackage(context.applicationContext.filesDir)
        mutable.value = state.value.copy(download = 0, message = null)
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    file.download { mutable.value = state.value.copy(download = it) }
                }
                mutable.value = state.value.copy(cached = true, download = null)
            } catch (_: Exception) {
                mutable.value = state.value.copy(cached = false, download = null, message = R.string.fw_file_error)
            }
        }
    }

    fun test(context: Context) = begin(context.applicationContext, null)

    fun install(context: Context, confirmed: Board) {
        if (state.value.canInstall && state.value.board === confirmed) begin(context.applicationContext, confirmed)
    }

    private fun begin(app: Context, tested: Board?) {
        if (state.value.busy) return
        mutable.value = FirmwareState(stage = Stage.OPEN, cached = state.value.cached, board = tested)
        RadioLink.reserveForFirmware()
        // Queue after any in-flight receiver read/close. Obtain Android's first USB grant before
        // starting a connectedDevice foreground service (required on Android 14+).
        ReceiverService.serial.execute {
            val image = if (tested == null) null else try {
                FirmwarePackage(app.filesDir).load()
            } catch (_: Exception) {
                main.post { end(R.string.fw_file_error, tested, false) }
                return@execute
            }
            try {
                val usb = FirmwareUsb(app)
                val job = FirmwareJob(usb, usb.initial(), tested, image)
                main.post {
                    pending = job
                    try {
                        val intent = Intent(app, FirmwareService::class.java).putExtra("job", job.token)
                        checkNotNull(app.startForegroundService(intent))
                    } catch (_: Exception) {
                        end(R.string.fw_open_error)
                    }
                }
            } catch (e: Exception) {
                main.post { end(if (e is GrantDenied) R.string.denied_usb else R.string.fw_open_error) }
            }
        }
    }

    fun take(token: String?): FirmwareJob? = pending?.takeIf { it.token == token }?.also { pending = null }

    fun run(job: FirmwareJob): Board = job.usb.run(job.device, job.tested, job.image) { stage, percent ->
        mutable.value = state.value.copy(stage = stage, percent = percent)
    }

    fun failed(denied: Boolean) {
        val status = when (state.value.stage) {
            Stage.WRITE -> R.string.fw_write_error
            Stage.RESTART, Stage.VERIFY -> if (state.value.board != null) R.string.fw_post_error else R.string.fw_return_error
            Stage.IDENTIFY -> R.string.fw_rom_error
            Stage.LOADER -> if (denied) R.string.fw_grant_error else R.string.fw_loader_error
            Stage.READ -> R.string.fw_board_error
            else -> R.string.fw_open_error
        }
        end(status)
    }

    fun end(message: Int, board: Board? = null, cached: Boolean = state.value.cached) {
        pending = null
        RadioLink.releaseFirmware()
        mutable.value = FirmwareState(board = board, cached = cached, message = message)
    }
}

/** Independent of activity rotation, tab changes and the lifetime of the walk notification. */
class FirmwareService : Service() {
    private var running = false
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = FirmwareUpdater.take(intent?.getStringExtra("job"))
        if (job == null) {
            if (!running) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            val channel = NotificationChannel("firmware", getString(R.string.fw_title), NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)!!.createNotificationChannel(channel)
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val note = Notification.Builder(this, channel.id).setSmallIcon(R.drawable.ic_luna)
                .setContentTitle(getString(R.string.fw_title)).setContentText(getString(R.string.fw_hold))
                .setOngoing(true).setContentIntent(open).build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(2, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(2, note)
            running = true
            ReceiverService.serial.execute {
                val result = runCatching {
                    val lock = getSystemService(PowerManager::class.java)!!
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Luna:Firmware")
                    lock.acquire(10 * 60_000L)
                    try {
                        FirmwareUpdater.run(job)
                    } finally {
                        if (lock.isHeld) lock.release()
                    }
                }
                Handler(Looper.getMainLooper()).post {
                    running = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    result.fold(
                        { FirmwareUpdater.end(if (job.image == null) R.string.fw_tested else R.string.fw_done, it) },
                        { FirmwareUpdater.failed(it is GrantDenied) },
                    )
                }
            }
        } catch (_: Exception) {
            running = false
            FirmwareUpdater.failed(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }
}
