package pl.lunatracker.app.firmware

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

/** In-memory identity from a successful probe. Never display or persist the base MAC. */
internal sealed interface RomBoard

/** One uninterrupted native-USB connection to the ESP32-S3 ROM. No reset or user-code execution. */
internal class EspRom(private val port: ServicePort) {
    private data class Chip(val mac: Long) : RomBoard {
        override fun toString() = "RomBoard"
    }

    private var closed = false

    /** No flash/eFuse writes. RDID uses only the volatile SPI controller, not the watchdogs. */
    @Synchronized
    fun probe(image: FactoryImage? = null): RomBoard {
        check(!closed)
        closed = true
        val (board, _) = identify()
        checkHardware(image)
        closed = false
        return board
    }

    /** Destructive first installation/recovery only. Recheck even on a freshly opened port. */
    @Synchronized
    fun install(expected: RomBoard, image: FactoryImage, progress: (Int) -> Unit) {
        check(!closed)
        closed = true // No reentry, resume or automatic retry, including after failure.
        val copy = snapshot(image)
        // No bootloader until all other images have passed full readback verification.
        val parts = listOf(Part(0x10000, copy.app), Part(0xe000, copy.otadata),
            Part(0x8000, copy.partitions), Part(0, copy.bootloader))
        progress(0)
        val (board, uart) = identify()
        check(board == expected) { "Board changed" }
        checkHardware(copy)
        if (uart == 4) disableUsbJtagWatchdogs()
        command(SPI_SET_PARAMS, words(0, FLASH_SIZE, 0x10000, 0x1000, 256, 0xffff))

        // The S3 ROM erases up front in FLASH_BEGIN. As in esp-serial-flasher's ROM
        // erase_region, no data is needed; ERASE_FLASH / ERASE_REGION are stub-only.
        // Invalidate the old bootloader first. Cover the entire 8 MiB, including NVS,
        // OTA selection, both slots, both historical llstate locations and the tail.
        val blank = md5(ByteArray(ERASE_CHUNK) { -1 })
        repeat(ERASE_STEPS) { i ->
            val address = i * ERASE_CHUNK
            begin(address, ERASE_CHUNK)
            verify(address, ERASE_CHUNK, blank)
            progress(i + 1)
        }

        val total = parts.sumOf { blocks(it.bytes.size) }
        var done = 0
        var percent = ERASE_STEPS
        for (part in parts) {
            writePart(part) {
                done++
                val next = ERASE_STEPS + done * (99 - ERASE_STEPS) / total
                if (next != percent) {
                    percent = next
                    progress(percent)
                }
            }
        }
        // Even FLASH_END with argument 1 can start user code on the ROM. Stay in ROM.
        progress(100)
    }

    private class Part(val address: Int, val bytes: ByteArray)

    private fun snapshot(image: FactoryImage): FactoryImage {
        // FactoryImage.read authenticates and validates the package. Keep physical
        // bounds here as well; neither offsets nor erase ranges come from the file.
        require(image.build > 0 && image.bootloader.size in 144..0x8000 &&
            image.partitions.size == 0xc00 && image.otadata.size == 0x2000 &&
            image.app.size in 288..0x300000) { "Invalid factory image sizes" }
        val boot = image.bootloader.copyOf()
        val table = image.partitions.copyOf()
        val ota = image.otadata.copyOf()
        val app = image.app.copyOf()
        fun s3(bytes: ByteArray) = bytes[0] == 0xe9.toByte() && (bytes[3].toInt() and 0xf0) == 0x30 &&
            bytes[12].toInt() == 9 && bytes[13].toInt() == 0
        require(s3(boot) && s3(app) && ota.all { it == (-1).toByte() }) { "Invalid factory images" }
        return FactoryImage(boot, table, ota, app, image.build)
    }

    private fun identify(): Pair<Chip, Int> {
        command(SYNC, byteArrayOf(7, 7, 0x12, 0x20) + ByteArray(32) { 0x55 })
        val security = command(GET_SECURITY_INFO, dataSize = 20).data
        check(ByteBuffer.wrap(security).order(LITTLE_ENDIAN).getInt(12) == 9) { "Expected ESP32-S3" }
        // All flags (including secure boot and secure download), SPI_BOOT_CRYPT_CNT
        // (even previously enabled is refused), KEY_PURPOSE_0..5. Slot 6 can be SYS_DATA.
        val systemSlot = security[11].toInt()
        check((0..10).all { security[it].toInt() == 0 } && (systemSlot == 0 || systemSlot == 12)) {
            "Expected stock ESP32-S3 security settings"
        }
        // Cross-check S3 eFuse *metadata*, never key blocks. Reject read protections,
        // disabled manual encryption, encryption history, revocations, key purposes,
        // secure boot/download, octal flash and hardware anti-rollback.
        check((readReg(0x60007030) and 0x0010007f) == 0 &&
            (readReg(0x60007034) ushr 18) == 0 &&
            (readReg(0x60007038) and 0x0030ffff) == 0 &&
            (readReg(0x6000703c) and 0x3fffc221) == 0) { "Unsupported ESP32-S3 eFuses" }
        // esptool v5.0.2 ESP32S3ROM.get_uart_no(): low byte of UARTDEV_BUF_NO in ROM BSS.
        val uart = readReg(0x3fcef14c) and 0xff
        check(uart == 3 || uart == 4) { "Expected native ESP32-S3 USB download mode" }
        val low = readReg(0x60007044).toLong() and 0xffffffffL
        val high = readReg(0x60007048) and 0xffff
        val mac = (high.toLong() shl 32) or low
        check(mac != 0L && high and 0x0100 == 0) { "Invalid base MAC" }
        return Chip(mac) to uart
    }

    private fun checkRevisions(image: FactoryImage, sys3: Int) {
        // IDF 5.5.2 esp32s3/efuse_hal.c and esptool 5.0.2 ESP32S3ROM. The
        // wafer minor straddles two BLOCK1 words; block major lives in BLOCK2.
        val sys5 = readReg(0x60007058)
        val block = (readReg(0x6000706c) and 3) * 100 + (sys3 ushr 24 and 7)
        val minorLo = sys3 ushr 18 and 7
        val minorHi = sys5 ushr 23 and 1
        // ECO0 used the major and high minor bits for unrelated data.
        val chip = if (block == 101 && minorLo == 0) 0 else
            (sys5 ushr 24 and 3) * 100 + (minorHi shl 3) + minorLo
        val flags = readReg(0x60007040) // RD_REPEAT_DATA4: DISABLE_{WAFER,BLK}_VERSION_MAJOR

        fun ByteBuffer.u16(offset: Int) = getShort(offset).toInt() and 0xffff
        fun isSet(rev: Int) = rev != 0 && rev != 0xffff
        fun checkChip(header: ByteBuffer, name: String) {
            val min = header.u16(15)
            val max = header.u16(17)
            // IDF always checks the full minimum. Also respect esptool's legacy
            // major-byte fallback and its upper bound on BOTH images (IDF's
            // bootloader self-check alone skips the bootloader maximum).
            val legacy = max == 0 || (max == 0xffff && min == 0)
            check(chip >= min && (!legacy || chip / 100 >= (header.get(14).toInt() and 0xff)) &&
                (!isSet(max) || chip <= max || flags and 1 != 0)) { "Incompatible ESP32-S3 revision for $name" }
        }
        val app = ByteBuffer.wrap(image.app).order(LITTLE_ENDIAN)
        checkChip(ByteBuffer.wrap(image.bootloader).order(LITTLE_ENDIAN), "bootloader")
        checkChip(app, "app")

        // Only esp_app_desc_t has eFuse limits (segment 0 at 32, fields at +176/+178).
        // IDF bootloader_common_loader.c: 0/0xffff mean unset; flags waive only maxima.
        val min = app.u16(32 + 176)
        val max = app.u16(32 + 178)
        check((!isSet(min) || block >= min) && (!isSet(max) || block <= max || flags and 2 != 0)) {
            "Incompatible ESP32-S3 eFuse block revision"
        }
    }

    private fun checkHardware(image: FactoryImage? = null) {
        // FLASH_CAP is 0 for external flash, 1 for embedded 8 MiB. Never infer the
        // size from SPI_SET_PARAMS (a host assertion), an image header or USB IDs.
        val sys3 = readReg(0x60007050)
        check((sys3 ushr 27 and 7) in 0..1) { "Unsupported embedded flash" }
        if (image != null) checkRevisions(image, sys3)
        command(SPI_ATTACH, words(0, 0)) // default pins, non-legacy; ROM requires both words

        // esptool ESPLoader.flash_id / run_spiflash_command, S3 SPI1 offsets.
        // Only JEDEC RDID (0x9f), 24 MISO bits and no MOSI data. Clear stale results.
        val usr = readReg(SPI_USR)
        val usr2 = readReg(SPI_USR2)
        val bits = readReg(SPI_MISO_DLEN)
        writeReg(SPI_MISO_DLEN, 23)
        writeReg(SPI_USR, 0x90000000.toInt()) // command + MISO
        writeReg(SPI_USR2, 0x7000009f) // 8-bit command
        writeReg(SPI_W0, 0)
        writeReg(SPI_CMD, SPI_CMD_USR)
        check((1..10).any { readReg(SPI_CMD) and SPI_CMD_USR == 0 }) { "SPI timeout" }
        val id = readReg(SPI_W0)
        writeReg(SPI_USR, usr)
        writeReg(SPI_USR2, usr2)
        writeReg(SPI_MISO_DLEN, bits)
        check((id and 0xff) in 1..254 && (id ushr 8 and 0xff) in 1..254 &&
            (id ushr 16 and 0xff) == 0x17) { "Expected 8 MiB SPI flash" }
    }

    private fun disableUsbJtagWatchdogs() {
        // ESP32S3ROM.disable_watchdogs: USB Serial/JTAG can leave the RTC WDT and SWD running.
        writeReg(0x600080b0, 0x50d83aa1)
        writeReg(0x60008098, 0)
        writeReg(0x600080b0, 0)
        writeReg(0x600080b8, 0x8f1d312a.toInt())
        writeReg(0x600080b4, readReg(0x600080b4) or Int.MIN_VALUE)
        writeReg(0x600080b8, 0)
    }

    private fun readReg(address: Int) = command(READ_REG, words(address)).value

    private fun writeReg(address: Int, value: Int) {
        command(WRITE_REG, words(address, value, -1, 0))
    }

    private fun blocks(size: Int) = (size + BLOCK - 1) / BLOCK

    private fun begin(address: Int, size: Int) {
        val erased = (size + 0xfff) and -0x1000
        check(address >= 0 && address % 0x1000 == 0 && erased in 0x1000..(FLASH_SIZE - address))
        command(FLASH_BEGIN, words(size, blocks(size), BLOCK, address, 0), timeoutMs = timeout(erased, 40))
    }

    private fun writePart(part: Part, advance: () -> Unit) {
        val bytes = part.bytes
        val digest = md5(bytes)
        begin(part.address, bytes.size)
        repeat(blocks(bytes.size)) { seq ->
            val start = seq * BLOCK
            val block = ByteArray(BLOCK) { -1 }
            bytes.copyInto(block, 0, start, minOf(start + BLOCK, bytes.size))
            val checksum = block.fold(0xef) { sum, byte -> sum xor (byte.toInt() and 0xff) }
            command(FLASH_DATA, words(BLOCK, seq, 0, 0) + block, checksum = checksum)
            advance()
        }
        verify(part.address, bytes.size, digest)
    }

    private fun md5(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes).toHexString()

    private fun verify(address: Int, size: Int, expected: String) {
        val reply = command(SPI_FLASH_MD5, words(address, size, 0, 0), dataSize = 32, timeoutMs = timeout(size, 8))
        // ROM: 32 hex characters, not the stub's 16 bytes. Transfer check, not authentication.
        check(reply.data.toString(Charsets.US_ASCII) == expected) { "Flash verification failed" }
    }

    // esptool ROM timeouts: 40 s/MB up-front erase, 8 s/MB MD5, minimum 3 s.
    private fun timeout(size: Int, secondsPerMB: Int) = maxOf(3000, size * secondsPerMB / 1000)

    private class Reply(val value: Int, val data: ByteArray)

    private fun command(
        op: Int, payload: ByteArray = byteArrayOf(), checksum: Int = 0,
        dataSize: Int = 0, timeoutMs: Int = 3000,
    ): Reply {
        val packet = ByteBuffer.allocate(8 + payload.size).order(LITTLE_ENDIAN)
            .put(0).put(op.toByte()).putShort(payload.size.toShort()).putInt(checksum).put(payload)
        val request = slip(packet.array())
        try {
            port.write(request)
            return receive(op, request, dataSize, timeoutMs)
        } finally {
            request.fill(0)
        }
    }

    private fun receive(op: Int, request: ByteArray, dataSize: Int, timeoutMs: Int): Reply {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var idleReads = (timeoutMs + 249) / 250
        var replies = if (op == SYNC) 8 else 1
        var syncRetries = 3
        var romSync = false
        val frame = ByteArray(8 + dataSize + 4) // S3 ROM status, error, two reserved bytes
        var size = -1 // waiting for opening delimiter
        var escaped = false
        while (System.nanoTime() - deadline < 0 && idleReads > 0) {
            val chunk = port.read(250)
            if (chunk == null || chunk.isEmpty()) {
                idleReads--
                // Only SYNC can be resent, and only before the first frame starts.
                if (op == SYNC && replies == 8 && size < 0 && syncRetries-- > 0) port.write(request)
                continue
            }
            try {
                for (i in chunk.indices) {
                    val byte = chunk[i].toInt() and 0xff
                    if (size < 0) {
                        if (byte == END) size = 0 else check(op == SYNC && replies == 8) { "Missing SLIP delimiter" }
                        continue // tolerate startup console text only before the first SYNC reply
                    }
                    if (!escaped && byte == END) {
                        if (size == 0) continue
                        val reply = parseReply(op, frame, size)
                        if (op == SYNC && reply.value != 0) romSync = true
                        if (--replies == 0) {
                            check(op != SYNC || romSync) { "Expected ROM, not stub" }
                            check(i == chunk.lastIndex) { "Unsolicited ROM data" }
                            return reply
                        }
                        size = -1
                        continue
                    }
                    if (!escaped && byte == ESC) {
                        escaped = true
                        continue
                    }
                    check(size < frame.size) { "Oversized ROM response" }
                    frame[size++] = if (!escaped) byte.toByte() else when (byte) {
                        0xdc -> END.toByte()
                        0xdd -> ESC.toByte()
                        else -> error("Bad SLIP escape")
                    }
                    escaped = false
                }
            } finally {
                chunk.fill(0)
            }
        }
        error("ROM command 0x${op.toString(16)} timed out")
    }

    private fun parseReply(op: Int, frame: ByteArray, size: Int): Reply {
        val header = ByteBuffer.wrap(frame).order(LITTLE_ENDIAN)
        check(size >= 12 && header.get().toInt() == 1 && header.get().toInt() == op &&
            header.short.toInt() == size - 8) { "Invalid ROM response to 0x${op.toString(16)}" }
        val value = header.int
        check(frame[size - 4].toInt() == 0 && frame[size - 3].toInt() == 0) {
            "ROM command 0x${op.toString(16)} failed (error ${frame[size - 3].toInt() and 0xff})"
        }
        check(size == frame.size) { "Wrong ROM response size" }
        return Reply(value, frame.copyOfRange(8, size - 4))
    }

    private fun slip(packet: ByteArray): ByteArray {
        val encoded = ByteArray(2 * packet.size + 2)
        var pos = 0
        encoded[pos++] = END.toByte()
        for (byte in packet) {
            when (byte.toInt() and 0xff) {
                END, ESC -> {
                    encoded[pos++] = ESC.toByte()
                    encoded[pos++] = if (byte == END.toByte()) 0xdc.toByte() else 0xdd.toByte()
                }
                else -> encoded[pos++] = byte
            }
        }
        encoded[pos++] = END.toByte()
        return encoded.copyOf(pos)
    }

    private fun words(vararg values: Int): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(LITTLE_ENDIAN)
        for (value in values) buffer.putInt(value)
        return buffer.array()
    }

    private companion object {
        const val FLASH_SIZE = 0x800000
        const val ERASE_CHUNK = 0x40000
        const val ERASE_STEPS = FLASH_SIZE / ERASE_CHUNK
        const val BLOCK = 0x400
        const val SPI_CMD = 0x60002000
        const val SPI_USR = 0x60002018
        const val SPI_USR2 = 0x60002020
        const val SPI_MISO_DLEN = 0x60002028
        const val SPI_W0 = 0x60002058
        const val SPI_CMD_USR = 1 shl 18
        const val FLASH_BEGIN = 0x02
        const val FLASH_DATA = 0x03
        const val SYNC = 0x08
        const val WRITE_REG = 0x09
        const val READ_REG = 0x0a
        const val SPI_SET_PARAMS = 0x0b
        const val SPI_ATTACH = 0x0d
        const val SPI_FLASH_MD5 = 0x13
        const val GET_SECURITY_INFO = 0x14
        const val END = 0xc0
        const val ESC = 0xdb
    }
}
