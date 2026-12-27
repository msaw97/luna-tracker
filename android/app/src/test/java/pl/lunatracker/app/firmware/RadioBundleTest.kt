package pl.lunatracker.app.firmware

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.BuildConfig
import pl.lunatracker.app.R

class RadioBundleTest {
    private val fixture = factoryBytes()
    private val pin = "bcb144187f3ba31b6ad24a49c625856e7c718aec5c6362b27b228316c526b0aa"
    private val app = FactoryImage.read(fixture.inputStream(), pin).app
    private val header = ByteBuffer.allocate(112).put("LUNAOTA1".toByteArray()).putInt(42).putInt(app.size)
        .put(MessageDigest.getInstance("SHA-256").digest(app)).put(ByteArray(64) { it.toByte() }).array()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun snapshot() = RadioBundle.read(fixture.inputStream(), pin, header.hex())

    @Test fun validatesTheActualReleaseWhenPresent() {
        val input = File("../radio/ll1.lunafactory")
        if (BuildConfig.FACTORY_SHA256.isEmpty()) {
            assertFalse(input.exists())
            assertTrue(BuildConfig.OTA_HEADER.isEmpty())
            return
        }
        val release = input.inputStream().use { RadioBundle.read(it, BuildConfig.FACTORY_SHA256, BuildConfig.OTA_HEADER) }
        assertEquals(release.factory.build, release.update.build)
        val bytes = ByteArrayOutputStream().also(release.update::writeTo).toByteArray()
        assertEquals(BuildConfig.OTA_HEADER, bytes.copyOfRange(0, 112).hex())
        assertArrayEquals(release.factory.app, bytes.copyOfRange(112, bytes.size))
    }

    @Test fun sameSnapshotForFactoryUsbAndWifi() {
        val release = snapshot()
        fixture.fill(0)
        assertArrayEquals(app, release.factory.app)
        assertArrayEquals(header + app, ByteArrayOutputStream().also(release.update::writeTo).toByteArray())
        assertEquals(42, release.update.build)
        assertThrows(IllegalArgumentException::class.java) { snapshot() }
    }

    @Test fun rejectsWrongFactoryPinOrInconsistentOtaBeforeOfferingEither() {
        assertThrows(IllegalArgumentException::class.java) { RadioBundle.read(fixture.inputStream(), "0".repeat(64), header.hex()) }
        assertThrows(java.io.EOFException::class.java) {
            RadioBundle.read(fixture.inputStream(), pin, header.copyOf().apply { this[15]++ }.hex())
        }
        for (bad in listOf("", "g".repeat(224), header.hex() + "00") + listOf(0, 11, 16).map { index ->
            header.copyOf().apply { this[index]++ }.hex()
        }) assertThrows(IllegalArgumentException::class.java) { RadioBundle.read(fixture.inputStream(), pin, bad) }
    }

    @Test fun usbAndWifiCompareOnlyAfterReadAndOnlyOfferStrictUpgrades() {
        val release = snapshot()
        for (role in RadioRole.entries) {
            val wifi = FirmwareState(role, release)
            assertSame(release.update, wifi.firmware)
            assertFalse(wifi.canUpload)
            assertFalse(wifi.copy(message = R.string.ota_trial, trialBuild = 40).canUpload)
            val usb = SetupState(SetupStep.UPDATE, update = release.update)
            assertFalse(usb.canWrite)
            for ((build, status) in listOf(41 to BuildStatus.AVAILABLE, 42 to BuildStatus.CURRENT, 43 to BuildStatus.AHEAD)) {
                val checked = wifi.copy(message = R.string.ota_current, checkedBuild = build)
                assertEquals(status, checked.comparison)
                assertEquals(build < 42, checked.canUpload)
                assertFalse(checked.copy(busy = true).canUpload)
                val board = UsbInfo(role.name.single(), "ARMED", build, true)
                val read = usb.copy(inspection = Inspection("usb", board))
                assertEquals(status, read.comparison(release.update))
                assertEquals(build < 42, read.canWrite)
                for (other in listOf(board.copy(ota = false), board.copy(state = "STAGED"))) {
                    val incompatible = usb.copy(inspection = Inspection("usb", other))
                    assertNull(incompatible.comparison(release.update))
                    assertFalse(incompatible.canWrite)
                }
            }
        }
    }
}
