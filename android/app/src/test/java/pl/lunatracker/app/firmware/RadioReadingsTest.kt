package pl.lunatracker.app.firmware

import org.junit.Assert.*
import org.junit.Test

class RadioReadingsTest {
    private val readings = RadioReadings()
    private val receiver = UsbInfo('R', "ARMED", 12, true)

    @Test fun releaseNamesUseZeroBasedPatchesButUpdatesCompareNumericBuilds() {
        assertEquals("0.1.0", firmwareVersion(1))
        assertEquals("0.1.1", firmwareVersion(2))
        assertEquals("0.1.9", firmwareVersion(10))
        assertEquals("0.1.10", firmwareVersion(11))
        assertEquals(BuildStatus.AVAILABLE, compareBuilds(10, 11))
        assertEquals(BuildStatus.AHEAD, compareBuilds(11, 10))
        assertEquals("0.1.2147483646", firmwareVersion(Int.MAX_VALUE))
    }

    @Test fun onlyRunningVersionsAreShownAndRolesStaySeparate() {
        assertTrue(readings.last.value.isEmpty())
        readings.usb(UsbInfo('N', "NEW", 10, true))
        assertTrue(readings.last.value.isEmpty())
        readings.wifi(RadioRole.T, 10)
        readings.usb(receiver)
        val transmitter = readings.last.value.getValue(RadioRole.T)
        assertEquals(RadioReading(10, ReadVia.WIFI, true), transmitter)
        assertEquals(BuildStatus.AVAILABLE, transmitter.comparison(12))
        val found = readings.last.value.getValue(RadioRole.R)
        assertEquals(RadioReading(12, ReadVia.USB, true), found)
        assertEquals(BuildStatus.CURRENT, found.comparison(12))
        assertEquals(BuildStatus.AHEAD, found.comparison(11))
        assertNull(found.comparison(null))
        assertEquals("0.1.11", firmwareVersion(found.build))
        readings.wifi(RadioRole.R, null)
        assertEquals(mapOf(RadioRole.T to transmitter), readings.last.value)
    }

    @Test fun readOnlySummaryDoesNotEnableUploadsOrSuggestIncompatibleUpdates() {
        for (board in listOf(receiver.copy(ota = false), receiver.copy(state = "STAGED"))) {
            readings.usb(board)
            val reported = readings.last.value.getValue(RadioRole.R)
            assertEquals(12, reported.build)
            assertFalse(reported.canUpdate)
            assertNull(reported.comparison(13))
        }
        assertFalse(FirmwareState(role = RadioRole.R, trialBuild = 13).canUpload)
        assertFalse(SetupState(SetupStep.UPDATE).canWrite)
    }

    @Test fun aWriteInvalidatesTheTargetUntilReadBackAndReprovisioningClearsBoth() {
        for (step in listOf(SetupStep.STAGE_T, SetupStep.FACTORY)) {
            readings.wifi(RadioRole.T, 11)
            readings.usb(receiver)
            readings.beforeUsbWrite(SetupStep.PASSWORD, receiver)
            assertEquals(2, readings.last.value.size)
            readings.beforeUsbWrite(SetupStep.UPDATE, receiver)
            assertEquals(setOf(RadioRole.T), readings.last.value.keys)
            readings.usb(receiver.copy(build = 13))
            assertEquals(13, readings.last.value[RadioRole.R]?.build)
            readings.beforeUsbWrite(step, null)
            assertTrue(readings.last.value.isEmpty())
        }
    }
}
