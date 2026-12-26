package pl.lunatracker.app.firmware

import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.security.MessageDigest

internal interface RomPort {
    /** One USB read, or null after 250 ms idle. */
    fun read(): ByteArray?
    fun write(request: ByteArray)
}

/** One uninterrupted native-USB connection to the ESP32-S3 ROM. Never starts user code. */
internal class EspRom(private val port: RomPort) {
    private enum class State { NEW, IDENTIFIED, VERIFIED, CLOSED }
    private var state = State.NEW

    @Synchronized
    fun identify(checkIdentity: (ByteArray) -> Unit): ByteArray {
        check(state == State.NEW || state == State.IDENTIFIED)
        state = State.CLOSED // A failed probe must not leave a previous approval usable.
        command(SYNC, byteArrayOf(7, 7, 0x12, 0x20) + ByteArray(32) { 0x55 })
        val security = command(GET_SECURITY_INFO, dataSize = 20).data
        check(ByteBuffer.wrap(security).order(LITTLE_ENDIAN).getInt(12) == 9) { "Expected ESP32-S3" }
        // Flags, SPI_BOOT_CRYPT_CNT (even previously enabled is refused), KEY_PURPOSE_0..5.
        // S3 has six user key blocks; the ROM's seventh slot can report SYS_DATA (12).
        val systemSlot = security[11].toInt()
        check((0..10).all { security[it] == 0.toByte() } && (systemSlot == 0 || systemSlot == 12)) {
            "Expected stock ESP32-S3 security settings"
        }

        // esptool v5.0.2 ESP32S3ROM.get_uart_no(): low byte of UARTDEV_BUF_NO in ROM BSS.
        val uart = readReg(0x3fcef14c) and 0xff
        check(uart == 3 || uart == 4) { "Expected native ESP32-S3 USB download mode" }
        val low = readReg(0x60007044)
        val high = readReg(0x60007048)
        val mac = ByteBuffer.allocate(6).putShort(high.toShort()).putInt(low).array() // big endian
        check(mac.any { it != 0.toByte() } && mac[0].toInt() and 1 == 0) { "Invalid base MAC" }

        checkIdentity(mac) // Reject swaps before touching any registers or configuring SPI.
        if (uart == 4) disableUsbJtagWatchdogs()
        command(SPI_ATTACH, words(0, 0)) // eFuse/default pins, non-legacy; ROM requires both words
        command(SPI_SET_PARAMS, words(0, 0x800000, 0x10000, 0x1000, 256, 0xffff))
        check(flashMd5(0x8000, 0xc00) == PARTITION_MD5) { "Unexpected partition table" }
        state = State.IDENTIFIED
        return mac
    }

    @Synchronized
    fun install(image: ByteArray, progress: (Int) -> Unit) {
        check(state == State.IDENTIFIED) { "Identify the ROM before installing" }
        state = State.CLOSED
        require(image.size in 1..APP0_SIZE) { "Invalid app0 image size" }
        // Callbacks and the caller must not be able to change the bytes after approval.
        val approved = image.copyOf()
        verifyFirmware(approved)
        writeApp0(approved, progress)
        state = State.VERIFIED
    }

    private fun writeApp0(image: ByteArray, progress: (Int) -> Unit) {
        val digest = MessageDigest.getInstance("MD5").digest(image).toHexString()
        val count = (image.size + BLOCK - 1) / BLOCK
        // Both slot boundaries are sector aligned, including the last padded block.
        val erased = (image.size + 0xfff) and -0x1000
        check(erased in 0x1000..APP0_SIZE && count * BLOCK <= erased)
        var percent = 0
        progress(percent)
        command(FLASH_BEGIN, words(image.size, count, BLOCK, APP0, 0), timeoutMs = timeout(erased, 40))
        repeat(count) { seq ->
            val start = seq * BLOCK
            val block = ByteArray(BLOCK) { -1 }
            image.copyInto(block, 0, start, minOf(start + BLOCK, image.size))
            val checksum = block.fold(0xef) { sum, byte -> sum xor (byte.toInt() and 0xff) }
            command(FLASH_DATA, words(BLOCK, seq, 0, 0) + block, checksum = checksum)
            val next = (seq + 1) * 99 / count
            if (next != percent) {
                percent = next
                progress(percent)
            }
        }
        // Unlike the stub, ROM FLASH_END can start user code even with reboot=0 (argument 1).
        // As in esptool.cmds.write_flash, verify directly and leave the loader running.
        check(flashMd5(APP0, image.size) == digest) { "Flashed firmware MD5 mismatch" }
        progress(100)
    }

    /** Clear only RTC_CNTL_FORCE_DOWNLOAD_BOOT. The caller owns the subsequent CDC reset. */
    @Synchronized
    fun prepareReset() {
        check(state == State.IDENTIFIED || state == State.VERIFIED)
        state = State.CLOSED
        command(WRITE_REG, words(0x6000812c, 0, 1, 0))
    }

    private fun disableUsbJtagWatchdogs() {
        // ESP32S3ROM.disable_watchdogs: USB Serial/JTAG can leave the RTC WDT and SWD running.
        command(WRITE_REG, words(0x600080b0, 0x50d83aa1, -1, 0))
        command(WRITE_REG, words(0x60008098, 0, -1, 0))
        command(WRITE_REG, words(0x600080b0, 0, -1, 0))
        command(WRITE_REG, words(0x600080b8, 0x8f1d312a.toInt(), -1, 0))
        val autoFeed = readReg(0x600080b4) or Int.MIN_VALUE
        command(WRITE_REG, words(0x600080b4, autoFeed, -1, 0))
        command(WRITE_REG, words(0x600080b8, 0, -1, 0))
    }

    private fun readReg(address: Int) = command(READ_REG, words(address)).value

    private fun flashMd5(address: Int, size: Int): String {
        val reply = command(SPI_FLASH_MD5, words(address, size, 0, 0), dataSize = 32, timeoutMs = timeout(size, 8))
        return reply.data.toString(Charsets.US_ASCII) // ROM: 32 hex characters, not the stub's 16 bytes
    }

    // esptool ROM timeouts: 40 s/MB up-front erase, 8 s/MB MD5, minimum 3 s.
    private fun timeout(size: Int, secondsPerMB: Int) = maxOf(3000, size * secondsPerMB / 1000)

    private data class Reply(val value: Int, val data: ByteArray)

    private fun command(
        op: Int, payload: ByteArray = byteArrayOf(), checksum: Int = 0,
        dataSize: Int = 0, timeoutMs: Int = 3000,
    ): Reply {
        val packet = ByteBuffer.allocate(8 + payload.size).order(LITTLE_ENDIAN)
            .put(0).put(op.toByte()).putShort(payload.size.toShort()).putInt(checksum).put(payload)
        val request = slip(packet.array())
        port.write(request)
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var idleReads = (timeoutMs + 249) / 250
        var replies = if (op == SYNC) 8 else 1
        var syncRetries = 3
        var romSync = false
        val frame = ByteArray(8 + dataSize + 4) // S3 ROM status, error, two reserved bytes
        var size = -1 // waiting for opening delimiter
        var escaped = false
        while (System.nanoTime() - deadline < 0 && idleReads > 0) {
            val chunk = port.read()
            if (chunk == null || chunk.isEmpty()) {
                idleReads--
                // Only SYNC can be resent, and only before the first frame starts.
                if (op == SYNC && replies == 8 && size < 0 && syncRetries-- > 0) port.write(request)
                continue
            }
            for (i in chunk.indices) {
                val byte = chunk[i].toInt() and 0xff
                if (size < 0) {
                    if (byte == END) size = 0 else check(op == SYNC) { "Missing SLIP delimiter" }
                    continue // tolerate startup console text only during SYNC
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
        const val APP0 = 0x10000
        const val APP0_SIZE = 0x330000
        const val BLOCK = 0x400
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
