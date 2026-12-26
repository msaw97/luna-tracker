package pl.lunatracker.app.firmware

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwarePolicyTest {
    // Synthetic FromRadio fixtures from the Meshtastic Python 2.7.11 descriptors.
    private val self = "1a04086f7802"
    private val node = "220e086f1208220602a1c1dbe2675001"
    private val favorite = "220408705001"
    private val metadata = "6a120a0e322e372e31352e353637623865614851"
    private val receiver = "2a040a020801"
    private val tracker = "2a040a020805"
    private val interval = "2a041202083c"
    private val channel = "522c12281220000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f1a044c554e411801"
    private val valid = listOf(self, node, metadata, receiver, interval, channel, favorite)

    private fun frame(body: ByteArray) = "94c300".hexToByteArray() + body.size.toByte() + body
    private fun records(fields: List<String>) = fields.fold(byteArrayOf()) { bytes, hex -> bytes + frame(hex.hexToByteArray()) }
    private fun complete(probe: BoardProbe): ByteArray {
        val request = probe.request()
        val input = CodedInputStream.newInstance(request, 4, request.size - 4)
        assertEquals(24, input.readTag())
        val stream = ByteArrayOutputStream()
        CodedOutputStream.newInstance(stream).apply { writeUInt32(7, input.readUInt32()); flush() }
        return frame(stream.toByteArray())
    }

    private fun probe(fields: List<String>): Board {
        val probe = BoardProbe()
        return checkNotNull(probe.feed(records(fields) + complete(probe)))
    }

    @Test fun bothRolesWithFragmentedFramesAndStaleCompletion() {
        val probe = BoardProbe()
        assertNull(probe.feed(records(valid) + frame(byteArrayOf(56, 1))))
        val bytes = records(valid - receiver + tracker) + complete(probe)
        for (byte in bytes.dropLast(1)) assertNull(probe.feed(byteArrayOf(byte)))
        val tx = checkNotNull(probe.feed(byteArrayOf(bytes.last())))
        assertFalse(tx.receiver)
        assertEquals(ORIGINAL_FW, tx.version)
        tx.checkRom("02a1c1dbe267".hexToByteArray())
        val rx = probe(valid)
        assertTrue(rx.receiver)
        rx.checkReadback(probe(valid), ORIGINAL_FW)
        assertThrows(IllegalArgumentException::class.java) { rx.checkReadback(tx, ORIGINAL_FW) }
    }

    @Test fun cannotCarryRecordsAcrossNonceOrReboot() {
        for (boundary in listOf("3801", "4001")) {
            assertThrows(IllegalArgumentException::class.java) { probe(valid + boundary + favorite) }
        }
    }

    @Test fun failClosedOnWrongModelRoleChannelOrPartialIdentity() {
        for (field in valid) assertThrows(IllegalArgumentException::class.java) { probe(valid - field) }
        for (fields in listOf(valid + tracker, valid + metadata, valid + node, valid - metadata + metadata.dropLast(2).plus("52"),
            valid - receiver + "2a040a020800", valid - channel + channel.replace("4c554e41", "4c554e42"),
            valid - node + node.replace("02a1c1dbe267", "000000000000"))) {
            assertThrows(IllegalArgumentException::class.java) { probe(fields) }
        }
    }

    @Test fun romAndPostRestartMustMatchTheTestedBoard() {
        val board = probe(valid)
        assertThrows(IllegalArgumentException::class.java) { board.checkRom("02a1c1dbe268".hexToByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { board.checkReadback(probe(valid), TARGET_FW) }
        for (change in listOf(valid - interval + "2a0412020878", valid - favorite + "220408715001",
            valid - node + node.replace("dbe2", "dbe3"))) {
            assertThrows(IllegalArgumentException::class.java) { board.checkReadback(probe(change), ORIGINAL_FW) }
        }
        val upgraded = probe(valid - metadata + metadata.replace(ORIGINAL_FW.toByteArray().toHexString(), TARGET_FW.toByteArray().toHexString()))
        board.checkReadback(upgraded, TARGET_FW)
        assertFalse(FirmwareState(board = upgraded, cached = true).canInstall)
        assertFalse(FirmwareState(cached = true).canInstall)
        assertFalse(FirmwareState(board = board).canInstall)
        assertFalse(FirmwareState(board = board, cached = true, stage = Stage.READ).canInstall)
        assertTrue(FirmwareState(board = board, cached = true).canInstall)
    }

    @Test fun rejectShortOversizeFactoryAndValidLookingTamperedImages() {
        val fake = ByteArray(IMAGE_BYTES).apply { this[0] = 0xe9.toByte(); this[12] = 9 }
        for (bytes in listOf(byteArrayOf(), fake.copyOf(100), fake + 0.toByte(), fake.copyOf(IMAGE_BYTES + 65536), fake)) {
            assertThrows(IllegalArgumentException::class.java) { readFirmware(bytes.inputStream()) }
        }
    }

    @Test fun loaderAllowlistNeverAcceptsNormalBoard() {
        assertTrue(isLoader(0x303a, 0x0009))
        assertFalse(isLoader(0x303a, 0x0002)) // S2 OTG
        assertFalse(isLoader(0x2886, 0x0009))
        assertTrue(isLoader(0x303a, 0x1001))
        assertFalse(isLoader(0x2886, 0x0059))
        assertFalse(isLoader(0x303a, 1))
    }
}
