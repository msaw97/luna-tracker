package pl.lunatracker.app.firmware

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import pl.lunatracker.app.R
import pl.lunatracker.app.transport.CdcPort

internal class SetupError(val messageId: Int) : Exception()

/** Only a read-only preflight can ask for USB access. A write requires an existing grant. */
internal class SetupUsb(private val app: Context, private val rom: Boolean) {
    private val usb = app.getSystemService(UsbManager::class.java)
        ?: throw SetupError(R.string.setup_no_board)

    private fun attached(): UsbDevice {
        val candidates = usb.deviceList.values.filter {
            possibleRadio(it.vendorId, it.productId)
        }
        val device = candidates.singleOrNull() ?: throw SetupError(R.string.setup_no_board)
        if (!setupCandidate(device.vendorId, device.productId, rom)) throw SetupError(R.string.setup_mode)
        return device
    }

    private fun ask(device: UsbDevice) {
        val done = CountDownLatch(1)
        val action = "${app.packageName}.SERVICE_GRANT.${UUID.randomUUID()}"
        val callback = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == action) done.countDown()
            }
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            usb.requestPermission(device, callback)
            if (!done.await(60, TimeUnit.SECONDS)) throw SetupError(R.string.setup_denied)
        } finally {
            callback.cancel()
            app.unregisterReceiver(receiver)
        }
    }

    fun <T> use(expected: String?, cancelled: () -> Boolean, work: (String, ServicePort) -> T): T {
        val device = attached()
        if (expected == null && !usb.hasPermission(device)) ask(device)
        val current = attached()
        if (current.deviceName != (expected ?: device.deviceName) || current.vendorId != device.vendorId ||
            current.productId != device.productId || cancelled()) throw SetupError(R.string.setup_changed)
        if (!usb.hasPermission(current)) throw SetupError(R.string.setup_denied)
        return CdcPort.open(usb, current, cancelled) { work(current.deviceName, it) }
    }
}
