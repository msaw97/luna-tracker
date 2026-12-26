package pl.lunatracker.app.transport

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import pl.lunatracker.app.firmware.RomPort

/** XIAO native USB CDC ACM. Only the explicit firmware flow requests a reset. */
internal class CdcPort private constructor(
    private val connection: UsbDeviceConnection,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint,
    private val controlId: Int,
) : RomPort {
    // A whole USB packet must be readable even if no subsequent short packet follows.
    private val buffer = ByteArray(input.maxPacketSize)
    private var immediateFailures = 0

    override fun write(request: ByteArray) {
        writeFully(request.size) { offset, remaining ->
            connection.bulkTransfer(output, request, offset, remaining, CONTROL_TIMEOUT_MS)
        }
    }

    override fun read(): ByteArray? {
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

    private fun baud(rate: Int): Int {
        val coding = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(rate).put(0).put(0).put(8).array()
        return connection.controlTransfer(CLASS_INTERFACE_OUT, SET_LINE_CODING, 0, controlId,
            coding, coding.size, CONTROL_TIMEOUT_MS)
    }

    private fun lines(mask: Int) = connection.controlTransfer(
        CLASS_INTERFACE_OUT, SET_CONTROL_LINE_STATE, mask, controlId, null, 0, CONTROL_TIMEOUT_MS,
    )

    // USB can disconnect during these transfers. Only a fresh enumeration proves a transition.
    fun enterLoader() {
        baud(1200)
        lines(0)
    }

    fun restart() {
        lines(0)
        lines(2) // RTS only, leave DTR deasserted
        Thread.sleep(200)
        lines(0)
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
            if (!attempt.cancelled) use(attempt.usb, device) { if (!attempt.cancelled) block(it) }
        }

        fun <T> use(usb: UsbManager, device: UsbDevice, rom: Boolean = false, block: (CdcPort) -> T): T {
            val interfaces = (0 until device.interfaceCount).map(device::getInterface)
            val control = interfaces.singleOrNull {
                it.interfaceClass == UsbConstants.USB_CLASS_COMM && it.interfaceSubclass == 2
            } ?: throw LinkFailure("UNSUPPORTED")
            val data = interfaces.singleOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
                ?: throw LinkFailure("UNSUPPORTED")
            val input = data.bulk(UsbConstants.USB_DIR_IN)
            val output = data.bulk(UsbConstants.USB_DIR_OUT)
            val connection = usb.openDevice(device) ?: throw LinkFailure("USB_ERROR")
            try {
                return connection.claim(control) {
                    connection.claim(data) {
                        val port = CdcPort(connection, input, output, control.id)
                        if (port.baud(115200) != 7 || port.lines(if (rom) 0 else DTR_RTS) != 0) {
                            throw LinkFailure("USB_ERROR")
                        }
                        block(port)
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

        private fun <T> UsbDeviceConnection.claim(intf: UsbInterface, block: () -> T): T {
            if (!claimInterface(intf, true)) throw LinkFailure("USB_ERROR")
            try {
                return block()
            } finally {
                releaseInterface(intf)
            }
        }
    }
}
