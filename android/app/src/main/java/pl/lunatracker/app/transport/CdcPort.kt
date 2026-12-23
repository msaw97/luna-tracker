package pl.lunatracker.app.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** XIAO native USB CDC ACM. No endpoint guessing, vendor-specific drivers or reset pulse. */
internal class CdcPort private constructor(
    private val connection: UsbDeviceConnection,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
) {
    // A whole USB packet must be readable even if no subsequent short packet follows.
    private val buffer = ByteArray(input.maxPacketSize)
    private var immediateFailures = 0

    fun write(request: ByteArray) {
        writeFully(request.size) { offset, remaining ->
            connection.bulkTransfer(output, request, offset, remaining, CONTROL_TIMEOUT_MS)
        }
    }

    fun read(): ByteArray? {
        val start = SystemClock.elapsedRealtime()
        val count = connection.bulkTransfer(input, buffer, buffer.size, READ_TIMEOUT_MS)
        // Android commonly returns -1 both for idle timeouts and for a failed endpoint.
        // Don't mistake a quiet radio for removal; also don't spin on a broken descriptor.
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
        private const val CONTROL_TIMEOUT_MS = 1500
        private const val CLASS_INTERFACE_OUT = 0x21
        private const val SET_LINE_CODING = 0x20
        private const val SET_CONTROL_LINE_STATE = 0x22
        private const val DTR_RTS = 0x03

        fun use(attempt: Attempt, block: (CdcPort) -> Unit) {
            val device = attempt.requireDevice()
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            val control = interfaces.singleOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2
            } ?: throw LinkFailure("UNSUPPORTED")
            val data = interfaces.singleOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                ?: throw LinkFailure("UNSUPPORTED")
            val input = data.bulk(UsbConstants.USB_DIR_IN)
            val output = data.bulk(UsbConstants.USB_DIR_OUT)
            if (attempt.cancelled) return
            val connection = attempt.usb.openDevice(device) ?: throw LinkFailure("USB_ERROR")
            try {
                connection.claim(control) {
                    connection.claim(data) {
                        if (!attempt.cancelled) {
                            connection.configure(control.id)
                            block(CdcPort(connection, input, output))
                        }
                    }
                }
            } finally {
                connection.close()
            }
        }

        private fun UsbInterface.bulk(direction: Int): UsbEndpoint =
            (0 until endpointCount).map(this::getEndpoint).singleOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction && it.maxPacketSize > 0
            } ?: throw LinkFailure("UNSUPPORTED")

        private fun UsbDeviceConnection.claim(intf: UsbInterface, block: () -> Unit) {
            if (!claimInterface(intf, true)) throw LinkFailure("USB_ERROR")
            try {
                block()
            } finally {
                releaseInterface(intf)
            }
        }

        private fun UsbDeviceConnection.configure(controlId: Int) {
            val coding = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(115200).put(0).put(0).put(8).array() // one stop bit, no parity, 8 data bits
            val written = controlTransfer(
                CLASS_INTERFACE_OUT, SET_LINE_CODING, 0, controlId, coding, coding.size, CONTROL_TIMEOUT_MS,
            )
            if (written != coding.size) throw LinkFailure("USB_ERROR")
            val result = controlTransfer(
                CLASS_INTERFACE_OUT, SET_CONTROL_LINE_STATE, DTR_RTS, controlId, null, 0, CONTROL_TIMEOUT_MS,
            )
            if (result != 0) throw LinkFailure("USB_ERROR")
        }
    }
}
