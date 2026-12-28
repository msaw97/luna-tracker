package pl.lunatracker.app.firmware

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbUpdateTest {
    private val armed = UsbInfo('R', "ARMED", 41, true)
    private val image = FirmwarePackage.read(packageBytes().inputStream())

    private class Port(
        val packet: Int = 64,
        val respond: (verb: String, nonce: String, args: List<String>) -> String,
    ) : ServicePort {
        val writes = mutableListOf<String>()
        val nonces = mutableListOf<String>()
        var response = ByteArrayInputStream(byteArrayOf())
        var idle = true

        override fun write(data: ByteArray) {
            assertTrue(data.size < 1500)
            val line = String(data, Charsets.US_ASCII)
            assertTrue(line.endsWith('\n') && line.count { it == '\n' } == 1)
            val parts = line.dropLast(1).split(' ')
            assertEquals("LL1", parts[0])
            val n = parts[2]
            assertTrue(n.matches(Regex("[0-9a-f]{16}")) && n != "0000000000000000")
            writes += parts[1]
            nonces += n
            response = ByteArrayInputStream(respond(parts[1], n, parts.drop(3)).toByteArray())
        }

        override fun read(timeoutMs: Int): ByteArray? {
            assertTrue(timeoutMs in 1..250)
            if (idle) {
                idle = false
                return null // no bytes this poll, not EOF
            }
            if (response.available() == 0) throw IOException()
            return ByteArray(minOf(packet, response.available())).also { response.read(it) }
        }
    }

    @Test fun readOnlyEvenWithBootAndInterleavedTraffic() {
        for (board in listOf(UsbInfo('N', "NEW", 1, false), UsbInfo('T', "STAGED", 42, true),
            UsbInfo('R', "ARMED", Int.MAX_VALUE, false), armed)) {
            val port = Port(packet = 7) { verb, n, args ->
                assertEquals("VERSION", verb)
                assertTrue(args.isEmpty())
                "LL1 BOOT\nLL1 VERSION 0000000000000000 R ARMED 2 1\nLL1 S 0000000000000001 10 2 -80 72\n" +
                    "LL1 VERSION $n ${board.role} ${board.state} ${board.build} ${if (board.ota) 1 else 0}\n"
            }
            val usb = UsbUpdate(port)
            assertEquals(board, usb.check())
            assertEquals(board, usb.check())
            assertNotEquals(port.nonces[0], port.nonces[1])
            assertEquals(listOf("VERSION", "VERSION"), port.writes)
        }
    }

    @Test fun malformedOrMissingResponsesFailClosed() {
        for (suffix in listOf("N ARMED 1 1", "T NEW 1 1", "t ARMED 1 1", "X ARMED 1 1", "R DEAD 1 1",
            "R ARMED 0 1", "R ARMED 01 1", "R ARMED +1 1", "R ARMED 2147483648 1", "R ARMED 1 2",
            "R ARMED 1 1\r", "R ARMED 1 1 ", "R ARMED 1 1\u0000", "R  ARMED 1 1")) {
            val port = Port { _, n, _ -> "LL1 VERSION $n $suffix\n" }
            assertThrows(IOException::class.java) { UsbUpdate(port).check() }
        }
        for (invalid in listOf("", "LL1 ERROR\n", "LL1 VERSION 0000000000000000 R ARMED 41 1\n",
            "x".repeat(130), "LL1 S 0000000000000001 10 2 -80 72\n".repeat(300))) {
            val port = Port { _, _, _ -> invalid }
            assertThrows(IOException::class.java) { UsbUpdate(port).check() }
            assertEquals(listOf("VERSION"), port.writes)
        }
    }

    @Test fun versionReplyBudgetSpansAllUsbReads() {
        fun query(bytes: Int) = UsbUpdate(Port { _, n, _ ->
            val reply = "LL1 VERSION $n R ARMED 41 1\n"
            "\n".repeat(bytes - reply.length) + reply
        }).check()

        assertEquals(armed, query(8192))
        assertThrows(IOException::class.java) { query(8193) }
    }

    @Test fun requiresFreshExactMatchAndNewerPackageBeforeRequestingConsent() {
        for (status in listOf("R ARMED 41 0", "R ARMED 40 1", "T ARMED 41 1", "R STAGED 41 1", "N NEW 1 1")) {
            val port = Port { _, n, _ -> "LL1 VERSION $n $status\n" }
            assertThrows(IOException::class.java) { UsbUpdate(port).install(armed, image) { error("No approval") } }
            assertEquals(listOf("VERSION"), port.writes)
        }
        for (expected in listOf(armed.copy(role = 'N'), armed.copy(state = "STAGED"), armed.copy(ota = false),
            armed.copy(build = 42), armed.copy(build = 43))) {
            val port = Port { _, _, _ -> error("No request") }
            assertThrows(IOException::class.java) { UsbUpdate(port).install(expected, image) {} }
        }
    }

    @Test fun devicePacesEveryFrameAndOnlyRebootConfirmsTrialSelection() {
        for ((role, packet) in listOf('T' to 3, 'T' to 128, 'R' to 128)) {
            val bytes = packageBytes(size = 8192)
            val received = ByteArrayOutputStream()
            val progress = mutableListOf<Int>()
            val report = if (role == 'R') "LL1 S 0000000000000001 10 2 -80 72\n" else ""
            val port = Port(packet) { verb, n, args ->
                when (verb) {
                    "VERSION" -> "LL1 VERSION $n $role ARMED 41 1\n$report"
                    "UPDATE" -> {
                        assertEquals(listOf(role.toString(), "41"), args)
                        "LL1 WAIT $n\n${report}LL1 NEXT $n 0 112\n"
                    }
                    "DATA" -> {
                        assertEquals(0, progress.first())
                        assertTrue(progress.last() in 1..99)
                        assertEquals(received.size().toString(), args[0])
                        val payload = Base64.getDecoder().decode(args[1])
                        assertTrue(payload.size in 1..1024)
                        received.write(payload)
                        val offset = received.size()
                        when (offset) {
                            112 -> "LL1 NEXT $n 112 288\n"
                            bytes.size -> "LL1 REBOOT $n\n"
                            else -> "LL1 NEXT $n $offset ${minOf(1024, bytes.size - offset)}\n"
                        }
                    }
                    else -> error("Unexpected command")
                }
            }
            UsbUpdate(port).install(armed.copy(role = role), FirmwarePackage.read(bytes.inputStream())) { progress += it }
            assertEquals(1, port.nonces.distinct().size)
            assertArrayEquals(bytes, received.toByteArray())
            assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
            assertEquals(100, progress.last())
        }
    }

    @Test fun noPayloadOnMissingConsentEarlySuccessOrWrongCredit() {
        for (bad in listOf("", "LL1 ERROR {n}\n", "LL1 REBOOT {n}\n", "LL1 NEXT {n} 0 1025\n",
            "LL1 NEXT {n} 1 112\n", "LL1 NEXT 0000000000000000 0 112\n", "LL1 BOOT\n")) {
            val port = Port(packet = 1) { verb, n, _ ->
                when (verb) {
                    "VERSION" -> "LL1 VERSION $n R ARMED 41 1\n"
                    "UPDATE" -> "LL1 WAIT $n\n" + bad.replace("{n}", n)
                    else -> error("Unexpected payload")
                }
            }
            assertThrows(IOException::class.java) { UsbUpdate(port).install(armed, image) {} }
            assertEquals(listOf("VERSION", "UPDATE"), port.writes)
        }
    }

    @Test fun extraBytesInSameReadStopBeforeDataOrSuccess() {
        val replies = listOf("LL1 WAIT {n}\nLL1 NEXT {n} 0 112\n", "LL1 NEXT {n} 112 288\n", "LL1 REBOOT {n}\n")
        for (at in replies.indices) {
            for (extra in listOf("LL1 ERROR {n}\n", "LL1 ERROR\n", "LL1 BOOT\n", "LL1 NEXT {n} 112 288\n", "L", "\u0000")) {
                val progress = mutableListOf<Int>()
                var index = 0
                val port = Port(packet = 128) { verb, n, _ ->
                    if (verb == "VERSION") "LL1 VERSION $n R ARMED 41 1\n" else {
                        val reply = replies[index] + if (index == at) extra else ""
                        index++
                        reply.replace("{n}", n)
                    }
                }
                assertThrows(IOException::class.java) { UsbUpdate(port).install(armed, image) { progress += it } }
                assertEquals(at, port.writes.count { it == "DATA" })
                assertTrue(100 !in progress)
            }
        }
    }

    @Test fun noSkippingUnsolicitedLinesAfterFirstCredit() {
        val port = Port(packet = 128) { verb, n, _ ->
            when (verb) {
                "VERSION" -> "LL1 VERSION $n R ARMED 41 1\n"
                "UPDATE" -> "LL1 WAIT $n\nLL1 NEXT $n 0 112\n"
                "DATA" -> "LL1 S 0000000000000001 10 2 -80 72\nLL1 NEXT $n 112 288\n"
                else -> error("Unexpected command")
            }
        }
        assertThrows(IOException::class.java) { UsbUpdate(port).install(armed, image) {} }
        assertEquals(listOf("VERSION", "UPDATE", "DATA"), port.writes)
    }

    @Test fun noRetryOrSuccessOnDuplicateCreditWriteFailureOrLostFinalAck() {
        for (bad in listOf("write failure", "repeat", "", "LL1 ERROR {n}\n", "LL1 REBOOT\n", "LL1 REBOOT {n}",
            "LL1 REBOOT {n}\r\n", "LL1 REBOOT 0000000000000000\n")) {
            val progress = mutableListOf<Int>()
            val port = Port(packet = 1) { verb, n, args ->
                when (verb) {
                    "VERSION" -> "LL1 VERSION $n R ARMED 41 1\n"
                    "UPDATE" -> "LL1 WAIT $n\nLL1 NEXT $n 0 112\n"
                    "DATA" -> when {
                        bad == "repeat" -> "LL1 NEXT $n 0 112\n"
                        args[0] == "0" -> "LL1 NEXT $n 112 288\n"
                        bad == "write failure" -> throw IOException()
                        else -> bad.replace("{n}", n)
                    }
                    else -> error("Unexpected command")
                }
            }
            assertThrows(IOException::class.java) { UsbUpdate(port).install(armed, image) { progress += it } }
            assertEquals(if (bad == "repeat") 1 else 2, port.writes.count { it == "DATA" })
            assertTrue(100 !in progress)
        }
    }
}
