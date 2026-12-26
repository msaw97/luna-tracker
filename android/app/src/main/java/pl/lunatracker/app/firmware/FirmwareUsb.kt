package pl.lunatracker.app.firmware

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import pl.lunatracker.app.transport.CdcPort
import pl.lunatracker.app.transport.isXiao

internal enum class Stage { OPEN, READ, LOADER, IDENTIFY, WRITE, RESTART, VERIFY }
internal class GrantDenied : Exception()

// USB-Serial/JTAG or ESP32-S3 ROM USB-OTG CDC (ESP-IDF tools/cmake/dfu.cmake; 0002 is S2).
// Never accept a loader as the initial device. The shared JTAG PID still requires an S3 ROM check.
internal fun isLoader(vid: Int, pid: Int) = vid == 0x303a && (pid == 0x1001 || pid == 0x0009)

/** Blocking calls on the shared serial executor, never on a UI or broadcast thread. */
internal class FirmwareUsb(private val app: Context) {
    private val usb = checkNotNull(app.getSystemService(UsbManager::class.java))

    private fun onlyDevice(): UsbDevice? {
        val candidates = usb.deviceList.values.filter {
            isXiao(it.vendorId, it.productId) || isLoader(it.vendorId, it.productId)
        }
        require(candidates.size <= 1)
        return candidates.singleOrNull()
    }

    private fun grant(device: UsbDevice): UsbDevice {
        if (!usb.hasPermission(device)) {
            val done = CountDownLatch(1)
            val action = "${app.packageName}.FW_GRANT.${UUID.randomUUID()}"
            val result = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == action) done.countDown()
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                usb.requestPermission(device, result)
                if (!done.await(60, TimeUnit.SECONDS)) throw GrantDenied()
            } finally {
                result.cancel()
                app.unregisterReceiver(receiver)
            }
        }
        return checkAttached(device)
    }

    private fun checkAttached(expected: UsbDevice): UsbDevice {
        val current = checkNotNull(onlyDevice())
        check(current.deviceName == expected.deviceName && current.vendorId == expected.vendorId &&
            current.productId == expected.productId)
        if (!usb.hasPermission(current)) throw GrantDenied()
        return current
    }

    fun initial(): UsbDevice {
        val device = checkNotNull(onlyDevice())
        require(isXiao(device.vendorId, device.productId))
        return grant(device)
    }

    private fun await(rom: Boolean): UsbDevice {
        val deadline = SystemClock.elapsedRealtime() + 40_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val current = onlyDevice()
            if (current != null && isLoader(current.vendorId, current.productId) == rom) {
                return grant(current)
            }
            Thread.sleep(150)
        }
        error("USB transition timed out")
    }

    private fun inspect(port: CdcPort): Board {
        val probe = BoardProbe()
        try {
            port.write(probe.request())
            val deadline = SystemClock.elapsedRealtime() + 45_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                val bytes = port.read() ?: continue
                try {
                    probe.feed(bytes)?.let { return it }
                } finally {
                    bytes.fill(0)
                }
            }
            error("No matching configuration")
        } finally {
            probe.clear()
        }
    }

    fun run(device: UsbDevice, tested: Board?, image: ByteArray?, update: (Stage, Int) -> Unit): Board {
        check((tested == null) == (image == null))
        if (image != null) verifyFirmware(image)
        update(Stage.READ, 0)
        val before = CdcPort.use(usb, checkAttached(device)) { port ->
            val board = inspect(port)
            require(board.version == ORIGINAL_FW || board.version == TARGET_FW)
            if (tested != null) tested.checkReadback(board, ORIGINAL_FW)
            checkAttached(device)
            update(Stage.LOADER, 0)
            port.enterLoader()
            board
        }
        val loader = await(rom = true)
        update(Stage.IDENTIFY, 0)
        CdcPort.use(usb, loader, rom = true) { port ->
            val rom = EspRom(port)
            rom.identify(before::checkRom)
            checkAttached(loader)
            if (image != null) {
                update(Stage.WRITE, 0)
                rom.install(image) { update(Stage.WRITE, it) }
            }
            update(Stage.RESTART, 0)
            rom.prepareReset()
            port.restart()
        }
        val restarted = await(rom = false)
        update(Stage.VERIFY, 0)
        Thread.sleep(2000) // Allow SerialConsole to start before sending a fresh nonce.
        val after = CdcPort.use(usb, checkAttached(restarted)) { inspect(it) }
        before.checkReadback(after, if (image == null) before.version else TARGET_FW)
        return after
    }
}
