package pl.lunatracker.app.firmware

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EspRomTest {
    private val fake = FakePort()
    private val rom = EspRom(fake)
    private fun preflight() = EspRom(FakePort()).probe()

    @Test fun probeUsesOnlyDiscoveryAndVolatileRdidAndReturnsOpaqueIdentity() {
        fake.fragmentReads = true
        fake.registers[0x3fcef14c] = 0x12340004
        val board = rom.probe()
        assertEquals("RomBoard", board.toString())
        assertEquals(preflight(), board)
        assertArrayEquals("07071220".hexToByteArray() + ByteArray(32) { 0x55 }, fake.requests[0].body)
        assertTrue(fake.requests[1].body.isEmpty())
        assertTrue(fake.ops.all { it in listOf(8, 20, 10, 13, 9) })
        assertArrayEquals(words(0, 0), fake.requests.single { it.op == 13 }.body)
        assertTrue(fake.requests.all { it.checksum == 0 })
        assertEquals(listOf(0x60002028, 0x60002018, 0x60002020, 0x60002058, 0x60002000,
            0x60002018, 0x60002020, 0x60002028), fake.writes.map { it.word(0) })
        assertEquals(0x1234, fake.registers[0x60002018])
        assertEquals(0x5678, fake.registers[0x60002020])
        assertEquals(31, fake.registers[0x60002028])
        fake.registers[0x60007048] = 0x001184fc // upper bits aren't part of the MAC
        assertEquals(board, rom.probe())
        fake.registers[0x60007044] = 42
        assertNotEquals(board, rom.probe())
    }

    @Test fun swapBetweenConnectionsStopsBeforeAnyRegisterWritesOrSpiSetup() {
        val expected = preflight()
        for ((addr, value) in listOf(0x60007044 to 1, 0x60007048 to 0x84fd)) {
            val port = FakePort()
            port.registers[0x3fcef14c] = 4
            port.registers[addr] = value
            val loader = EspRom(port)
            assertThrows(IllegalStateException::class.java) { loader.install(expected, factory()) {} }
            assertTrue(port.ops.all { it == 8 || it == 20 || it == 10 })
            val requests = port.requests.size
            assertThrows(IllegalStateException::class.java) { loader.install(expected, factory()) {} }
            assertEquals(requests, port.requests.size)
        }
    }

    @Test fun securityInfoRejectsWrongChipFlagsKeysEncryptionHistoryAndWrongLength() {
        val stock = fake.security
        val bad = (0..15).map { i -> stock.copyOf().apply { this[i] = if (i == 4) 3 else 1 } } +
            listOf(stock.copyOf(12), stock.copyOf(21), stock.copyOf().apply { this[0] = 4 })
        for (info in bad) {
            val port = FakePort()
            port.security = info
            assertThrows(IllegalStateException::class.java) { EspRom(port).probe() }
            assertEquals(listOf(8, 20), port.ops)
        }
        val expected = preflight()
        fake.security[4] = 1
        assertThrows(IllegalStateException::class.java) { rom.install(expected, factory()) {} }
        assertEquals(listOf(8, 20), fake.ops)
    }

    @Test fun rejectsContradictoryEfusesNonNativeUsbAndInvalidIdentity() {
        val expected = preflight()
        for ((address, value) in listOf(
            0x60007030 to 1, 0x60007030 to (1 shl 20),
            0x60007034 to (1 shl 18), 0x60007034 to (3 shl 18), 0x60007034 to (4 shl 24),
            0x60007038 to (1 shl 20), 0x60007038 to 9, 0x6000703c to (1 shl 5),
            0x6000703c to (1 shl 9), 0x6000703c to (1 shl 14), 0x60007050 to (2 shl 27),
            0x3fcef14c to 0, 0x60007048 to 0xfffc,
        )) {
            val port = FakePort()
            port.registers[address] = value
            assertThrows(IllegalStateException::class.java) { EspRom(port).install(expected, factory()) {} }
            assertFalse(13 in port.ops || 9 in port.ops || 2 in port.ops)
        }
        fake.registers[0x60007044] = 0
        fake.registers[0x60007048] = 0
        assertThrows(IllegalStateException::class.java) { rom.probe() }
        assertFalse(13 in fake.ops)
    }

    @Test fun incompatibleImageCannotPassReadOnlyProbeForWriteConfirmation() {
        assertThrows(IllegalStateException::class.java) { rom.probe(factory(appChip = 3..99)) }
        assertTrue(fake.ops.all { it == 8 || it == 20 || it == 10 })
        assertEquals(preflight(), EspRom(FakePort()).probe(factory()))
    }

    @Test fun installationChecksEachImageAgainstLiveRevisionsBeforeSpiOrErase() {
        // S3 v0.2 with eFuse block v1.2. Change one requirement at a time.
        for (image in listOf(
            factory(bootChip = 3..99), factory(bootChip = 0..1),
            factory(appChip = 3..99), factory(appChip = 0..1),
            factory(appBlock = 103..199), factory(appBlock = 0..101),
            factory(appChip = 0xffff..0xffff), // unlike eFuse limits, full chip minimum is mandatory
            factory(bootChip = 0..0, legacyMajor = 1), factory(appChip = 0..0xffff, legacyMajor = 1),
        )) expectCompatibility(false, image)
        expectCompatibility(true, factory(bootChip = 2..2, appChip = 2..2, appBlock = 102..102))
    }

    @Test fun s3SplitWaferMinorAndEco0RepurposedBits() {
        // Future v3.13 (high bit + 5), block v3.6. Exercise both bytes of each LE limit.
        val exact = factory(bootChip = 313..313, appChip = 313..313, appBlock = 306..306)
        expectCompatibility(true, exact, sys3 = 0x0e140000, sys5 = 0x03800000, blockWord = 0x405a0003)
        // Block v1.1 + minor low bits 0 means v0.0, NOT v3.8.
        expectCompatibility(true, sys3 = 0x01000000, sys5 = 0x03800000)
        expectCompatibility(false, factory(appChip = 1..99), sys3 = 0x01000000, sys5 = 0x03800000)
        expectCompatibility(false, sys3 = 0x01040000, sys5 = 0x03800000) // low bits nonzero
        expectCompatibility(false, sys3 = 0x02000000, sys5 = 0x03800000) // block v1.2
    }

    @Test fun independentVersionFlagsWaiveOnlyTheirRespectiveUpperLimits() {
        // Default IDF 5.5.2 maxima are v0.99 for silicon and v1.99 for eFuse blocks.
        expectCompatibility(false, sys5 = 1 shl 24, flags = 2)
        expectCompatibility(false, blockWord = 2, flags = 1)
        expectCompatibility(true, sys5 = 1 shl 24, flags = 1)
        expectCompatibility(true, blockWord = 2, flags = 2)
        expectCompatibility(false, factory(bootChip = 3..99), flags = 3)
        expectCompatibility(false, factory(appBlock = 103..199), flags = 3)
        val unset = factory(bootChip = 0..0, appChip = 0..0xffff, appBlock = 0xffff..0)
        expectCompatibility(true, unset, sys5 = 1 shl 24, blockWord = 2)
    }

    private fun expectCompatibility(
        compatible: Boolean, image: FactoryImage = factory(), sys3: Int = 0x02080000,
        sys5: Int = 0, blockWord: Int = 1, flags: Int = 0,
    ) {
        val port = FakePort()
        port.registers[0x60007050] = sys3
        port.registers[0x60007058] = sys5
        port.registers[0x6000706c] = blockWord
        port.registers[0x60007040] = flags
        val expected = preflight() // separate connection, same MAC
        val progress = mutableListOf<Int>()
        fun install() = EspRom(port).install(expected, image) { progress.add(it) }
        // Stop positive cases at SPI_SET_PARAMS; the full transfer is exercised separately.
        port.filter = { op, frame -> if (op == 11) throw IOException() else frame }
        if (compatible) {
            assertThrows(IOException::class.java) { install() }
            assertEquals(11, port.ops.last())
        } else {
            assertThrows(IllegalStateException::class.java) { install() }
            assertTrue(port.ops.all { it == 8 || it == 20 || it == 10 })
        }
        assertEquals(listOf(0), progress)
    }

    @Test fun noAssumedFlashSizeOnEitherConnectionOrStuckSpi() {
        val expected = preflight()
        for (id in listOf(0, -1, 0x1640ef, 0x1840ef, 0x174000, 0x1740ff, 0x1700ef, 0x17ffef)) {
            val port = FakePort()
            port.flashId = id
            assertThrows(IllegalStateException::class.java) { EspRom(port).probe() }
            assertThrows(IllegalStateException::class.java) { EspRom(port).install(expected, factory()) {} }
            assertFalse(11 in port.ops || 2 in port.ops || 3 in port.ops)
        }
        fake.busyReads = 99
        assertThrows(IllegalStateException::class.java) { rom.install(expected, factory()) {} }
        assertEquals(10, fake.requests.count { it.op == 10 && it.word(0) == 0x60002000 })
        assertFalse(2 in fake.ops)
    }

    @Test fun rejectsStubMalformedFramesWrongCommandAndFourByteRomFailure() {
        val invalid = listOf(
            "c001080200070712200000c0".repeat(8), // stub status
            "c0010804000000000000000000c0".repeat(8), // stub sync value
            "c0010804000707122001070000c0", // status and error before reserved bytes
            "c0010904000707122000000000c0",
            "c0000804000707122000000000c0",
            "c0010805000707122000000000c0",
            "c00108db00c0",
            "c001080400070712200000000000c0",
            "c0010804000707122000000000c0", // only one reply
            "c0010804000707122000000000c0".repeat(8) + "00", // unsolicited data
            "c0010804000707", // cut off mid-frame
        )
        for (response in invalid) {
            val port = FakePort()
            port.filter = { _, _ -> response.hexToByteArray() }
            assertThrows(IllegalStateException::class.java) { EspRom(port).probe() }
            assertEquals(listOf(8), port.ops)
        }
    }

    @Test fun boundedSyncRetriesOnIdle() {
        fake.filter = { _, _ -> byteArrayOf() }
        assertThrows(IllegalStateException::class.java) { rom.probe() }
        assertEquals(listOf(8, 8, 8, 8), fake.ops)
        assertEquals(12, fake.reads)
    }

    @Test fun invalidPartsFailBeforeOpeningATransfer() {
        val expected = preflight()
        val f = factory()
        for (bad in listOf(
            FactoryImage(f.bootloader.copyOf(0x8001), f.partitions, f.otadata, f.app, 1),
            FactoryImage(f.bootloader, ByteArray(0x1001), f.otadata, f.app, 1),
            FactoryImage(f.bootloader, f.partitions, ByteArray(0x2000), f.app, 1),
            FactoryImage(f.bootloader, f.partitions, f.otadata, ByteArray(0), 1),
            FactoryImage(f.bootloader, f.partitions, f.otadata, f.app.copyOf(0x300001), 1),
            factory().apply { app[12] = 0 }, factory().apply { bootloader[3] = 0x20 },
        )) {
            assertThrows(IllegalArgumentException::class.java) { EspRom(fake).install(expected, bad) {} }
            assertTrue(fake.requests.isEmpty())
        }
    }

    @Test fun freshConnectionErasesAndVerifiesAllFlashThenProgramsAndChecksFourSnapshotsBootLast() {
        fake.registers[0x3fcef14c] = 4
        val expected = preflight()
        val image = factory()
        val progress = mutableListOf<Int>()
        rom.install(expected, image) {
            if (it == 0) {
                // No callback can change the bytes in flight or reenter the loader.
                image.app.fill(-1) // even the revision checks must use the snapshots
                image.bootloader.fill(-1)
                image.partitions.fill(0)
                image.otadata.fill(0)
                assertThrows(IllegalStateException::class.java) { rom.probe() }
            }
            if (it == 100) assertEquals(0 to image.bootloader.size, fake.verified.last())
            progress.add(it)
        }
        assertEquals(0, progress.first())
        assertEquals(100, progress.last())
        assertEquals(progress.distinct().sorted(), progress)
        assertEquals(listOf(8, 20), fake.ops.take(2))
        val watchdog = fake.writes.filter { it.word(0) >= 0x60008000 }
        assertEquals(6, watchdog.size)
        assertArrayEquals(words(0x600080b0, 0x50d83aa1, -1, 0), watchdog[0].body)
        assertArrayEquals(words(0x60008098, 0, -1, 0), watchdog[1].body)
        assertArrayEquals(words(0x600080b0, 0, -1, 0), watchdog[2].body)
        assertArrayEquals(words(0x600080b8, 0x8f1d312a.toInt(), -1, 0), watchdog[3].body)
        assertArrayEquals(words(0x600080b4, 0x80000123.toInt(), -1, 0), watchdog[4].body)
        assertArrayEquals(words(0x600080b8, 0, -1, 0), watchdog[5].body)
        assertArrayEquals(words(0, 0x800000, 65536, 4096, 256, 65535), fake.requests.single { it.op == 11 }.body)

        val original = factory()
        val parts = listOf(0x10000 to original.app, 0xe000 to original.otadata,
            0x8000 to original.partitions, 0 to original.bootloader)
        val clean = ByteArray(0x800000) { -1 }
        for ((offset, data) in parts) data.copyInto(clean, offset)
        assertArrayEquals(clean, fake.flash)
        assertEquals(parts.map { it.first }, fake.programmed)
        assertEquals((0 until 0x800000 step 0x40000).map { it to 0x40000 } +
            parts.map { it.first to it.second.size }, fake.verified)
        val (begin, first, last, md5) = fake.requests.dropWhile { it.op != 2 || it.word(0) != 1088 }
        assertArrayEquals(words(1088, 2, 1024, 0x10000, 0), begin.body)
        assertEquals(0xc0, first.checksum) // SLIP escape in header and payload
        assertArrayEquals(words(1024, 0, 0, 0) + original.app.copyOf(1024), first.body)
        assertArrayEquals(words(1024, 1, 0, 0) + original.app.copyOfRange(1024, 1088) + ByteArray(960) { -1 }, last.body)
        assertArrayEquals(words(0x10000, 1088, 0, 0), md5.body)
        assertEquals(listOf(2, 3, 19), fake.ops.takeLast(3))
        assertThrows(IllegalStateException::class.java) { rom.install(expected, original) {} }
    }

    @Test fun unerasedStateStopsBeforeProgrammingAnything() {
        fake.stuckByte = 0x610000 // llstate
        val progress = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) { rom.install(preflight(), factory()) { progress.add(it) } }
        assertTrue(fake.programmed.isEmpty())
        assertFalse(100 in progress)
        assertEquals(19, fake.ops.last())
    }

    @Test fun badReadbackOfAnyImageStopsBeforeNextImageOrCompletion() {
        val expected = preflight()
        val order = listOf(0x10000, 0xe000, 0x8000, 0)
        for ((i, address) in order.withIndex()) {
            val port = FakePort()
            port.corruptImage = address
            val progress = mutableListOf<Int>()
            assertThrows(IllegalStateException::class.java) {
                EspRom(port).install(expected, factory()) { progress.add(it) }
            }
            assertEquals(order.take(i + 1), port.programmed)
            assertEquals(19, port.ops.last())
            assertFalse(100 in progress)
        }
    }

    @Test fun writeTimeoutIsNotRetriedAndDisconnectPropagates() {
        val expected = preflight()
        fake.filter = { op, frame -> if (op == 3) byteArrayOf() else frame }
        val progress = mutableListOf<Int>()
        assertThrows(IllegalStateException::class.java) { rom.install(expected, factory()) { progress.add(it) } }
        assertEquals(listOf(2, 3), fake.ops.takeLast(2))
        assertTrue(fake.writes.none { it.word(0) >= 0x60008000 }) // USB OTG
        assertFalse(100 in progress)
        val port = FakePort()
        port.filter = { op, frame -> if (op == 2) throw IOException() else frame }
        assertThrows(IOException::class.java) { EspRom(port).install(expected, factory()) {} }
        assertEquals(1, port.ops.count { it == 2 })
    }

    private fun factory(
        bootChip: IntRange = 0..99, appChip: IntRange = 0..99, appBlock: IntRange = 0..199,
        legacyMajor: Int = 0,
    ): FactoryImage {
        // Synthetic S3 images with the project's IDF 5.5.2 defaults. Package/pin tested separately.
        fun image(boot: Boolean, chip: IntRange): ByteArray {
            val fields = ByteBuffer.allocate(if (boot) 176 else 1088).order(LITTLE_ENDIAN)
            val bytes = fields.array()
            val iram = if (boot) 0x403c8700 else 0x40374000
            fields.putInt(0x3f0202e9).putInt(iram + 4).put(0xee.toByte())
            fields.putShort(12, 9).put(14, legacyMajor.toByte()).put(23, 1)
            fields.putShort(15, chip.first.toShort()).putShort(17, chip.last.toShort())
            if (boot) {
                fields.putInt(24, 0x3fce2820).putInt(28, 80).putInt(32, 0x50).putInt(36, 1)
            } else {
                fields.putInt(24, 0x3c000020).putInt(28, 384).putInt(32, 0xabcd5432.toInt())
                "ll1-1".toByteArray().copyInto(bytes, 48)
                "luna-link".toByteArray().copyInto(bytes, 80)
                fields.putShort(208, appBlock.first.toShort()).putShort(210, appBlock.last.toShort()).put(212, 16)
            }
            "v5.5.2".toByteArray().copyInto(bytes, if (boot) 40 else 144)
            val second = 32 + fields.getInt(28)
            val end = bytes.size - 40 // seven zero pad bytes, checksum, hash
            fields.putInt(second, iram).putInt(second + 4, end - second - 8)
            for (i in second + 8 until end) bytes[i] = i.toByte()
            if (!boot) {
                // Force SLIP escaping in the ROM checksum without overwriting the app descriptor.
                val checksum = bytes.copyOf(1024).fold(0xef) { sum, b -> sum xor (b.toInt() and 0xff) }
                bytes[512] = (bytes[512].toInt() xor checksum xor 0xc0).toByte()
            }
            var checksum = 0xef
            for (i in 32 until second) checksum = checksum xor bytes[i].toInt()
            for (i in second + 8 until end) checksum = checksum xor bytes[i].toInt()
            bytes[bytes.size - 33] = checksum.toByte()
            val hash = MessageDigest.getInstance("SHA-256")
            hash.update(bytes, 0, bytes.size - 32)
            hash.digest().copyInto(bytes, bytes.size - 32)
            return bytes
        }
        return FactoryImage(image(true, bootChip), ByteArray(0xc00) { 0x50 }, ByteArray(0x2000) { -1 },
            image(false, appChip), 1)
    }

    private class Request(val op: Int, val checksum: Int, val body: ByteArray) {
        fun word(i: Int) = ByteBuffer.wrap(body).order(LITTLE_ENDIAN).getInt(i * 4)
    }

    /** Strict command whitelist. Flash starts dirty everywhere and only FLASH_BEGIN erases. */
    private inner class FakePort : ServicePort {
        val requests = mutableListOf<Request>()
        val ops get() = requests.map { it.op }
        val writes get() = requests.filter { it.op == 9 }
        var security = words(0, 0, 0x0c000000, 9, 0)
        val registers = mutableMapOf(
            0x60007030 to 0, 0x60007034 to 0, 0x60007038 to 0, 0x6000703c to 0, 0x60007040 to 0,
            0x60007050 to 0x02080000, 0x60007058 to 0, 0x6000706c to 1, // S3 v0.2, block v1.2
            0x3fcef14c to 3, 0x60007044 to 0xdbc01234.toInt(), 0x60007048 to 0x789084fc,
            0x600080b4 to 0x123, 0x60002018 to 0x1234, 0x60002020 to 0x5678, 0x60002028 to 31,
        )
        var flashId = 0x1740ef
        var busyReads = 1
        val flash by lazy { ByteArray(0x800000) }
        val programmed = mutableListOf<Int>()
        val verified = mutableListOf<Pair<Int, Int>>()
        var stuckByte: Int? = null
        var corruptImage: Int? = null
        private var address = -1
        private var count = 0
        private var sequence = 0
        var fragmentReads = false
        var filter: (Int, ByteArray) -> ByteArray = { _, bytes -> bytes }
        private val chunks = ArrayDeque<ByteArray?>()
        var reads = 0

        override fun read(timeoutMs: Int): ByteArray? {
            assertTrue(timeoutMs in 1..250)
            reads++
            return chunks.removeFirstOrNull()
        }

        override fun write(data: ByteArray) {
            assertTrue(chunks.isEmpty())
            val raw = data.toString(Charsets.ISO_8859_1)
            assertTrue(raw.startsWith("\u00c0") && raw.endsWith("\u00c0"))
            val packet = raw.substring(1, raw.lastIndex)
            assertFalse('\u00c0' in packet)
            val buffer = ByteBuffer.wrap(packet.replace("\u00db\u00dc", "\u00c0")
                .replace("\u00db\u00dd", "\u00db").toByteArray(Charsets.ISO_8859_1)).order(LITTLE_ENDIAN)
            assertEquals(0, buffer.get().toInt())
            val op = buffer.get().toInt() and 0xff
            val length = buffer.short.toInt()
            val checksum = buffer.int
            assertEquals(length, buffer.remaining())
            if (op != 3) assertEquals(0, checksum)
            val body = ByteArray(length).also { buffer.get(it) }
            val req = Request(op, checksum, body)
            requests.add(req)
            var value = 0
            var result = byteArrayOf()
            when (op) {
                8 -> value = 0x20120707
                20 -> result = security
                10 -> value = when (val reg = req.word(0)) {
                    0x60002000 -> if (busyReads-- > 0) 1 shl 18 else 0
                    else -> registers.getValue(reg)
                }
                9 -> {
                    val reg = req.word(0)
                    assertArrayEquals(words(reg, req.word(1), -1, 0), body)
                    registers[reg] = req.word(1)
                    if (reg == 0x60002000) {
                        assertEquals(1 shl 18, req.word(1))
                        assertEquals(0x90000000.toInt(), registers[0x60002018])
                        assertEquals(0x7000009f, registers[0x60002020])
                        assertEquals(23, registers[0x60002028])
                        assertEquals(0, registers[0x60002058])
                        registers[0x60002058] = flashId
                    }
                }
                13, 11 -> Unit
                2 -> {
                    assertTrue(11 in ops)
                    val size = req.word(0)
                    address = req.word(3)
                    count = (size + 1023) / 1024
                    sequence = 0
                    assertArrayEquals(words(size, count, 1024, address, 0), body)
                    assertEquals(0, address % 4096)
                    val end = address + ((size + 4095) / 4096) * 4096
                    flash.fill(-1, address, end)
                    stuckByte?.let { flash[it] = 0 }
                }
                3 -> {
                    if (sequence == 0) programmed.add(address)
                    assertTrue(sequence < count)
                    assertArrayEquals(words(1024, sequence, 0, 0), body.copyOf(16))
                    assertEquals(1040, body.size)
                    var sum = 0xef
                    for (i in 16 until body.size) sum = sum xor (body[i].toInt() and 0xff)
                    assertEquals(sum, checksum)
                    body.copyInto(flash, address + sequence * 1024, 16)
                    sequence++
                }
                19 -> {
                    val size = req.word(1)
                    assertArrayEquals(words(address, size, 0, 0), body)
                    assertTrue(sequence == 0 || sequence == count)
                    verified.add(address to size)
                    if (sequence > 0 && corruptImage == address) flash[address + size - 1]++
                    val digest = MessageDigest.getInstance("MD5")
                    digest.update(flash, address, size)
                    result = digest.digest().toHexString().toByteArray()
                }
                else -> throw AssertionError("Unexpected ROM command $op")
            }
            val reply = byteArrayOf(1, op.toByte(), (result.size + 4).toByte(), 0) + words(value) + result + words(0)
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
