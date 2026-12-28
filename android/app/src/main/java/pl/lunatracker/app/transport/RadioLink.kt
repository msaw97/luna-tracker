package pl.lunatracker.app.transport

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.Snapshot

/** Lifecycle, grants and state publication run on main. Only the service touches the port. */
object RadioLink {
    private val main = Handler(Looper.getMainLooper())
    private val updates = MutableStateFlow(LinkState())
    val state: StateFlow<LinkState> = updates.asStateFlow()
    private var current: Attempt? = null
    private var servicing = false

    /** Resume, USB attach and notification permission callbacks must not open a board under maintenance. */
    internal fun serviceMode(enabled: Boolean) {
        check(Looper.myLooper() == main.looper)
        servicing = enabled
        if (enabled) disconnectWith("STOPPED")
    }

    fun connect(context: Context, automatic: Boolean = false, requestNotifications: (() -> Unit)? = null) = onMain {
        if (servicing || current != null || (automatic && !updates.value.autoConnectAllowed())) return@onMain
        val app = context.applicationContext
        try {
            val usb = app.getSystemService(UsbManager::class.java)
            if (usb == null || !app.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
                updates.value = LinkState("UNSUPPORTED")
                return@onMain
            }
            val device = usb.receiver()
            // Avoid a permission dialog unless there is a single candidate.
            // On return the activity calls connect again, rechecking USB before opening it.
            if (requestNotifications != null) {
                updates.value = LinkState("CONNECTING")
                requestNotifications()
                return@onMain
            }
            val attempt = Attempt(app, usb, device)
            current = attempt
            attempt.begin()
        } catch (failure: Exception) {
            if (automatic && failure is LinkFailure && failure.status == "MISSING") return@onMain
            disconnectWith((failure as? LinkFailure)?.status ?: "USB_ERROR")
        }
    }

    /** One explicit request on the current session. Observe radio.change and radio.requested for its result. */
    fun applySettings(settings: LinkSettings) {
        val source = state.value
        onMain {
            if (state.value === source) current?.commands?.offer(source, settings)
        }
    }

    fun checkCompatibility(readyAtMs: Long) = onMain {
        val source = state.value
        if (source.radio.readyAtMs == readyAtMs) current?.commands?.offerProbe(source)
    }

    fun disconnect() = onMain { disconnectWith("STOPPED") }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post { block() }
    }

    internal fun find(token: String?): Attempt? = current?.takeIf { it.token == token }

    internal fun publish(attempt: Attempt, value: LinkState, handoff: Boolean = false) {
        if (!attempt.live.offer(value, handoff)) return
        onMain {
            val latest = attempt.live.take()
            if (current === attempt) {
                if (latest.handoff) attempt.commands.handoffPublished()
                updates.value = latest.state
                attempt.service?.updateNotification(attempt, latest.state)
            }
        }
    }

    internal fun end(attempt: Attempt, status: String, radio: Snapshot? = null) = onMain {
        if (current === attempt) disconnectWith(status, radio ?: state.value.radio)
    }

    private fun disconnectWith(status: String, radio: Snapshot = Snapshot()) {
        val attempt = current
        current = null
        attempt?.close()
        // A cable loss does not make the last measurement new or confirm the next board.
        updates.value = LinkState(status, radio.disconnected())
    }
}

/** A new identity for every user request, including reconnects to the same USB address. */
internal class Attempt(
    private val app: Context,
    val usb: UsbManager,
    private val device: UsbDevice,
) : BroadcastReceiver() {
    val token = UUID.randomUUID().toString()
    val commands = SettingsMailbox()
    val live = LiveUpdates()
    private val grantAction = "${app.packageName}.USB_PERMISSION.$token"
    private val stopAction = "${app.packageName}.USB_STOP.$token"
    private var registered = false
    private var grant: PendingIntent? = null
    var service: ReceiverService? = null
    @Volatile var cancelled = false
        private set

    fun begin() {
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply {
            addAction(grantAction)
            addAction(stopAction)
        }
        ContextCompat.registerReceiver(app, this, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
        if (usb.hasPermission(device)) {
            start()
        } else {
            val pending = callback(grantAction)
            grant = pending
            RadioLink.publish(this, LinkState("PERMISSION"))
            usb.requestPermission(device, pending)
        }
    }

    private fun callback(action: String): PendingIntent = PendingIntent.getBroadcast(
        app, 0, Intent(action).setPackage(app.packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
    )

    fun stopAction(): PendingIntent = callback(stopAction)

    override fun onReceive(context: Context, intent: Intent) {
        if (cancelled) return
        when (intent.action) {
            grantAction -> if (grant != null) {
                grant = null
                start()
            }
            stopAction -> RadioLink.end(this, "STOPPED", Snapshot())
            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                val removed = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (removed?.deviceName == device.deviceName) RadioLink.end(this, "DETACHED")
            }
        }
    }

    private fun start() {
        try {
            // Never trust a broadcast extra as authority. An immutable callback only signals
            // completion; re-enumerate and ask Android about the original device's grant.
            requireDevice()
            RadioLink.publish(this, LinkState("CONNECTING"))
            val intent = Intent(app, ReceiverService::class.java).putExtra(EXTRA_ATTEMPT, token)
            if (app.startForegroundService(intent) == null) throw LinkFailure("USB_ERROR")
        } catch (failure: Exception) {
            RadioLink.end(this, (failure as? LinkFailure)?.status ?: "USB_ERROR")
        }
    }

    fun requireDevice(): UsbDevice {
        val attached = usb.receiver(device.deviceName)
        if (!usb.hasPermission(attached)) throw LinkFailure("DENIED")
        return attached
    }

    fun close() {
        cancelled = true
        grant?.cancel()
        if (registered) app.unregisterReceiver(this)
        service?.stop()
        service = null
    }
}

internal const val EXTRA_ATTEMPT = "attempt"

private fun UsbManager.receiver(expected: String? = null): UsbDevice {
    val matches = deviceList.filterValues { isLunaRadioLinkCandidate(it.vendorId, it.productId) }
    return matches.getValue(selectReceiver(matches.keys.toList(), expected))
}
