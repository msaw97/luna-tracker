package pl.lunatracker.app.firmware

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OtaProtocolTest {
    private val bytes = packageBytes()
    private val image = FirmwarePackage.read(bytes.inputStream())

    @Test fun checksCurrentBuildWithoutAnyRequestOrSecondResponse() {
        for (role in RadioRole.entries) {
            val output = ByteArrayOutputStream()
            val input = "LL1 OTA $role 2147483647\n".byteInputStream()
            assertEquals(OtaResult.Current(Int.MAX_VALUE), exchange(input, output, role, null, null))
            assertEquals(0, output.size())
        }
    }

    @Test fun sendsExactlyPutThenUnchangedPackageAndReportsOnlyTrial() {
        for (role in RadioRole.entries) {
            val input = "LL1 OTA $role 1\nLL1 REBOOT\n".byteInputStream()
            val output = ByteArrayOutputStream()
            assertEquals(OtaResult.Trial(42), exchange(input, output, role, image, 1))
            assertArrayEquals("LL1 PUT $role\n".toByteArray() + bytes, output.toByteArray())
        }
    }

    @Test fun wrongRoleBlocksBothOperationsAndOnlyStrictUpgradesAreSent() {
        val output = ByteArrayOutputStream()
        for (firmware in listOf(null, image)) {
            assertEquals(OtaResult.WrongRole,
                exchange("LL1 OTA R 1\n".byteInputStream(), output, RadioRole.T, firmware, 1))
        }
        for (build in listOf(42, 43, Int.MAX_VALUE)) {
            assertEquals(OtaResult.NotNewer(build),
                exchange("LL1 OTA T $build\n".byteInputStream(), output, RadioRole.T, image, build))
        }
        assertEquals(0, output.size())
    }

    @Test fun noUploadIfTheReadbackIsAbsentOrChangedEvenWhenBothAreOlder() {
        val output = ByteArrayOutputStream()
        for (reviewed in listOf(null, 39)) {
            assertEquals(OtaResult.Changed,
                exchange("LL1 OTA R 40\n".byteInputStream(), output, RadioRole.R, image, reviewed))
        }
        assertEquals(0, output.size())
    }

    @Test fun rejectsNonCanonicalOrIncompleteGreetingsBeforeAnyWrite() {
        val output = ByteArrayOutputStream()
        val invalidBuilds = listOf("", "0", "-1", "+1", "01", "1 ", " 1", "1.0", "2147483648", "99999999999")
        for (line in invalidBuilds.map { "LL1 OTA T $it\n" } + listOf(
            "", "LL1 OTA T 1", "LL1 OTA T 1\r\n", "LL1 OTA X 1\n", "LL1 OTA t 1\n", "LL1 OTA  T 1\n",
            "LL2 OTA T 1\n", "LL1 OTA T 1\u0000\n", "LL1 OTA T ١\n", "\nLL1 OTA T 1\n",
        )) {
            assertThrows(IOException::class.java) { exchange(line.byteInputStream(), output, RadioRole.T, image, 1) }
        }
        val endless = "a".repeat(10_000).byteInputStream()
        assertThrows(IOException::class.java) { exchange(endless, output, RadioRole.T, image, 1) }
        assertEquals(10_000 - 21, endless.available())
        assertEquals(0, output.size())
    }

    @Test fun errorEofAndUnexpectedResponsesNeverMeanTrialOrTriggerRetry() {
        for (reply in listOf("LL1 ERROR\n", "", "LL1 REBOOT", "LL1 REBOOT\r\n", "LL1 OK\n", "LL1 REBOOT!\n", "\nLL1 REBOOT\n")) {
            val input = "LL1 OTA R 41\n$reply".byteInputStream()
            val output = ByteArrayOutputStream()
            assertThrows(IOException::class.java) { exchange(input, output, RadioRole.R, image, 41) }
            assertArrayEquals("LL1 PUT R\n".toByteArray() + bytes, output.toByteArray())
        }
    }

    @Test fun stopsImmediatelyOnPartialWriteEvenIfReplyIsAvailable() {
        val output = object : OutputStream() {
            var written = 0
            override fun write(b: Int) {
                if (++written == 100) throw IOException()
            }
        }
        val input = "LL1 OTA T 2\nLL1 REBOOT\n".byteInputStream()
        assertThrows(IOException::class.java) { exchange(input, output, RadioRole.T, image, 2) }
        assertEquals(100, output.written)
        assertEquals("LL1 REBOOT\n".length, input.available())
    }
}
