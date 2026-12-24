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
        assertEquals("HANDSHAKE", Snapshot().linkState(29_999).status)
        assertEquals("TIMEOUT", Snapshot().linkState(30_000).status)
        val ready = Snapshot(readyAtMs = 1200)
        assertEquals("READY", ready.linkState(90_000).status)
        val rejected = ready.copy(error = "RECEIVER").linkState(90_000)
        assertEquals("PROTOCOL_ERROR", rejected.status)
        assertEquals("RECEIVER", rejected.radio.error)
        assertNull(rejected.timerBaseMs())
    }

    @Test fun timerStartsAtValidatedCompletionThenUsesOnlyActualContact() {
        val ready = Snapshot(readyAtMs = 1200)
        assertNull(Snapshot().linkState(1000).timerBaseMs())
        assertEquals(1200L, ready.linkState(2000).timerBaseMs())
        val heard = ready.copy(contactMs = 3200L).linkState(6000)
        assertEquals(3200L, heard.timerBaseMs())
        assertNull(heard.copy(status = "DETACHED").timerBaseMs())
    }

    @Test fun automaticStartRespectsDisconnectAndDenial() {
        for (status in listOf("IDLE", "MISSING", "DETACHED")) assertTrue(LinkState(status).autoConnectAllowed())
        for (status in listOf("STOPPED", "DENIED", "CONNECTING", "READY", "PERMISSION", "PROTOCOL_ERROR", "MULTIPLE")) {
            assertFalse(LinkState(status).autoConnectAllowed())
        }
    }

    private fun failure(status: String, action: () -> Unit) {
        assertEquals(status, assertThrows(LinkFailure::class.java) { action() }.status)
    }
}
