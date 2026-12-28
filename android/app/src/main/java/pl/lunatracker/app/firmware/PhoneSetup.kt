package pl.lunatracker.app.firmware

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import pl.lunatracker.app.R
import pl.lunatracker.app.transport.RadioLink
import pl.lunatracker.app.transport.ReceiverService

internal class Inspection(val address: String, val radio: UsbInfo? = null, val rom: RomBoard? = null)

internal data class SetupState(
    val step: SetupStep = SetupStep.INFO,
    val inspection: Inspection? = null,
    val factory: FactoryImage? = null,
    val update: FirmwarePackage? = null,
    val expected: UsbInfo? = null,
    val firstBoard: UsbInfo? = null,
    val swapFrom: String? = null,
    val message: Int? = null,
    val busy: Boolean = false,
    val progress: Int? = null,
    val stopped: Boolean = false,
) {
    fun comparison(offered: FirmwarePackage?): BuildStatus? {
        val board = inspection?.radio ?: return null
        if (offered == null || !board.canUpdate) return null
        return compareBuilds(board.build, offered.build)
    }

    val canWrite: Boolean get() {
        if (busy || stopped || step.readOnly) return false
        val probe = inspection ?: return false
        return if (step == SetupStep.FACTORY) probe.rom != null && factory != null
        else probe.address != swapFrom && probe.radio?.let(::accepts) == true
    }

    fun accepts(board: UsbInfo): Boolean = step.accepts(board, update?.build) &&
        (!step.pairing || firstBoard?.let {
            SetupStep.CHECK_R.accepts(it) && it.build == board.build && it.ota == board.ota
        } == true)

    // A different peripheral must never interrupt a write on the already opened target.
    fun affectedBy(address: String, detached: Boolean): Boolean =
        !busy || inspection == null || (detached && inspection.address == address)
}

/** A single in-memory session for the entire process. No job, grant or proof survives process death. */
internal object PhoneSetup {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow<SetupState?>(null)
    val state = mutable.asStateFlow()
    private lateinit var app: Application
    var bundle: RadioBundle? = null
        private set
    private var readings: RadioReadings? = null
    private var pairing: Pairing? = null
    private var pending: WriteJob? = null
    @Volatile private var generation = 0L

    private val cables = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val current = mutable.value ?: return
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return
            val detached = intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED
            if (!possibleRadio(device.vendorId, device.productId) || !current.affectedBy(device.deviceName, detached)) return
            generation++
            if (!current.busy) mutable.value = current.copy(inspection = null,
                swapFrom = current.swapFrom?.takeUnless { detached && it == device.deviceName })
        }
    }

    private val expire = Runnable {
        val current = mutable.value ?: return@Runnable
        if (!current.busy) {
            pairing?.close()
            pairing = null
            mutable.value = SetupState(stopped = true, message = if (current.step.partialPair || current.stopped)
                R.string.setup_partial else R.string.setup_expired)
        }
    }

    private fun publish(s: SetupState) {
        main.removeCallbacks(expire)
        mutable.value = s
        if (!s.busy && !s.stopped) {
            val delay = pairing?.remainingMs ?: (10 * 60_000L)
            if (delay == 0L) expire.run() else main.postDelayed(expire, delay)
        }
    }

    /** Also recheck after deep sleep, which can suspend Android's handler clock. */
    fun checkExpiry(): Boolean {
        if (pairing?.remainingMs != 0L) return true
        expire.run()
        return false
    }

    fun enter(application: Application, release: RadioBundle?, readings: RadioReadings) {
        if (mutable.value != null) return
        app = application
        bundle = release
        this.readings = readings
        ContextCompat.registerReceiver(app, cables, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        RadioLink.serviceMode(true)
        publish(SetupState())
    }

    fun exit() {
        if (mutable.value?.busy != false) return
        main.removeCallbacks(expire)
        pairing?.close()
        pairing = null
        app.unregisterReceiver(cables)
        mutable.value = null
        bundle = null
        readings = null
        RadioLink.serviceMode(false)
    }

    fun choose(step: SetupStep, useBundle: Boolean = true) {
        val current = mutable.value ?: return
        if (current.busy || current.stopped || current.step.partialPair || current.step == SetupStep.RESTART) return
        if (step.pairing || step == SetupStep.VERIFY_R || step == SetupStep.RESTART) return
        pairing?.close()
        pairing = if (step == SetupStep.CHECK_R || step == SetupStep.VERIFY_T) Pairing(SystemClock::elapsedRealtime) else null
        // Changing the source always invalidates the probe, even for the same build number.
        val selected = bundle.takeIf { useBundle }
        publish(SetupState(step, factory = selected?.factory?.takeIf { step == SetupStep.FACTORY },
            update = selected?.update?.takeIf { step == SetupStep.UPDATE }))
    }

    /** Read a single bounded snapshot. Never reopen a document by name for programming. */
    fun load(current: SetupState, uri: Uri, pin: String) {
        if (mutable.value !== current || current.busy || current.stopped ||
            current.step !in listOf(SetupStep.FACTORY, SetupStep.UPDATE)) return
        val clean = SetupState(current.step)
        val loading = clean.copy(busy = true, message = R.string.ota_reading)
        val failure = clean.copy(message = if (current.step == SetupStep.FACTORY)
            R.string.setup_bad_factory else R.string.ota_bad_file)
        publish(loading)
        // Content providers can block in open() or read() despite cancellation. The UI deadline
        // must not join their worker, and a late provider must never replace a newer snapshot.
        val signal = CancellationSignal()
        val timeout = Runnable {
            if (mutable.value === loading) {
                publish(failure)
                scope.launch(Dispatchers.IO) { signal.cancel() }
            }
        }
        main.postDelayed(timeout, 60_000L)
        scope.launch(Dispatchers.IO) {
            val result = try {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrEmpty())
                checkNotNull(app.contentResolver.openAssetFileDescriptor(uri, "r", signal)).use { fd ->
                    signal.throwIfCanceled()
                    fd.createInputStream().useWithDeadline(30_000L) {
                        if (current.step == SetupStep.FACTORY) clean.copy(factory = FactoryImage.read(it, pin))
                        else clean.copy(update = FirmwarePackage.read(it))
                    }
                }
            } catch (_: Exception) { failure }
            main.post {
                main.removeCallbacks(timeout)
                if (mutable.value === loading) publish(result)
            }
        }
    }

    fun inspect() {
        val current = mutable.value ?: return
        if (current.busy || current.stopped || !checkExpiry()) return
        val reading = current.copy(inspection = null, busy = true, message = R.string.setup_reading)
        publish(reading)
        val epoch = generation
        val pair = pairing
        ReceiverService.serial.execute {
            val result = try {
                val rom = current.step == SetupStep.FACTORY
                SetupUsb(app, rom).use(null, { generation != epoch }) { name, port ->
                    if (rom) current.copy(
                        inspection = Inspection(name, rom = EspRom(port).probe(checkNotNull(current.factory))),
                        message = R.string.setup_rom_ok)
                    else {
                        val board = UsbUpdate(port).check()
                        val probe = Inspection(name, radio = board)
                        when {
                            current.step == SetupStep.CHECK_R && current.accepts(board) ->
                                SetupState(current.step.next(), firstBoard = board, swapFrom = name)
                            current.step == SetupStep.RESTART -> {
                                if (board == current.expected) SetupState(inspection = probe, message = R.string.setup_running)
                                else current.copy(inspection = probe, message = R.string.setup_unconfirmed)
                            }
                            current.step == SetupStep.VERIFY_T || current.step == SetupStep.VERIFY_R -> {
                                check(current.step.accepts(board))
                                check(checkNotNull(pair).verify(port, checkNotNull(current.step.role)) == board.state)
                                SetupState(current.step.next(), message = when {
                                    current.step == SetupStep.VERIFY_T -> R.string.setup_swap
                                    board.state == "ARMED" -> R.string.setup_match
                                    else -> R.string.setup_inactive
                                })
                            }
                            current.step == SetupStep.UPDATE && board.canUpdate ->
                                current.copy(inspection = probe, message = null) // Show version comparison, even if not newer.
                            else -> current.copy(inspection = probe, message = if (current.accepts(board) && current.swapFrom != name)
                                null else R.string.setup_incompatible)
                        }
                    }
                }
            } catch (failure: Exception) {
                val reason = (failure as? SetupError)?.messageId ?: R.string.setup_probe_failed
                if (current.step == SetupStep.VERIFY_T || current.step == SetupStep.VERIFY_R)
                    SetupState(message = if (failure is Pairing.Failure) R.string.setup_no_match else reason)
                else current.copy(inspection = null, message = reason)
            }
            main.post {
                if (result.step == SetupStep.INFO) {
                    pair?.close()
                    pairing = null
                }
                if (epoch == generation) {
                    if (result.step == SetupStep.INFO || result.step == SetupStep.UPDATE) {
                        result.inspection?.radio?.let { readings?.usb(it) }
                    }
                    publish(result)
                } else publish(result.copy(inspection = null, message = R.string.setup_changed))
            }
        }
    }

    /** The dialog passes back the exact snapshot it showed. No permission prompt can resume a write. */
    fun confirm(shown: SetupState, password: CharArray? = null) {
        if (mutable.value !== shown || !shown.canWrite || pending != null || !checkExpiry() ||
            (password != null) != (shown.step == SetupStep.PASSWORD)) {
            password?.fill('\u0000')
            return
        }
        readings?.beforeUsbWrite(shown.step, shown.inspection?.radio)
        val job = WriteJob(shown, password, pairing, generation)
        pending = job
        publish(shown.copy(busy = true, message = R.string.setup_writing))
        try {
            val intent = Intent(app, SetupService::class.java).putExtra("job", job.id)
            checkNotNull(app.startForegroundService(intent))
            main.postDelayed({ reject(job.id) }, 15_000L)
        } catch (_: RuntimeException) {
            reject(job.id)
        }
    }

    fun reject(id: String?) {
        val job = pending?.takeIf { it.id == id } ?: return
        pending = null
        job.password?.fill('\u0000')
        publish(job.shown.copy(inspection = null, message = R.string.setup_not_started))
    }

    fun start(id: String?, done: () -> Unit): Boolean {
        val job = pending?.takeIf { it.id == id } ?: return false
        pending = null
        ReceiverService.serial.execute {
            val result = try {
                job.run { percent -> main.post {
                    val state = mutable.value ?: return@post
                    mutable.value = state.copy(progress = percent)
                } }
            } catch (_: Exception) {
                val partial = job.shown.step.pairing && job.pair?.mayHaveWritten == true
                SetupState(message = if (partial) R.string.setup_partial else R.string.setup_unknown, stopped = true)
            } finally {
                job.password?.fill('\u0000')
            }
            main.post {
                if (!result.step.partialPair) {
                    pairing?.close()
                    pairing = null
                }
                done()
                publish(result)
            }
        }
        return true
    }

    private class WriteJob(
        val shown: SetupState, val password: CharArray?, val pair: Pairing?, private val epoch: Long,
    ) {
        val id = UUID.randomUUID().toString()
        fun run(progress: (Int) -> Unit): SetupState {
            val step = shown.step
            val inspected = checkNotNull(shown.inspection)
            val deadline = SystemClock.elapsedRealtime() + 11 * 60_000L
            return SetupUsb(app, step == SetupStep.FACTORY).use(inspected.address,
                { epoch != generation || SystemClock.elapsedRealtime() >= deadline }) { _, port ->
                if (step == SetupStep.FACTORY) {
                    val image = checkNotNull(shown.factory)
                    EspRom(port).install(checkNotNull(inspected.rom), image, progress)
                    return@use SetupState(SetupStep.RESTART, expected = UsbInfo('N', "NEW", image.build, true),
                        message = R.string.setup_reset)
                }
                val board = checkNotNull(inspected.radio)
                val usb = UsbUpdate(port)
                check(usb.check() == board)
                val message = when (step) {
                    SetupStep.STAGE_T, SetupStep.STAGE_R -> {
                        checkNotNull(pair).stage(port, checkNotNull(step.role))
                        R.string.setup_staged
                    }
                    SetupStep.ARM_R, SetupStep.ARM_T -> {
                        checkNotNull(pair).arm(port, checkNotNull(step.role))
                        if (step == SetupStep.ARM_T) R.string.setup_paired else R.string.setup_armed
                    }
                    SetupStep.PASSWORD -> {
                        Pairing().use { it.wifi(port, board.role, checkNotNull(password)) }
                        R.string.setup_saved
                    }
                    SetupStep.UPDATE -> {
                        val image = checkNotNull(shown.update)
                        usb.install(board, image, progress)
                        return@use SetupState(SetupStep.RESTART, expected = board.copy(build = image.build),
                            message = R.string.setup_trial)
                    }
                    else -> error("Read-only step")
                }
                SetupState(step.next(), message = message, firstBoard = if (step.next().partialPair)
                    shown.firstBoard else null)
            }
        }
    }
}
