package pl.lunatracker.app.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import pl.lunatracker.app.firmware.ServicePort
import pl.lunatracker.app.protocol.LunaLinkSession

/** Native USB Serial/JTAG: claim only CDC data, never change line coding, DTR or RTS. */
internal class CdcPort private constructor(
    private val cancelled: () -> Boolean,
    private val connection: UsbDeviceConnection,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) : ServicePort {
    private val buffer = ByteArray(input.maxPacketSize)
    private var immediateFailures = 0

    override fun write(data: ByteArray) {
        writeFully(data.size) { offset, remaining ->
            if (cancelled()) throw LinkFailure("STOPPED")
            connection.bulkTransfer(output, data, offset, minOf(remaining, 16384), WRITE_TIMEOUT_MS)
        }
    }

    fun sendAndClear(bytes: ByteArray) {
        try {
            write(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun read() = read(READ_TIMEOUT_MS)

    override fun read(timeoutMs: Int): ByteArray? {
        require(timeoutMs > 0) // zero means an unbounded wait in Android
        if (cancelled()) throw LinkFailure("STOPPED")
        val start = SystemClock.elapsedRealtime()
        val count = connection.bulkTransfer(input, buffer, buffer.size, timeoutMs)
        // Android commonly returns -1 both for idle timeouts and for a failed endpoint.
        if (count <= 0 && SystemClock.elapsedRealtime() - start < timeoutMs / 2) {
            if (++immediateFailures >= 5) throw LinkFailure("USB_ERROR")
        } else {
            immediateFailures = 0
        }
        if (count <= 0) return null
        return buffer.copyOf(count).also { buffer.fill(0, 0, count) }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 250
        private const val WRITE_TIMEOUT_MS = 1500

        fun use(attempt: Attempt, block: (CdcPort, LunaLinkSession) -> Unit) {
            val device = attempt.requireDevice()
            if (!attempt.cancelled) open(attempt.usb, device, { attempt.cancelled }) { port ->
                val session = LunaLinkSession()
                port.sendAndClear(session.hello())
                block(port, session)
            }
        }

        fun <T> open(usb: UsbManager, device: UsbDevice, cancelled: () -> Boolean, block: (CdcPort) -> T): T {
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            if (interfaces.count { it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2 } != 1) {
                throw LinkFailure("UNSUPPORTED")
            }
            val data = interfaces.singleOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                ?: throw LinkFailure("UNSUPPORTED")
            val input = data.bulk(UsbConstants.USB_DIR_IN)
            val output = data.bulk(UsbConstants.USB_DIR_OUT)
            val connection = usb.openDevice(device) ?: throw LinkFailure("USB_ERROR")
            try {
                if (!connection.claimInterface(data, false)) throw LinkFailure("USB_ERROR")
                try {
                    return block(CdcPort(cancelled, connection, input, output))
                } finally {
                    connection.releaseInterface(data)
                }
            } finally {
                connection.close()
            }
        }

        private fun UsbInterface.bulk(direction: Int): UsbEndpoint =
            (0 until endpointCount).map(this::getEndpoint).singleOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction && it.maxPacketSize > 0
            } ?: throw LinkFailure("UNSUPPORTED")
    }
}
