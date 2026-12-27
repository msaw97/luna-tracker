package pl.lunatracker.app.firmware

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

private const val HEADER_SIZE = 112
private const val MAX_APP_SIZE = 3 * 1024 * 1024

/** Keep the exact validated snapshot, never reopen the document at upload time. */
internal class FirmwarePackage private constructor(val build: Int, private val bytes: ByteArray) {
    fun writeTo(output: OutputStream) = output.write(bytes)

    companion object {
        fun read(stream: InputStream): FirmwarePackage {
            val input = DataInputStream(stream)
            val header = ByteArray(HEADER_SIZE)
            input.readFully(header)
            require(String(header, 0, 8, Charsets.US_ASCII) == "LUNAOTA1")
            val fields = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            val build = fields.getInt(8)
            val size = fields.getInt(12)
            require(build > 0 && size in 288..MAX_APP_SIZE)

            val bytes = header.copyOf(HEADER_SIZE + size)
            input.readFully(bytes, HEADER_SIZE, size)
            require(input.read() == -1)

            val app = ByteBuffer.wrap(bytes, HEADER_SIZE, size).slice().order(ByteOrder.LITTLE_ENDIAN)
            require(app.get(0) == 0xe9.toByte() && app.getShort(12).toInt() == 9) // ESP32-S3
            require(app.getInt(32) == 0xabcd5432.toInt())
            fun matches(offset: Int, value: String) =
                String(bytes, HEADER_SIZE + offset, value.length + 1, Charsets.US_ASCII) == "$value\u0000"
            require(matches(48, "ll1-$build") && matches(80, "luna-link"))

            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(bytes, HEADER_SIZE, size)
            require(digest.digest().contentEquals(header.copyOfRange(16, 48)))
            // Bytes 48..111 are the signature. The board decides trust using its installed owner key.
            return FirmwarePackage(build, bytes)
        }
    }
}
