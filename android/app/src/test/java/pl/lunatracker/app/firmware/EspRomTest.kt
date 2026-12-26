package pl.lunatracker.app.firmware

import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

class EspRomTest {
    private val fake = FakePort()
    private val rom = EspRom(fake)
    private fun EspRom.identify() = identify { assertArrayEquals("84fcdbc01234".hexToByteArray(), it) }

    @Test fun boardSwapStopsBeforeWatchdogAccessOrSpiSetup() {
        fake.registers[0x3fcef14c] = 4
        assertThrows(IllegalArgumentException::class.java) { rom.identify { throw IllegalArgumentException() } }
        assertEquals(listOf(8, 20, 10, 10, 10), fake.ops)
        assertThrows(IllegalStateException::class.java) { rom.install(byteArrayOf(1)) {} }
    }

    @Test fun otgIdentifiesWithSplitEscapesIdleAndEightCoalescedSyncReplies() {
        fake.fragmentReads = true
        assertArrayEquals("84fcdbc01234".hexToByteArray(), rom.identify())
        assertEquals(listOf(8, 20, 10, 10, 10, 13, 11, 19), fake.ops)
        assertArrayEquals("07071220".hexToByteArray() + ByteArray(32) { 0x55 }, fake.requests[0].body)
        assertTrue(fake.requests[1].body.isEmpty())
        assertArrayEquals(words(0, 0), fake.requests[5].body)
        assertArrayEquals(words(0, 8388608, 65536, 4096, 256, 65535), fake.requests[6].body)
        assertArrayEquals(words(0x8000, 0xc00, 0, 0), fake.requests[7].body)
        assertTrue(fake.requests.all { it.checksum == 0 })
        rom.prepareReset()
        assertEquals(9, fake.ops.last())
        assertArrayEquals(words(0x6000812c, 0, 1, 0), fake.requests.last().body)
        assertThrows(IllegalStateException::class.java) { rom.prepareReset() }
        assertThrows(IllegalStateException::class.java) { rom.install(byteArrayOf(1)) {} }
    }

    @Test fun serialJtagOnlyDisablesRtcWatchdogAndEnablesSwdAutoFeed() {
        fake.registers[0x3fcef14c] = 0x12340004
        rom.identify()
        val writes = fake.requests.filter { it.op == 9 }.map { it.body }
        assertEquals(6, writes.size)
        assertArrayEquals(words(0x600080b0, 0x50d83aa1, -1, 0), writes[0])
        assertArrayEquals(words(0x60008098, 0, -1, 0), writes[1])
        assertArrayEquals(words(0x600080b0, 0, -1, 0), writes[2])
        assertArrayEquals(words(0x600080b8, 0x8f1d312a.toInt(), -1, 0), writes[3])
        assertArrayEquals(words(0x600080b4, 0x80000123.toInt(), -1, 0), writes[4])
        assertArrayEquals(words(0x600080b8, 0, -1, 0), writes[5])
    }

    @Test fun rejectsWrongChipUnknownFlagsKeysEncryptionHistoryAndShortSecurityInfo() {
        for (index in 0..12) {
            val port = FakePort()
            port.security[index] = if (index == 4) 3 else 1
            assertThrows(IllegalStateException::class.java) { EspRom(port).identify() }
            assertEquals(listOf(8, 20), port.ops)
        }
        fake.security = fake.security.copyOf(12)
        assertThrows(IllegalStateException::class.java) { rom.identify() }
    }

    @Test fun rejectsNonUsbConsoleAndInvalidMacBeforeSpi() {
        for (reg in listOf(0x3fcef14c, 0x60007048)) {
            val port = FakePort()
            port.registers[reg] = if (reg == 0x3fcef14c) 0 else 0xfffc
            assertThrows(IllegalStateException::class.java) { EspRom(port).identify() }
            assertFalse(13 in port.ops)
        }
    }

    @Test fun rejectsStubMalformedFramesWrongCommandAndFourByteRomFailure() {
        val invalid = listOf(
            "c001080200070712200000c0", // stub status
            "c0010804000000000000000000c0", // zero sync value
            "c0010804000707122001070000c0", // status and error before reserved bytes
            "c0010904000707122000000000c0",
            "c0000804000707122000000000c0",
            "c0010805000707122000000000c0",
            "c00108db00c0",
            "c001080400070712200000000000c0",
            "c0010804000707122000000000c0", // only one reply
            "c0010804000707", // cut off mid-frame
        )
        for (response in invalid) {
            val port = FakePort()
            port.filter = { _, _ -> response.hexToByteArray() }
            assertThrows(IllegalStateException::class.java) { EspRom(port).identify() }
            assertEquals(listOf(8), port.ops)
        }
    }

    @Test fun boundedSyncRetriesOnIdle() {
        fake.filter = { _, _ -> byteArrayOf() }
        assertThrows(IllegalStateException::class.java) { rom.identify() }
        assertEquals(listOf(8, 8, 8, 8), fake.ops)
        assertEquals(12, fake.reads)
    }

    @Test fun failedLayoutRecheckInvalidatesApproval() {
        rom.identify()
        fake.partition = "0".repeat(32)
        assertThrows(IllegalStateException::class.java) { rom.identify() }
        assertThrows(IllegalStateException::class.java) { rom.install(byteArrayOf(1)) {} }
        assertThrows(IllegalStateException::class.java) { rom.prepareReset() }
        assertFalse(2 in fake.ops)
    }

    @Test fun noWritesBeforeIdentificationOrOnUnapprovedImage() {
        assertThrows(IllegalStateException::class.java) { rom.install(byteArrayOf(1)) {} }
        assertThrows(IllegalStateException::class.java) { rom.prepareReset() }
        assertTrue(fake.ops.isEmpty())
        for (size in listOf(0, 1024, 0x330001)) {
            val port = FakePort()
            val loader = EspRom(port)
            loader.identify()
            assertThrows(IllegalArgumentException::class.java) { loader.install(ByteArray(size)) {} }
            assertEquals(19, port.ops.last())
            assertFalse(2 in port.ops)
        }
    }

    @Test fun uncompressedApp0PadsOnlyLastBlockChecksumsDataAndVerifiesOriginalLength() {
        rom.identify()
        val image = ByteArray(1027) { it.toByte() }
        image[0] = 0x2f // force an escaped checksum (0xef xor 0x2f = 0xc0)
        val percentages = mutableListOf<Int>()
        writeSynthetic(image) { percentages.add(it) }
        assertEquals(listOf(2, 3, 3, 19), fake.ops.takeLast(4))
        val (begin, first, last, md5) = fake.requests.takeLast(4)
        assertArrayEquals(words(1027, 2, 1024, 0x10000, 0), begin.body)
        assertArrayEquals(words(1024, 0, 0, 0) + image.copyOf(1024), first.body)
        assertEquals(0xc0, first.checksum)
        assertArrayEquals(words(1024, 1, 0, 0) + byteArrayOf(0, 1, 2) + ByteArray(1021) { -1 }, last.body)
        assertEquals(0xef xor 1 xor 2 xor 255, last.checksum)
        assertArrayEquals(words(0x10000, 1027, 0, 0), md5.body)
        assertEquals(listOf(0, 49, 99, 100), percentages)
        assertFalse(4 in fake.ops)
    }

    @Test fun writeTimeoutIsNotRetriedAndNeverReportsCompletion() {
        rom.identify()
        fake.filter = { op, frame -> if (op == 3) byteArrayOf() else frame }
        val progress = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) { writeSynthetic(ByteArray(1025)) { progress.add(it) } }
        assertEquals(listOf(2, 3), fake.ops.takeLast(2))
        assertEquals(listOf(0), progress)
    }

    @Test fun badReadbackFailsWithoutResetOrCompletion() {
        rom.identify()
        fake.corrupt = true
        val progress = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) { writeSynthetic(ByteArray(1024)) { progress.add(it) } }
        assertEquals(listOf(2, 3, 19), fake.ops.takeLast(3))
        assertFalse(100 in progress)
    }

    // No injectable approval bypass in the APK. Exercise just the private transfer with tiny fixtures.
    private fun writeSynthetic(image: ByteArray, progress: (Int) -> Unit) {
        val transfer = EspRom::class.java.getDeclaredMethod("writeApp0", ByteArray::class.java, Function1::class.java)
        transfer.isAccessible = true
        try {
            transfer.invoke(rom, image, progress)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    @Test fun publicInstallWithOptionalPinnedRelease() {
        // Offline: supply the exact approved binary, never download from a unit test.
        val path = System.getenv("LUNA_TEST_FIRMWARE")
        assumeNotNull(path)
        val image = File(path!!).readBytes()
        val original = image.copyOf()
        rom.identify()
        val percentages = mutableListOf<Int>()
        rom.install(image) {
            if (it == 0) image.fill(0)
            percentages.add(it)
        }
        assertArrayEquals(original, fake.written.toByteArray().copyOf(original.size))
        assertEquals((0..100).toList(), percentages)
        rom.prepareReset()
        assertEquals(listOf(19, 9), fake.ops.takeLast(2))
        assertFalse(4 in fake.ops)
    }

    private data class Request(val op: Int, val checksum: Int, val body: ByteArray)

    private inner class FakePort : RomPort {
        val requests = mutableListOf<Request>()
        val ops get() = requests.map { it.op }
        var security = words(0, 0, 0x0c000000, 9, 0)
        val registers = mutableMapOf(
            0x3fcef14c to 3, 0x60007044 to 0xdbc01234.toInt(), 0x60007048 to 0x789084fc,
            0x600080b4 to 0x123,
        )
        var partition = PARTITION_MD5
        val written = ByteArrayOutputStream()
        var corrupt = false
        var fragmentReads = false
        var filter: (Int, ByteArray) -> ByteArray = { _, bytes -> bytes }
        private val chunks = ArrayDeque<ByteArray?>()
        var reads = 0

        override fun read(): ByteArray? {
            reads++
            return chunks.removeFirstOrNull()
        }

        override fun write(request: ByteArray) {
            assertTrue(chunks.isEmpty())
            val raw = request.toString(Charsets.ISO_8859_1)
            assertTrue(raw.startsWith("\u00c0") && raw.endsWith("\u00c0"))
            val packet = raw.substring(1, raw.lastIndex)
            assertFalse('\u00c0' in packet)
            val buffer = ByteBuffer.wrap(packet.replace("\u00db\u00dc", "\u00c0")
                .replace("\u00db\u00dd", "\u00db").toByteArray(Charsets.ISO_8859_1)).order(LITTLE_ENDIAN)
            assertEquals(0, buffer.get().toInt())
            val op = buffer.get().toInt()
            val length = buffer.short.toInt()
            val checksum = buffer.int
            assertEquals(length, buffer.remaining())
            val body = ByteArray(length).also { buffer.get(it) }
            requests.add(Request(op, checksum, body))
            val args = ByteBuffer.wrap(body).order(LITTLE_ENDIAN)
            var value = 0
            var data = byteArrayOf()
            when (op) {
                8 -> value = 0x20120707
                20 -> data = security
                10 -> value = registers.getValue(args.int)
                9, 13, 11, 2 -> Unit
                3 -> written.write(body, 16, 1024)
                19 -> data = when (args.int) {
                    0x8000 -> partition.toByteArray()
                    0x10000 -> {
                        val bytes = written.toByteArray().copyOf(args.int)
                        if (corrupt) bytes[0]++
                        MessageDigest.getInstance("MD5").digest(bytes).toHexString().toByteArray()
                    }
                    else -> throw AssertionError("Unexpected MD5 range")
                }
                else -> throw AssertionError("Unexpected ROM command $op")
            }
            val reply = byteArrayOf(1, op.toByte(), (data.size + 4).toByte(), 0) + words(value) + data + words(0)
            val encoded = reply.toString(Charsets.ISO_8859_1).replace("\u00db", "\u00db\u00dd").replace("\u00c0", "\u00db\u00dc")
            val frame = "\u00c0$encoded\u00c0"
            val stream = if (op == 8) "ESP-ROM\r\n" + frame.repeat(8) else frame
            val response = filter(op, stream.toByteArray(Charsets.ISO_8859_1))
            if (fragmentReads && op != 8) {
                for (b in response) chunks.add(byteArrayOf(b))
                chunks.add(2, null)
            } else if (response.isNotEmpty()) chunks.add(response)
        }
    }

    private fun words(vararg ints: Int): ByteArray = ByteBuffer.allocate(4 * ints.size).order(LITTLE_ENDIAN)
        .apply { ints.forEach { putInt(it) } }.array()
}
