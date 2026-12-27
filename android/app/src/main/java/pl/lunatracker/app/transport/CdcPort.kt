package pl.lunatracker.app.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import pl.lunatracker.app.protocol.LunaLinkSession

/** Native USB Serial/JTAG: claim only CDC data, never change line coding, DTR or RTS. */
internal class CdcPort private constructor(
    private val attempt: Attempt,
    private val connection: UsbDeviceConnection,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) {
    private val buffer = ByteArray(input.maxPacketSize)
    private var immediateFailures = 0

    fun write(bytes: ByteArray) {
        try {
            writeFully(bytes.size) { offset, remaining ->
                if (attempt.cancelled) throw LinkFailure("STOPPED")
                connection.bulkTransfer(output, bytes, offset, remaining, WRITE_TIMEOUT_MS)
            }
        } finally {
            bytes.fill(0)
        }
    }

    fun read(): ByteArray? {
        val start = SystemClock.elapsedRealtime()
        val count = connection.bulkTransfer(input, buffer, buffer.size, READ_TIMEOUT_MS)
        // Android commonly returns -1 both for idle timeouts and for a failed endpoint.
        if (count <= 0 && SystemClock.elapsedRealtime() - start < READ_TIMEOUT_MS / 2) {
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
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            if (interfaces.count { it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2 } != 1) {
                throw LinkFailure("UNSUPPORTED")
            }
            val data = interfaces.singleOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                ?: throw LinkFailure("UNSUPPORTED")
            val input = data.bulk(UsbConstants.USB_DIR_IN)
            val output = data.bulk(UsbConstants.USB_DIR_OUT)
            if (attempt.cancelled) return
            val connection = attempt.usb.openDevice(device) ?: throw LinkFailure("USB_ERROR")
            try {
                if (!connection.claimInterface(data, false)) throw LinkFailure("USB_ERROR")
                try {
                    val session = LunaLinkSession()
                    val port = CdcPort(attempt, connection, input, output)
                    port.write(session.hello())
                    block(port, session)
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
