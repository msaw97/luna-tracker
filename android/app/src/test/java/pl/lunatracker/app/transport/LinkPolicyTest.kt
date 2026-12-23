package pl.lunatracker.app.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.lunatracker.app.protocol.Snapshot

class LinkPolicyTest {
    @Test fun onlyOneMatchingDeviceAndNoSubstitutionWhileAwaitingPermission() {
        assertTrue(isXiao(0x2886, 0x0059))
        assertFalse(isXiao(0x2886, 0x0058))
        assertFalse(isXiao(0x1234, 0x0059))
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

    @Test fun deadlineOnlyAppliesDuringHandshakeAndErrorsWin() {
        assertEquals("HANDSHAKE", Snapshot().linkState(29_999, null).status)
        assertEquals("TIMEOUT", Snapshot().linkState(30_000, null).status)
        val ready = Snapshot(ready = true, candidate = 17)
        assertEquals("READY", ready.linkState(90_000, null).status)
        val rejected = ready.copy(error = "RECEIVER").linkState(90_000, null)
        assertEquals("PROTOCOL_ERROR", rejected.status)
        assertEquals("RECEIVER", rejected.radio.error)
        assertFalse(rejected.radio.canConfirm(17))
    }

    @Test fun timerStartsAtConfirmationThenUsesOnlyActualContact() {
        val ready = Snapshot(ready = true, candidate = 17)
        assertFalse(ready.copy(ready = false).canConfirm(17))
        assertFalse(ready.canConfirm(18))
        assertTrue(ready.canConfirm(17))
        assertNull(ready.linkState(1000, null).timerBaseMs())
        val confirmed = ready.copy(confirmed = true)
        assertFalse(confirmed.canConfirm(17))
        assertEquals(1200L, confirmed.linkState(2000, 1200).timerBaseMs())
        val heard = confirmed.copy(contactMs = 3200L).linkState(6000, 1200)
        assertEquals(1200L, heard.confirmedMs)
        assertEquals(3200L, heard.timerBaseMs())
        assertNull(LinkState("CONNECTING").confirmedMs)
        assertNull(ready.linkState(7000, 1200).confirmedMs)
    }

    private fun failure(status: String, action: () -> Unit) {
        assertEquals(status, assertThrows(LinkFailure::class.java) { action() }.status)
    }
}
