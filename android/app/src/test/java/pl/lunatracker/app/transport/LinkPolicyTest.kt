package pl.lunatracker.app.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.lunatracker.app.protocol.ChangeState
import pl.lunatracker.app.protocol.LinkSettings
import pl.lunatracker.app.protocol.LunaRadioLinkSession
import pl.lunatracker.app.protocol.ProbeState
import pl.lunatracker.app.protocol.Snapshot

class LinkPolicyTest {
    @Test fun onlyOneMatchingDeviceAndNoSubstitutionWhileAwaitingPermission() {
        assertTrue(isLunaRadioLinkCandidate(0x303a, 0x1001))
        assertFalse(isLunaRadioLinkCandidate(0x303a, 0x0009))
        assertFalse(isLunaRadioLinkCandidate(0x1234, 0x1001))
        assertEquals("a", selectReceiver(listOf("a"), "a"))
        failure("MISSING") { selectReceiver(emptyList()) }
        failure("MULTIPLE") { selectReceiver(listOf("a", "b"), "a") }
        failure("DETACHED") { selectReceiver(listOf("b"), "a") }
        failure("DETACHED") { selectReceiver(emptyList(), "a") }
    }

    @Test fun shortWritesAdvanceWithoutReplayingThePrefix() {
        val calls = mutableListOf<Pair<Int, Int>>()
        writeFully(7) { offset, remaining ->
            calls.add(offset to remaining)
            minOf(remaining, 3)
        }
        assertEquals(listOf(0 to 7, 3 to 4, 6 to 1), calls)
        for (invalid in listOf(-1, 0, 8)) failure("USB_ERROR") { writeFully(7) { _, _ -> invalid } }
    }

    @Test fun deadlineOnlyAppliesDuringHandshakeAndRebootEndsReception() {
        assertEquals("HANDSHAKE", Snapshot().linkState(29_999).status)
        assertEquals("TIMEOUT", Snapshot().linkState(30_000).status)
        val ready = Snapshot(readyAtMs = 1200)
        assertEquals("READY", ready.linkState(90_000).status)
        val rejected = Snapshot(rebooted = true).linkState(90_000)
        assertEquals("REBOOTED", rejected.status)
        assertNull(rejected.timerBaseMs())
    }

    @Test fun timerStartsAtReadyThenUsesOnlyActualContact() {
        val ready = Snapshot(readyAtMs = 1200)
        assertNull(Snapshot().linkState(1000).timerBaseMs())
        assertEquals(1200L, ready.linkState(2000).timerBaseMs())
        val heard = ready.copy(contactMs = 3200L).linkState(6000)
        assertEquals(3200L, heard.timerBaseMs())
        assertNull(heard.copy(status = "DETACHED").timerBaseMs())
    }

    @Test fun blockedUiReceivesNewestFixOnceWithoutLosingHistoryOrReplayingStatus() {
        val session = LunaRadioLinkSession { 3 }
        val nonce = session.hello().decodeToString().substringAfterLast(' ').trimEnd()
        val live = LiveUpdates()
        val recorded = mutableListOf<Long>()
        var callbacks = 0
        fun read(line: String, now: Long) {
            session.feed("LL1 $line\n".toByteArray(), now, now) { recorded += it.unixMs }
            if (live.offer(session.snapshot.linkState(now), false)) callbacks++
        }
        read("READY $nonce", 0)
        read("CAPS $nonce CFG1", 1)
        read("CAPS $nonce CFG2", 2)
        for (i in 1..100) {
            read("P $nonce M200:200:5 $i ${i * 200} 100 $i -80 20", i * 200L + 60)
        }
        read("P $nonce M200:200:5 101 19800 100 1 -82 10", 20260)
        read("S $nonce U200:200:5 102 -85 0", 20460)
        assertEquals(1, callbacks)
        val shown = live.take().state.radio
        assertEquals(102, shown.packets)
        assertEquals(100, shown.measurements)
        assertEquals(20000L, shown.fix?.unixMs)
        assertEquals(460L, shown.fix?.ageMs(20460))
        assertTrue(shown.gpsRateUnverified)
        assertEquals((1..100).map { it * 200L }, recorded)
        assertEquals(recorded.takeLast(3), shown.recentFixes.map { it.unixMs })
        read("P $nonce M200:200:5 103 20600 100 103 -80 20", 20660)
        assertEquals(2, callbacks)
        assertEquals(20600L, live.take().state.radio.fix?.unixMs)
    }

    @Test fun coalescingCarriesCommandHandoffOnceAndNeverAcrossAttempts() {
        val first = LiveUpdates()
        val second = LiveUpdates()
        val ready = LinkState("READY", Snapshot(readyAtMs = 50))
        val pending = ready.copy(radio = ready.radio.copy(probe = ProbeState.PENDING))
        val resolved = ready.copy(radio = ready.radio.copy(probe = ProbeState.COMPATIBLE))
        assertTrue(first.offer(ready, false))
        assertFalse(first.offer(pending, true))
        assertFalse(first.offer(resolved, false))
        assertTrue(second.offer(ready, false))
        assertEquals(LiveUpdates.Update(ready, false), second.take())
        assertEquals(LiveUpdates.Update(resolved, true), first.take())
        assertTrue(first.offer(resolved, false))
        assertFalse(first.take().handoff)
    }

    @Test fun oneHandoffUntilPendingIsPublishedAndResolved() {
        val commands = SettingsMailbox()
        val settings = LinkSettings(5000, 15000, 9)
        val radio = Snapshot(readyAtMs = 100, contactMs = 200,
            settings = LinkSettings(), configSupported = true)
        val ready = LinkState("READY", radio)
        commands.offer(ready.copy(status = "DETACHED"), settings)
        commands.offer(ready.copy(radio = radio.copy(configSupported = false)), settings)
        commands.offer(ready.copy(radio = radio.copy(settings = null)), settings)
        commands.offer(ready, LinkSettings(gpsMs = 200))
        assertNull(commands.take())
        commands.offer(ready, settings)
        commands.offer(ready, LinkSettings())
        assertEquals(SettingsCommand.Apply(settings, LinkSettings(), false), commands.take())
        commands.offer(ready, settings)
        assertNull(commands.take())
        val pending = ready.copy(radio = radio.copy(change = ChangeState.PENDING, requested = settings))
        commands.handoffPublished()
        commands.offer(pending, settings)
        assertNull(commands.take())
        val done = ready.copy(radio = pending.radio.copy(change = ChangeState.APPLIED, settings = settings))
        assertNull(commands.take())
        commands.offer(done, LinkSettings())
        assertEquals(SettingsCommand.Apply(LinkSettings(), settings, false), commands.take())
    }

    @Test fun probeAndSettingsShareOneExplicitHandoffAndRequireTheSameBaseline() {
        val session = LunaRadioLinkSession()
        val nonce = session.hello().decodeToString().substringAfterLast(' ').trimEnd()
        val commands = SettingsMailbox()
        val fast = LinkSettings(200, 200, 5)
        val legacy = LinkSettings(1000, 1000, 7)
        fun feed(text: String) = session.feed(text.toByteArray(), 100, 100)
        fun state() = session.snapshot.linkState(100)
        feed("LL1 READY $nonce\nLL1 CAPS $nonce CFG1\nLL1 S $nonce 10 1 -99 1\n")
        commands.offerProbe(state())
        feed("LL1 CAPS $nonce CFG2\n")
        commands.offerProbe(state().copy(status = "DETACHED"))
        commands.offer(state(), fast)
        assertNull(commands.take())
        commands.offerProbe(state())
        commands.offer(state(), legacy)
        val probe = commands.take()!!
        assertEquals(SettingsCommand.Probe, probe)
        commands.offerProbe(state())
        assertNull(commands.take())
        assertEquals("LL1 PROBE $nonce\n", probe.start(session, 100)?.decodeToString())
        commands.handoffPublished()
        commands.offer(state(), legacy)
        commands.offerProbe(state())
        assertNull(commands.take())
        feed("LL1 QUEUED $nonce\nLL1 PEER $nonce CFG2\n")
        commands.offer(state(), fast)
        val apply = commands.take()!!
        feed("LL1 S $nonce U200:800:7 2 -99 1\n")
        assertNull(apply.start(session, 100))
        commands.handoffPublished()
        commands.offer(state(), fast)
        val retry = commands.take()!!
        feed("LL1 S $nonce M200:800:7 3 -99 1\n")
        assertNull(retry.start(session, 100))
        commands.handoffPublished()
        commands.offer(state(), fast)
        assertEquals("LL1 CONFIG2 $nonce 200:200:5\n", commands.take()!!.start(session, 100)?.decodeToString())
    }

    @Test fun disconnectRetainsContactButNoControlStateOrCustomPeriod() {
        val radio = Snapshot(readyAtMs = 100, contactMs = 500, packets = 3,
            settings = LinkSettings(200, 800, 7), configSupported = true,
            receiverCfg2 = true, probe = ProbeState.COMPATIBLE, gpsRateUnverified = true,
            change = ChangeState.PENDING, requested = LinkSettings())
        assertEquals(500L, radio.linkState(90_000).timerBaseMs())
        val disconnected = radio.disconnected()
        assertEquals(Snapshot(contactMs = 500, packets = 3), disconnected)
        assertNull(LinkState("DETACHED", disconnected).timerBaseMs())
    }

    @Test fun automaticStartRespectsDisconnectAndDenial() {
        for (status in listOf("IDLE", "MISSING", "DETACHED")) assertTrue(LinkState(status).autoConnectAllowed())
        for (status in listOf("STOPPED", "DENIED", "CONNECTING", "READY", "PERMISSION", "REBOOTED", "MULTIPLE", "TIMEOUT")) {
            assertFalse(LinkState(status).autoConnectAllowed())
        }
    }

    private fun failure(status: String, action: () -> Unit) {
        assertEquals(status, assertThrows(LinkFailure::class.java) { action() }.status)
    }
}
