package pl.lunatracker.app.firmware

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

private fun ByteArray.updateDigest() {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(this, 112, size - 112)
    digest.digest().copyInto(this, 16)
}

// Synthetic binary with distinct signature bytes; no key or real firmware is needed.
internal fun packageBytes(build: Int = 42, size: Int = 288): ByteArray {
    val bytes = ByteArray(112 + size)
    ByteBuffer.wrap(bytes).put("LUNAOTA1".toByteArray()).putInt(build).putInt(size)
    for (i in 48..111) bytes[i] = i.toByte()
    bytes[112] = 0xe9.toByte()
    bytes[112 + 12] = 9
    byteArrayOf(0x32, 0x54, 0xcd.toByte(), 0xab.toByte()).copyInto(bytes, 112 + 32)
    "ll1-$build".toByteArray().copyInto(bytes, 112 + 48)
    "luna-link".toByteArray().copyInto(bytes, 112 + 80)
    bytes.updateDigest()
    return bytes
}

class FirmwarePackageTest {
    @Test fun acceptsInclusiveLimitsAndRetainsOnlyTheValidatedSnapshot() {
        for ((build, size) in listOf(1 to 288, Int.MAX_VALUE to 3_145_728)) {
            val bytes = packageBytes(build, size)
            val selected = FirmwarePackage.read(bytes.inputStream())
            assertEquals(build, selected.build)
            bytes.fill(0)
            val output = ByteArrayOutputStream()
            selected.writeTo(output)
            assertArrayEquals(packageBytes(build, size), output.toByteArray())
        }
    }

    @Test fun readsFragmentedStreamsAndLeavesSignatureVerificationToTheDevice() {
        val bytes = packageBytes().apply { fill(0, 48, 112) }
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        val output = ByteArrayOutputStream()
        FirmwarePackage.read(input).writeTo(output)
        assertArrayEquals(bytes, output.toByteArray())
    }

    @Test fun rejectsBadMagicUnsignedBuildAndSizesBeforeReadingAnyPayload() {
        val header = packageBytes().copyOf(112)
        val fields = ByteBuffer.wrap(header)
        for (invalid in listOf(0, -1, Int.MIN_VALUE)) {
            fields.putInt(8, invalid)
            assertInvalid(header)
        }
        fields.putInt(8, 42)
        for (invalid in listOf(0, 287, 3_145_729, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            fields.putInt(12, invalid)
            assertInvalid(header)
        }
        fields.putInt(12, 288)
        header[7] = '2'.code.toByte()
        assertInvalid(header)
    }

    @Test fun rejectsTruncationTrailingDataCorruptionAndMismatchedDigest() {
        val bytes = packageBytes()
        for (length in listOf(0, 47, 111, 112, bytes.size - 1)) {
            assertThrows(EOFException::class.java) { FirmwarePackage.read(bytes.inputStream(0, length)) }
        }
        assertInvalid(bytes + 0.toByte())
        assertInvalid(bytes.clone().apply { this[lastIndex] = 1 })
        assertInvalid(bytes.clone().apply { this[16] = this[16].inc() })
        assertInvalid(bytes.clone().apply { this[47] = this[47].inc() })
    }

    @Test fun rejectsNonS3OrForeignAppEvenWithMatchingDigest() {
        // Both chip-id bytes, descriptor magic, version/project and their exact NUL terminators.
        for (offset in listOf(0, 12, 13, 32, 35, 48, 53, 54, 80, 88, 89)) {
            val bytes = packageBytes()
            bytes[112 + offset]++
            bytes.updateDigest()
            assertInvalid(bytes)
        }
        val bytes = packageBytes()
        ByteBuffer.wrap(bytes).putInt(8, 4) // A prefix of ll1-42 is not the version ll1-4.
        assertInvalid(bytes)
    }

    private fun assertInvalid(bytes: ByteArray) {
        assertThrows(IllegalArgumentException::class.java) { FirmwarePackage.read(bytes.inputStream()) }
    }
}
