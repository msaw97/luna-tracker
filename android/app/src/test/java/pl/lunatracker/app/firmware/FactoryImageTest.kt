package pl.lunatracker.app.firmware

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

// Independently construct firmware/tests/test_factory_package.py's synthetic wire vector.
private const val PIN = "bcb144187f3ba31b6ad24a49c625856e7c718aec5c6362b27b228316c526b0aa"
private val point = ("04" + "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
    "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
    .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

private fun pin(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it) }

private fun ByteArray.seal() {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(this, 0, size - 32)
    digest.digest().copyInto(this, size - 32)
}

private fun image(boot: Boolean, edit: ByteArray.() -> Unit = {}): ByteArray {
    val fields = ByteBuffer.allocate(if (boot) 224 else 496).order(ByteOrder.LITTLE_ENDIAN)
    val bytes = fields.array()
    fields.putInt(0x3f0203e9).putInt(if (boot) 0x403c8704 else 0x40374004)
    fields.put(12, 9).put(23, 1)
    if (boot) {
        fields.putInt(24, 0x3fce2820).putInt(28, 96).putInt(32, 0x50).putInt(36, 1)
        fields.putInt(128, 0x403c8700).putInt(132, 24).putInt(160, 0x403cb700).putInt(164, 16)
    } else {
        fields.putInt(24, 0x3c000020).putInt(28, 352).putInt(32, 0xabcd5432.toInt())
        "ll1-42".toByteArray().copyInto(bytes, 48)
        "luna-link".toByteArray().copyInto(bytes, 80)
        point.copyInto(bytes, 288)
        fields.putInt(384, 0x40374000).putInt(388, 32).putInt(424, 0x420001b0).putInt(428, 16)
    }
    "v5.5.2".toByteArray().copyInto(bytes, if (boot) 40 else 144)
    bytes.edit()
    var checksum = 0xef
    // Only the first segment has nonzero data in this fixture.
    for (i in 32 until (if (boot) 128 else 384)) checksum = checksum xor bytes[i].toInt()
    bytes[bytes.size - 33] = checksum.toByte()
    bytes.seal()
    return bytes
}

private fun table(): ByteArray {
    val fields = ByteBuffer.allocate(0xc00).order(ByteOrder.LITTLE_ENDIAN)
    fun entry(name: String, kind: Int, subtype: Int, offset: Int, size: Int) {
        fields.putShort(0x50aa).put(kind.toByte()).put(subtype.toByte()).putInt(offset).putInt(size)
        fields.put(name.toByteArray().copyOf(16)).putInt(0)
    }
    entry("nvs", 1, 2, 0x9000, 0x5000)
    entry("otadata", 1, 0, 0xe000, 0x2000)
    entry("app0", 0, 16, 0x10000, 0x300000)
    entry("app1", 0, 17, 0x310000, 0x300000)
    entry("llstate", 1, 2, 0x610000, 0x80000)
    entry("storage", 1, 6, 0x690000, 0x160000)
    val checksum = MessageDigest.getInstance("MD5").digest(fields.array().copyOf(192))
    fields.array().fill(-1, 192)
    fields.putShort(0xebeb.toShort())
    checksum.copyInto(fields.array(), 208)
    return fields.array()
}

internal fun factoryBytes(boot: ByteArray = image(true), app: ByteArray = image(false)): ByteArray {
    val header = ByteBuffer.allocate(24).put("LUNAFAC1".toByteArray())
        .putInt(42).putInt(boot.size).putInt(app.size).putInt(288)
    return header.array() + boot + table() + ByteArray(0x2000) { -1 } + app
}

class FactoryImageTest {
    @Test fun acceptsPythonVectorFragmentedAndKeepsSnapshot() {
        val bytes = factoryBytes()
        assertEquals(PIN, pin(bytes))
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        val result = FactoryImage.read(input, PIN.uppercase())
        bytes.fill(0)
        assertEquals(42, result.build)
        assertArrayEquals(image(true), result.bootloader)
        assertArrayEquals(table(), result.partitions)
        assertArrayEquals(ByteArray(8192) { -1 }, result.otadata)
        assertArrayEquals(image(false), result.app)
    }

    @Test fun acceptsRelocatedIdf552DescriptorButRejectsWrongPagesAndOtherReleases() {
        fun relocated(address: Int) = factoryBytes(app = image(false) {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(24, address)
        })
        for (address in listOf(0x3c030020, 0x3c090020)) {
            val bytes = relocated(address)
            assertEquals(42, FactoryImage.read(bytes.inputStream(), pin(bytes)).build)
        }
        for (address in listOf(0x3bff0020, 0x3c030024, 0x3e000020)) invalid(relocated(address))
        invalid(factoryBytes(boot = image(true) { this[45]++ }, app = image(false) { this[149]++ }))
    }

    @Test fun requiresExactIndependentFullPinEvenForValidSubstitutes() {
        val bytes = factoryBytes()
        for (bad in listOf("", PIN.drop(1), "$PIN ", " $PIN", "${PIN.dropLast(1)}g", "0".repeat(64))) {
            invalid(bytes, bad)
        }
        val changed = factoryBytes(boot = image(true) { this[73]++ })
        invalid(changed, PIN)
        FactoryImage.read(changed.inputStream(), pin(changed))
    }

    @Test fun rejectsBadHeaderSizesTrailingBytesAndTruncation() {
        val bytes = factoryBytes()
        for (n in listOf(0, 23, 24, 300, bytes.size - 1)) {
            assertThrows(EOFException::class.java) { FactoryImage.read(bytes.inputStream(0, n), PIN) }
        }
        invalid(bytes + 0.toByte())
        for (i in listOf(0, 12, 16, 20)) {
            for (bad in listOf(0, -1, Int.MAX_VALUE)) {
                invalid(bytes.copyOf(24).apply { ByteBuffer.wrap(this).putInt(i, bad) })
            }
        }
        for (bad in listOf(0, -1, 4, Int.MAX_VALUE)) {
            invalid(bytes.clone().apply { ByteBuffer.wrap(this).putInt(8, bad) })
        }
        invalid(bytes.clone().apply { ByteBuffer.wrap(this).putInt(20, 350) })
    }

    @Test fun rejectsMalformedComponentsEvenWithRecomputedPin() {
        // Both ends of the table and erased otadata, and stale ESP digests.
        for (i in listOf(247, 248, 3319, 3320, 11511, 11512)) {
            invalid(factoryBytes().apply { this[i]++ })
        }
        for (i in listOf(0, 1, 2, 3, 5, 12, 13, 23, 27, 31, 32, 40, 163)) {
            invalid(factoryBytes(boot = image(true) { this[i] = (this[i].toInt() xor 128).toByte() }))
        }
        for (i in listOf(12, 13, 23, 24, 28, 35, 48, 54, 80, 89, 144, 288, 352)) {
            invalid(factoryBytes(app = image(false) { this[i]++ }))
        }
        for (i in listOf(33, 34)) {
            invalid(factoryBytes(app = image(false).apply { this[size - i]++; seal() }))
        }
    }

    private fun invalid(bytes: ByteArray, expected: String = pin(bytes)) {
        assertThrows(IllegalArgumentException::class.java) { FactoryImage.read(bytes.inputStream(), expected) }
    }
}
