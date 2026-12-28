package pl.lunatracker.app.ui

import org.junit.Assert.*
import org.junit.Test
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.ProbeState
import pl.lunatracker.app.protocol.Snapshot
import pl.lunatracker.app.transport.LinkState

class SettingsTest {
    private val fast = LinkSettings(200, 800, 7)
    private val baseline = LinkSettings(500, 500, 6)
    private val radio = Snapshot(readyAtMs = 100, contactMs = 200, settings = baseline,
        configSupported = true, receiverCfg2 = true, probe = ProbeState.COMPATIBLE)

    @Test fun draftAndFractionalLabelsDoNotRoundIntervalsOrThresholdsToWholeSeconds() {
        assertEquals(SettingsDraft(200, 800, 7), SettingsDraft(fast))
        assertEquals("0.2", fractionalSeconds(200))
        assertEquals("0.5", fractionalSeconds(500))
        assertEquals("0.8", fractionalSeconds(fast.radioMs))
        assertEquals("1.6", fractionalSeconds(fast.staleAfterMs))
        assertEquals("2.4", fractionalSeconds(fast.silentAfterMs))
        assertEquals("0.001", fractionalSeconds(1))
        assertEquals("1.035", fractionalSeconds(1035))
    }

    @Test fun confirmationRequiresBothCapabilitiesForFastButNotForRollback() {
        val ready = LinkState("READY", radio)
        assertNotNull(ready.confirmation(fast))
        assertNull(ready.confirmation(null))
        assertNull(ready.confirmation(baseline))
        assertNull(ready.confirmation(LinkSettings(200, 500, 6)))
        assertNull(ready.copy(status = "DETACHED").confirmation(fast))
        assertNull(ready.copy(radio = radio.copy(settings = null)).confirmation(fast))
        assertNull(ready.copy(radio = radio.copy(receiverCfg2 = false)).confirmation(fast))
        val unchecked = ready.copy(radio = radio.copy(probe = ProbeState.UNCHECKED))
        assertNull(unchecked.confirmation(fast))
        assertNotNull(unchecked.confirmation(LinkSettings()))
        assertNull(ready.copy(radio = radio.copy(probe = ProbeState.PENDING)).confirmation(LinkSettings()))
    }

    @Test fun confirmationSurvivesOnlyUnchangedBaselineInSameSession() {
        val ready = LinkState("READY", radio)
        val confirmation = ready.confirmation(fast)
        assertEquals(confirmation, ready.copy(radio = radio.copy(contactMs = 700, packets = 2)).confirmation(fast))
        assertNotEquals(confirmation, ready.copy(radio = radio.copy(gpsRateUnverified = true)).confirmation(fast))
        assertNotEquals(confirmation, ready.copy(radio = radio.copy(settings = LinkSettings())).confirmation(fast))
        assertNotEquals(confirmation, ready.copy(radio = radio.copy(readyAtMs = 150)).confirmation(fast))
        assertNotEquals(confirmation, ready.confirmation(LinkSettings()))
    }
}
